package com.carlos.numen_tacz.gun;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * 把「从眼睛到目标」换算成 TACZ 需要的 pitch / yaw。
 *
 * <p>TACZ 的 {@code shoot()} 直接吃这两个角度生成子弹，所以假人不需要真的转头也能打准；
 * 但为了观感，调用方通常还是会让假人把视线转过去。
 *
 * <p>坐标约定与 Minecraft 一致：yaw 0 朝 +Z（南），-90 朝 +X（东）；
 * pitch -90 朝上，+90 朝下。
 */
public final class GunAim {
    private GunAim() {
    }

    /** 一组瞄准角度（度）。 */
    public record Angles(float pitch, float yaw) {
        @Override
        public String toString() {
            return String.format(java.util.Locale.ROOT, "pitch=%.1f yaw=%.1f", this.pitch, this.yaw);
        }
    }

    /**
     * 瞄准点：目标的眼睛高度。
     *
     * <p>用眼睛而不是脚底/中心，有两个原因：一是子弹从射手眼睛发出，瞄眼睛是平射；
     * 二是打围栏里的怪时，眼高（僵尸 1.74）能越过 1.5 格高的栅栏，瞄胸高会被栏杆挡住。
     */
    public static Vec3 aimPoint(Entity target) {
        return new Vec3(target.getX(), target.getEyeY(), target.getZ());
    }

    public static Angles at(ServerPlayer shooter, Entity target) {
        return to(shooter.getEyePosition(), aimPoint(target));
    }

    /**
     * 预判瞄准（Step 4）：按真实弹速 / 空气阻力 / 重力，算出目标「子弹到达时」会在哪，再换算角度。
     *
     * <p>与 {@link #at} 的区别：{@code at} 打的是目标现在的位置，横向移动的目标会被甩开；
     * 这里打的是未来位置。飞行时间 {@code < 1 tick} 时两者几乎一样（p90 在 20 格外就是这种情况），
     * 但慢弹（霰弹枪、远距离）差别会到一个身位以上。
     */
    public static Aim lead(ServerPlayer shooter, Entity target, GunSnapshot gun) {
        Vec3 eye = shooter.getEyePosition();
        Ballistics.Lead lead = Ballistics.lead(
                target,
                eye,
                BulletProbe.speedPerTick(gun),
                gun == null ? 0.0F : gun.bulletFriction(),
                gun == null ? 0.0F : gun.bulletGravity());
        return new Aim(to(eye, lead.point()), lead.point(), lead);
    }

    /**
     * 一次预判瞄准的完整结果。
     *
     * @param angles 换算好的 pitch/yaw
     * @param point  真正瞄准的那个点（目标未来位置 + 下坠补偿）
     * @param lead   飞行时间与下坠量，用于日志核对
     */
    public record Aim(Angles angles, Vec3 point, Ballistics.Lead lead) {
    }

    public static Angles to(Vec3 eye, Vec3 point) {
        double dx = point.x - eye.x;
        double dy = point.y - eye.y;
        double dz = point.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(Math.atan2(-dy, horizontal));
        return new Angles(pitch, yaw);
    }
}
