package com.carlos.numen_tacz.combat;

import java.util.Locale;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.EggItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.SnowballItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TieredItem;
import net.minecraft.world.item.TridentItem;

/**
 * PVP 伤害源 / 武器分级（P1+ 愤怒值系统）。
 *
 * <p>只做分类，不改状态：把一次伤害解释成「空手 / 非致命物品 / 近战 / 远程 / 枪械 / 指令」，
 * 给 {@link PvpMemory} 累愤怒值。真正的还手策略在 {@link PvpMemory} 和 {@code AutoEngage}。
 *
 * <p>为什么不用 {@code GunStack.read} 判断枪：本类在 TACZ 缺席时也要能被加载。
 * 这里用注册名/类名判断，避免直接触碰 {@code com.tacz.*}。
 */
public final class ThreatSource {
    public enum Kind {
        BARE,
        NON_LETHAL,
        MELEE,
        RANGED,
        GUN,
        COMMAND,
        OTHER
    }

    public record Info(Kind kind, double weight, String label) {
    }

    private ThreatSource() {
    }

    /** HURT 事件用：伤害源 + 攻击者当前主手。 */
    public static Info classify(Player attacker, DamageSource source) {
        if (source != null && source.getEntity() == null && source.getDirectEntity() == null
                && isCommand(source)) {
            return new Info(Kind.COMMAND, 100.0D, "指令伤害（" + source.getMsgId() + "）");
        }
        if (attacker == null) {
            return source != null && isCommand(source)
                    ? new Info(Kind.COMMAND, 100.0D, "指令伤害（" + source.getMsgId() + "）")
                    : new Info(Kind.OTHER, 0.0D, "无攻击者");
        }
        return currentHand(attacker, source == null ? null : source.getDirectEntity());
    }

    /** 兜底用：只知道玩家，没有 DamageSource（lastHurtByMob 轮询）。 */
    public static Info currentHand(Player attacker) {
        return currentHand(attacker, null);
    }

    /**
     * P2（2026-11-29 第二轮）：**不看攻击者**，只看伤害源本身像不像枪。
     *
     * <p>用于「TACZ 弹丸解析不出射手」的情况：{@link #classify} 在 attacker==null 时
     * 只能给出 OTHER，但弹丸类型本身就是枪的证据。有了它，未知射手的枪伤也能进入
     * 反射的盲躲路径，而不是被当成"摔伤"丢掉。
     */
    public static boolean isGunDamage(DamageSource source) {
        if (source == null) {
            return false;
        }
        try {
            Entity direct = source.getDirectEntity();
            return direct != null && isGunProjectile(direct);
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    private static Info currentHand(Player attacker, Entity direct) {
        if (direct != null && isGunProjectile(direct)) {
            return new Info(Kind.GUN, 40.0D, "枪械弹丸（" + direct.getType().toString() + "）");
        }
        if (direct instanceof AbstractArrow) {
            return new Info(Kind.RANGED, 30.0D, "箭/弩箭");
        }
        if (direct != null) {
            String projectile = direct.getClass().getSimpleName().toLowerCase(Locale.ROOT);
            if (projectile.contains("snowball") || projectile.contains("egg")
                    || projectile.contains("throwable")) {
                return new Info(Kind.NON_LETHAL, 5.0D, "投掷物（" + direct.getType().toString() + "）");
            }
        }

        ItemStack held = attacker.getMainHandItem();
        if (held == null || held.isEmpty()) {
            return new Info(Kind.BARE, 2.0D, "空手");
        }
        Item item = held.getItem();
        String id = itemId(held);
        if (isGunItem(held)) {
            return new Info(Kind.GUN, 40.0D, "枪械（" + id + "）");
        }
        if (item instanceof BowItem || item instanceof CrossbowItem) {
            return new Info(Kind.RANGED, 30.0D, "弓/弩（" + id + "）");
        }
        if (item instanceof SwordItem || item instanceof AxeItem || item instanceof TridentItem) {
            return new Info(Kind.MELEE, 15.0D, "近战武器（" + id + "）");
        }
        if (item instanceof TieredItem) {
            return new Info(Kind.MELEE, 12.0D, "工具（" + id + "）");
        }
        if (item instanceof SnowballItem || item instanceof EggItem
                || item instanceof FishingRodItem || item instanceof ShieldItem) {
            return new Info(Kind.NON_LETHAL, 5.0D, "非致命物品（" + id + "）");
        }
        // 泥土/木棍/食物等：能打疼人，但不像武器
        return new Info(Kind.NON_LETHAL, 5.0D, "非致命物品（" + id + "）");
    }

    public static boolean isCommand(DamageSource source) {
        if (source == null || source.getEntity() != null || source.getDirectEntity() != null) {
            return false;
        }
        String msg = source.getMsgId();
        String lower = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
        // /kill → genericKill / generic_kill；/damage 无攻击者 → generic
        return lower.contains("generic") || lower.equals("kill") || lower.contains("generickill");
    }

    private static boolean isGunItem(ItemStack stack) {
        try {
            var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
            String namespace = key == null ? "" : key.getNamespace();
            String path = key == null ? "" : key.getPath();
            String className = stack.getItem().getClass().getName().toLowerCase(Locale.ROOT);
            return className.contains("gun") || className.contains("kinetic")
                    || (namespace.equals("tacz") && (className.contains("modern")
                    || className.contains("firearm") || path.contains("gun")));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isGunProjectile(Entity direct) {
        String name = direct.getClass().getName().toLowerCase(Locale.ROOT);
        return name.contains("kinetic") || name.contains("bullet") || name.contains("projectilegun");
    }

    private static String itemId(ItemStack stack) {
        try {
            var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
            return key == null ? stack.getItem().toString() : key.toString();
        } catch (RuntimeException ignored) {
            return stack.getItem().toString();
        }
    }
}
