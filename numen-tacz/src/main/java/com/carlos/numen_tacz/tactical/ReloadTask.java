package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunOperator;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.dwinovo.numen.core.FailureType;
import com.dwinovo.numen.core.task.base.AbstractCompanionTask;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Hotbar;
import com.dwinovo.numen.task.TaskState;
import java.util.Optional;

/**
 * {@code tacz.gun.reload} 的任务实现：必要的话先切枪/抬枪，再等 TACZ 把弹匣补满。
 *
 * <p>不凭空生成备弹：备弹 0 时直接失败并说清楚，模型应该去拾取/让主人给弹药，
 * 而不是反复调用换弹把时间耗光。
 */
public final class ReloadTask extends AbstractCompanionTask<TacticalTaskRecords.Reload> {
    private static final int DRAW_WAIT_TICKS = 40;
    private static final int RELOAD_START_TICKS = 40;
    private static final int RELOAD_DONE_TICKS = 120;

    private int ticks;
    private int magazineBefore;
    private String gunId = "";
    private int phase;
    private boolean drawn;

    public ReloadTask(NumenPlayer player, TacticalTaskRecords.Reload record) {
        super(player, record);
    }

    @Override
    protected void onStart() {
        Optional<GunHandle> gun = ensureGun();
        if (gun.isEmpty()) {
            fail("主手和背包里都没有 TACZ 枪", FailureType.WRONG_TOOL);
            return;
        }
        this.gunId = gun.get().data().gunId();
        this.magazineBefore = gun.get().data().magazine();
        if (gun.get().data().magazineSize() > 0
                && this.magazineBefore >= gun.get().data().magazineSize()) {
            succeed();
            return;
        }
        if (!gun.get().data().canReload()) {
            fail("没有备弹，换不了弹（不是枪的问题）", FailureType.NO_MATERIAL,
                    "去拾取同口径弹药，或让主人给弹药；不要反复换弹");
        }
        // 抬枪放到第一次 onTick：sync 任务进槽就 start()，此时可能还没轮到它，
        // 不能在这里把手从横移/别的动作里抢走。
    }

    @Override
    protected TaskState onTick() {
        this.ticks++;
        Optional<GunHandle> main = com.carlos.numen_tacz.gun.GunHand.mainHand(this.player);
        if (main.isEmpty()) {
            fail("主手不是 TACZ 枪了", FailureType.WRONG_TOOL);
            return TaskState.RUNNING;
        }
        if (!this.drawn) {
            this.drawn = true;
            try {
                GunOperator.draw(this.player, this.player.getMainHandItem());
            } catch (RuntimeException broken) {
                fail("TACZ 抬枪失败：" + broken.getMessage(), FailureType.INTERNAL);
            }
            return TaskState.RUNNING;
        }
        if (this.phase == 0) {
            if (GunOperator.drawRemaining(this.player) > 0L) {
                if (this.ticks > DRAW_WAIT_TICKS) {
                    fail("抬枪超时（" + DRAW_WAIT_TICKS / 20 + " 秒）", FailureType.TIMED_OUT);
                }
                return TaskState.RUNNING;
            }
            try {
                GunOperator.reload(this.player);
            } catch (RuntimeException broken) {
                fail("TACZ 拒绝换弹：" + broken.getMessage(), FailureType.INTERNAL);
                return TaskState.RUNNING;
            }
            this.phase = 1;
            this.ticks = 0;
            return TaskState.RUNNING;
        }

        if (GunOperator.reloading(this.player)) {
            if (this.ticks > RELOAD_DONE_TICKS) {
                fail("换弹超时（" + RELOAD_DONE_TICKS / 20 + " 秒）", FailureType.TIMED_OUT);
            }
            return TaskState.RUNNING;
        }
        int now = main.get().data().magazine();
        if (now > this.magazineBefore) {
            succeed();
        } else if (this.ticks > RELOAD_START_TICKS) {
            fail("换了但弹匣没变（" + this.magazineBefore + " → " + now + "）", FailureType.NO_MATERIAL);
        }
        return TaskState.RUNNING;
    }

    @Override
    protected String successMessage() {
        return "换弹：" + this.gunId + " " + this.magazineBefore + " → " + currentMagazine();
    }

    @Override
    protected Object value() {
        Optional<GunHandle> main = com.carlos.numen_tacz.gun.GunHand.mainHand(this.player);
        GunSnapshot gun = main.map(GunHandle::data).orElse(null);
        return new TacticalResults.Reloaded(
                gun == null ? this.gunId : gun.gunId(),
                this.magazineBefore,
                gun == null ? this.magazineBefore : gun.magazine(),
                gun == null ? 0 : gun.reserve());
    }

    private int currentMagazine() {
        return com.carlos.numen_tacz.gun.GunHand.mainHand(this.player)
                .map(handle -> handle.data().magazine())
                .orElse(this.magazineBefore);
    }

    /** 优先换模型选的那把枪；没有选择时用主手，再不济从背包切一把。 */
    private Optional<GunHandle> ensureGun() {
        Optional<GunHandle> preferred = com.carlos.numen_tacz.gun.GunHand.preferred(this.player);
        if (preferred.isEmpty()) {
            return Optional.empty();
        }
        int slot = preferred.get().slot();
        if (this.player.getInventory().selected == slot) {
            return com.carlos.numen_tacz.gun.GunHand.mainHand(this.player).or(() -> preferred);
        }
        try {
            Hotbar.hold(this.player, slot);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 主动换弹切枪失败：{}", broken.toString());
            return Optional.empty();
        }
        return com.carlos.numen_tacz.gun.GunHand.mainHand(this.player).or(() -> preferred);
    }
}
