package com.carlos.numen_tacz.combat;

import java.util.Locale;

/**
 * 武器裁决的**纯函数内核**（2026-11-22，任务①）。
 *
 * <h2>为什么要把它单独抽出来</h2>
 * 以前「用枪还是用剑」的规则散在 {@link WeaponPolicy} 和
 * {@code GunCombat.begin0} 的 PVP 覆写里：距离一个规则、愤怒值一个规则，
 * 谁都不知道**大模型刚用 {@code tacz.gun.equip} 选过枪**，于是僵尸一贴脸，
 * 底层就把枪收走换剑，模型的选择被无声推翻。
 *
 * <p>现在所有输入都是基本类型，规则集中在这一个方法里，顺序即优先级：
 * <ol>
 *   <li><b>偏好=近战</b>（模型/命令显式）：最高优先，直接拔剑；</li>
 *   <li><b>没有可用枪</b>（弹匣 0 且没有备弹）：物理现实，只能近战；</li>
 *   <li><b>模型显式选枪</b>：★不再看距离/愤怒，底层永不收回；</li>
 *   <li><b>主手持有可用枪</b>：★不因贴脸强制换近战（枪在背包里不算）；</li>
 *   <li><b>偏好=远程</b>：有可用枪就用；</li>
 *   <li><b>AUTO 距离回退</b>：只有「枪在背包里、手里是剑」时，贴脸才换近战；</li>
 *   <li>其余：用枪。</li>
 * </ol>
 *
 * <p>这样设计的好处：不依赖任何 Minecraft 类型，可以直接在
 * {@code _selftest/BriefSelfTest} 里逐条断言，改规则时不用进游戏试。
 */
public final class WeaponArbitration {
    private WeaponArbitration() {
    }

    /**
     * 一次裁决的全部输入。
     *
     * @param preference       模型/配置给这场战斗的偏好
     * @param respectModelWeapon 总开关；false 时退回旧行为（只认距离/弹药）
     * @param modelChoseGun    模型是否用 {@code tacz.gun.equip} 显式选过一把还能用的枪
     * @param holdsUsableGun   主手这把枪现在能不能打（有弹或能换弹）
     * @param gunUsable        候选枪（任何一把）现在能不能打
     * @param hasMelee         背包里有没有原版近战武器
     * @param distance         到目标距离；< 0 表示还没锁定
     */
    public record Inputs(
            WeaponPreference preference,
            boolean respectModelWeapon,
            boolean modelChoseGun,
            boolean holdsUsableGun,
            boolean gunUsable,
            String gunId,
            boolean gunLoaded,
            boolean gunCanReload,
            boolean hasMelee,
            double distance,
            double minGunRange,
            boolean wasRanged
    ) {
    }

    /** 裁决结果；{@code reason} 会进日志，方便排查「她为什么忽然拔剑/收枪」。 */
    public record Decision(boolean ranged, String reason) {
    }

    /** 按优先级裁决这一 tick 用枪还是近战。 */
    public static Decision resolve(Inputs in) {
        WeaponPreference preference = in.preference() == null
                ? WeaponPreference.AUTO : in.preference();
        String gun = in.gunId() == null || in.gunId().isBlank() ? "枪" : in.gunId();

        // 1) 显式近战：模型/命令说了算，底层不再插嘴
        if (preference == WeaponPreference.MELEE) {
            return new Decision(false, "偏好=近战（显式指定，拔剑）");
        }
        // 2) 物理现实：没有能打的枪
        if (!in.gunUsable()) {
            return new Decision(false, "没有可用的枪（弹匣 0，备弹 0）");
        }
        // 3) ★模型选枪锁：HANDOFF §H7.19 任务①
        if (in.respectModelWeapon() && in.modelChoseGun()) {
            return new Decision(true, "模型已选枪 " + gun + " → 底层不收回（距离再近也用枪）");
        }
        // 4) ★主手持有可用枪：不因贴脸强制换
        if (in.respectModelWeapon() && in.holdsUsableGun()) {
            return new Decision(true, "主手持有可用枪 " + gun + " → 底层不因距离强制换近战");
        }
        // 5) 显式远程
        if (preference == WeaponPreference.RANGED) {
            return new Decision(true, "偏好=远程 " + gun);
        }

        // 6) AUTO 距离回退：只有枪不在主手（在背包里）才走到这里。
        //    迟滞：拔枪要 4 格，收枪要 2.5 格，避免在阈值上下每 tick 来回切。
        double threshold = in.minGunRange() + (in.wasRanged() ? -0.5D : 1.0D);
        if (in.distance() >= 0.0D && in.distance() < threshold) {
            if (!in.hasMelee()) {
                // 没有近战武器时「改近战」= 用拳头送死；枪再贴脸也比空手强。
                return new Decision(true, String.format(Locale.ROOT,
                        "距离 %.1f < %.1f 格，但没有近战武器 → 继续用枪 %s",
                        in.distance(), threshold, gun));
            }
            return new Decision(false, String.format(Locale.ROOT,
                    "距离 %.1f < %.1f 格，太近改近战（枪在背包里，不是模型选的）",
                    in.distance(), threshold));
        }
        // 7) 默认用枪
        return new Decision(true, String.format(Locale.ROOT,
                "自动 %s（%s，距离 %s）",
                gun,
                in.gunLoaded() ? "有弹" : (in.gunCanReload() ? "需换弹" : "无弹"),
                in.distance() < 0.0D ? "未锁定" : String.format(Locale.ROOT, "%.1f", in.distance())));
    }
}
