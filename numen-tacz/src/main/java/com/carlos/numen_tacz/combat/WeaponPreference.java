package com.carlos.numen_tacz.combat;

import java.util.Locale;
import java.util.Optional;

/**
 * 「这场架用什么打」的偏好。
 *
 * <p>不是硬编码的 {@code if (hasGun) shoot()}：偏好可以来自配置、命令，或者大模型
 * （`tacz.gun.set_weapon_preference`），由 {@link WeaponPolicy} 统一裁决。
 */
public enum WeaponPreference {
    /** 自动：有枪有弹、距离合适就用枪，太近或没弹退回近战。 */
    AUTO,
    /** 强制远程：只要有能用的枪就用枪。 */
    RANGED,
    /** 强制近战：即使背着枪也拔剑（大模型可以这样「收枪」）。 */
    MELEE;

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** 解析 {@code auto}/{@code ranged}/{@code melee}（也认中文）。 */
    public static Optional<WeaponPreference> parse(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String key = text.trim().toLowerCase(Locale.ROOT);
        return switch (key) {
            case "auto", "自动" -> Optional.of(AUTO);
            case "ranged", "gun", "remote", "远程", "枪" -> Optional.of(RANGED);
            case "melee", "sword", "近战", "剑" -> Optional.of(MELEE);
            default -> Optional.empty();
        };
    }
}
