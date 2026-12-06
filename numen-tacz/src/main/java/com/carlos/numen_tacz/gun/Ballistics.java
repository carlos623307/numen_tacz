package com.carlos.numen_tacz.gun;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * 弹道预判：算「子弹飞到目标要几刻」「该提前打到哪」。
 *
 * <h2>TACZ 的实际物理（读 1.1.8 字节码得出，不是猜的）</h2>
 * {@code EntityKineticBullet.m_8119_()} 每 tick 做四件事，顺序固定：
 * <ol>
 *   <li>沿当前速度做一次射线检测（撞方块/实体）；</li>
 *   <li>{@code setPos(pos + delta)} —— 所以 delta 的单位是<b>格/刻</b>；</li>
 *   <li>{@code delta *= (1 - friction)}；</li>
 *   <li>{@code delta.y -= gravity}。</li>
 * </ol>
 * 因此 t 刻内的水平飞行距离是等比级数：
 * <pre>covered(t) = s * (1 - (1-f)^t) / f</pre>
 * t 刻后的累计下坠是 {@code g * t * (t-1) / 2}（第 1 刻还没吃到重力）。
 *
 * <h2>单位</h2>
 * {@code BulletData.speed} 不是格/刻：TACZ 在生成子弹时还会乘
 * {@code AmmoConfig.GLOBAL_BULLET_SPEED_MODIFIER}（默认 2.0），并且这串数字是按「格/秒」写的。
 * p90 的 {@code speed=310} 对应 620 格/秒 = 31 格/刻，接近真实 5.7mm 的初速。
 * 但配置可以被改，所以真正用于预判的格/刻由 {@link BulletProbe} 在第一次开火后<b>实测校准</b>，
 * 这里只用 {@link BulletProbe#estimate(float)} 做首发的估值。
 */
public final class Ballistics {
    /** 速度低于这个值就当子弹几乎不动，避免除零。 */
    private static final double MIN_SPEED = 0.05D;
    /** 算出来的飞行时间超过这个值就认为打不到（TACZ 子弹寿命通常只有 0.8 秒）。 */
    private static final double MAX_FLIGHT_TICKS = 40.0D;

    private Ballistics() {
    }

    /**
     * 一次开火的预判结果。
     *
     * @param point       应该瞄准的点（目标未来位置 + 下坠补偿）
     * @param flightTicks 子弹预计飞行时间（刻）
     * @param drop        这段时间内子弹自身的下坠量（格）
     * @param speed       目标相对地面的水平速度（格/刻），日志核对用
     */
    public record Lead(Vec3 point, double flightTicks, double drop, double speed) {
    }

    /** 水平距离 {@code distance}、初速 {@code speed}（格/刻）、每刻损耗 {@code friction} 时需要几刻飞到。 */
    public static double flightTicks(double distance, double speed, double friction) {
        if (distance <= 0.0D) {
            return 0.0D;
        }
        double s = Math.max(speed, MIN_SPEED);
        // friction 必须落在 (0,1)：0 表示无阻力（直线匀速），≥1 表示子弹刻内就停住
        if (friction <= 1.0E-6D || friction >= 1.0D) {
            return Math.min(distance / s, MAX_FLIGHT_TICKS);
        }
        // 等比级数求和：covered(t) = s*(1-(1-f)^t)/f ≥ distance
        double ratio = 1.0D - distance * friction / s;
        if (ratio <= 1.0E-6D) {
            return MAX_FLIGHT_TICKS; // 阻力把子弹吃光了，飞不到
        }
        return Math.min(Math.log(ratio) / Math.log(1.0D - friction), MAX_FLIGHT_TICKS);
    }

    /** t 刻后的累计下坠。 */
    public static double drop(double gravity, double ticks) {
        if (gravity <= 0.0D || ticks <= 1.0D) {
            return 0.0D;
        }
        return gravity * ticks * (ticks - 1.0D) * 0.5D;
    }

    /**
     * 这颗子弹在物理上能不能打到那么远（任务②，2026-11-22）。
     *
     * <p>「距离在射程内」不能只看配置：霰弹枪的摩擦力大、弹速低，60 格外飞不到；
     * 用同一个等比级数算出飞行时间，撞到 {@link #MAX_FLIGHT_TICKS} 上限就说明
     * 弹道根本覆盖不到这个点。反射据此决定「还击」还是「只横移、不浪费弹药」。
     */
    public static boolean reachable(Vec3 eye, Vec3 point, GunSnapshot gun) {
        if (eye == null || point == null || gun == null) {
            return false;
        }
        double distance = horizontal(eye, point);
        if (distance <= 0.0D) {
            return true;
        }
        double ticks = flightTicks(distance, BulletProbe.speedPerTick(gun), gun.bulletFriction());
        return ticks < MAX_FLIGHT_TICKS - 0.5D;
    }

    /**
     * 预判目标位置（两阶迭代）。
     *
     * <p>目标速度取 {@link TargetMotion#velocity(Entity)}（位置差，**不是** {@code getDeltaMovement()}：
     * 骑矿车的僵尸后者恒为 0）。
     *
     * <p>迭代：先用「当前位置的距离」估飞行时间 t0 → 算出预判点 P1；
     * 再用「到 P1 的距离」重算 t1 → 算出 P2 …… 收敛很快（通常 2 次就稳定，最多 3 次）。
     * 这一步对慢弹（霰弹枪）和远距离有意义；对 kar98 这种 30+ 格/刻的快弹，t 还不到 1 刻。
     */
    public static Lead lead(Entity target, Vec3 eye, double speedPerTick, double friction, double gravity) {
        Vec3 now = new Vec3(target.getX(), target.getEyeY(), target.getZ());
        Vec3 velocity = TargetMotion.velocity(target);
        double targetSpeed = Math.sqrt(velocity.x * velocity.x + velocity.z * velocity.z);

        double ticks = flightTicks(horizontal(eye, now), speedPerTick, friction);
        Vec3 point = now;

        for (int pass = 0; pass < 3 && ticks < MAX_FLIGHT_TICKS; pass++) {
            Vec3 next = now.add(velocity.scale(ticks));
            double nextTicks = flightTicks(horizontal(eye, next), speedPerTick, friction);
            point = next;
            boolean settled = Math.abs(nextTicks - ticks) < 0.02D;
            ticks = nextTicks;
            if (settled) {
                break;
            }
        }

        // 子弹根本飞不到（阻力太大/太慢）：别硬算提前量，老老实实瞄当前位置
        if (ticks >= MAX_FLIGHT_TICKS) {
            return new Lead(now, ticks, 0.0D, targetSpeed);
        }

        double drop = drop(gravity, ticks);
        return new Lead(point.add(0.0D, drop, 0.0D), ticks, drop, targetSpeed);
    }

    private static double horizontal(Vec3 from, Vec3 to) {
        return Math.sqrt(sq(to.x - from.x) + sq(to.z - from.z));
    }

    private static double sq(double value) {
        return value * value;
    }
}
