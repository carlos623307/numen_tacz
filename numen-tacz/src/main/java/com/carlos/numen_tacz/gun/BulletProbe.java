package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import com.tacz.guns.entity.EntityKineticBullet;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * 实测 TACZ 子弹的「格/刻」速度，用来校准 {@link Ballistics} 的预判。
 *
 * <p>为什么不能直接信 JSON：{@code BulletData.speed} 是「按格/秒写的平衡值」，
 * 真正的初速还乘了 {@code AmmoConfig.GLOBAL_BULLET_SPEED_MODIFIER}（默认 2.0），再 /20 变成格/刻。
 * 而且这个系数可以被玩家配置改掉、配件也会改。所以这里在**每次开火后**去射手眼睛附近
 * 找刚生成的那颗 {@link EntityKineticBullet}，直接读它的 {@code getDeltaMovement().length()} ——
 * 这是子弹真实的一刻位移，不存在单位歧义。
 *
 * <p>测到之后按枪 id 缓存，后面所有射击都用它算提前量。第一发还没量到时用
 * {@link #estimate(float)} 估值（默认系数），误差最多让第一发偏一点点，第二发起就准了。
 *
 * <p>只在服务器主线程访问；缓存按枪 id 存，与具体哪个假人无关。
 */
public final class BulletProbe {
    /** TACZ {@code AmmoConfig.GLOBAL_BULLET_SPEED_MODIFIER} 的默认值，用于首发射击的估值。 */
    private static final double DEFAULT_GLOBAL_SPEED_MODIFIER = 2.0D;
    /** Minecraft 一秒 20 tick。 */
    private static final double TICKS_PER_SECOND = 20.0D;

    /** 枪 id → 实测格/刻。0 表示还没量到。 */
    private static final Map<String, Double> SPEED_PER_TICK = new ConcurrentHashMap<>();

    private BulletProbe() {
    }

    /** 已经实测到的速度（格/刻）。 */
    public static Optional<Double> measured(String gunId) {
        Double value = gunId == null ? null : SPEED_PER_TICK.get(gunId);
        return value == null || value <= 0.0D ? Optional.empty() : Optional.of(value);
    }

    /**
     * 用于预判的速度（格/刻）：量到了用实测值，没量到用估值。
     */
    public static double speedPerTick(GunSnapshot gun) {
        if (gun == null) {
            return 1.0D;
        }
        return measured(gun.gunId()).orElseGet(() -> estimate(gun.bulletSpeed()));
    }

    /**
     * 还没实测时的估值：{@code speed / 20 * 2.0}。
     *
     * <p>以 p90 为例：310 / 20 * 2.0 = 31 格/刻 = 620 格/秒。
     */
    public static double estimate(float bulletSpeed) {
        if (bulletSpeed <= 0.0F) {
            return 1.0D;
        }
        return bulletSpeed / TICKS_PER_SECOND * DEFAULT_GLOBAL_SPEED_MODIFIER;
    }

    /**
     * 开火成功之后调一次：找射手眼睛附近刚生成的那颗子弹，把它的速度记下来。
     *
     * <p>只认 {@code tickCount == 0} 的子弹 —— 子弹一旦 tick 过，速度就已经被摩擦和重力改过，
     * 实测里同一个枪能读到 31.2 和 35.1 两个值（差 11%），那是「读晚了」不是真的变慢。
     * 找不到就下次再试，不记错误数据。
     */
    public static void observe(ServerPlayer shooter, GunSnapshot gun) {
        if (gun == null || gun.gunId() == null) {
            return;
        }
        EntityKineticBullet freshest = null;
        try {
            Vec3 eye = shooter.getEyePosition();
            AABB box = new AABB(eye, eye).inflate(4.0D);
            for (EntityKineticBullet bullet : shooter.level().getEntitiesOfClass(EntityKineticBullet.class, box)) {
                Entity owner = bullet.getOwner();
                if (owner != null && owner != shooter) {
                    continue; // 别人打的
                }
                if (bullet.tickCount != 0) {
                    continue; // 已经飞行过，速度不再是初速
                }
                if (freshest == null
                        || bullet.getDeltaMovement().lengthSqr() > freshest.getDeltaMovement().lengthSqr()) {
                    freshest = bullet;
                }
            }
        } catch (RuntimeException broken) {
            NumenTacz.LOG.debug("[numen_tacz] 弹速实测失败（不影响开火）", broken);
            return;
        }
        if (freshest == null) {
            return;
        }

        double measured = freshest.getDeltaMovement().length();
        if (measured <= 0.01D) {
            return;
        }
        record(gun, measured);
    }

    /**
     * 记一个实测值。同一把枪只保留**最大值**（初始速度是样本里最快的那个，
     * 配件改口径时也不会被旧的低值拖住）。
     */
    public static void record(GunSnapshot gun, double speedPerTick) {
        if (gun == null || gun.gunId() == null || speedPerTick <= 0.01D) {
            return;
        }
        Double previous = SPEED_PER_TICK.get(gun.gunId());
        if (previous != null && previous >= speedPerTick) {
            return;
        }
        SPEED_PER_TICK.put(gun.gunId(), speedPerTick);
        if (previous != null) {
            return; // 只是刷新了更高的值，不必再刷日志
        }
        NumenTacz.LOG.info("[numen_tacz] 弹速校准：{} 数据 {} → 实测 {} 格/刻（倍率 {}）",
                gun.gunId(),
                String.format(java.util.Locale.ROOT, "%.0f", gun.bulletSpeed()),
                String.format(java.util.Locale.ROOT, "%.2f", speedPerTick),
                gun.bulletSpeed() <= 0.0F
                        ? "-"
                        : String.format(java.util.Locale.ROOT, "%.3f", speedPerTick / gun.bulletSpeed()));
    }

    /** 测试/换口径时清空缓存。 */
    public static void clear() {
        SPEED_PER_TICK.clear();
    }
}
