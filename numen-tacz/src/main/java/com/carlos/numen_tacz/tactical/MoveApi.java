package com.carlos.numen_tacz.tactical;

import com.dwinovo.numen.agent.script.ApiError;
import com.dwinovo.numen.agent.script.ErrorKind;
import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.sdk.Doc;
import com.dwinovo.numen.sdk.CellOrEntity;
import com.dwinovo.numen.sdk.EntityRef;
import com.dwinovo.numen.sdk.Example;
import com.dwinovo.numen.sdk.Fn;
import com.dwinovo.numen.sdk.Job;
import com.dwinovo.numen.sdk.Note;
import com.dwinovo.numen.sdk.Omitted;
import com.dwinovo.numen.sdk.Pending;
import com.dwinovo.numen.sdk.SeeAlso;
import com.dwinovo.numen.sdk.ServerCall;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

/**
 * 给大模型用的战术移动接口（{@code tacz.move.*}）。
 *
 * <p>为什么单独一个 group：numen 的 API 名是「命名空间.分组.函数」三段式，
 * 枪械读写在 {@code tacz.gun.*}，移动在 {@code tacz.move.*}，模型看文档时一眼能分清
 * 「我现在能打什么」和「我该怎么走」。
 *
 * <h2>阻塞还是后台</h2>
 * <ul>
 *   <li>{@code strafe} 是 0.5 秒的短动作，阻塞（{@link Pending}）——模型拿到结果就能决定下一步；</li>
 *   <li>{@code retreat}/{@code pursue} 可能几秒到十几秒，走 {@link Job}，结束发 {@code task_finished}，
 *       不把程序卡死。</li>
 * </ul>
 */
public final class MoveApi {
    private static final int STRAFE_DEFAULT_TICKS = 10;
    private static final int STRAFE_MAX_TICKS = 40;
    private static final double RETREAT_DEFAULT_DISTANCE = 12.0D;
    private static final double RETREAT_MAX_DISTANCE = 40.0D;
    private static final int RETREAT_DEFAULT_SECONDS = 4;
    private static final int RETREAT_MAX_SECONDS = 15;
    private static final double PURSUE_DEFAULT_RANGE = 8.0D;
    private static final int PURSUE_DEFAULT_SECONDS = 15;
    private static final int PURSUE_MAX_SECONDS = 60;

    private MoveApi() {
    }

    /** 由 {@code NumenPlugins.register} 调用。 */
    public static void install(NumenApi numen) {
        numen.api("move", "Tactical movement with a gun: strafe to dodge, retreat to break contact, pursue a runner.",
                MoveApi.class);
    }

    @Fn("Sidestep left or right for a moment while keeping your eyes on the target.")
    @Example("tacz.move.strafe({direction = \"right\", ticks = 10, target = 184})")
    @Note("A short tactical dodge (0.5 s by default), not a pathfind: it presses A/D like a player, with a temporary speed boost and jump so it actually clears the line of fire. Walk into a wall and it fails — use tacz.move.retreat for a real route.")
    @Note("While strafing you do not fire: fire_at braces your feet. Dodge first, then fire.")
    @SeeAlso({"tacz.move.retreat", "tacz.move.pursue", "tacz.gun.fire_at"})
    public static Pending<TacticalResults.Moved> strafe(ServerCall call, Strafe args) {
        String direction = normalizeDirection(args.direction().orElse("right"));
        int ticks = clamp(args.ticks().orElse(STRAFE_DEFAULT_TICKS), 2, STRAFE_MAX_TICKS);
        int targetId = args.target().map(ref -> call.entity(ref).getId()).orElse(-1);
        boolean jump = args.jump().orElse(true);
        return call.sync(new TacticalTaskRecords.Strafe(call, direction, ticks, targetId, jump));
    }

    @Fn("Back away from a threat until you are farther away, following a real path.")
    @Example("tacz.move.retreat({distance = 14, from = 184, seconds = 4})")
    @Note("Background work: returns at once, then reports as a task_finished event. Without from it backs away from the nearest PVP threat, else the nearest hostile mob.")
    @Note("It reuses the body's pathfinding and consent rules: if the route needs to break or place blocks, your owner is asked first.")
    @SeeAlso({"tacz.move.strafe", "tacz.move.pursue"})
    public static Job<TacticalResults.Moved> retreat(ServerCall call, Retreat args) {
        double distance = clamp(args.distance().orElse(RETREAT_DEFAULT_DISTANCE), 2.0D, RETREAT_MAX_DISTANCE);
        int seconds = clamp(args.seconds().orElse(RETREAT_DEFAULT_SECONDS), 1, RETREAT_MAX_SECONDS);
        int fromId = args.from()
                .map(ref -> ref.in((net.minecraft.server.level.ServerLevel) call.her().level()))
                .map(Entity::getId)
                .orElse(-1);
        return Job.of(new TacticalTaskRecords.Retreat(call, distance, fromId, seconds));
    }

