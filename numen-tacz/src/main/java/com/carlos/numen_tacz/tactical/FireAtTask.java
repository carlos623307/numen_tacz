package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunOperator;
import com.carlos.numen_tacz.gun.GunShot;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.carlos.numen_tacz.gun.GunStates;
import com.dwinovo.numen.core.FailureType;
import com.dwinovo.numen.core.task.base.AbstractCompanionTask;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Hotbar;
import com.dwinovo.numen.task.TaskState;
import java.util.Optional;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

/**
 * {@code tacz.gun.fire_at} 的任务实现：抬枪 → 举镜 → 预判/射界 → 打满 N 发 → 统计命中。
 *
 * <p>不新写射击逻辑：整个弹道/射界/命中确认都在 {@link GunShot} 里，本类只负责
 * 「目标解析、没枪时切枪、超时/射界被挡时的可读失败原因」。
 */
public final class FireAtTask extends AbstractCompanionTask<TacticalTaskRecords.FireAt> {
    private LivingEntity target;
    private GunShot shot;

    public FireAtTask(NumenPlayer player, TacticalTaskRecords.FireAt record) {
        super(player, record);
    }

    @Override
    protected void onStart() {
        this.target = resolveTarget();
        if (this.target == null) {
            fail("目标已经不在了（可能在同意/排队期间死亡或离开）", FailureType.TARGET_LOST);
        }
    }

    @Override
    protected TaskState onTick() {
        if (this.target == null) {
            this.target = resolveTarget();
            if (this.target == null) {
                fail("目标已经不在了", FailureType.TARGET_LOST);
                return TaskState.RUNNING;
            }
        }
        // 点射/连发前校验：目标已死就取消排队中的子弹，绝不补枪鞭尸
        if (!this.target.isAlive() || this.target.isRemoved()) {
            if (this.shot != null) {
                this.shot.abort();
            }
            fail("目标已经死亡/移除，取消点射", FailureType.TARGET_LOST);
            return TaskState.RUNNING;
        }
        if (this.shot == null) {
            if (!ensureGun()) {
                fail("主手和背包里都没有能吃弹的 TACZ 枪", FailureType.WRONG_TOOL,
                        "先 tacz.gun.get_inventory() 看有什么枪，或让主人给一把");
                return TaskState.RUNNING;
            }
            this.shot = GunShot.volley(this.player, this.target, this.r.shots, this.r.maxTicks);
        }
        GunShot.Result result = this.shot.tick();
        if (!result.finished()) {
            return TaskState.RUNNING;
        }
        if (this.shot.shotsFired() > 0) {
            // 打出去过就算成功：射界被挡/目标死亡导致的提前结束仍然带命中数回去
            succeed();
        } else if (result.blockedOut()) {
            fail("射界被挡，一发都没打出去：" + result.message(), FailureType.OCCLUDED);
        } else {
            fail(result.message(), FailureType.UNKNOWN);
        }
        return TaskState.RUNNING;
    }

    @Override
    protected String successMessage() {
        return this.shot == null ? "没有开火" : this.shot.summary();
    }

    @Override
    protected Object value() {
        int fired = this.shot == null ? 0 : this.shot.shotsFired();
        int hits = this.shot == null ? 0 : this.shot.shotsHit();
        Optional<GunHandle> main = com.carlos.numen_tacz.gun.GunHand.mainHand(this.player);
        GunSnapshot gun = main.map(GunHandle::data).orElse(null);
        return new TacticalResults.Fired(
                fired, hits,
                gun == null ? "" : gun.gunId(),
                gun == null ? 0 : gun.magazine(),
                gun == null ? 0 : gun.reserve(),
                this.target != null && !this.target.isAlive());
    }

    @Override
    protected void cleanup() {
        if (this.shot != null) {
            // 只收举镜/停止开火，不丢统计：AbstractCompanionTask.result() 会在 cleanup 之后
            // 才调用 successMessage()/value()，这里清空 shot 会让返回值变成 0 发。
            this.shot.abort();
        }
        NumenTacz.LOG.info("[numen_tacz] 战术点射结束：{}", this.target == null ? "无目标" : this.target.getName().getString());
    }

    private LivingEntity resolveTarget() {
        Entity found = this.player.level().getEntity(this.r.targetId);
        return found instanceof LivingEntity living && living.isAlive() ? living : null;
    }

    /** 主手不是「该用的枪」时，从背包切到 preferred（模型选枪优先）；切枪后下一 tick 再建 {@link GunShot}。 */
    private boolean ensureGun() {
        Optional<GunHandle> preferred = com.carlos.numen_tacz.gun.GunHand.preferred(this.player);
        if (preferred.isEmpty()) {
            return false;
        }
        if (this.player.getInventory().selected == preferred.get().slot()) {
            return true;
        }
        if (!this.player.isUsingItem()) {
            try {
                Hotbar.hold(this.player, preferred.get().slot());
            } catch (RuntimeException broken) {
                NumenTacz.LOG.warn("[numen_tacz] 战术点射切枪失败：{}", broken.toString());
                return false;
            }
        }
        return true;
    }
}
