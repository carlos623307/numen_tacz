package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.core.task.base.AbstractCompanionTask;
import com.dwinovo.numen.core.task.chain.FleeChain;
import com.dwinovo.numen.sdk.Dispatcher;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Mixin 是否真的注入成功的自检。
 *
 * <p>玩法：{@link AbstractCompanionTaskMixin} 往 {@code AbstractCompanionTask} 里塞了一个
 * {@code @Unique} 标记方法 {@code numenTacz$marker}。这个类用反射看它存不存在：
 * 存在 = Mixin 确实改写了目标类；不存在 = 配置没加载/注入失败。
 *
 * <p>另外提供一次性日志：任何 numen 任务 tick 第一次被我们拦截时打一行，
 * 不用进战斗就能在 latest.log 里看到证据。
 */
public final class MixinProbe {
    public static final String MARKER = "numenTacz$marker";
    /** 方案 E：{@code FleeChainMixin} 塞进 {@link FleeChain} 的标记。 */
    public static final String FLEE_MARKER = "numenTacz$fleeMarker";
    /** 服务端防崩：{@code DispatcherSafetyMixin} 塞进 {@link Dispatcher} 的标记。 */
    public static final String DISPATCH_MARKER = "numenTacz$dispatchMarker";

    private static final AtomicBoolean FIRST_TASK_LOGGED = new AtomicBoolean();

    private MixinProbe() {
    }

    /** 由 Mixin 的 tick 注入调用：第一次被拦截时打一行日志。 */
    public static void noteTaskTick(Object task) {
        if (FIRST_TASK_LOGGED.compareAndSet(false, true)) {
            NumenTacz.LOG.info("[numen_tacz] Mixin 已生效：拦截到第一个任务 tick（{}）",
                    task.getClass().getSimpleName());
        }
    }

    /** 反射检查 Mixin 是否真的把标记方法注入了目标类。 */
    public static boolean mixinInstalled() {
        try {
            AbstractCompanionTask.class.getDeclaredMethod(MARKER);
            return true;
        } catch (NoSuchMethodException | LinkageError missing) {
            return false;
        }
    }

    /** 方案 E 的自检：{@code FleeChain} 里有没有我们注入的标记方法。 */
    public static boolean fleeMixinInstalled() {
        try {
            FleeChain.class.getDeclaredMethod(FLEE_MARKER);
            return true;
        } catch (NoSuchMethodException | LinkageError | RuntimeException missing) {
            return false;
        }
    }

    /** 服务端防崩的自检：{@code Dispatcher} 里有没有我们注入的标记方法。 */
    public static boolean dispatcherGuardInstalled() {
        try {
            Dispatcher.class.getDeclaredMethod(DISPATCH_MARKER);
            return true;
        } catch (NoSuchMethodException | LinkageError | RuntimeException missing) {
            return false;
        }
    }

    /** 供日志/聊天栏展示的一句话。 */
    public static String describe() {
        if (mixinInstalled() && fleeMixinInstalled()) {
            return "Mixin 已注入（" + AbstractCompanionTask.class.getSimpleName() + "." + MARKER
                    + " + " + FleeChain.class.getSimpleName() + "." + FLEE_MARKER + " 都存在）"
                    + " ｜ API 结果防崩=" + (dispatcherGuardInstalled() ? "已注入" : "未注入（不致命）");
        }
        return "Mixin 未全部注入：任务=" + (mixinInstalled() ? "OK" : "失败")
                + "，Flee=" + (fleeMixinInstalled() ? "OK" : "失败")
                + "，API 结果防崩=" + (dispatcherGuardInstalled() ? "OK" : "未注入")
                + "（检查 numen_tacz.mixins.json 是否被 MANIFEST 的 MixinConfigs 加载）";
    }
}
