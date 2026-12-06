package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import net.minecraftforge.fml.ModList;

/**
 * TACZ 是否在场的唯一判断点。
 *
 * <p>所有直接触碰 {@code com.tacz.*} 类型的代码都放在 {@link GunStack} / {@link GunHand} 里，
 * 调用方先问这里；这样即使以后把 TACZ 从整合包里拿掉，低层类不会被加载，也不会
 * {@code NoClassDefFoundError}。
 */
public final class TaczGate {
    private static Boolean present;

    private TaczGate() {
    }

    public static boolean present() {
        if (present == null) {
            ModList mods = ModList.get();
            present = mods != null && mods.isLoaded("tacz");
            if (!present) {
                NumenTacz.LOG.warn("[numen_tacz] 没有检测到 tacz，枪械功能全部关闭");
            }
        }
        return present;
    }
}
