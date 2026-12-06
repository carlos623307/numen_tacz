package com.carlos.numen_tacz.gun;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * 估算目标「每 tick 移动多少格」—— 预判的输入。
 *
 * <p><b>为什么不用 {@code getDeltaMovement()}：</b>
 * 实测发现打矿车上的僵尸时提前量永远是 0。原因在 Minecraft 本身：
 * {@code Entity.rideTick()} 的第一行就是 {@code setDeltaMovement(Vec3.ZERO)}，
 * 乘客的速度每 tick 都被清零，它的位移由载具的 {@code positionRider()} 直接改坐标完成。
 * 所以骑矿车的僵尸 `deltaMovement` 恒为 0 —— 按它预判等于「目标不动」。
 *
 * <p>改用位置差：{@code (x - xo, y - yo, z - zo)}。
 * {@code xo/yo/zo} 是 {@code setOldPosAndRot()} 记下的「上一 tick 的位置」，
 * 乘客和载具都会在 tick 前更新，所以对矿车、船、马、被活塞推的实体全都成立。
 *
 * <p>位置差为 0 时才退回 {@code getDeltaMovement()}（例如刚生成的实体 {@code xo} 还没更新）。
 */
public final class TargetMotion {
    /** 小于这个位移就当作「这一 tick 没动」。 */
    private static final double STILL = 1.0E-4D;

    private TargetMotion() {
    }

    /** 目标每 tick 的位移向量（格/刻）。 */
    public static Vec3 velocity(Entity target) {
        if (target == null) {
            return Vec3.ZERO;
        }
        double vx = target.getX() - target.xo;
        double vy = target.getY() - target.yo;
        double vz = target.getZ() - target.zo;
        if (Math.abs(vx) + Math.abs(vy) + Math.abs(vz) > STILL) {
            return new Vec3(vx, vy, vz);
        }
        Vec3 delta = target.getDeltaMovement();
        return delta.lengthSqr() > 0.0D ? delta : Vec3.ZERO;
    }

    /** 水平速度（格/刻），日志用。 */
    public static double horizontalSpeed(Entity target) {
        Vec3 velocity = velocity(target);
        return Math.sqrt(velocity.x * velocity.x + velocity.z * velocity.z);
    }
}
