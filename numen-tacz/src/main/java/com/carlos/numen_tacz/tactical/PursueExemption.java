package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.TaskRecord;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 战术追击期间的「生存本能临时豁免」（2026-11-22 任务③）。
 *
 * <h2>问题</h2>
 * numen 的反射优先级是 Flee(25) → PvpSurvival(26) → …，而 {@code tacz.move.pursue}
 * 只是模型的前台任务。目标一出视野，{@link com.carlos.numen_tacz.combat.FleeGuard}
 * 的旧判断会先看「有效血量 ≤ 8」→ 直接放行逃跑，于是她追到一半突然掉头跑掉，
 * 最后已知位置（LKP）永远到不了。
 *
 * <h2>做法</h2>
 * 追击任务启动时在本表登记一个**带硬上限的临时豁免**；追击结束/被替换/死亡时释放。
 * 判定是否生效时**不只看时间戳**，还要求：
 * <ul>
 *   <li>这具身体当前的前台任务仍是一个 {@code tacz.move.pursue}，且是 LKP（坐标）模式；</li>
 *   <li>她还活着；</li>
 *   <li>配置 {@code pursue_flee_exempt} 开着。</li>
 * </ul>
 * 这样即使 numen 的 {@code dropNoResult}（死亡）跳过了 {@code cleanup}，
 * 豁免也会随着任务记录一起消失，**不可能永久残留**。
 *
 * <p>只屏蔽「逃跑类」判定（FleeChain / PvpSurvival）；战斗反射仍然可以抢占她去闪避/还击 ——
 * 用户 2026-11-22 拍板：追击可以被打断去打架，但不能被吓得掉头。
 */
public final class PursueExemption {
    /** 硬上限：5 分钟。真正的结束条件仍是「任务记录消失」，这里只是防泄漏。 */
    private static final long MAX_TICKS = 6000L;
    /** 同一具身体 5 秒内最多一条“压制了逃跑”的日志，避免持续被追时刷屏。 */
    private static final int LOG_GAP_TICKS = 100;

    /** body UUID → 豁免截止 tick。 */
    private static final Map<UUID, Long> UNTIL = new HashMap<>();
    /** body UUID → 给日志/诊断看的原因。 */
    private static final Map<UUID, String> WHY = new HashMap<>();
    private static final Map<UUID, Long> LAST_LOG = new HashMap<>();

    private PursueExemption() {
    }

    /** 追击（LKP）启动时登记。 */
    public static void grant(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        long now = companion.level().getGameTime();
        UNTIL.put(companion.getUUID(), now + MAX_TICKS);
        WHY.put(companion.getUUID(), "追击最后已知位置");
    }

    /** 追击结束 / 被替换 / 死亡时释放。幂等。 */
    public static void release(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        Long until = UNTIL.remove(companion.getUUID());
        WHY.remove(companion.getUUID());
        if (until != null) {
            NumenTacz.LOG.info("[numen_tacz] 追击豁免结束：{}（追到点/任务结束，逃跑本能恢复判定）",
                    companion.getName().getString());
        }
    }

    /** 死亡/移除后的彻底清理（连日志表一起）。 */
    public static void forget(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        UNTIL.remove(companion.getUUID());
        WHY.remove(companion.getUUID());
        LAST_LOG.remove(companion.getUUID());
    }

    /**
     * 现在是否处在「追击 LKP 的临时豁免」中（**不看配置开关**）。
     *
     * <p>三重校验（时间 + 活着的 LKP 追击任务 + 活着），任何一项不满足都返回 false。
     * 具体让哪个本能让位由 {@link #blocksFlee} / {@link #blocksRetreat} 决定，
     * 两个配置键互不连坐。
     */
    public static boolean active(NumenPlayer companion) {
        if (companion == null || !companion.isAlive()) {
            return false;
        }
        Long until = UNTIL.get(companion.getUUID());
        if (until == null) {
            return false;
        }
        long now = companion.level().getGameTime();
        if (now > until) {
            UNTIL.remove(companion.getUUID());
            WHY.remove(companion.getUUID());
            return false;
        }
        return liveLkpPursue(companion);
    }

    /** 是否屏蔽 FleeChain（配置 {@code pursue_flee_exempt}）。 */
    public static boolean blocksFlee(NumenPlayer companion) {
        return TaczConfig.pursueFleeExempt() && active(companion);
    }

    /** 是否屏蔽 PvpSurvival 低血撤退（配置 {@code pursue_exempt_retreat}）。 */
    public static boolean blocksRetreat(NumenPlayer companion) {
        return TaczConfig.pursueExemptRetreat() && active(companion);
    }

    /** 这具身体现在是不是真的在跑一个 LKP 追击任务（防残留豁免的核心）。 */
    private static boolean liveLkpPursue(NumenPlayer companion) {
        try {
            TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
            return current instanceof TacticalTaskRecords.Pursue pursue && pursue.point != null;
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    /** 给 {@code /taczt guard} / {@code /taczt pursue} 看的一句话。 */
    public static String describe(NumenPlayer companion) {
        if (companion == null) {
            return "无";
        }
        if (!TaczConfig.pursueFleeExempt() && !TaczConfig.pursueExemptRetreat()) {
            return "关（pursue_flee_exempt 与 pursue_exempt_retreat 都是 false）";
        }
        Long until = UNTIL.get(companion.getUUID());
        if (until == null) {
            return "未授予";
        }
        long left = until - companion.level().getGameTime();
        if (left <= 0L) {
            return "已过期";
        }
        if (!liveLkpPursue(companion)) {
            return "已失效（当前没有 LKP 追击任务）";
        }
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        String point = "";
        if (current instanceof TacticalTaskRecords.Pursue pursue && pursue.point != null) {
            point = "，" + pursue.point.getX() + "," + pursue.point.getY() + "," + pursue.point.getZ();
        }
        return "生效中（" + WHY.getOrDefault(companion.getUUID(), "追击") + point
                + "；Flee=" + (TaczConfig.pursueFleeExempt() ? "屏蔽" : "放行")
                + "，撤退=" + (TaczConfig.pursueExemptRetreat() ? "屏蔽" : "放行") + "）";
    }

    /**
     * 记一条「本来要逃，但被追击豁免压住了」的日志（100 tick 节流）。
     *
     * <p>由 {@link com.carlos.numen_tacz.combat.FleeGuard} 调用 —— 这是验收
     * 「FleeChain 真的被屏蔽了」的唯一日志锚点。
     */
    public static void noteSuppressed(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        long now = companion.level().getGameTime();
        Long last = LAST_LOG.get(companion.getUUID());
        if (last != null && now - last < LOG_GAP_TICKS) {
            return;
        }
        LAST_LOG.put(companion.getUUID(), now);
        NumenTacz.LOG.info("[numen_tacz] 逃跑判定被追击豁免压制：{} 正在追最后已知位置 → 不逃",
                companion.getName().getString());
    }
}
