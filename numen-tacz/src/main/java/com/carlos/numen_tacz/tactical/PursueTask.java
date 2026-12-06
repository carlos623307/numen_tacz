package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.combat.LastKnown;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.GunHand;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunOperator;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.dwinovo.numen.core.FailureType;
import com.dwinovo.numen.core.nav.Trip;
import com.dwinovo.numen.core.task.base.AbstractCompanionTask;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.search.Goal;
import com.dwinovo.numen.task.Task;
import com.dwinovo.numen.task.TaskState;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

/**
 * {@code tacz.move.pursue}：追实体，或追到「最后已知位置」（LKP）。
 *
 * <h2>两种目标</h2>
 * <ul>
 *   <li><b>实体</b>：目标每移动 2 格或每 20 tick 重新规划；死亡/跨维度 → {@code TARGET_LOST}；</li>
 *   <li><b>坐标</b>（LKP）：走到离该点 {@code range} 格内即 SUCCESS。目标不在实体列表里也能追，
 *       到点后模型重新扫描即可。</li>
 * </ul>
 *
 * <h2>追击中换弹（2026-11-21 需求 ③）</h2>
 * 弹匣打空且还有备弹时：<b>暂停寻路 → 原地抬枪/换弹 → 用同一个任务重新规划</b>。
 * 不产生第二个任务、不发 {@code task_finished}，所以不会出现「换弹被当成新动作、
 * 把追击打断」的问题。换弹超时或弹匣没变化 → 记日志后继续追。
 */
public final class PursueTask extends AbstractCompanionTask<TacticalTaskRecords.Pursue> {
    private static final int REPLAN_TICKS = 20;
    private static final double REPLAN_DISTANCE = 2.0D;
    private static final int MAX_REPLANS = 2;
    /** LKP 刷新的上限：防止目标反复露头/消失时无限改点。 */
    private static final int MAX_LKP_REFRESH = 20;
    /** 新位置离当前目标点超过这么多格才算“动了”，避免抖动。 */
    private static final double LKP_MOVE_THRESHOLD = 2.0D;
    /** 抬枪最多等多久。 */
    private static final int DRAW_WAIT_TICKS = 60;
    /** 换弹最多等多久（从按下换弹算起）。 */
    private static final int RELOAD_WAIT_TICKS = 120;

    private LivingEntity target;
    private BlockPos point;
    /**
     * LKP 追击追踪的目标键（{@link LastKnown#keyOf}）：模型只给坐标，
     * 启动时用最近的 ghost 反查“在追谁”，之后才能持续刷新到同一目标的新位置。
     */
    private String trackKey;
    private long lkpSeenTick;
    private int lkpRefreshes;
    private Vec3 plannedAt = Vec3.ZERO;
    private int plannedTick;
    private int replans;
    private int ticks;

    // P2：直线冲锋会被当靶子 —— 暴露在敌方视线内时插侧向点，走 Z 字
    private BlockPos detour;
    private boolean detourLeft;
    private int detourTicks;
    private int exposureTicks;

    /** 换弹状态机（不打断追击：只是暂停 nav）。 */
    private boolean reloadPhase;
    private boolean reloadDrawn;
    private boolean reloadIssued;
    private int reloadTicks;
    private int magazineBeforeReload;
    private int reloads;

    public PursueTask(NumenPlayer player, TacticalTaskRecords.Pursue record) {
        super(player, record);
    }

