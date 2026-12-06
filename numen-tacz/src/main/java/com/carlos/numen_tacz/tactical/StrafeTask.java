package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.core.FailureType;
import com.dwinovo.numen.core.task.base.AbstractCompanionTask;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.task.TaskState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * {@code tacz.move.strafe}：按住 A/D 横移一小段，并持续面向目标。
 *
 * <p>具体移速/跳跃/冲量在 {@link StrafeMotion}：基础移速 +0.085、跳跃横移、前两 tick 侧向冲量。
 * 这样持枪减速时也能在 0.5 秒内挪出 3~4 格，而不是原版走路的一格半。
 */
public final class StrafeTask extends AbstractCompanionTask<TacticalTaskRecords.Strafe> {
    private static final double MIN_MOVE = 0.1D;

    private Entity face;
    private Vec3 from;
    private int ticks;
    private boolean left;
    private boolean started;

    public StrafeTask(NumenPlayer player, TacticalTaskRecords.Strafe record) {
        super(player, record);
    }

    @Override
    protected void onStart() {
        this.face = this.r.targetId >= 0 ? this.player.level().getEntity(this.r.targetId) : null;
        this.from = this.player.position();
        this.left = "left".equals(this.r.direction);
        // 注意：sync 任务一进槽就会 start()（即使本 tick 没被选中）。所以这里不做按键/加速，
        // 等真正被 TaskSelector 选中、第一次 onTick 再做，避免和 CombatReflex 抢方向盘。
    }

    @Override
    protected TaskState onTick() {
        if (!this.started) {
            this.started = true;
            StrafeMotion.begin(this.player, this.left, this.face, this.r.jump);
            return TaskState.RUNNING;
        }
        this.ticks++;
        StrafeMotion.tick(this.player, this.left, this.face, this.r.jump, this.ticks);
        if (this.ticks < this.r.ticks) {
            return TaskState.RUNNING;
        }
        StrafeMotion.stop(this.player);
        double moved = horizontalDistance(this.from, this.player.position());
        if (moved < MIN_MOVE) {
            fail("横移被挡住（只挪了 " + String.format(java.util.Locale.ROOT, "%.2f", moved)
                    + " 格），改用 tacz.move.retreat() 绕路", FailureType.NO_PATH);
        } else {
            succeed();
        }
        return TaskState.RUNNING;
    }

    @Override
    protected String successMessage() {
        return "向" + (this.left ? "左" : "右") + "横移 "
                + String.format(java.util.Locale.ROOT, "%.1f", horizontalDistance(this.from, this.player.position())) + " 格";
    }

    @Override
    protected Object value() {
        return new TacticalResults.Moved("strafe", horizontalDistance(this.from, this.player.position()),
                this.ticks, this.r.direction + (this.r.jump ? "+jump" : ""));
    }

    @Override
    protected void cleanup() {
        StrafeMotion.stop(this.player);
    }

    @Override
    public void stop(NumenPlayer companion, StopReason why) {
        StrafeMotion.stop(this.player);
        super.stop(companion, why);
    }

    private static double horizontalDistance(Vec3 from, Vec3 to) {
        if (from == null || to == null) {
            return 0.0D;
        }
        double dx = to.x - from.x;
        double dz = to.z - from.z;
        return Math.sqrt(dx * dx + dz * dz);
    }
}
