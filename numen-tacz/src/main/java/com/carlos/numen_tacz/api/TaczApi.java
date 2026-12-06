package com.carlos.numen_tacz.api;

import com.carlos.numen_tacz.combat.CombatSession;
import com.carlos.numen_tacz.combat.WeaponPolicy;
import com.carlos.numen_tacz.combat.WeaponPreference;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.GunHand;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunLoadout;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.carlos.numen_tacz.tactical.TacticalResults;
import com.carlos.numen_tacz.tactical.TacticalTaskRecords;
import com.dwinovo.numen.agent.script.ApiError;
import com.dwinovo.numen.agent.script.ErrorKind;
import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.core.task.combat.AttackTaskRecord;
import com.dwinovo.numen.core.task.combat.Fought;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Hotbar;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.sdk.Doc;
import com.dwinovo.numen.sdk.EntityRef;
import com.dwinovo.numen.sdk.Example;
import com.dwinovo.numen.sdk.Fn;
import com.dwinovo.numen.sdk.Job;
import com.dwinovo.numen.sdk.Note;
import com.dwinovo.numen.sdk.Omitted;
import com.dwinovo.numen.sdk.Pending;
import com.dwinovo.numen.sdk.SeeAlso;
import com.dwinovo.numen.sdk.ServerCall;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.TaskRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.world.entity.Entity;

/**
 * 给大模型用的 {@code tacz.gun.*} 接口（Phase 3 / Step 6）。
 *
 * <p>为什么是 {@code tacz.gun.xxx} 而不是 {@code tacz.xxx}：numen 的 API 注册表是
 * 「命名空间.分组.函数」三段式（{@code numen.fight.attack}、{@code numen.task.status}），
 * 分组不能为空。所以三个函数实际叫：
 * <pre>
 *   tacz.gun.get_inventory()
 *   tacz.gun.set_weapon_preference("auto" | "ranged" | "melee")
 *   tacz.gun.engage(entity_id)
 *   tacz.gun.auto_engage(true | false)
 *   tacz.gun.held()
 * </pre>
 *
 * <p>设计原则：**读的状态永远是真的，写的状态一定能查回来**。
 * 所有函数都直接读背包/策略对象，不缓存，模型调完立刻能验证。
 */
public final class TaczApi {
    /** engage 一单最长 2 分钟，和 numen 的 fight.attack 一致。 */
    private static final long ENGAGE_TICKS = 2400L;

    private TaczApi() {
    }

    /** 由 {@code NumenPlugins.register} 调用。 */
    public static void install(NumenApi numen) {
        // P0（2026-11-22）：以前一个函数的返回类型没有 codec，会让整个 gun 组注册回滚，
        // 模型连 fire_at/reload 都看不到。现在：完整组失败 → 至少保底注册最小接口。
        try {
            numen.api("gun", "TACZ guns: what you carry, which weapon you prefer, and fighting with it.", TaczApi.class);
        } catch (Throwable broken) {
            com.carlos.numen_tacz.NumenTacz.LOG.error(
                    "[numen_tacz] tacz.gun 完整注册失败（整个 gun 组被回滚）：{}", broken.toString(), broken);
            try {
                numen.api("gun", "TACZ guns (core): fire and reload.", CoreGunApi.class);
                com.carlos.numen_tacz.NumenTacz.LOG.warn(
                        "[numen_tacz] 已降级注册 tacz.gun 最小接口（fire_at / reload / held）");
            } catch (Throwable again) {
                com.carlos.numen_tacz.NumenTacz.LOG.error(
                        "[numen_tacz] tacz.gun 最小接口也注册失败，模型将没有 tacz.gun", again);
            }
        }
        try {
            numen.contributeBodyState(TaczApi::bodyState);
        } catch (Throwable broken) {
            com.carlos.numen_tacz.NumenTacz.LOG.error(
                    "[numen_tacz] <gun>/<arsenal> 身体状态片段注册失败（不影响 API）：{}", broken.toString());
        }
    }

    // ------------------------------------------------------------------ 读

