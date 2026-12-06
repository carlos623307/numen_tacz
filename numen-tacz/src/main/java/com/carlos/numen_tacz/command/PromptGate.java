package com.carlos.numen_tacz.command;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Q2（2026-11-29 止血）：战况简报的<b>推送闸口</b>。
 *
 * <h2>为什么需要它</h2>
 * 内测里一场 60 秒 PVP 唤醒模型 40~60 次，根因不是模型"话多"，而是
 * {@code PromptRelay} 每 3 秒 / 每 2 秒就用 {@code urgent=true} 单独开一轮。
 * 一次完整回合要带 system prompt + 全量历史 + tools，于是 token 和聊天栏一起爆炸。
 *
 * <h2>三层限流</h2>
 * <ol>
 *   <li><b>去重</b>：快照没有任何有意义的变化 → 不推（{@link #assess}）；</li>
 *   <li><b>分级</b>：只有「目标换了 / 弹尽 / 强制纠正」才算急件，其余都是静默件；</li>
 *   <li><b>预算</b>：60 秒滑动窗口里急件 ≤ N、静默件 ≤ M，超出的丢弃并记原因。</li>
 * </ol>
 *
 * <p>本类**刻意不引用任何 Minecraft / numen 类型**：它只吃 {@link Snapshot} 这种纯数据，
 * 因此可以直接放进 {@code _selftest/BriefSelfTest} 做离线回归（和 {@code PromptRelay.assemble} 一样）。
 */
public final class PromptGate {
    /** 推送级别。 */
    public enum Urgency {
        /** 不推。 */
        NONE,
        /** 静默注入：进队列，但不叫醒模型，等下一次自然轮带走。 */
        QUIET,
        /** 急件：立刻叫醒模型（一次完整 LLM 回合）。 */
        URGENT
    }

    /** 预算窗口（tick）：60 秒。 */
    public static final int BUDGET_WINDOW_TICKS = 1200;

    /**
     * 一帧战况（只放"变了会影响决策"的字段）。
     *
     * @param target      主目标描述（例如 {@code "9:companion"} / {@code "7:player"}；无目标为空串）
     * @param targetCount 候选数量
     * @param gunId       主手枪 id
     * @param magazine    弹匣
     * @param reserve     备弹
     * @param los         主目标视线是否通畅
     * @param hpBand      血量分档 0..4（0 = 濒死，4 = 满）
     * @param round       持续交战轮次
     * @param fighting    反射/会话是否正在打
     */
    public record Snapshot(String target, int targetCount, String gunId, int magazine, int reserve,
                           boolean los, int hpBand, int round, boolean fighting) {
        public static final Snapshot EMPTY =
                new Snapshot("", 0, "", 0, 0, false, 4, 0, false);

        public boolean dry() {
            // 空手不算“打空”：换枪/收枪不该触发急件
            return gunId != null && !gunId.isEmpty() && magazine <= 0 && reserve <= 0;
        }

        public boolean hasTarget() {
            return target != null && !target.isEmpty();
        }
    }

    /**
     * 一次判定结果。
     *
     * @param urgency 推不推 / 用哪种级别推
     * @param reason  给人看的原因（日志 / {@code /taczt prompt status}）
     */
    public record Verdict(Urgency urgency, String reason) {
        public static Verdict none(String why) {
            return new Verdict(Urgency.NONE, why);
        }

        public boolean send() {
            return urgency != Urgency.NONE;
        }

        public boolean urgent() {
            return urgency == Urgency.URGENT;
        }
    }

    private PromptGate() {
    }

    /**
     * 判断这一帧要不要推、用什么级别推。
     *
     * @param now               当前快照
     * @param last              上次已推送的快照（null = 本场还没推过）
     * @param sinceLastAutoTick 距上次自动推送多少 tick（没推过传 {@link Long#MAX_VALUE}）
     * @param minGapTicks       静默件最小间隔（默认 300t = 15 秒）
     * @param urgentCap         急件预算（0 = 不允许自动急件）
     * @param forceUrgent       调用方明确要求急件（例如 order_enforced / 第一次挨枪）
     * @param stateUrgent       配置 {@code prompt_state_urgent=true}：退回旧行为，全部急件
     * @return 判定结果；{@code NONE} 表示这一帧丢弃
     */
    public static Verdict assess(Snapshot now, Snapshot last, long sinceLastAutoTick, long minGapTicks,
                                 int urgentCap, boolean forceUrgent, boolean stateUrgent) {
        if (now == null) {
            return Verdict.none("没有快照");
        }
        if (last != null && now.equals(last)) {
            return Verdict.none("状态没变，不推");
        }
        String change = describeChange(last, now);
        String why = change == null ? "首次快照" : change;

        Urgency wanted = Urgency.QUIET;
        if (stateUrgent || forceUrgent || urgentCap > 0 && isUrgentChange(last, now)) {
            wanted = Urgency.URGENT;
        }

        long gap = Math.max(1L, minGapTicks);
        // 急件也不能抖：目标在 A/B 之间来回切换时，至少隔 1/3 个静默间隔再叫醒。
        long urgentGap = Math.max(100L, gap / 3L);
        boolean degraded = false;
        if (wanted == Urgency.URGENT && sinceLastAutoTick < urgentGap) {
            // 急件还在冷却 → 降级成静默件（能进队列，但不烧一轮）
            wanted = Urgency.QUIET;
            degraded = true;
            why = why + "（急件冷却，降级静默）";
        }
        if (wanted == Urgency.QUIET && !degraded && sinceLastAutoTick < gap) {
            return Verdict.none(why + "（静默间隔未到，还剩 "
                    + Math.max(0L, gap - sinceLastAutoTick) + "t）");
        }
        // 降级件不占"叫醒"预算，但也不能同一 tick 连推：留 20t 下限
        if (degraded && sinceLastAutoTick < 20L) {
            return Verdict.none(why + "（同 tick 防抖）");
        }
        return new Verdict(wanted, why);
    }

    /** 哪些变化值得单独叫醒一次模型。 */
    public static boolean isUrgentChange(Snapshot last, Snapshot now) {
        if (last == null) {
            // 本场第一次看到目标 → 该让模型知道"打起来了"
            return now.hasTarget();
        }
        String before = last.target() == null ? "" : last.target();
        String after = now.target() == null ? "" : now.target();
        if (!before.equals(after) && !after.isEmpty()) {
            return true;
        }
        // 弹匣 + 备弹都空了：换枪/换位/撤，都属于模型该做的决定
        return now.dry() && !last.dry();
    }

    /** 人话版变化描述（给日志用）；没有变化返回 null。 */
    public static String describeChange(Snapshot last, Snapshot now) {
        if (now == null) {
            return null;
        }
        if (last == null) {
            return now.hasTarget() ? "接战（目标 " + now.target() + "）" : "进入战斗状态";
        }
        StringBuilder out = new StringBuilder();
        String before = safe(last.target());
        String after = safe(now.target());
        if (!before.equals(after)) {
            out.append("目标 ").append(before.isEmpty() ? "无" : before)
                    .append("→").append(after.isEmpty() ? "无" : after);
        }
        if (now.dry() && !last.dry()) {
            append(out, "弹匣+备弹打空");
        }
        if (now.magazine() > 0 && last.magazine() <= 0) {
            append(out, "换弹完成（" + now.magazine() + "）");
        }
        if (now.los() != last.los()) {
            append(out, now.los() ? "视线恢复" : "视线被挡");
        }
        if (now.hpBand() != last.hpBand()) {
            append(out, "血量 " + last.hpBand() + "/4→" + now.hpBand() + "/4");
        }
        if (now.round() != last.round()) {
            append(out, "轮次 " + last.round() + "→" + now.round());
        }
        if (!safe(now.gunId()).equals(safe(last.gunId()))) {
            append(out, "换枪 " + (safe(last.gunId()).isEmpty() ? "空手" : last.gunId())
                    + "→" + (safe(now.gunId()).isEmpty() ? "空手" : now.gunId()));
        }
        return out.length() == 0 ? null : out.toString();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static void append(StringBuilder out, String part) {
        if (out.length() > 0) {
            out.append("，");
        }
        out.append(part);
    }

    /**
     * 60 秒滑动窗口预算（每个同伴一份）。
     *
     * <p>只记 tick，不记真实时间：服务端 tick 是唯一稳定时钟；暂停/回滚造成的轻微偏差
     * 对"限流"这个用途无影响。
     */
    public static final class Budget {
        private final Deque<Long> urgentAt = new ArrayDeque<>();
        private final Deque<Long> quietAt = new ArrayDeque<>();
        private final int urgentCap;
        private final int quietCap;
        private int droppedUrgent;
        private int droppedQuiet;
        private String lastDrop = "";

        public Budget(int urgentCap, int quietCap) {
            this.urgentCap = Math.max(0, urgentCap);
            this.quietCap = Math.max(0, quietCap);
        }

        /** 过期的记录先扔掉，再判断这次能不能推。 */
        public boolean take(Urgency urgency, long nowTick) {
            prune(nowTick);
            if (urgency == Urgency.URGENT) {
                if (urgentCap <= 0) {
                    noteDrop(urgency, "急件预算=0（只允许手动）");
                    return false;
                }
                if (urgentAt.size() >= urgentCap) {
                    noteDrop(urgency, "急件预算已满 " + urgentCap + "/60s");
                    return false;
                }
                urgentAt.addLast(nowTick);
                return true;
            }
            if (urgency == Urgency.QUIET) {
                if (quietAt.size() >= quietCap) {
                    noteDrop(urgency, "静默预算已满 " + quietCap + "/60s");
                    return false;
                }
                quietAt.addLast(nowTick);
                return true;
            }
            return false;
        }

        /** 手动推送记账：不占自动预算，但重置窗口统计以便观察。 */
        public void noteManual(long nowTick) {
            prune(nowTick);
        }

        private void prune(long nowTick) {
            long floor = nowTick - BUDGET_WINDOW_TICKS;
            while (!urgentAt.isEmpty() && urgentAt.peekFirst() < floor) {
                urgentAt.removeFirst();
            }
            while (!quietAt.isEmpty() && quietAt.peekFirst() < floor) {
                quietAt.removeFirst();
            }
        }

        private void noteDrop(Urgency urgency, String why) {
            lastDrop = why;
            if (urgency == Urgency.URGENT) {
                droppedUrgent++;
            } else {
                droppedQuiet++;
            }
        }

        public int pushedUrgent() {
            return urgentAt.size();
        }

        public int pushedQuiet() {
            return quietAt.size();
        }

        public int dropped() {
            return droppedUrgent + droppedQuiet;
        }

        public String lastDrop() {
            return lastDrop;
        }

        /** 一行诊断：{@code 急 1/2 · 静 3/4 · 丢 2（静默预算已满）}。 */
        public String describe() {
            StringBuilder out = new StringBuilder(64);
            out.append("急 ").append(urgentAt.size()).append('/').append(urgentCap)
                    .append(" · 静 ").append(quietAt.size()).append('/').append(quietCap);
            if (dropped() > 0) {
                out.append(" · 丢 ").append(dropped());
                if (!lastDrop.isEmpty()) {
                    out.append("（").append(lastDrop).append("）");
                }
            }
            return out.toString();
        }
    }
}
