package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.tactical.PursueExemption;
import com.dwinovo.numen.core.nav.Trip;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.event.NumenEvents;
import com.dwinovo.numen.pathing.body.Snapshots;
import com.dwinovo.numen.pathing.search.Goal;
import com.dwinovo.numen.pathing.search.Goals;
import com.dwinovo.numen.pathing.spec.RouteSpec;
import com.dwinovo.numen.task.Task;
import com.dwinovo.numen.task.TaskState;
import com.dwinovo.numen.task.reflex.Reflex;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * PVP 低血生存 reflex（P1，用户 2026-11-14 拍板）。
 *
 * <p>只做一件事：<b>真实 HP ≤ 6 且附近有 PVP 威胁时，抢占方向盘撤退 3 秒，然后把控制权
 * 交还给大模型/其他本能。</b>不反击、不吃饭、不长期占方向盘。
 *
 * <p>为什么单独做，而不是塞进 {@link AutoEngage}：AutoEngage 在低血时会
 * {@code canRun=false}，根本不会被 tick；而 {@code FleeChain} 只认 {@link net.minecraft.world.entity.Mob}，
 * 玩家打她不会触发逃跑。结果就是 19:30 日志里那种“3 血站在弹道上被反复打死”。
 *
 * <p>顺序 26：Flee(25) 仍然优先；MobDefense(30)/AutoEngage(35) 让位。只撤 60 tick
 * （3 秒），之后 100 tick 冷却，避免底层长期抢方向盘。
 */
public final class PvpSurvival implements Task, Reflex {
    public static final String ID = "tacz_pvp_survival";

    private static final int RETREAT_TICKS = 60;
    /** 撤退结束后的静默期（200 tick = 10 秒）：把 3 秒撤退变成“一次战术动作”，而不是每 5 秒抢一次。 */
    private static final int COOLDOWN_TICKS = 200;
    private static final double RETREAT_DISTANCE = 12.0D;
    private static final double THREAT_RANGE = 32.0D;

    /** 每具身体撤退结束后的冷却，避免 3 秒一到又立刻抢。 */
    private static final Map<UUID, Long> COOLDOWN_UNTIL = new HashMap<>();
    /** 正在撤退的身体（给 /taczt pvp 看）。 */
    private static final Set<UUID> ACTIVE = ConcurrentHashMap.newKeySet();

    private Trip nav;
    private int ticks;
    private boolean retreating;

    @Override
    public boolean canRun(NumenPlayer companion) {
        if (this.retreating) {
            // 任务③：已经撤退到一半，但模型刚下了 LKP 追击 → 让位，别把追击拽回来。
            if (PursueExemption.blocksRetreat(companion)) {
                NumenTacz.LOG.info("[numen_tacz] PVP 低血撤退让位：{} 正在追击最后已知位置（追击豁免）",
                        companion.getName().getString());
                return false;
            }
            return true;
        }
        return wouldRun(companion);
    }

    /**
     * 本本能现在是否能接管（不改变任何状态）。
     *
     * <p>给 {@link CombatReflex} 用：HP 低于撤退线时，如果这里能撤，就让它撤；
     * 如果它在冷却/没有威胁（例如 10 秒静默期），反射必须自己横移，不能两边都拒绝 ——
     * 2026-11-21 实测的「低血罚站」就是两边同时说“不”造成的。
     */
    public static boolean wouldRun(NumenPlayer companion) {
        if (companion == null) {
            return false;
        }
        if (!TaczConfig.autoEngage() || !TaczConfig.pvpSurvival()) {
            return false;
        }
        if (TaczConfig.pvpEngage() == PvpPolicy.OFF) {
            return false;
        }
        if (companion.reflexPaused(ID) || !companion.isAlive()) {
            return false;
        }
        // 任务③（2026-11-22）：追击 LKP 期间不抢方向盘。
        // 否则会出现“FleeChain 被豁免了，但 PvpSurvival 还是把她拽去撤退”的观感。
        if (PursueExemption.blocksRetreat(companion)) {
            return false;
        }
        if (ACTIVE.contains(companion.getUUID())) {
            return true;
        }
        if (companion.getHealth() > TaczConfig.pvpRetreatHp()) {
            return false;
        }
        if (cooldownLeft(companion) > 0L) {
            return false;
        }
        Player threat = PvpMemory.nearestThreat(companion);
        return threat != null && companion.distanceTo(threat) <= THREAT_RANGE;
    }

    @Override
    public TaskState tick(NumenPlayer companion) {
        if (!this.retreating) {
            if (!begin(companion)) {
                return TaskState.RUNNING;
            }
        }

        this.ticks++;
        Player threat = PvpMemory.nearestThreat(companion);
        if (this.ticks > RETREAT_TICKS || threat == null
                || companion.distanceTo(threat) > THREAT_RANGE + 8.0D) {
            finish(companion, "撤退时间到/威胁已脱离");
            return TaskState.RUNNING;
        }

        if (this.nav == null) {
            finish(companion, "没有可走的撤退路线");
            return TaskState.RUNNING;
        }
        Trip.Status status;
        try {
            status = this.nav.tick();
        } catch (RuntimeException broken) {
            NumenTacz.LOG.error("[numen_tacz] PVP 撤退寻路异常，提前结束", broken);
            finish(companion, "寻路异常");
            return TaskState.RUNNING;
        }
        if (status == Trip.Status.ARRIVED) {
            finish(companion, "已拉开距离");
        } else if (status == Trip.Status.FAILED) {
            finish(companion, "撤退寻路失败：" + this.nav.failReason());
        }
        return TaskState.RUNNING;
    }