    @Fn("Every TACZ gun you carry: its id, magazine, reserve ammo and slot.")
    @Example("tacz.gun.get_inventory()")
    @Note("Read-only and instant. Call it before a fight or after picking something up.")
    @Note("magazine is what is in the gun now; reserve is loose ammo of the same caliber in your inventory.")
    @SeeAlso({"tacz.gun.held", "tacz.gun.set_weapon_preference", "tacz.gun.engage"})
    public static Inventory getInventory(ServerCall call) {
        NumenPlayer her = call.her();
        Optional<GunHandle> main = GunHand.mainHand(her);
        int mainSlot = main.map(GunHandle::slot).orElse(-1);

        List<Gun> guns = new ArrayList<>();
        for (GunHandle handle : GunHand.scan(her)) {
            GunSnapshot data = handle.data();
            guns.add(new Gun(data.gunId(), data.magazine(), data.reserve(), handle.slot(),
                    handle.slot() == mainSlot, data.magazineSize(), data.fireMode(),
                    data.rpm(), data.damage(), data.bulletSpeed()));
        }
        return new Inventory(guns, WeaponPolicy.preference(her).id(), TaczConfig.autoEngage());
    }

    @Fn("The gun in your main hand, or nothing when you hold something else.")
    @Example("local g = tacz.gun.held()\nprint(g.id, g.magazine, g.reserve)")
    @Note("Read-only. Returns { equipped = false } when the main hand is not a gun.")
    @SeeAlso({"tacz.gun.get_inventory"})
    public static Held held(ServerCall call) {
        Optional<GunHandle> main = GunHand.mainHand(call.her());
        if (main.isEmpty()) {
            return new Held(false, "", 0, 0, 0, "");
        }
        GunSnapshot data = main.get().data();
        return new Held(true, data.gunId(), data.magazine(), data.reserve(), main.get().slot(), data.fireMode());
    }

    @Fn("Which weapon you will pick when a fight starts: auto, ranged or melee.")
    @Example("tacz.gun.weapon_preference()")
    @Note("Read-only. auto means the body decides by distance and ammo; melee keeps the gun on your back.")
    @SeeAlso({"tacz.gun.set_weapon_preference"})
    public static Preference weaponPreference(ServerCall call) {
        WeaponPreference preference = WeaponPolicy.preference(call.her());
        return new Preference(preference.id(), TaczConfig.autoEngage());
    }

    // ------------------------------------------------------------------ 写

    @Fn("Choose what you fight with: auto, ranged or melee.")
    @Example("tacz.gun.set_weapon_preference(\"melee\")")
    @Note("Takes effect on the next fight tick: melee makes the body walk in and swing even while it carries a gun.")
    @Note("Setting auto also releases a gun you picked with tacz.gun.equip, so the body decides by distance and ammo again.")
    @Note("It is per-body and lasts until the server restarts or you set it back to auto.")
    @SeeAlso({"tacz.gun.weapon_preference", "tacz.gun.engage"})
    public static Preference setWeaponPreference(ServerCall call, SetPreference args) {
        String text = args.preference() == null ? "" : args.preference().strip();
        WeaponPreference wanted = WeaponPreference.parse(text).orElseThrow(() -> new ApiError(
                ErrorKind.BAD_ARGUMENT,
                "weapon preference is auto, ranged or melee; got \"" + text + "\"",
                (String) null));
        WeaponPreference before = WeaponPolicy.preference(call.her());
        WeaponPolicy.set(call.her(), wanted);
        return new Preference(wanted.id(), TaczConfig.autoEngage());
    }

