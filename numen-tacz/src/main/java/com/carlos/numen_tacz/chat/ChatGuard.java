package com.carlos.numen_tacz.chat;

import com.carlos.numen_tacz.config.TaczConfig;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Q2（2026-11-29）：聊天栏硬闸口 —— <b>纯策略层</b>。
 *
 * <h2>为什么需要它</h2>
 * 光靠提示词约束「说话要短」不够：模型一旦输出 200 字战术分析，聊天栏已经刷完了。
 * 所以在**显示层**（numen 的 {@code ChatLines}）再加一道硬闸口：
 * <ul>
 *   <li><b>超长截断</b>：普通 ≤ {@code chat_guard_max_chars}（默认 40 字），
 *       战斗中（被 {@link ChatArming} 续期）≤ {@code chat_guard_combat_chars}（默认 12 字）；</li>
 *   <li><b>冷却静音</b>：同一同伴两条「叙述型」消息间隔 &lt; {@code chat_guard_cooldown_ms}
 *       （默认 5000ms）时，后一条直接丢弃；</li>
 *   <li><b>短句豁免</b>：≤ {@code chat_guard_min_pass_chars}（默认 10 字）的报点/应答
 *       永远放行，正常对话不会被误伤。</li>
 * </ul>
 *
 * <h2>为什么用「名字」而不是 UUID 做键</h2>
 * numen 的 {@code ChatLines.companion(name, text)} 只有名字、没有 UUID；
 * 为了在客户端 Mixin 里用同一个桶做冷却/战斗态，这里统一用<b>同伴名</b>做键
 * （numen 要求名字 3~16 位且唯一，实际不会冲突）。
 *
 * <h2>fail-open</h2>
 * 任何异常、任何未知状态都返回 {@link Action#PASS}：闸口出问题绝不能让聊天消失。
 * 本类**不引用任何 Minecraft / numen 类型**，因此可直接进离线自测。
 */
public final class ChatGuard {
    /** 判定结果。 */
    public enum Action {
        /** 原样显示。 */
        PASS,
        /** 截断后显示。 */
        TRUNCATE,
        /** 静音（这一次不显示）。 */
        MUTE
    }

    /**
     * 一条判定。
     *
     * @param action 动作
     * @param text   要显示的文字（TRUNCATE 时是截断后的文本；PASS/MUTE 时是原文）
     * @param reason 原因（日志/诊断用）
     */
    public record Decision(Action action, String text, String reason) {
    }

    /**
     * 一次判定的全部输入（把配置/时间抽出来，离线自测可以直接构造）。
     *
     * @param enabled      闸口总开关
     * @param maxChars     普通上限
     * @param combatChars  战斗态上限
     * @param cooldownMs   冷却（毫秒）
     * @param minPassChars 短句豁免字数
     */
    public record Policy(boolean enabled, int maxChars, int combatChars, long cooldownMs, int minPassChars) {
        /** 从配置读（生产路径）。 */
        public static Policy fromConfig() {
            return new Policy(TaczConfig.chatGuard(), TaczConfig.chatGuardMaxChars(),
                    TaczConfig.chatGuardCombatChars(), TaczConfig.chatGuardCooldownMs(),
                    TaczConfig.chatGuardMinPassChars());
        }
    }

    /** 战斗态有效期（毫秒）：服务端战斗中每 20t（1 秒）续期一次，留 2 秒余量。 */
    public static final long ARM_WINDOW_MS = 3000L;

    private static final Map<String, Long> ARMED_UNTIL = new HashMap<>();
    private static final Map<String, Long> LAST_LINE_AT = new HashMap<>();
    private static final Map<String, Stats> STATS = new HashMap<>();
    private static final ThreadLocal<Boolean> BYPASS = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** 每个同伴的闸口计数（给 {@code /taczt chat} 看）。 */
    public static final class Stats {
        private int passed;
        private int truncated;
        private int muted;
        private String last = "";

        public int passed() {
            return passed;
        }

        public int truncated() {
            return truncated;
        }

        public int muted() {
            return muted;
        }

        public String last() {
            return last;
        }
    }

    private ChatGuard() {
    }

    // ------------------------------------------------------------------ 战斗态

    /** 服务端调用：这个同伴从现在起 {@code windowMs} 内算"战斗中"。 */
    public static synchronized void arm(String key, long windowMs) {
        if (key == null || key.isEmpty()) {
            return;
        }
        ARMED_UNTIL.put(key, System.currentTimeMillis() + Math.max(500L, windowMs));
    }

    /** 战斗态是否仍然有效（每次都读真实时间，与游戏 tick 无关）。 */
    public static synchronized boolean armed(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        Long until = ARMED_UNTIL.get(key);
        if (until == null) {
            return false;
        }
        if (System.currentTimeMillis() > until) {
            ARMED_UNTIL.remove(key);
            return false;
        }
        return true;
    }

    /** 解除战斗态（脱战/死亡时调用；过期也会自动解除）。 */
    public static synchronized void disarm(String key) {
        if (key != null) {
            ARMED_UNTIL.remove(key);
        }
    }

    // ------------------------------------------------------------------ 判定

    /**
     * 判定一条聊天要不要显示（生产入口：读配置 + 真实时钟 + 战斗态）。
     *
     * @param key       同伴名（见类注释）
     * @param text      模型输出的正文
     * @param streaming 是否"流式增量"（流式只截断、不静音，否则聊天栏会闪）
     */
    public static synchronized Decision judge(String key, String text, boolean streaming) {
        try {
            return judge(Policy.fromConfig(), armed(key), key, text, streaming,
                    System.currentTimeMillis());
        } catch (RuntimeException broken) {
            // fail-open：闸口自身出问题绝不吞聊天
            return pass(key, "闸口异常(" + broken.getClass().getSimpleName() + ")");
        }
    }

    /**
     * 纯判定（自测/复现都走这条）：不含任何全局读时钟、不读配置。
     *
     * @param policy    当次策略
     * @param combat    是否战斗态（生产路径由 {@link #armed} 决定）
     * @param nowMs     当前毫秒（自测可注入固定值）
     */
    public static synchronized Decision judge(Policy policy, boolean combat, String key,
                                              String text, boolean streaming, long nowMs) {
        try {
            if (text == null || text.isBlank()) {
                return pass(key, "空文本");
            }
            if (policy == null || !policy.enabled()) {
                return pass(key, "闸口关闭");
            }
            String flat = text.strip();
            int max = combat ? Math.min(policy.maxChars(), policy.combatChars()) : policy.maxChars();
            if (flat.length() > max) {
                String cut = truncate(flat, max);
                Stats stats = stats(key);
                stats.truncated++;
                stats.last = "截断 " + flat.length() + "→" + cut.length() + " 字"
                        + (combat ? "（战斗态）" : "");
                return new Decision(Action.TRUNCATE, cut, stats.last);
            }
            if (streaming) {
                return pass(key, "流式增量放行");
            }
            if (flat.length() <= policy.minPassChars()) {
                return pass(key, "短句放行");
            }
            Long lastAt = LAST_LINE_AT.get(key);
            if (lastAt != null && nowMs - lastAt < policy.cooldownMs()) {
                long left = policy.cooldownMs() - (nowMs - lastAt);
                Stats stats = stats(key);
                stats.muted++;
                stats.last = String.format(Locale.ROOT, "冷却静音（还剩 %.1fs，%d 字）",
                        left / 1000.0D, flat.length());
                return new Decision(Action.MUTE, flat, stats.last);
            }
            LAST_LINE_AT.put(key, nowMs);
            return pass(key, "放行");
        } catch (RuntimeException broken) {
            return pass(key, "闸口异常(" + broken.getClass().getSimpleName() + ")");
        }
    }

    /** 兼容两参调用。 */
    public static Decision judge(String key, String text) {
        return judge(key, text, false);
    }

    private static Decision pass(String key, String why) {
        stats(key).passed++;
        return new Decision(Action.PASS, null, why);
    }

    private static Stats stats(String key) {
        return STATS.computeIfAbsent(key == null ? "" : key, ignored -> new Stats());
    }

    /** 截断到 {@code max} 个字符（不切开代理对）。 */
    public static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        int end = Math.min(text.length(), Math.max(1, max));
        if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, Math.max(1, end)) + "…";
    }

    // ------------------------------------------------------------------ 重入保护（给 Mixin 用）

    /** 当前线程是否在"闸口放行"重发路径里（截断后重新显示，避免二次判定）。 */
    public static boolean bypassing() {
        return Boolean.TRUE.equals(BYPASS.get());
    }

    /** 在 bypass 状态下执行一次重发（截断文本二次显示）。 */
    public static void withBypass(Runnable action) {
        boolean before = bypassing();
        BYPASS.set(Boolean.TRUE);
        try {
            action.run();
        } finally {
            BYPASS.set(before);
        }
    }

    // ------------------------------------------------------------------ 诊断

    /** 一行诊断（{@code /taczt chat}）。 */
    public static synchronized String describe(String key) {
        StringBuilder out = new StringBuilder(160);
        out.append("聊天闸口=").append(TaczConfig.chatGuard() ? "开" : "关")
                .append("（≤").append(TaczConfig.chatGuardMaxChars()).append(" 字，战斗 ≤")
                .append(TaczConfig.chatGuardCombatChars()).append(" 字，冷却 ")
                .append(TaczConfig.chatGuardCooldownMs()).append("ms，短句 ≤")
                .append(TaczConfig.chatGuardMinPassChars()).append(" 字豁免）");
        if (key != null && !key.isEmpty()) {
            out.append(" ｜ ").append(armed(key) ? "战斗态" : "非战斗态");
            Stats stats = STATS.get(key);
            if (stats != null) {
                out.append(" ｜ 放行 ").append(stats.passed)
                        .append(" / 截断 ").append(stats.truncated)
                        .append(" / 静音 ").append(stats.muted);
                if (!stats.last.isEmpty()) {
                    out.append(" ｜ 最近=").append(stats.last);
                }
            }
        }
        return out.toString();
    }

    /** 清空统计/冷却（{@code /taczt chat reset}）；key 为 null 时全清。 */
    public static synchronized void reset(String key) {
        if (key == null) {
            STATS.clear();
            LAST_LINE_AT.clear();
            ARMED_UNTIL.clear();
            return;
        }
        STATS.remove(key);
        LAST_LINE_AT.remove(key);
        ARMED_UNTIL.remove(key);
    }
}