    private boolean begin(NumenPlayer companion) {
        Player threat = PvpMemory.nearestThreat(companion);
        if (threat == null) {
            return false;
        }
        this.retreating = true;
        this.ticks = 0;
        ACTIVE.add(companion.getUUID());
        try {
            Goal goal = retreatGoal(companion, threat);
            this.nav = Trip.to(companion, goal, RouteSpec.defaults(), threat.blockPosition());
            NumenTacz.LOG.info("[numen_tacz] PVP 撤退：{} HP {}/{}，远离 {}（{} 格），最多 {} 秒",
                    companion.getName().getString(), fmt(companion.getHealth()), fmt(companion.getMaxHealth()),
                    threat.getName().getString(),
                    String.format(java.util.Locale.ROOT, "%.1f", companion.distanceTo(threat)),
                    RETREAT_TICKS / 20);
            // Q2（2026-11-29）：低血撤退的旁白默认关闭（见 reflex_narrate），
            // 撤退本身完全不受影响，只少一条塞进模型队列的事件。
            if (TaczConfig.reflexNarrate()) {
                NumenEvents.reflex(companion, this,
                        "血量太低，先远离玩家 " + threat.getName().getString() + "，撤 3 秒后把方向盘交还给你");
            }
            return true;
        } catch (RuntimeException broken) {
            NumenTacz.LOG.error("[numen_tacz] PVP 撤退启动失败", broken);
            finish(companion, "启动失败");
            return false;
        }
    }

    private Goal retreatGoal(NumenPlayer companion, Player threat) {
        Vec3 away = companion.position().subtract(threat.position());
        if (away.x * away.x + away.z * away.z < 0.01D) {
            away = new Vec3(1.0D, 0.0D, 0.0D);
        }
        away = away.normalize().scale(RETREAT_DISTANCE);
        BlockPos candidate = BlockPos.containing(companion.position().add(away));
        BlockPos standing = Goals.standingOn(companion.level(), Snapshots.stats(companion), candidate);
        if (standing != null) {
            return Goals.within(Goals.at(standing), 0.0D, 2.0D);
        }
        // 落点没有合法站立位置时退化成“朝那个方向走 12 格”的列目标，仍由 Trip 负责避障
        return Goals.within(Goals.column(candidate.getX(), candidate.getZ()), 0.0D, 3.0D);
    }

    private void finish(NumenPlayer companion, String why) {
        if (this.nav != null) {
            try {
                this.nav.stop();
            } catch (RuntimeException ignored) {
                // 身体可能已经没了
            }
            this.nav = null;
        }
        this.retreating = false;
        try {
            companion.controls().releaseAll();
        } catch (RuntimeException ignored) {
            // 同上
        }
        ACTIVE.remove(companion.getUUID());
        COOLDOWN_UNTIL.put(companion.getUUID(),
                companion.level().getGameTime() + COOLDOWN_TICKS);
        NumenTacz.LOG.info("[numen_tacz] PVP 撤退结束：{}（{}），方向盘交还，{} tick 内不再抢",
                companion.getName().getString(), why, COOLDOWN_TICKS);
    }

    @Override
    public void stop(NumenPlayer companion, StopReason why) {
        boolean wasRetreating = this.retreating;
        if (this.nav != null) {
            try {
                this.nav.stop();
            } catch (RuntimeException ignored) {
                // 忽略
            }
            this.nav = null;
        }
        this.retreating = false;
        this.ticks = 0;
        ACTIVE.remove(companion.getUUID());
        try {
            companion.controls().releaseAll();
        } catch (RuntimeException ignored) {
            // 忽略
        }
        // 正常 finish 已经写了 100 tick 冷却；只有“撤退途中被抢”才缩短为 20 tick，
        // 避免 next tick 的 stop(PREEMPTED) 把正常冷却覆盖掉。
        if (why == StopReason.PREEMPTED && wasRetreating) {
            COOLDOWN_UNTIL.put(companion.getUUID(),
                    companion.level().getGameTime() + 20L);
        }
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String name() {
        return ID;
    }

    @Override
    public String describe() {
        return "血量很低（默认 6 以下）且被玩家追打时，自动后退 3 秒拉开距离，然后把方向盘交还给大模型；"
                + "只撤 3 秒，不会长期抢控制权";
    }

    /** 给 {@code /taczt pvp} 看的状态。 */
    public static String describeState(NumenPlayer companion) {
        if (companion == null) {
            return "无";
        }
        long now = companion.level().getGameTime();
        Long until = COOLDOWN_UNTIL.get(companion.getUUID());
        if (until != null && until <= now) {
            COOLDOWN_UNTIL.remove(companion.getUUID());
            until = null;
        }
        if (ACTIVE.contains(companion.getUUID())) {
            return "撤退中";
        }
        if (until != null) {
            return "冷却 " + (until - now) + " tick";
        }
        return "待命（HP>" + fmt(TaczConfig.pvpRetreatHp()) + " 或没有 PVP 威胁）";
    }

    public static void forget(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        COOLDOWN_UNTIL.remove(companion.getUUID());
        ACTIVE.remove(companion.getUUID());
    }

    private static long cooldownLeft(NumenPlayer companion) {
        Long until = COOLDOWN_UNTIL.get(companion.getUUID());
        if (until == null) {
            return 0L;
        }
        long left = until - companion.level().getGameTime();
        if (left <= 0L) {
            COOLDOWN_UNTIL.remove(companion.getUUID());
            return 0L;
        }
        return left;
    }

    private static String fmt(double value) {
        return (double) Math.round(value) == value ? String.valueOf((int) value)
                : String.format(java.util.Locale.ROOT, "%.1f", value);
    }
}