    @Fn("Equip one of your guns by slot (0-35) or by its id, and keep using it for this fight.")
    @Example("tacz.gun.equip({gun = \"tacz:kar98\"})")
    @Example("tacz.gun.equip({slot = 3})")
    @Note("Instant. The low-level reflex then keeps this gun (even across reloads) instead of picking another one; it only falls back when this gun has no rounds and no reserve left.")
    @Note("While this gun is usable the body will NOT switch you back to melee at close range: your pick wins over distance and over the low-anger melee rule.")
    @Note("Use it when the range changes: a sniper at 25+ blocks, an SMG under 10. The starting gun is chosen by the body.")
    @SeeAlso({"tacz.gun.get_inventory", "tacz.gun.held", "tacz.gun.fire_at", "tacz.gun.set_weapon_preference"})
    public static Held equip(ServerCall call, Equip args) {
        NumenPlayer her = call.her();
        List<GunHandle> guns = GunHand.scan(her);
        Integer slot = args.slot().orElse(null);
        String wanted = args.gun().map(String::strip).orElse("");
        GunHandle found = null;
        for (GunHandle handle : guns) {
            if (slot != null && handle.slot() == slot) {
                found = handle;
                break;
            }
            if (slot == null && !wanted.isEmpty() && handle.data().gunId() != null
                    && (wanted.equalsIgnoreCase(handle.data().gunId())
                            || handle.data().gunId().toLowerCase(Locale.ROOT)
                                    .contains(wanted.toLowerCase(Locale.ROOT)))) {
                found = handle;
                break;
            }
        }
        if (found == null) {
            StringBuilder list = new StringBuilder();
            for (GunHandle handle : guns) {
                if (list.length() > 0) {
                    list.append(", ");
                }
                list.append(handle.data().gunId()).append("(slot ").append(handle.slot()).append(')');
            }
            throw new ApiError(ErrorKind.NOT_FOUND,
                    "没有这把枪：slot=" + slot + " gun=\"" + wanted + "\"；可用："
                            + (list.length() == 0 ? "背包里没有枪" : list),
                    (String) null);
        }
        try {
            if (her.getInventory().selected != found.slot()) {
                Hotbar.hold(her, found.slot());
            }
        } catch (RuntimeException broken) {
            throw new ApiError(ErrorKind.FAILED,
                    "切枪失败：" + broken.getClass().getSimpleName() + " — " + broken.getMessage(),
                    (String) null);
        }
        GunLoadout.choose(her, found);
        com.carlos.numen_tacz.NumenTacz.LOG.info("[numen_tacz] 模型选枪：{} → {}（slot {}，弹匣 {}/{}，备弹 {}）",
                her.getName().getString(), found.data().gunId(), found.slot(),
                found.data().magazine(), found.data().magazineSize(), found.data().reserve());
        return held(call);
    }

    @Fn("Read or set whether you go after enemies on your own while idle.")
    @Example("tacz.gun.auto_engage(false)")
    @Note("Leave the argument out to just read the current value.")
    @Note("While it is on, your body picks the nearest hostile when you have given it no task, and stops the moment you do.")
    public static AutoEngage autoEngage(ServerCall call, SetAutoEngage args) {
        Boolean wanted = args.enabled().orElse(null);
        if (wanted != null) {
            TaczConfig.setAutoEngage(wanted);
            TaczConfig.save();
            if (!wanted) {
                // 模型叫停：显式/自动的持续交战也一起停，避免“说了停还在追”
                CombatSession.clear(call.her(), "模型 auto_engage(false)");
            }
        }
        return new AutoEngage(TaczConfig.autoEngage());
    }

    @Fn("Fight one entity until it is dead, lost or out of reach, and keep the engagement alive across deaths.")
    @Example("tacz.gun.engage(184)")
    @Note("Background work: returns at once and reports as a task_finished event when it ends.")
    @Note("Sustained: after the target dies it enters a 10 s alert; if the same player respawns (tracked by UUID) it re-engages at once, and a new enemy in range is taken too. Call tacz.gun.stop_engage() or numen.task.stop to end it.")
    @Note("Unlike auto-engage this is your order, so it runs even while another task is queued; it asks your owner first when their rules require it. In a sustained engagement the body uses your gun instead of falling back to fists after a kill.")
    @SeeAlso({"tacz.gun.stop_engage", "tacz.gun.set_weapon_preference", "tacz.gun.get_inventory", "numen.task.status"})
    public static Job<Fought> engage(ServerCall call, Engage args) {
        Entity target = call.entity(args.entity());
        if (!target.isAlive() || target.isRemoved()) {
            throw new ApiError(ErrorKind.NOT_FOUND,
                    target.getName().getString() + " is already dead/removed; pick a live target",
                    (String) null);
        }
        AttackTaskRecord record = new AttackTaskRecord(
                call.fn(), call.callId(), call.her().level().getGameTime() + ENGAGE_TICKS,
                List.of(target.getId()), false);
        // 会话在模型任务之外继续存在：目标死亡后按 UUID 追踪复活，直到 stop_engage/超时。
        CombatSession.beginExplicit(call.her(), target, record);
        return Job.<Fought>of(record).replayedAs(new Engage(EntityRef.of(target)));
    }

