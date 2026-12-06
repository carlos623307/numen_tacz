package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.core.FailureType;
import com.dwinovo.numen.core.nav.Trip;
import com.dwinovo.numen.core.task.base.AbstractCompanionTask;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.search.Goal;
import com.dwinovo.numen.task.TaskState;
import java.util.Locale;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

/**
 * {@code tacz.move.retreat}：远离威胁，复用 numen 的 {@link Trip} 寻路。
 *
 * <p>与 {@link com.carlos.numen_tacz.combat.PvpSurvival} 的区别：这是模型显式下达的战术动作
 * （Job，可被 query/停止），不是低血本能；距离、时长、远离对象都可以由模型指定。
 */
public final class RetreatTask extends AbstractCompanionTask<TacticalTaskRecords.Retreat> {
    private LivingEntity threat;
    private Vec3 from;
    private int ticks;

    public RetreatTask(NumenPlayer player, TacticalTaskRecords.Retreat record) {
        super(player, record);
    }

    @Override
    protected void onStart() {
        this.threat = TacticalGoal.resolveThreat(this.player, this.r.fromId);
        if (this.threat == null) {
            fail("附近没有需要远离的威胁（既没有 PVP 目标，也没有 24 格内敌对生物）", FailureType.TARGET_LOST);
            return;
        }
        this.from = this.player.position();
        try {
            Goal goal = TacticalGoal.retreatGoal(this.player, this.threat, this.r.distance);
            this.nav = TacticalGoal.tripTo(this.player, goal, this.threat.blockPosition());
            NumenTacz.LOG.info("[numen_tacz] 战术后撤：{} 远离 {}（{} 格），目标距离 {} 格",
                    this.player.getName().getString(), this.threat.getName().getString(),
                    Math.round(this.r.distance), fmt(this.player.distanceTo(this.threat)));
        } catch (RuntimeException broken) {
            fail("后撤路线规划失败：" + broken.getMessage(), FailureType.NO_PATH);
        }
    }

    @Override
    protected TaskState onTick() {
        if (this.nav == null) {
            fail("没有可走的撤退路线", FailureType.NO_PATH);
            return TaskState.RUNNING;
        }
        this.ticks++;
        Trip.Status status;
        try {
            status = this.nav.tick();
        } catch (RuntimeException broken) {
            NumenTacz.LOG.error("[numen_tacz] 战术后撤寻路异常", broken);
            fail("后撤寻路异常：" + broken.getMessage(), FailureType.INTERNAL);
            return TaskState.RUNNING;
        }
        if (status == Trip.Status.ARRIVED) {
            succeed();
        } else if (status == Trip.Status.FAILED) {
            fail("后撤走不通：" + this.nav.failReason(), this.nav.failType());
        }
        return TaskState.RUNNING;
    }

    @Override
    protected String successMessage() {
        return "后撤到 " + fmt(moved()) + " 格外";
    }

    @Override
    protected Object value() {
        return new TacticalResults.Moved("retreat", moved(), this.ticks,
                this.threat == null ? "" : "远离 " + this.threat.getName().getString());
    }

    private double moved() {
        return this.from == null || this.player == null ? 0.0D : this.from.distanceTo(this.player.position());
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
