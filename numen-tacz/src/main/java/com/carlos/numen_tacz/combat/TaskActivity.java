package com.carlos.numen_tacz.combat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;

/**
 * 记录每个假人「最近一次真正在跑的任务是谁的」。
 *
 * <p>为什么需要它：numen 的 {@code TaskSelector} 把**本能排在模型任务前面**，
 * 所以本能只要 {@code canRun()} 返回 true 就会抢走方向盘。我们的主动索敌必须知道
 * 「挡前这个任务是不是我自己开的」，否则会把自己的战斗任务误判成「模型在干活」，
 * 或者反过来把模型的任务抢走。
 *
 * <p>数据来自 {@code AbstractCompanionTaskMixin} 在每个任务 tick 头部的埋点。
 * 只在服务器主线程访问。
 */
public final class TaskActivity {
    private static final Map<UUID, Mark> MARKS = new HashMap<>();

    /**
     * @param task     正在 tick 的任务实例
     * @param gameTime 这一 tick 的世界时间
     */
    public record Mark(Object task, long gameTime) {
    }

    private TaskActivity() {
    }

    public static void note(ServerPlayer companion, Object task, long gameTime) {
        MARKS.put(companion.getUUID(), new Mark(task, gameTime));
    }

    /**
     * 最近 {@code windowTicks} 内有没有「不是我们开的」任务在跑。
     *
     * <p>判断「模型在干活」：numen 的前台任务用
     * {@code CompanionTickDispatcher.currentTaskFor} 就能看到；
     * 这个补的是同步任务（阻塞式 Lua 调用，不进前台槽）以及其它本能。
     */
    public static boolean foreignRecently(ServerPlayer companion, int windowTicks) {
        Mark mark = MARKS.get(companion.getUUID());
        if (mark == null || AutoEngage.isOurs(mark.task())) {
            return false;
        }
        long now = companion.level().getGameTime();
        return now - mark.gameTime() <= windowTicks;
    }

    public static void forget(ServerPlayer companion) {
        MARKS.remove(companion.getUUID());
    }
}