    @Fn("Stop the sustained engagement (explicit engage or auto PVP alert) and release the fight.")
    @Example("tacz.gun.stop_engage()")
    @Note("Use this when the owner says stop, or when the fight is clearly over and you do not want a respawn chase.")
    @SeeAlso({"tacz.gun.engage", "tacz.gun.auto_engage"})
    public static Stopped stopEngage(ServerCall call) {
        boolean stopped = CombatSession.stop(call.her(), "模型 stop_engage");
        // 如果初始 engage 任务还在 current 槽，也一起停；否则她还会继续打这一轮
        TaskRecord active = CompanionTickDispatcher.currentTaskFor(call.her().getUUID());
        if (active != null && "tacz.gun.engage".equals(active.getToolName())) {
            CompanionTickDispatcher.stopActive(call.her(), TaskRecord.StopCause.TASK_STOP);
            stopped = true;
        }
        return new Stopped(stopped);
    }

    @Fn("Aim at one entity and fire at it now, then report hits and ammo left.")
    @Example("tacz.gun.fire_at(184, {shots = 3})")
    @Example("tacz.gun.fire_at(184, {shots = 1, max_ticks = 80})")
    @Example("tacz.gun.fire_at(184, {shots = 0})")
    @Note("Blocks until the burst ends (usually under 2 seconds): draw, aim down sights, lead the target, check line of fire, then fire. It does NOT travel — call numen.move.to or tacz.move.pursue first if it is far.")
    @Note("shots = 0 (or sustain = true) keeps firing until the target dies, the magazine is empty, the line of fire is blocked, or max_ticks runs out. Use it in a sustained PVP engagement; keep 1-3 shots for ordinary mobs.")
    @Note("Attacking a player still goes through your owner's rules: when they require asking, the call waits for the answer, and a refusal fires nothing.")
    @Note("Walking accuracy: it braces your feet before each shot, so you do not shoot on the move. Strafe first, then fire — the low-level reflex is the one that fires while strafing.")
    @SeeAlso({"tacz.gun.reload", "tacz.move.strafe", "tacz.gun.get_inventory"})
    public static Pending<TacticalResults.Fired> fireAt(ServerCall call, FireAt args) {
        Entity target = call.entity(args.target());
        boolean sustain = args.sustain().orElse(false)
                || args.shots().map(shots -> shots != null && shots == 0).orElse(false);
        int shots = sustain ? 0 : clamp(args.shots().orElse(1), 1, 30);
        int defaultTicks = shots == 0
                ? TaczConfig.pvpSustainMaxTicks()
                : 40 + shots * 20;
        int maxTicks = clamp(args.maxTicks().orElse(defaultTicks), 40, 600);
        return call.authorize(Action.attack(target))
                .thenWait(allowed -> call.sync(
                        new TacticalTaskRecords.FireAt(call, target.getId(), shots, maxTicks)));
    }

