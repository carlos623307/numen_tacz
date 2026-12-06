package com.carlos.numen_tacz.gun;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

/**
 * 模型显式选择的那把枪（按身体记住）。
 *
 * <h2>为什么需要它</h2>
 * 2026-11-21 用户要求：**选枪的決定权交给大模型**，底层只决定「战斗开始时先用哪把」。
 * 之前的排序（快捷栏优先 → 已上膛优先 → 弹匣多优先）会在模型选了狙之后，一旦主手打空
 * 就自动切到别的枪，等于把模型的选择覆盖掉。现在：
 * <ul>
 *   <li>模型 {@code tacz.gun.equip(...)} 选定的枪记在这里；</li>
 *   <li>{@link GunHand#preferred} 优先返回它（只要还能打/能换弹）；</li>
 *   <li>只有它**彻底打干**（弹匣 0、备弹 0）或从背包消失时才回退到排序逻辑；</li>
 *   <li>死亡/复活清空；重新选枪会覆盖。</li>
 * </ul>
 *
 * <p>槽位可能因为快捷栏交换而变：查找时先认槽位，槽位里不是同一把枪就按 gunId 全背包找回，
 * 找到后更新槽位。这样模型不需要在每次换位后重新选枪。
 */
public final class GunLoadout {
    /** UUID → 模型选择的枪（槽位 + gunId）。 */
    private static final Map<UUID, Choice> CHOSEN = new ConcurrentHashMap<>();

    private GunLoadout() {
    }

    /** 记下「这具身体现在要用这把枪」。 */
    public static void choose(ServerPlayer player, GunHandle handle) {
        if (player == null || handle == null) {
            return;
        }
        CHOSEN.put(player.getUUID(), new Choice(handle.slot(),
                handle.data() == null ? null : handle.data().gunId()));
    }

    public static void clear(ServerPlayer player) {
        if (player != null) {
            CHOSEN.remove(player.getUUID());
        }
    }

    public static void forget(UUID id) {
        if (id != null) {
            CHOSEN.remove(id);
        }
    }

    /** 模型选中的枪现在还在不在；不在/变成别的物品就清掉并返回 empty。 */
    public static Optional<GunHandle> chosen(ServerPlayer player) {
        if (player == null || player.getInventory() == null) {
            return Optional.empty();
        }
        Choice choice = CHOSEN.get(player.getUUID());
        if (choice == null) {
            return Optional.empty();
        }
        try {
            // 1) 先看原槽位
            if (choice.slot >= 0 && choice.slot < 36) {
                ItemStack stack = player.getInventory().getItem(choice.slot);
                if (stack != null && !stack.isEmpty()) {
                    Optional<GunHandle> direct = GunStack.read(stack, player)
                            .map(data -> new GunHandle(choice.slot, stack, data))
                            .filter(handle -> choice.gunId == null
                                    || choice.gunId.equals(handle.data().gunId()));
                    if (direct.isPresent()) {
                        return direct;
                    }
                }
            }
            // 2) 快捷栏交换后按 gunId 找回来，并更新槽位
            if (choice.gunId != null) {
                for (GunHandle handle : GunHand.scan(player)) {
                    if (choice.gunId.equals(handle.data().gunId())) {
                        CHOSEN.put(player.getUUID(), new Choice(handle.slot(), choice.gunId));
                        return Optional.of(handle);
                    }
                }
            }
        } catch (RuntimeException | LinkageError broken) {
            // 背包瞬时变化：当作这次没选中，下一次再试
            return Optional.empty();
        }
        CHOSEN.remove(player.getUUID());
        return Optional.empty();
    }

    /** 给提示词/调试用：选中的槽位，未选为 -1。 */
    public static int chosenSlot(ServerPlayer player) {
        return chosen(player).map(GunHandle::slot).orElse(-1);
    }

    private record Choice(int slot, String gunId) {
    }
}
