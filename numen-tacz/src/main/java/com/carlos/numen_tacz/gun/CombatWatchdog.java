package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.pathing.body.Snapshots;
import com.dwinovo.numen.pathing.search.Goal;
import com.dwinovo.numen.pathing.search.Goals;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 枪械战斗的走位看门狗（P1）。
 *
 * <p>解决“目标后撤/移动/躲进掩体后，她站在环里不动也不开枪”：
 *
 * <ul>
 *   <li>目标移动且距离超出站位环 → 要求重建寻路；</li>
 *   <li>视线连续被挡 10 tick → 选一个侧向 60°/90° 的合法站位，临时站过去找射界；</li>
 *   <li>自己 20 tick 没位移且目标在环外 → 重建寻路；连续 3 次还走不动 → 绕侧；</li>
 *   <li>40 tick 没开火 + 目标在动 → 重建寻路（不让她“举着枪等”）。</li>
 * </ul>
 *
 * <p>只改 {@link GunState#repathNow}/{@link GunState#forcedGoal}，真正的寻路由
 * {@code AttackCompanionTask.driveApproach()} 和 {@code standoffGoal()} 的注入点执行。
 * 每个任务一份，不静态共享。
 */
public final class CombatWatchdog {
    private static final int LOS_CHECK_INTERVAL = 5;
    private static final int LOS_BLOCKED_TRIGGER = 10;
    private static final int STUCK_TRIGGER = 20;
    private static final int NO_SHOT_TRIGGER = 40;
    private static final int REPATH_GAP = 20;
    private static final int FLANK_GAP = 30;
    private static final long FORCED_TICKS = 40L;

    private Vec3 lastOwnPos;
    private long lastMoveTick;
    private Vec3 lastTargetPos;
    private long lastTargetMoveTick;
    private long lastLosCheck;
    private boolean losBlocked;
    private long blockedSince;
    private long lastRepathTick;
    private long lastFlankTick;
    private long lastLogTick;
    private int repaths;

    public void tick(ServerPlayer player, Entity target, GunState state) {
        if (player == null || target == null || !target.isAlive() || target.isRemoved()) {
            return;
        }
        long now = player.level().getGameTime();
        double distance = player.distanceTo(target);

        if (lastOwnPos == null) {
            lastOwnPos = player.position();
            lastMoveTick = now;
        } else if (player.position().distanceToSqr(lastOwnPos) > 0.09D) {
            lastOwnPos = player.position();
            lastMoveTick = now;
        }

        boolean targetMoved = false;
        if (lastTargetPos == null) {
            lastTargetPos = target.position();
            lastTargetMoveTick = now;
        } else if (target.position().distanceToSqr(lastTargetPos) > 4.0D) {
            lastTargetPos = target.position();
            lastTargetMoveTick = now;
            targetMoved = true;
        }

        if (now - lastLosCheck >= LOS_CHECK_INTERVAL) {
            lastLosCheck = now;
            losBlocked = blocked(player, target);
        }
        if (losBlocked) {
            if (blockedSince == 0L) {
                blockedSince = now;
            }
        } else {
            blockedSince = 0L;
        }

        // 目标后撤到站位环外，或目标在动但已经很久没开火 → 重建寻路
        boolean outsideRing = distance > GunCombat.MAX_RANGE;
        boolean noShotForAWhile = state.lastShotTick > 0L && now - state.lastShotTick > NO_SHOT_TRIGGER;
        if (outsideRing && (targetMoved || now - lastTargetMoveTick <= 20L)
                && now - lastRepathTick >= REPATH_GAP) {
            requestRepath(state, now, "目标移动，重新寻路");
        } else if (outsideRing && now - lastMoveTick > STUCK_TRIGGER
                && now - lastRepathTick >= REPATH_GAP) {
            requestRepath(state, now, "距离 " + Math.round(distance) + " 格但走不动");
            if (repaths >= 3) {
                forceFlank(player, target, state, now, "连续走不动，绕侧");
            }
        } else if (noShotForAWhile && targetMoved && now - lastFlankTick >= FLANK_GAP) {
            forceFlank(player, target, state, now, "目标在动但很久没开火");
        }

        // 视线被挡：先绕侧找射界；找不到合法的侧点就重新接近
        if (losBlocked && blockedSince > 0L && now - blockedSince >= LOS_BLOCKED_TRIGGER) {
            forceFlank(player, target, state, now, "射界被挡 " + (now - blockedSince) + " tick");
        }

        if (state.forcedUntil > 0L && now > state.forcedUntil) {
            state.forcedGoal = null;
            state.forcedUntil = 0L;
        }
    }

    /** 本 tick 是否要清掉旧 nav，让 driveApproach 下一 tick 重建。 */
    public boolean consumeRepath(GunState state) {
        if (!state.repathNow) {
            return false;
        }
        state.repathNow = false;
        return true;
    }

    private void requestRepath(GunState state, long now, String why) {
        state.repathNow = true;
        lastRepathTick = now;
        if (repaths < 99) {
            repaths++;
        }
        log(now, "[numen_tacz] 枪械走位：{}", why);
    }

    private void forceFlank(ServerPlayer player, Entity target, GunState state, long now, String why) {
        if (now - lastFlankTick < FLANK_GAP) {
            return;
        }
        lastFlankTick = now;
        Goal goal = flankGoal(player, target, player.distanceTo(target));
        if (goal == null) {
            // 找不到有射界的侧点：先靠近，至少不要站着
            BlockPos targetPos = target.blockPosition();
            goal = Goals.within(Goals.column(targetPos.getX(), targetPos.getZ()), 0.0D, 6.0D);
        }
        state.forcedGoal = goal;
        state.forcedUntil = now + FORCED_TICKS;
        state.repathNow = true;
        lastRepathTick = now;
        log(now, "[numen_tacz] 枪械走位：{} → {}", why, goal == null ? "无" : "临时站位");
    }

    private Goal flankGoal(ServerPlayer player, Entity target, double distance) {
        Vec3 raw = player.position().subtract(target.position());
        Vec3 flat = new Vec3(raw.x, 0.0D, raw.z);
        if (flat.lengthSqr() < 0.01D) {
            flat = new Vec3(1.0D, 0.0D, 0.0D);
        }
        flat = flat.normalize();
        double radius = Math.max(8.0D, Math.min(16.0D, distance <= 0.0D ? 10.0D : distance));
        double[] angles = {Math.toRadians(60.0D), Math.toRadians(-60.0D),
                Math.toRadians(90.0D), Math.toRadians(-90.0D),
                Math.toRadians(120.0D), Math.toRadians(-120.0D)};

        for (double angle : angles) {
            double cos = Math.cos(angle);
            double sin = Math.sin(angle);
            double x = flat.x * cos - flat.z * sin;
            double z = flat.x * sin + flat.z * cos;
            Vec3 candidate = target.position().add(x * radius, 0.0D, z * radius);
            BlockPos standing = Goals.standingOn(player.level(), Snapshots.stats(player),
                    BlockPos.containing(candidate));
            if (standing == null) {
                continue;
            }
            Vec3 eye = new Vec3(standing.getX() + 0.5D, standing.getY() + 1.6D, standing.getZ() + 0.5D);
            HitResult hit = player.level().clip(new ClipContext(
                    eye, GunAim.aimPoint(target), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
            if (hit.getType() == HitResult.Type.MISS) {
                return Goals.within(Goals.at(standing), 0.0D, 2.0D);
            }
        }
        return null;
    }

    private boolean blocked(ServerPlayer player, Entity target) {
        HitResult hit = player.level().clip(new ClipContext(
                player.getEyePosition(), GunAim.aimPoint(target),
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
        return hit.getType() != HitResult.Type.MISS;
    }

    private void log(long now, String pattern, Object... args) {
        if (now - lastLogTick < 40L) {
            return;
        }
        lastLogTick = now;
        NumenTacz.LOG.info(pattern, args);
    }
}
