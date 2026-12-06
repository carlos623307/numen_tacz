package com.carlos.numen_tacz.gun;

import net.minecraft.world.item.ItemStack;

/**
 * 一把「可操作的枪」：槽位 + 实时物品栈 + 数据快照。
 *
 * <p>{@code stack} 是实时引用（NBT 会随开火/换弹变化），所以每次决策前都应该重新
 * {@link GunStack#read} 一次；{@code data} 只代表读取那一刻的状态。
 *
 * <p>以后 {@code AttackCompanionTask} 的注入点拿到的就是这个对象：
 * <code>GunHand.mainHand(player)</code> 得到它，再交给 GunCombat 决定 draw / shoot / reload。
 */
public record GunHandle(int slot, ItemStack stack, GunSnapshot data) {
    public static final int HOTBAR_SIZE = 9;

    /** 在快捷栏里（0~8）才能直接被选中；背包格需要先换进快捷栏。 */
    public boolean inHotbar() {
        return this.slot >= 0 && this.slot < HOTBAR_SIZE;
    }

    public boolean loaded() {
        return this.data.loaded();
    }
}
