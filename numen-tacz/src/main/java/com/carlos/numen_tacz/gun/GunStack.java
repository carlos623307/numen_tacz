package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import com.tacz.guns.api.TimelessAPI;
import com.tacz.guns.api.item.IAmmo;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.api.item.gun.FireMode;
import com.tacz.guns.resource.index.CommonGunIndex;
import com.tacz.guns.resource.pojo.data.gun.Bolt;
import com.tacz.guns.resource.pojo.data.gun.BulletData;
import com.tacz.guns.resource.pojo.data.gun.GunData;
import java.util.Optional;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/**
 * 只读地读取一把 TACZ 枪：枪 id、弹匣、备弹、模式、RPM、弹速、抬枪时间。
 *
 * <p>这是整个模组唯一直接调用 {@code com.tacz.*} 的读取层。它不做任何动作
 * （不 draw、不 shoot、不改 NBT），所以随时调用都安全。
 */
public final class GunStack {
    /** 玩家背包的 36 个主格（含快捷栏 0~8）。 */
    private static final int MAIN_SLOTS = 36;

    private GunStack() {
    }

    /**
     * 读取这把枪的当前状态；不是枪、或 NBT 损坏时返回 {@link Optional#empty()}。
     *
     * @param stack  待检查的物品
     * @param holder 持有者，用来数背包里的备弹（可以是 null，那样备弹记 0）
     */
    public static Optional<GunSnapshot> read(ItemStack stack, LivingEntity holder) {
        if (stack == null || stack.isEmpty()) {
            return Optional.empty();
        }
        IGun gun = IGun.getIGunOrNull(stack);
        if (gun == null) {
            return Optional.empty();
        }
        try {
            ResourceLocation gunId = gun.getGunId(stack);
            Optional<CommonGunIndex> index = gunId == null
                    ? Optional.empty()
                    : TimelessAPI.getCommonGunIndex(gunId);
            GunData data = index.map(CommonGunIndex::getGunData).orElse(null);
            BulletData bullet = index.map(CommonGunIndex::getBulletData).orElse(null);
            FireMode mode = gun.getFireMode(stack);

            // TACZ 的 HUD 把「膛内那一发」算在弹匣里：GunCurrentAmmoCount 不含它，
            // 但 HUD 会 +1（open bolt 的枪除外，它的膛内弹不算可击发）。
            boolean bulletInBarrel = gun.hasBulletInBarrel(stack);
            Bolt bolt = data == null ? null : data.getBolt();
            boolean chamberCounts = bulletInBarrel && bolt != Bolt.OPEN_BOLT;
            int magazine = gun.getCurrentAmmoCount(stack) + (chamberCounts ? 1 : 0);

            return Optional.of(new GunSnapshot(
                    gunId == null ? "tacz:unknown" : gunId.toString(),
                    magazine,
                    data == null ? 0 : data.getAmmoAmount(),
                    gun.getDummyAmmoAmount(stack),
                    gun.useDummyAmmo(stack),
                    countReserve(holder, stack),
                    gun.useInventoryAmmo(stack),
                    mode == null ? "UNKNOWN" : mode.name(),
                    gun.getRPM(stack),
                    bulletInBarrel,
                    bullet == null ? 0.0F : bullet.getSpeed(),
                    bullet == null ? 0.0F : bullet.getDamageAmount(),
                    data == null ? 0.0F : data.getDrawTime(),
                    bullet == null ? 0.0F : bullet.getGravity(),
                    bullet == null ? 0.0F : bullet.getFriction()));
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 读取枪械数据失败（NBT 可能损坏）: {}", broken.toString());
            return Optional.empty();
        }
    }

    /**
     * 数背包里与这把枪同口径的弹药总数（含快捷栏与副手）。
     *
     * <p>只认 TACZ 的 {@link IAmmo}：弹药盒（{@code IAmmoBox}）不计入，因为它要先倒出来。
     */
    public static int countReserve(LivingEntity holder, ItemStack gunStack) {
        if (!(holder instanceof Player player)) {
            return 0;
        }
        Inventory inventory = player.getInventory();
        int total = 0;
        for (int slot = 0; slot < MAIN_SLOTS; slot++) {
            total += countAmmo(inventory.getItem(slot), gunStack);
        }
        total += countAmmo(player.getOffhandItem(), gunStack);
        return total;
    }

    private static int countAmmo(ItemStack candidate, ItemStack gunStack) {
        if (candidate == null || candidate.isEmpty()) {
            return 0;
        }
        IAmmo ammo = IAmmo.getIAmmoOrNull(candidate);
        if (ammo == null) {
            return 0;
        }
        try {
            // TACZ 的签名是 isAmmoOfGun(gunStack, ammoStack)
            return ammo.isAmmoOfGun(gunStack, candidate) ? candidate.getCount() : 0;
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    /**
     * 把 {@code from} 背包里与这把枪同口径的弹药复制几组给 {@code to}（调试用）。
     *
     * @return 实际给了几组
     */
    public static int copyAmmoTo(Player from, ServerPlayer to, ItemStack gunStack, int maxStacks) {
        int copied = 0;
        for (int slot = 0; slot < MAIN_SLOTS && copied < maxStacks; slot++) {
            ItemStack stack = from.getInventory().getItem(slot);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo == null) {
                continue;
            }
            boolean matches;
            try {
                matches = ammo.isAmmoOfGun(gunStack, stack);
            } catch (RuntimeException ignored) {
                matches = false;
            }
            if (!matches) {
                continue;
            }
            ItemStack copy = stack.copy();
            copy.setCount(copy.getMaxStackSize());
            if (!to.getInventory().add(copy)) {
                break;
            }
            copied++;
        }
        return copied;
    }
}
