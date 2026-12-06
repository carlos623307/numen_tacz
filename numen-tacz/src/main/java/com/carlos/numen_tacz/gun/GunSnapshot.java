package com.carlos.numen_tacz.gun;

import java.util.Locale;

/**
 * 一把 TACZ 枪在某一刻的只读快照。
 *
 * <p>刻意不持有任何 TACZ 类型（只有字符串与数字），所以：
 * <ul>
 *   <li>以后 {@code Loadout} 的替换逻辑、提示词里的 body 状态、单元测试都能直接用它；</li>
 *   <li>TACZ 不在场时这类依然能安全存在。</li>
 * </ul>
 *
 * <p>术语：{@code magazine} 是弹匣里现有子弹，{@code reserve} 是背包内同口径弹药总数。
 * 「现在能不能扣扳机」看 {@link #loaded()}，「打空后还能不能补」看 {@link #reserve()}。
 *
 * <p>弹道三个量（{@code bulletSpeed}/{@code bulletGravity}/{@code bulletFriction}）直接来自
 * TACZ 的 {@code BulletData}，单位见 {@link Ballistics}：速度是「数据里的单位」而不是格/刻，
 * 真正的格/刻由 {@link BulletProbe} 在第一次开火后实测校准。
 */
public record GunSnapshot(
        String gunId,
        int magazine,
        int magazineSize,
        int dummyAmmo,
        boolean usesDummyAmmo,
        int reserve,
        boolean inventoryAmmo,
        String fireMode,
        int rpm,
        boolean bulletInBarrel,
        float bulletSpeed,
        float damage,
        float drawSeconds,
        float bulletGravity,
        float bulletFriction
) {
    /** 弹匣里现在有可发射的弹（dummy ammo 的枪看 DummyAmmo）。 */
    public boolean loaded() {
        return magazine > 0 || (usesDummyAmmo && dummyAmmo > 0);
    }

    /** 弹匣空、备弹也空：应该换近战或去补给。 */
    public boolean dry() {
        return !loaded() && reserve <= 0;
    }

    /** 打空这一匣后还有没有得补。 */
    public boolean canReload() {
        return reserve > 0;
    }

    /** 一行摘要：聊天栏与日志共用。 */
    public String summary() {
        StringBuilder sb = new StringBuilder(gunId == null ? "tacz:?" : gunId);
        sb.append(" | 弹匣 ").append(magazine);
        if (magazineSize > 0) {
            sb.append('/').append(magazineSize);
        }
        if (usesDummyAmmo) {
            sb.append(" (dummy ").append(dummyAmmo).append(')');
        }
        sb.append(" | 备弹 ").append(reserve)
                .append(" | ").append(fireMode)
                .append(" | ").append(rpm).append(" RPM");
        if (bulletSpeed > 0.0F) {
            sb.append(" | 弹速 ").append(String.format(Locale.ROOT, "%.0f", bulletSpeed));
            if (bulletGravity > 0.0F || bulletFriction > 0.0F) {
                sb.append("（重力 ").append(String.format(Locale.ROOT, "%.2f", bulletGravity))
                        .append(" 摩擦 ").append(String.format(Locale.ROOT, "%.3f", bulletFriction)).append('）');
            }
        }
        if (drawSeconds > 0.0F) {
            sb.append(" | 抬枪 ").append(String.format(Locale.ROOT, "%.2f", drawSeconds)).append('s');
        }
        return sb.toString();
    }

    /** 状态位一行，给调试命令用。 */
    public String flags() {
        return "膛内有弹 " + yesNo(bulletInBarrel)
                + " | 背包直读 " + yesNo(inventoryAmmo)
                + " | 现在能开火 " + yesNo(loaded());
    }

    private static String yesNo(boolean value) {
        return value ? "是" : "否";
    }
}