    @Fn("Chase one entity until you are within range of it, or walk to a last-known position when the target is out of sight.")
    @Example("tacz.move.pursue(184, {range = 8, seconds = 20})")
    @Example("tacz.move.pursue({x = 120, y = 64, z = -35}, {range = 4, seconds = 20})")
    @Note("Background work: returns at once, then reports as a task_finished event. This is what ends the \"they backed off and I stood still\" problem.")
    @Note("Passing coordinates (a Pos/Block, e.g. the lkp attribute of a ghost target) walks to that spot instead — use it when the target left <targets>, then scan again on arrival.")
    @Note("While a coordinate chase is running, the body's flee instinct is suppressed so she reaches the spot instead of running away; it resumes when the task ends or she drops to 2 HP.")
    @Note("If the same target is seen again while walking, the destination is updated to the newer last-known position instead of the stale one.")
    @Note("If a chased entity dies, changes dimension or vanishes it fails with TARGET_LOST instead of walking to the last spot forever. A coordinate chase simply arrives.")
    @Note("While pursuing, if the magazine runs dry the task reloads once on the spot (same task, it does NOT interrupt the chase); do not call tacz.gun.reload during a pursue.")
    @SeeAlso({"tacz.move.strafe", "tacz.gun.fire_at", "tacz.gun.engage"})
    public static Job<TacticalResults.Moved> pursue(ServerCall call, Pursue args) {
        double range = clamp(args.range().orElse(PURSUE_DEFAULT_RANGE), 2.0D, 24.0D);
        int seconds = clamp(args.seconds().orElse(PURSUE_DEFAULT_SECONDS), 1, PURSUE_MAX_SECONDS);
        CellOrEntity ref = args.target();
        if (ref.cell() != null) {
            return Job.of(new TacticalTaskRecords.Pursue(call, -1, ref.cell(), range, seconds));
        }
        LivingEntity target = call.entity(ref.entity()) instanceof LivingEntity living
                ? living : null;
        if (target == null) {
            throw new ApiError(ErrorKind.NOT_FOUND, "that entity is not a living thing you can chase",
                    (String) null);
        }
        return Job.of(new TacticalTaskRecords.Pursue(call, target.getId(), null, range, seconds));
    }

    private static String normalizeDirection(String raw) {
        String text = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return switch (text) {
            case "left", "l", "a" -> "left";
            case "right", "r", "d", "" -> "right";
            default -> throw new ApiError(ErrorKind.BAD_ARGUMENT,
                    "direction is left or right; got \"" + raw + "\"", (String) null);
        };
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    /** strafe 的参数。 */
    public record Strafe(
            @Doc("left or right.") @Omitted("right") Optional<String> direction,
            @Doc("How long to hold the key, in ticks (2-40).") @Omitted("10 ticks") Optional<Integer> ticks,
            @Doc("What to keep facing: an Entity from numen.scan.entities, or its id.") @Omitted("keep facing where you face")
            Optional<EntityRef> target,
            @Doc("Jump while strafing, which makes you much harder to hit.") @Omitted("true") Optional<Boolean> jump) {
    }

    /** retreat 的参数。 */
    public record Retreat(
            @Doc("How far to get from the threat, in blocks (2-40).") @Omitted("12") Optional<Double> distance,
            @Doc("The threat to back away from; defaults to the nearest PVP threat or hostile mob.")
            @Omitted("nearest threat") Optional<EntityRef> from,
            @Doc("Time budget in seconds (1-15).") @Omitted("4") Optional<Integer> seconds) {
    }

    /** pursue 的参数：实体或坐标（LKP）。 */
    public record Pursue(
            @Doc("The entity to chase (id/Entity), or a cell (Pos/Block) to walk to — use the lkp of a ghost target.")
            CellOrEntity target,
            @Doc("Stop once you are this many blocks from it (2-24).") @Omitted("8") Optional<Double> range,
            @Doc("Time budget in seconds (1-60).") @Omitted("15") Optional<Integer> seconds) {
    }
}