    @Fn("Reload the gun in your main hand now, and report the magazine before and after.")
    @Example("tacz.gun.reload()")
    @Note("Blocks until the reload finishes. If the main hand is not a gun it takes the best usable one from your backpack first.")
    @Note("It never creates ammo: with no reserve it fails and says so — pick ammo up instead of calling it again.")
    @SeeAlso({"tacz.gun.held", "tacz.gun.fire_at", "tacz.gun.get_inventory"})
    public static Pending<TacticalResults.Reloaded> reload(ServerCall call) {
        return call.sync(new TacticalTaskRecords.Reload(call));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ------------------------------------------------------------------ 身体状态（每轮注入提示词）

    static String bodyState(NumenPlayer her) {
        try {
            Optional<GunHandle> main = GunHand.mainHand(her);
            String preference = WeaponPolicy.preference(her).id();
            int mainSlot = main.map(GunHandle::slot).orElse(-1);
            String arsenal = arsenalXml(her, mainSlot);
            if (main.isEmpty()) {
                return "<gun preference=\"" + preference + "\" equipped=\"false\"/>" + arsenal;
            }
            GunSnapshot data = main.get().data();
            return "<gun preference=\"" + preference + "\""
                    + " id=\"" + data.gunId() + "\""
                    + " ammo=\"" + data.magazine() + "\""
                    + " reserve=\"" + data.reserve() + "\""
                    + " mode=\"" + data.fireMode() + "\"/>" + arsenal;
        } catch (RuntimeException broken) {
            return "";
        }
    }

    /**
     * 武器库全貌：**所有**可用枪（不只是主手），让模型自己决定远近切枪。
     *
     * <p>用户 2026-11-21 要求：底层不再按距离替模型选枪，只决定起始枪。模型看到这张表
     * 就能在混战里 `tacz.gun.equip`：远距离切狙、贴脸切冲锋枪。最多列 6 把，控制 token。
     */
    private static String arsenalXml(NumenPlayer her, int mainSlot) {
        List<GunHandle> guns;
        try {
            guns = GunHand.scan(her);
        } catch (RuntimeException | LinkageError broken) {
            return "";
        }
        if (guns.isEmpty()) {
            return "";
        }
        int chosen = GunLoadout.chosenSlot(her);
        StringBuilder out = new StringBuilder(64 + guns.size() * 96);
        out.append("<arsenal count=\"").append(guns.size()).append('"');
        if (chosen >= 0) {
            out.append(" chosen=\"").append(chosen).append('"');
        }
        out.append('>');
        int shown = 0;
        for (GunHandle handle : guns) {
            if (shown++ >= 6) {
                break;
            }
            GunSnapshot data = handle.data();
            out.append("<a slot=\"").append(handle.slot()).append('"')
                    .append(" id=\"").append(data.gunId()).append('"')
                    .append(" ammo=\"").append(data.magazine()).append('"')
                    .append(" size=\"").append(data.magazineSize()).append('"')
                    .append(" reserve=\"").append(data.reserve()).append('"')
                    .append(" mode=\"").append(data.fireMode()).append('"')
                    .append(" rpm=\"").append(data.rpm()).append('"')
                    .append(" dmg=\"").append(String.format(Locale.ROOT, "%.1f", data.damage())).append('"');
            if (data.bulletSpeed() > 0.0F) {
                out.append(" speed=\"").append(String.format(Locale.ROOT, "%.0f", data.bulletSpeed())).append('"');
            }
            out.append(" equipped=\"").append(handle.slot() == mainSlot).append('"');
            if (handle.slot() == chosen) {
                out.append(" chosen=\"true\"");
            }
            out.append("/>");
        }
        out.append("</arsenal>");
        return out.toString();
    }

    // ------------------------------------------------------------------ 参数/返回值

    /** 一把枪的现状。 */
    @Doc("One gun you carry.")
    public record Gun(
            @Doc("Its id, e.g. tacz:p90.") String id,
            @Doc("Rounds in the gun right now (a chambered round counts).") int magazine,
            @Doc("Loose ammo of the same caliber in your inventory.") int reserve,
            @Doc("Inventory slot, 0-35.") int slot,
            @Doc("True when this is the gun in your main hand.") boolean inHand,
            @Doc("Magazine size, 0 when unknown.") int magazineSize,
            @Doc("AUTO, SEMI or BURST.") String fireMode,
            @Doc("Rounds per minute.") int rpm,
            @Doc("Base damage per bullet (double: numen has no float codec).") double damage,
            @Doc("Bullet speed in TACZ units.") double bulletSpeed) {
    }

    /** 背包总览 + 当前策略。 */
    @Doc("What you carry and how you will fight.")
    public record Inventory(
            @Doc("Your TACZ guns; the main-hand one first.") List<Gun> guns,
            @Doc("auto, ranged or melee.") String preference,
            @Doc("Whether you go after enemies on your own while idle.") boolean autoEngage) {
    }

    /** 主手那把枪。 */
    @Doc("The gun in your main hand.")
    public record Held(
            @Doc("False when the main hand is not a TACZ gun.") boolean equipped,
            @Doc("Its id, empty when not equipped.") String id,
            @Doc("Rounds in it now.") int magazine,
            @Doc("Loose ammo of the same caliber.") int reserve,
            @Doc("Inventory slot.") int slot,
            @Doc("AUTO, SEMI or BURST.") String fireMode) {
    }

    /** 当前武器偏好。 */
    @Doc("Your weapon preference right now.")
    public record Preference(
            @Doc("auto, ranged or melee.") String preference,
            @Doc("Whether auto-engage is on.") boolean autoEngage) {
    }

    /** 改偏好的参数。 */
    public record SetPreference(
            @Doc("auto, ranged or melee.") String preference) {
    }

    /** 主动索敌开关的参数。 */
    public record SetAutoEngage(
            @Doc("true to fight on your own when idle, false to stand down.")
            @com.dwinovo.numen.sdk.Omitted("just read the current value")
            Optional<Boolean> enabled) {
    }

    /** equip 的参数：槽位或枪 id，二选一。 */
    public record Equip(
            @Doc("Inventory slot 0-35 of the gun to take in hand.") @Omitted("use gun")
            Optional<Integer> slot,
            @Doc("Gun id to take in hand, e.g. tacz:kar98 (prefix match allowed).") @Omitted("use slot")
            Optional<String> gun) {
    }

    /** 主动索敌开关的现状。 */
    @Doc("Whether auto-engage is on.")
    public record AutoEngage(
            @Doc("True when the body goes after enemies by itself while idle.") boolean enabled) {
    }

    /** engage 的参数。 */
    public record Engage(
            @Doc("The entity to fight: an Entity from numen.scan.entities, or its id.") EntityRef entity) {
    }

    /** stop_engage 的结果。 */
    @Doc("Whether a sustained engagement was actually cancelled.")
    public record Stopped(
            @Doc("True when an explicit or auto-alert engagement was running and has now stopped.") boolean stopped) {
    }

    /** fire_at 的参数。 */
    public record FireAt(
            @Doc("The entity to shoot: an Entity from numen.scan.entities, or its id.") EntityRef target,
            @Doc("How many rounds to fire (0-30). 0 = keep firing until the target dies, the magazine and reserve are empty, or max_ticks. Default 1.") @Omitted("1")
            Optional<Integer> shots,
            @Doc("Readable alias of shots = 0: sustained fire until empty/dead/timeout. Omit for normal bursts.") @Omitted("false")
            Optional<Boolean> sustain,
            @Doc("Time budget in ticks (40-600); the burst ends early when the shots are done. Default 40 + 20 per shot, 160 for sustained fire.") @Omitted("40 + 20 per shot")
            Optional<Integer> maxTicks) {
    }

    /**
     * 保底接口：完整 {@code tacz.gun} 组因为某个新类型没有 codec 被回滚时，至少保住
     * 「开火 / 换弹 / 看主手」这三个模型最不能缺的函数。
     *
     * <p>只使用已经验证过的类型（{@code Pending<Fired>} / {@code Pending<Reloaded>} / {@code Held}），
     * 不再引用任何新增字段，避免再次连坐。
     */
    public static final class CoreGunApi {
        @Fn("Aim at one entity and fire at it now, then report hits and ammo left.")
        @Example("tacz.gun.fire_at(184, {shots = 3})")
        public static Pending<TacticalResults.Fired> fireAt(ServerCall call, FireAt args) {
            return TaczApi.fireAt(call, args);
        }

        @Fn("Reload the gun in your main hand now.")
        @Example("tacz.gun.reload()")
        public static Pending<TacticalResults.Reloaded> reload(ServerCall call) {
            return TaczApi.reload(call);
        }

        @Fn("The gun in your main hand, or nothing when you hold something else.")
        public static Held held(ServerCall call) {
            return TaczApi.held(call);
        }
    }
}
