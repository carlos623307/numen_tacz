package com.carlos.numen_tacz.gun;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

/**
 * 在假玩家身上「找枪」。
 *
 * <p>给后续战斗集成预留的三个入口：
 * <ul>
 *   <li>{@link #mainHand} —— 注入 {@code AttackCompanionTask.shootAt()} 时，先看主手是不是枪；</li>
 *   <li>{@link #best} —— 替换 {@code Loadout} 的选枪结果时，用「已上膛 > 有备弹 > 快捷栏优先」挑一把；</li>
 *   <li>{@link #scan} —— 给模型/调试命令看背包里都有什么枪。</li>
 * </ul>
 */
public final class GunHand {
    /** 玩家背包的 36 个主格（含快捷栏 0~8）。 */
    private static final int MAIN_SLOTS = 36;

    private GunHand() {
    }

    /** 主手那把枪；主手不是枪就是 empty。 */
    public static Optional<GunHandle> mainHand(ServerPlayer player) {
        if (player == null) {
            return Optional.empty();
        }
        try {
            if (player.getInventory() == null) {
                return Optional.empty();
            }
            ItemStack held = player.getMainHandItem();
            if (held == null || held.isEmpty()) {
                return Optional.empty();
            }
            int slot = player.getInventory().selected;
            return GunStack.read(held, player).map(data -> new GunHandle(slot, held, data));
        } catch (RuntimeException | LinkageError broken) {
            // tick 路径里绝不能让一次背包读取异常把服务端带崩（HANDOFF §H7.15）
            return Optional.empty();
        }
    }

    /** 背包里所有枪（含主手），按「快捷栏优先 → 已上膛优先 → 弹匣多优先」排好。 */
    public static List<GunHandle> scan(ServerPlayer player) {
        List<GunHandle> found = new ArrayList<>();
        if (player == null) {
            return found;
        }
        try {
            if (player.getInventory() == null) {
                return found;
            }
            for (int slot = 0; slot < MAIN_SLOTS; slot++) {
                ItemStack stack = player.getInventory().getItem(slot);
                if (stack == null || stack.isEmpty()) {
                    continue;
                }
                int gunSlot = slot;
                GunStack.read(stack, player)
                        .ifPresent(data -> found.add(new GunHandle(gunSlot, stack, data)));
            }
            found.sort(Comparator
                    .comparing((GunHandle handle) -> !handle.inHotbar())
                    .thenComparing(handle -> !handle.loaded())
                    .thenComparing(handle -> -handle.data().magazine()));
        } catch (RuntimeException | LinkageError broken) {
            return new ArrayList<>();
        }
        return found;
    }

    /**
     * 最值得用的那把枪：主手已上膛就用主手，否则挑一把已上膛的；
     * 全都空仓时退回主手（让调用方去做换弹或换近战的决定）。
     */
    public static Optional<GunHandle> best(ServerPlayer player) {
        Optional<GunHandle> main = mainHand(player);
        if (main.isPresent() && main.get().loaded()) {
            return main;
        }
        List<GunHandle> all = scan(player);
        for (GunHandle handle : all) {
            if (handle.loaded()) {
                return Optional.of(handle);
            }
        }
        return main.isPresent() ? main : all.stream().findFirst();
    }

    /**
     * 底层「现在该用哪把枪」的唯一入口。
     *
     * <p>顺序：<b>模型选的枪</b>（还能打/能换弹）→ 主手可用枪 → {@link #bestUsable}。
     * 用户 2026-11-21 明确要求：选枪权归模型，底层只决定起始枪；模型选了狙之后，
     * 这里不能在它打空时偷偷换成冲锋枪（彻底打干、无备弹时才回退，否则等于空手）。
     */
    public static Optional<GunHandle> preferred(ServerPlayer player) {
        Optional<GunHandle> chosen = GunLoadout.chosen(player);
        if (chosen.isPresent()
                && (chosen.get().data().loaded() || chosen.get().data().canReload())) {
            return chosen;
        }
        Optional<GunHandle> main = mainHand(player);
        if (main.isPresent() && (main.get().data().loaded() || main.get().data().canReload())) {
            return main;
        }
        return bestUsable(player);
    }

    /**
     * 挑一把「现在就能打，或者换弹就能打」的枪，用于战斗开始时自动切枪。
     *
     * <p>与 {@link #best} 的区别：这里把「弹匣空但有备弹」也算可用，
     * 因为战斗状态机会自己换弹。
     */
    public static Optional<GunHandle> bestUsable(ServerPlayer player) {
        return scan(player).stream()
                .filter(handle -> handle.data().loaded() || handle.data().canReload())
                .findFirst();
    }
}
