package com.carlos.numen_tacz.gun;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * 每个战斗任务实例的 {@link GunState} 存放处。
 *
 * <p>用弱键：任务对象被回收后条目自动消失，不会长期占着假人和目标的引用。
 * 只在服务器主线程访问，不做同步。
 */
public final class GunStates {
    private static final Map<Object, GunState> STATES = new WeakHashMap<>();

    private GunStates() {
    }

    public static GunState of(Object task) {
        return STATES.computeIfAbsent(task, ignored -> new GunState());
    }

    public static void drop(Object task) {
        STATES.remove(task);
    }
}
