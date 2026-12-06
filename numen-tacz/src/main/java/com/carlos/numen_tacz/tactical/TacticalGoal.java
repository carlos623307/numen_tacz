package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.combat.PvpMemory;
import com.dwinovo.numen.core.nav.Trip;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Snapshots;
import com.dwinovo.numen.pathing.search.Goal;
import com.dwinovo.numen.pathing.search.Goals;
import com.dwinovo.numen.pathing.spec.RouteSpec;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * 后撤/追击的共用小工具：解析「威胁」、算落点、开 {@link Trip}。
 *
 * <p>刻意不直接改玩家速度，也不自己写避障：全部复用 numen 的寻路与同意链，
 * 这样跨地形/需要挖方块时仍会问主人，不会把假人带进岩浆或别人家。
 */
public final class TacticalGoal {
    /** 没给 from 时，最多在这个半径内找最近的敌对生物。 */
    private static final double FALLBACK_ENEMY_RANGE = 24.0D;

    private TacticalGoal() {
    }

    /**
     * 解析后撤要远离的对象。
     *
     * <p>优先级：调用方显式给的实体 → {@link PvpMemory#nearestThreat} → 24 格内最近的 {@link Enemy}。
     * 都没有就返回 null，由任务回传可读原因，而不是原地乱走。
     */
    public static LivingEntity resolveThreat(NumenPlayer her, int fromId) {
        if (fromId >= 0) {
            Entity explicit = her.level().getEntity(fromId);
            if (explicit instanceof LivingEntity living && living.isAlive()) {
                return living;
            }
        }
        Player pvp = PvpMemory.nearestThreat(her);
        if (pvp != null) {
            return pvp;
        }
        return her.level().getEntitiesOfClass(
                        LivingEntity.class,
                        her.getBoundingBox().inflate(FALLBACK_ENEMY_RANGE),
                        entity -> entity instanceof Enemy && entity != her && entity.isAlive())
                .stream()
                .min(Comparator.comparingDouble(her::distanceToSqr))
                .orElse(null);
    }

    /** 从威胁反方向找一个不高于 12 格的落点；找不到就退回「朝反方向走」的列目标。 */
    public static Goal retreatGoal(NumenPlayer her, LivingEntity threat, double distance) {
        Vec3 away = her.position().subtract(threat.position());
        if (away.x * away.x + away.z * away.z < 0.01D) {
            away = new Vec3(1.0D, 0.0D, 0.0D);
        }
        away = away.normalize().scale(Math.max(2.0D, distance));
        BlockPos candidate = BlockPos.containing(her.position().add(away));
        BlockPos standing = Goals.standingOn(her.level(), Snapshots.stats(her), candidate);
        if (standing != null) {
            return Goals.within(Goals.at(standing), 0.0D, 2.0D);
        }
        return Goals.within(Goals.column(candidate.getX(), candidate.getZ()), 0.0D, 3.0D);
    }

    /** 追到目标 {@code range} 格以内（不是踩到它身上，避免贴脸被近战）。 */
    public static Goal approachGoal(LivingEntity target, double range) {
        return Goals.within(Goals.at(target.blockPosition()), 0.0D, Math.max(1.0D, range));
    }

    /** 追到最后已知位置（LKP）附近 {@code range} 格内；到点后由模型重新扫描。 */
    public static Goal pointGoal(BlockPos point, double range) {
        return Goals.within(Goals.at(point), 0.0D, Math.max(1.0D, range));
    }

    /**
     * 侧翼绕行点（P2，2026-11-22）：从威胁方向 90° 侧移 {@code offset} 格并稍微前压，
     * 优先落在可站立方块上，找不到就退化成「朝那个方向的列目标」。
     *
     * <p>用途：追击时如果敌方视线正对着她（直线冲锋 = 活靶子），先插一个侧向点，
     * 形成 Z 字走位，绕开敌方枪线后再继续追。
     */
    public static BlockPos flankPoint(NumenPlayer her, LivingEntity threat, boolean left, double offset) {
        Vec3 away = her.position().subtract(threat.position());
        if (away.x * away.x + away.z * away.z < 1.0E-4D) {
            away = new Vec3(1.0D, 0.0D, 0.0D);
        }
        away = away.normalize();
        Vec3 side = left ? new Vec3(-away.z, 0.0D, away.x) : new Vec3(away.z, 0.0D, -away.x);
        Vec3 wanted = her.position().add(side.scale(Math.max(3.0D, offset))).add(away.scale(1.0D));
        BlockPos candidate = BlockPos.containing(wanted);
        BlockPos standing = Goals.standingOn(her.level(), Snapshots.stats(her), candidate);
        return standing != null ? standing : candidate;
    }

    public static BlockPos toward(Entity entity) {
        return entity.blockPosition();
    }

    public static Trip tripTo(NumenPlayer her, Goal goal, BlockPos toward) {
        return Trip.to(her, goal, RouteSpec.defaults(), toward);
    }

    /** 找一把现在就能打、或者换弹就能打的枪；没有就 empty。模型选过枪就优先用那把。 */
    public static java.util.Optional<com.carlos.numen_tacz.gun.GunHandle> usableGun(
            net.minecraft.server.level.ServerPlayer player) {
        return com.carlos.numen_tacz.gun.GunHand.preferred(player)
                .filter(handle -> handle.data().loaded() || handle.data().canReload())
                .or(() -> com.carlos.numen_tacz.gun.GunHand.bestUsable(player));
    }

    /** 附近敌对生物数量（给日志/未来感官用）。 */
    public static int hostilesNear(NumenPlayer her, double radius) {
        List<LivingEntity> found = her.level().getEntitiesOfClass(
                LivingEntity.class,
                her.getBoundingBox().inflate(radius),
                entity -> entity instanceof Enemy && entity != her && entity.isAlive());
        return found.size();
    }

    /** 目标是否还活着且和她在同一维度。 */
    public static boolean valid(NumenPlayer her, LivingEntity target) {
        return target != null && target.isAlive() && !target.isRemoved() && target.level() == her.level();
    }

    /** 非 Mob/Player 的 LivingEntity 用不到，但保留类型判断给调用方。 */
    public static boolean isMob(Entity entity) {
        return entity instanceof Mob;
    }
}
