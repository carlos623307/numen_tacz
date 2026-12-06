package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.event.TickEvent;

/**
 * 调试命令用的单发队列：{@code /taczt shoot} 把一次射击排进来，
 * 之后每个服务器 tick 推进 {@link GunShot}，直到打出结果再回报。
 *
 * <p>Step 3 的战斗任务不需要它 —— 那里由任务自身的 tick 驱动同一个状态机。
 */
public final class ShotQueue {
    private static final int MAX_PENDING = 8;
    private static final List<Entry> PENDING = new ArrayList<>();

    private ShotQueue() {
    }

    public static boolean submit(ServerPlayer shooter, Entity target, Consumer<String> feedback) {
        if (PENDING.size() >= MAX_PENDING) {
            return false;
        }
        PENDING.add(new Entry(new GunShot(shooter, target), feedback));
        return true;
    }

    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || PENDING.isEmpty()) {
            return;
        }
        Iterator<Entry> iterator = PENDING.iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next();
            // 排队期间目标已经死了/被移除：直接丢掉，绝不补枪“鞭尸”
            if (!entry.shot.targetAlive()) {
                iterator.remove();
                String message = "[numen_tacz] 目标已死亡/移除，取消排队射击";
                NumenTacz.LOG.info(message);
                try {
                    entry.feedback.accept(message);
                } catch (RuntimeException ignored) {
                    // 执行者可能已离线
                }
                continue;
            }

            GunShot.Result result;
            try {
                result = entry.shot.tick();
            } catch (RuntimeException failure) {
                // 一次射击出错绝不能拖垮整个服务器 tick 循环
                iterator.remove();
                NumenTacz.LOG.error("[numen_tacz] 射击过程中出错，已安全丢弃本次射击", failure);
                try {
                    entry.feedback.accept("[numen_tacz] 这次射击出错，已安全丢弃：" + failure);
                } catch (RuntimeException ignored) {
                    // 执行者可能已离线
                }
                continue;
            }

            if (!result.finished()) {
                continue;
            }
            iterator.remove();
            String message = "[numen_tacz] " + result.message();
            NumenTacz.LOG.info(message);
            try {
                entry.feedback.accept(message);
            } catch (RuntimeException ignored) {
                // 命令执行者可能已经离线，忽略即可
            }
        }
    }

    private record Entry(GunShot shot, Consumer<String> feedback) {
    }
}
