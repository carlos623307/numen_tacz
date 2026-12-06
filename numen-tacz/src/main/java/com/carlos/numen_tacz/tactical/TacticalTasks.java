package com.carlos.numen_tacz.tactical;

import com.dwinovo.numen.task.TaskFactory;

/**
 * 把五个战术 record 接到 numen 的任务工厂。
 *
 * <p>必须在 {@code FMLCommonSetupEvent} 里、第一次 API 调用之前注册；
 * 否则 {@code Job}/{@code sync} 会退化成 {@code UnsupportedTask}。
 */
public final class TacticalTasks {
    private static boolean registered;

    private TacticalTasks() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        TaskFactory.register(TacticalTaskRecords.FireAt.class, FireAtTask::new);
        TaskFactory.register(TacticalTaskRecords.Reload.class, ReloadTask::new);
        TaskFactory.register(TacticalTaskRecords.Strafe.class, StrafeTask::new);
        TaskFactory.register(TacticalTaskRecords.Retreat.class, RetreatTask::new);
        TaskFactory.register(TacticalTaskRecords.Pursue.class, PursueTask::new);
    }
}