    @Override
    protected void onStart() {
        if (this.r.point != null) {
            this.point = this.r.point;
            // 模型只给了坐标：反查这是“在追谁”，后续才能把点刷新到同一目标的新位置
            LastKnown.Ghost ghost = LastKnown.nearestTo(this.player,
                    this.point.getX() + 0.5D, this.point.getY() + 0.5D, this.point.getZ() + 0.5D, 3.0D)
                    .orElse(null);
            if (ghost != null) {
                this.trackKey = ghost.key();
                this.lkpSeenTick = ghost.seenTick();
            }
            // 任务③：追击 LKP 期间临时豁免 FleeChain / PvpSurvival 的逃跑判定
            PursueExemption.grant(this.player);
            planPoint();
            String abort = TaczConfig.pursueAbortHp() <= 0.0D
                    ? "永不放弃（配置 0）" : "血量 ≤ " + fmt(TaczConfig.pursueAbortHp());
            NumenTacz.LOG.info("[numen_tacz] 战术追击（LKP）：{} → 最后已知位置 {},{},{}（{} 格内）{}；"
                            + "逃跑本能已临时豁免（追到点/任务结束/{} 才交还）",
                    this.player.getName().getString(), this.point.getX(), this.point.getY(),
                    this.point.getZ(), Math.round(this.r.range),
                    ghost == null ? "，没有匹配到具体目标（只走到坐标）"
                            : "，追踪 " + ghost.name() + "（" + fmt(ghost.age(this.player) / 20.0D) + " 秒前看见）",
                    abort);
            return;
        }
        this.target = resolveTarget();
        if (this.target == null) {
            fail("目标已经不在了（可能在同意/排队期间死亡或离开）", FailureType.TARGET_LOST);
            return;
        }
        plan();
        NumenTacz.LOG.info("[numen_tacz] 战术追击：{} → {}（{} 格，目标 {} 格内）",
                this.player.getName().getString(), this.target.getName().getString(),
                fmt(this.player.distanceTo(this.target)), Math.round(this.r.range));
    }

