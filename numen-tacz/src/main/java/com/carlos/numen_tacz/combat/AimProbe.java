package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.gun.GunOperator;
import com.carlos.numen_tacz.gun.GunStack;
import com.carlos.numen_tacz.gun.TaczGate;
import java.util.Optional;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 「谁在真正瞄她」的唯一判定点（P3 修正版）。
 *
 * <h2>为什么要重写</h2>
 * 旧版只要「拿着 TACZ 枪 + 视线夹角 < 28°」就算被瞄准。实测里玩家只是拿枪围观/腰射，
 * 她就会连续跳跃横移，看起来像抽搐。现在必须满足：
 * <ul>
 *   <li><b>TACZ：</b>准星射线真正命中她的碰撞箱（{@link #rayHitsBox}），
 *       并把它与 {@code getSynIsAiming()/getSynAimingProgress()} 一起记录；
 *       ADS 作为辅助信号，但服务端 aim 包晚到时，精确射线本身已足够判定“瞄她”；</li>
 *   <li><b>弓/弩：</b>正在拉弓 / 已上弦，且射线命中碰撞箱；</li>
 *   <li>射线必须先通过方块遮挡检查（隔着墙不算）。</li>
 * </ul>
 *
 * <p>唯一的例外是「她刚刚吃过枪伤」——那由 {@link CombatReflex} 的 GUN_HURT 直接放行，
 * 不再经过这里。这样既不会对围观抽搐，也不会在真正挨枪后还判断“没被瞄准”。
 */
public final class AimProbe {
    /** 和反射的检测半径一致（P3 2026-11-22：34 → 64，远距离举镜也能触发闪避）。 */
    public static final double MAX_RANGE = 64.0D;
    /** 命中箱稍微放大一点，吸收服务端旋转包的少量延迟。 */
    private static final double BOX_INFLATE = 0.15D;
    /** TACZ 认为“已经举镜”的进度。 */
    public static final float ADS_READY = 0.5F;

    private AimProbe() {
    }

    /** 玩家是否正在用远程武器真正瞄她（枪伤例外在调用方处理）。 */
    public static boolean aimedAt(Player player, LivingEntity target) {
        if (player == null || target == null) {
            return false;
        }
        if (player.level() != target.level() || !player.hasLineOfSight(target)) {
            return false;
        }
        if (player.distanceTo(target) > MAX_RANGE) {
            return false;
        }
        ItemStack main = player.getMainHandItem();
        boolean drawing = player.isUsingItem()
                && (main.getItem() instanceof BowItem || main.getItem() instanceof CrossbowItem);
        boolean chargedCrossbow = main.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(main);
        if (drawing || chargedCrossbow) {
            return rayHitsBox(player, target);
        }
        if (!TaczGate.present()) {
            return false;
        }
        try {
            if (GunStack.read(main, null).isEmpty()) {
                return false;
            }
            // 先做射线：准星没落在她身上，ADS 也不算“瞄她”
            if (!rayHitsBox(player, target)) {
                // 远距离时服务端旋转/插值会让精确射线差一点点；只有「已经举镜」
                // 且横向偏差 < 0.75 格才放行，避免围观腰射也被判成瞄准。
                if (!adsReady(player) || rayMissDistance(player, target) > 0.75D) {
                    return false;
                }
            }
            // 射线命中碰撞箱本身就是精确瞄准。ADS 状态用于日志/辅助判断，
            // 不作为唯一条件：服务端 aim 包偶尔会晚到，太严会漏掉真正的举镜。
            return true;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    /** TACZ 是否处于 ADS（举镜键按下或进度过半）。 */
    public static boolean adsReady(Player player) {
        if (!TaczGate.present() || player == null) {
            return false;
        }
        try {
            if (GunStack.read(player.getMainHandItem(), null).isEmpty()) {
                return false;
            }
            return GunOperator.of(player).getSynIsAiming()
                    || GunOperator.of(player).getSynAimingProgress() >= ADS_READY;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public static float adsProgress(Player player) {
        if (!TaczGate.present() || player == null) {
            return 0.0F;
        }
        try {
            if (GunStack.read(player.getMainHandItem(), null).isEmpty()) {
                return 0.0F;
            }
            return GunOperator.of(player).getSynAimingProgress();
        } catch (RuntimeException | LinkageError ignored) {
            return 0.0F;
        }
    }

    public static boolean taczGun(Player player) {
        if (!TaczGate.present() || player == null) {
            return false;
        }
        try {
            return GunStack.read(player.getMainHandItem(), null).isPresent();
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    /**
     * 玩家的准星射线是否命中她的碰撞箱（并且中间没有方块）。
     *
     * <p>{@link AABB#clip(Vec3, Vec3)} 做的是精确的射线-盒相交；之后再用方块
     * {@link ClipContext} 检查「眼睛 → 命中点」之间有没有遮挡。
     */
    public static boolean rayHitsBox(Player shooter, LivingEntity target) {
        Vec3 from = shooter.getEyePosition();
        Vec3 look = shooter.getLookAngle();
        Vec3 to = from.add(look.scale(MAX_RANGE));
        AABB box = target.getBoundingBox().inflate(BOX_INFLATE);
        Optional<Vec3> hit = box.clip(from, to);
        if (hit.isEmpty()) {
            return false;
        }
        HitResult block = shooter.level().clip(new ClipContext(
                from, hit.get(), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter));
        return block.getType() == HitResult.Type.MISS;
    }

    /**
     * 她的碰撞箱中心到玩家准星射线的最近距离（格）。
     *
     * <p>只给“举镜近失”兜底用：远距离 1 格以内基本就是瞄着她，只是因为服务端旋转包
     * 晚了半 tick 才没精确穿过碰撞箱。
     */
    public static double rayMissDistance(Player shooter, LivingEntity target) {
        Vec3 from = shooter.getEyePosition();
        Vec3 look = shooter.getLookAngle();
        Vec3 center = target.getBoundingBox().getCenter();
        Vec3 rel = center.subtract(from);
        double along = rel.dot(look);
        if (along <= 0.0D) {
            return Double.MAX_VALUE;
        }
        Vec3 closest = from.add(look.scale(along));
        return closest.distanceTo(center);
    }

    /** 给诊断用：射线是否命中、ADS 进度。 */
    public static String describe(Player player, LivingEntity target) {        if (player == null || target == null) {
            return "n/a";
        }
        return "ads=" + String.format(java.util.Locale.ROOT, "%.2f", adsProgress(player))
                + " synAim=" + (TaczGate.present() && player != null && adsReady(player))
                + " ray=" + rayHitsBox(player, target)
                + " los=" + player.hasLineOfSight(target);
    }
}
