package com.carlos.numen_tacz.gun;

import com.tacz.guns.api.entity.IGunOperator;
import com.tacz.guns.api.entity.ReloadState;
import com.tacz.guns.api.entity.ShootResult;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;

/**
 * 对 {@link IGunOperator} 的极薄封装。
 *
 * <p>Phase 1 已经证明：服务端可以直接驱动 {@code ServerPlayer}（包括 numen 的假玩家）
 * 抬枪、开火、换弹，不需要客户端。这里只把「可能为 null / 需要 Supplier」的细节包掉。
 *
 * <p>约定：{@code getSynDrawCoolDown()} 与 {@code getSynShootCoolDown()} 返回的都是
 * <b>剩余毫秒</b>（不是时间戳），0 表示就绪。
 */
public final class GunOperator {
    private GunOperator() {
    }

    public static IGunOperator of(LivingEntity entity) {
        return IGunOperator.fromLivingEntity(entity);
    }

    /** 抬枪；同一把枪只需要抬一次，之后靠 {@link #drawRemaining} 等冷却。 */
    public static void draw(ServerPlayer shooter, ItemStack stack) {
        of(shooter).draw(() -> stack);
    }

    /**
     * 开火。pitch/yaw 由 {@link GunAim} 算出，TACZ 用它生成子弹，不依赖实体朝向。
     *
     * @return TACZ 的 {@link ShootResult}，调用方必须按它分支处理
     */
    public static ShootResult shoot(ServerPlayer shooter, float pitch, float yaw) {
        return of(shooter).shoot(() -> pitch, () -> yaw);
    }

    public static void reload(ServerPlayer shooter) {
        of(shooter).reload();
    }

    /**
     * 举镜（ADS）。不举镜时 TACZ 用的是「腰射散布」，狙击枪在远距离会偏得很离谱；
     * 举镜进度上去以后散布才收敛到枪械标称值。
     */
    public static void aim(ServerPlayer shooter, boolean aiming) {
        of(shooter).aim(aiming);
    }

    /** 当前瞄准进度 0~1（{@link #aim} 之后由服务端逐步推进）。 */
    public static float aimProgress(ServerPlayer shooter) {
        return of(shooter).getSynAimingProgress();
    }

    public static boolean aiming(ServerPlayer shooter) {
        return of(shooter).getSynIsAiming();
    }

    public static void bolt(ServerPlayer shooter) {
        of(shooter).bolt();
    }

    /** 剩余抬枪时间（毫秒），0 = 已就绪。 */
    public static long drawRemaining(ServerPlayer shooter) {
        return of(shooter).getSynDrawCoolDown();
    }

    /** 剩余射击冷却（毫秒）。 */
    public static long shootRemaining(ServerPlayer shooter) {
        return of(shooter).getSynShootCoolDown();
    }

    public static boolean reloading(ServerPlayer shooter) {
        ReloadState state = of(shooter).getSynReloadState();
        return state != null && state.getStateType() != ReloadState.StateType.NOT_RELOADING;
    }

    public static boolean bolting(ServerPlayer shooter) {
        return of(shooter).getSynIsBolting();
    }

    /** 疾跑会被 TACZ 拒绝开火（IS_SPRINTING），开火前必须清掉。 */
    public static void stopSprinting(ServerPlayer shooter) {
        if (shooter.isSprinting()) {
            shooter.setSprinting(false);
        }
    }
}