    @Override
    protected TaskState onTick() {
        this.ticks++;

        if (this.point != null) {
            return tickPoint();
        }

        if (!TacticalGoal.valid(this.player, this.target)) {
            fail("目标已经消失/死亡/跨维度了", FailureType.TARGET_LOST);
            return TaskState.RUNNING;
        }
        // 任务③：追击途中只要还能看见目标，就把 LKP 刷到“此刻”——
        // 这样目标下一秒躲进掩体时，模型/追击任务拿到的是最后一瞬的坐标，而不是几十 tick 前的。
        try {
            if (this.player.hasLineOfSight(this.target)) {
                LastKnown.see(this.player, this.target, true);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 记忆失败不影响追击
        }
        double distance = this.player.distanceTo(this.target);
        if (distance <= this.r.range) {
            succeed();
            return TaskState.RUNNING;
        }
        // 需求 ③：追击途中弹匣空 → 先在原地换一次弹，再继续同一趟追击
        if (tickReload()) {
            return TaskState.RUNNING;
        }
        // P2：敌方视线正对着她时，先插侧向绕行点（Z 字），别直线送死
        updateDetour();
        if (this.nav == null
                || (this.ticks - this.plannedTick >= REPLAN_TICKS
                        && this.target.position().distanceTo(this.plannedAt) > REPLAN_DISTANCE)) {
            plan();
        }
        if (this.nav == null) {
            fail("没有可走的追击路线", FailureType.NO_PATH);
            return TaskState.RUNNING;
        }
        Trip.Status status;
        try {
            status = this.nav.tick();
        } catch (RuntimeException broken) {
            NumenTacz.LOG.error("[numen_tacz] 战术追击寻路异常", broken);
            fail("追击寻路异常：" + broken.getMessage(), FailureType.INTERNAL);
            return TaskState.RUNNING;
        }
        if (status == Trip.Status.FAILED) {
            if (this.replans++ >= MAX_REPLANS) {
                fail("追击走不通：" + this.nav.failReason(), this.nav.failType());
            } else {
                plan();
            }
        }
        return TaskState.RUNNING;
    }

    /** 追坐标：先看要不要保命放弃，再把点刷新到最新 LKP，最后才判断“到了没有”。 */
    private TaskState tickPoint() {
        if (abortIfBleeding()) {
            return TaskState.RUNNING;
        }
        refreshLkpPoint();
        if (distanceToPoint() <= this.r.range) {
            succeed();
            return TaskState.RUNNING;
        }
        if (tickReload()) {
            return TaskState.RUNNING;
        }
        if (this.nav == null) {
            planPoint();
        }
        if (this.nav == null) {
            fail("没有可走的路去最后已知位置", FailureType.NO_PATH);
            return TaskState.RUNNING;
        }
        Trip.Status status;
        try {
            status = this.nav.tick();
        } catch (RuntimeException broken) {
            NumenTacz.LOG.error("[numen_tacz] 追击 LKP 寻路异常", broken);
            fail("追击寻路异常：" + broken.getMessage(), FailureType.INTERNAL);
            return TaskState.RUNNING;
        }
        if (status == Trip.Status.FAILED) {
            if (this.replans++ >= MAX_REPLANS) {
                fail("最后已知位置走不通：" + this.nav.failReason(), this.nav.failType());
            } else {
                planPoint();
            }
        }
        return TaskState.RUNNING;
    }

    /**
     * 任务③：追击途中如果同一个目标又被看见，把目标点刷新到新位置。
     *
     * <p>只认启动时反查到的那个 {@link #trackKey}，不会因为旁边有别人就改追别人；
     * 新位置离当前点不到 {@link #LKP_MOVE_THRESHOLD} 格时不改点，只更新时间戳。
     */
    private void refreshLkpPoint() {
        if (this.trackKey == null || this.point == null || this.lkpRefreshes >= MAX_LKP_REFRESH) {
            return;
        }
        Optional<LastKnown.Ghost> found = LastKnown.find(this.player, this.trackKey);
        if (found.isEmpty()) {
            return;
        }
        LastKnown.Ghost ghost = found.get();
        if (ghost.seenTick() <= this.lkpSeenTick || !ghost.sameDimension(this.player)) {
            return;
        }
        double moved = distanceFromPoint(ghost);
        this.lkpSeenTick = ghost.seenTick();
        if (moved < LKP_MOVE_THRESHOLD) {
            return;
        }
        BlockPos next = BlockPos.containing(ghost.x(), ghost.y(), ghost.z());
        this.lkpRefreshes++;
        NumenTacz.LOG.info("[numen_tacz] LKP 刷新：{} → {},{},{}（{} 秒前又露头，偏离 {} 格，第 {} 次）",
                this.point.getX() + "," + this.point.getY() + "," + this.point.getZ(),
                next.getX(), next.getY(), next.getZ(),
                fmt(ghost.age(this.player) / 20.0D), fmt(moved), this.lkpRefreshes);
        this.point = next;
        planPoint();
    }

    /**
     * 任务③的保命阀：血量低到配置线时**主动放弃追击**，把方向盘交还给逃跑本能。
     *
     * <p>不是让 Flee 和追击互相打架 —— 是追击任务自己承认“追不动了”，
     * 下一 tick 豁免随 cleanup 释放，FleeChain 自然接管。
     *
     * @return true = 本 tick 已经判失败，调用方立刻返回
     */
    private boolean abortIfBleeding() {
        double min = TaczConfig.pursueAbortHp();
        if (min <= 0.0D || this.player.getHealth() > min) {
            return false;
        }
        PursueExemption.release(this.player);
        fail("血量 " + fmt(this.player.getHealth()) + " ≤ " + fmt(min)
                + "，放弃追击最后已知位置（方向盘交还逃跑本能）", FailureType.HAZARD);
        return true;
    }

    /** 当前目标点中心到某条 ghost 的距离。 */
    private double distanceFromPoint(LastKnown.Ghost ghost) {
        if (this.point == null) {
            return Double.MAX_VALUE;
        }
        double dx = ghost.x() - (this.point.getX() + 0.5D);
        double dy = ghost.y() - (this.point.getY() + 0.5D);
        double dz = ghost.z() - (this.point.getZ() + 0.5D);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    // ------------------------------------------------------------------ 追击中换弹

    /**
     * 每 tick 检查一次：弹匣空、有备弹 → 暂停寻路，抬枪 + 换弹，完成后恢复寻路。
     *
     * @return true = 本 tick 正在换弹（调用方不要再推进 nav）
     */
    private boolean tickReload() {
        Optional<GunHandle> main = GunHand.mainHand(this.player);
        if (main.isEmpty()) {
            resetReload();
            return false;
        }
        GunSnapshot gun = main.get().data();
        if (!this.reloadPhase) {
            if (gun.loaded() || !gun.canReload()) {
                return false;
            }
            startReload();
            return true;
        }

        this.reloadTicks++;
        if (!this.reloadDrawn) {
            try {
                GunOperator.draw(this.player, this.player.getMainHandItem());
            } catch (RuntimeException broken) {
                NumenTacz.LOG.warn("[numen_tacz] 追击换弹抬枪失败（继续追）：{}", broken.toString());
                resetReload();
                return false;
            }
            this.reloadDrawn = true;
            return true;
        }
        if (GunOperator.drawRemaining(this.player) > 0L) {
            if (this.reloadTicks > DRAW_WAIT_TICKS) {
                NumenTacz.LOG.warn("[numen_tacz] 追击换弹抬枪超时（继续追）");
                resetReload();
                return false;
            }
            return true;
        }
        if (!this.reloadIssued) {
            try {
                GunOperator.reload(this.player);
            } catch (RuntimeException broken) {
                NumenTacz.LOG.warn("[numen_tacz] 追击换弹被 TACZ 拒绝（继续追）：{}", broken.toString());
                resetReload();
                return false;
            }
            this.reloadIssued = true;
            return true;
        }
        if (GunOperator.reloading(this.player)) {
            if (this.reloadTicks > DRAW_WAIT_TICKS + RELOAD_WAIT_TICKS) {
                NumenTacz.LOG.warn("[numen_tacz] 追击换弹超时（继续追）");
                resetReload();
                return false;
            }
            return true;
        }
        int now = GunHand.mainHand(this.player).map(handle -> handle.data().magazine())
                .orElse(this.magazineBeforeReload);
        if (now > this.magazineBeforeReload) {
            this.reloads++;
            NumenTacz.LOG.info("[numen_tacz] 追击中换弹完成：{} → {}（同一趟追击继续）",
                    this.magazineBeforeReload, now);
        } else {
            NumenTacz.LOG.warn("[numen_tacz] 追击中换了弹但弹匣没变（{} → {}），继续追",
                    this.magazineBeforeReload, now);
        }
        resetReload();
        return false;
    }

    private void startReload() {
        this.reloadPhase = true;
        this.reloadDrawn = false;
        this.reloadIssued = false;
        this.reloadTicks = 0;
        this.magazineBeforeReload = GunHand.mainHand(this.player)
                .map(handle -> handle.data().magazine()).orElse(0);
        stopNav(); // 原地换弹；换完 plan()/planPoint() 会重新算路
        NumenTacz.LOG.info("[numen_tacz] 追击中弹匣空 → 原地换弹（不打断追击，弹匣 {}）",
                this.magazineBeforeReload);
    }

    private void resetReload() {
        this.reloadPhase = false;
        this.reloadDrawn = false;
        this.reloadIssued = false;
        this.reloadTicks = 0;
    }

    // ------------------------------------------------------------------ 规划

    private void plan() {
        if (this.target == null) {
            return;
        }
        if (this.nav != null) {
            stopNav();
        }
        try {
            Goal goal;
            BlockPos toward;
            if (this.detour != null) {
                // Z 字侧向点：到了附近再继续追，减少暴露时间
                goal = TacticalGoal.pointGoal(this.detour, 2.0D);
                toward = this.detour;
            } else {
                goal = TacticalGoal.approachGoal(this.target, this.r.range);
                toward = this.target.blockPosition();
            }
            this.nav = TacticalGoal.tripTo(this.player, goal, toward);
            this.plannedAt = this.target.position();
            this.plannedTick = this.ticks;
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 战术追击规划失败：{}", broken.toString());
            this.nav = null;
        }
    }

    /**
     * P2：如果敌方正看着她（直线冲锋 = 活靶子），每 5 tick 暴露后插一个左右交替的侧向点。
     *
     * <p>规则：距离 ≥8 格、敌方视线通、连续暴露 5 tick → 向侧前方 6 格插点；
     * 到点/走满 30 tick/脱离视线 → 清掉 detour，恢复直线追击。侧向交替形成 Z 字。
     */
    private void updateDetour() {
        if (this.target == null || this.point != null) {
            return;
        }
        boolean exposed = false;
        try {
            exposed = this.player.distanceTo(this.target) >= 8.0D
                    && this.target.hasLineOfSight(this.player);
        } catch (RuntimeException | LinkageError ignored) {
            // 读不到视线就当没暴露，别影响追击
        }
        if (!exposed) {
            this.exposureTicks = 0;
            if (this.detour != null) {
                this.detour = null;
                this.detourTicks = 0;
                NumenTacz.LOG.info("[numen_tacz] 追击：已脱离敌方视线，恢复直线追击");
                plan();
            }
            return;
        }
        this.exposureTicks++;
        if (this.exposureTicks < 5) {
            return;
        }
        boolean needNew = this.detour == null
                || this.detourTicks > 30
                || this.player.position().distanceTo(Vec3.atCenterOf(this.detour)) < 2.0D;
        if (!needNew) {
            this.detourTicks++;
            return;
        }
        this.detourLeft = !this.detourLeft;
        this.detour = TacticalGoal.flankPoint(this.player, this.target, this.detourLeft, 6.0D);
        this.detourTicks = 0;
        if (this.detour != null) {
            NumenTacz.LOG.info("[numen_tacz] 追击：暴露在 {} 视线内 → 向{}绕侧 6 格（Z 字走位）",
                    this.target.getName().getString(), this.detourLeft ? "左" : "右");
            if (this.nav != null) {
                stopNav();
            }
            this.nav = null;
        }
    }

    private void planPoint() {
        if (this.point == null) {
            return;
        }
        if (this.nav != null) {
            stopNav();
        }
        try {
            Goal goal = TacticalGoal.pointGoal(this.point, this.r.range);
            this.nav = TacticalGoal.tripTo(this.player, goal, this.point);
            this.plannedTick = this.ticks;
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 追击 LKP 规划失败：{}", broken.toString());
            this.nav = null;
        }
    }

    private double distanceToPoint() {
        if (this.point == null) {
            return Double.MAX_VALUE;
        }
        Vec3 center = Vec3.atCenterOf(this.point);
        return Math.sqrt(this.player.distanceToSqr(center.x, center.y, center.z));
    }

    // ------------------------------------------------------------------ 结果

    @Override
    protected String successMessage() {
        if (this.point != null) {
            return "到达最后已知位置附近（" + this.point.getX() + "," + this.point.getY() + ","
                    + this.point.getZ() + "）" + (this.reloads > 0 ? "，途中换弹 " + this.reloads + " 次" : "");
        }
        return "追到 " + (this.target == null ? "目标" : this.target.getName().getString())
                + " " + fmt(this.player.distanceTo(this.target)) + " 格内"
                + (this.reloads > 0 ? "，途中换弹 " + this.reloads + " 次" : "");
    }

    @Override
    protected Object value() {
        if (this.point != null) {
            return new TacticalResults.Moved("pursue_lkp", distanceToPoint(), this.ticks,
                    this.point.getX() + "," + this.point.getY() + "," + this.point.getZ());
        }
        return new TacticalResults.Moved("pursue",
                this.target == null ? 0.0D : this.player.distanceTo(this.target),
                this.ticks, this.target == null ? "" : this.target.getName().getString());
    }

    // ------------------------------------------------------------------ 生命周期 / 豁免释放

    /**
     * 任务真正结束时释放追击豁免（{@code result()} 会调到这里）。
     *
     * <p>死亡路径 numen 的 {@code dropNoResult} 不会调 cleanup；{@link PursueExemption#active}
     * 还有“任务记录必须仍存在”的校验，所以豁免不会残留。
     */
    @Override
    protected void cleanup() {
        if (this.point != null) {
            PursueExemption.release(this.player);
        }
        super.cleanup();
    }

    @Override
    public void stop(NumenPlayer companion, Task.StopReason why) {
        // PREEMPTED = 被反射/别的本能临时抢占，任务记录还在，豁免必须保留，
        // 否则反射结束的那一 tick 就会被 FleeChain 抢走。真正结束由 cleanup() 释放。
        if (why != Task.StopReason.PREEMPTED) {
            PursueExemption.release(this.player);
        }
        super.stop(companion, why);
    }

    private LivingEntity resolveTarget() {
        Entity found = this.player.level().getEntity(this.r.targetId);
        return found instanceof LivingEntity living && living.isAlive() ? living : null;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
