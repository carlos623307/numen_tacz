package com.carlos.numen_tacz.command;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.chat.ChatArming;
import com.carlos.numen_tacz.combat.BattleOrder;
import com.carlos.numen_tacz.combat.CombatReflex;
import com.carlos.numen_tacz.combat.CombatSession;
import com.carlos.numen_tacz.combat.PvpMemory;
import com.carlos.numen_tacz.combat.PvpPolicy;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunHand;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.dwinovo.numen.agent.inbox.EventQueue;
import com.dwinovo.numen.api.NumenPlugins;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.event.NumenEvents;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

/**
 * 把「当前局势」推给大模型（{@code <targets>} / {@code <gun>} / {@code <vitals>} / {@code <combat>}）。
 *
 * <h2>投递档：urgent vs quiet（2026-11-29 Q2 止血）</h2>
 * numen 的 {@code EventQueue.push} 会按事件类型决定这一条要不要叫醒模型：
 * <pre>
 * effective = delivery.wakes() &amp;&amp; (alwaysUrgent || asSent)
 * </pre>
 * 未注册的 {@code tacz_state} 是 {@code STEER / alwaysUrgent=false}，所以
 * <b>只有显式 urgent=true 才会立刻开一轮 LLM 回合</b>。内测里 60 秒 40~60 轮，就是
 * 每个 3 秒快照都带了 urgent=true。
 *
 * <p>现在默认 <b>静默注入（urgent=false）</b>：事件照常进队列，由模型下一次自然轮
 * （主人说话 / 任务结束 / 攒够条数）带走；只有「目标换了、弹尽、硬纠正」这类
 * 真正需要模型决策的时刻才 urgent，并且受 {@link PromptGate.Budget} 限流。
 *
 * <h2>只读边界</h2>
 * 本类**不修改任何战斗逻辑**：只读 {@link CombatReflex#isActive}/{@link CombatReflex#describeState}、
 * {@link CombatSession#describe}、{@link PvpMemory#nearestThreat}、{@link GunHand#preferred}
 * 与 {@link NumenPlugins#bodyStateFragments}。
 */
public final class PromptRelay {
    /** 事件类型名：模型看到 {@code <event kind="tacz_state">}。 */
    public static final String EVENT_KIND = "tacz_state";
    /** 手动推送的触发名。 */
    public static final String TRIGGER_MANUAL = "manual";
    /** 反射结束后自动推送的触发名。 */
    public static final String TRIGGER_REFLEX_END = "reflex_end";
    /** 宏观战斗指令被违反时强制推送的触发名。 */
    public static final String TRIGGER_ORDER_ENFORCED = "order_enforced";
    /** 受枪伤时推送（让模型在挨第一枪的那一轮就能下令 fire_at/pursue）。 */
    public static final String TRIGGER_GUN_HURT = "gun_hurt";
    /** 状态变化驱动的静默快照（替代原来的每 3 秒固定快照）。 */
    public static final String TRIGGER_STATE = "state_change";
    /** 旧触发名（兼容：2026-11-21 的定期快照，现已被 {@link #TRIGGER_STATE} 取代）。 */
    public static final String TRIGGER_COMBAT_TICK = "combat_tick";

    /** 没有宏观指令时的收尾提示。 */
    public static final String DIRECTIVE_DEFAULT =
            "反射已经结束、方向盘回到你手里：按上面的 <targets>/<gun> 决定下一步"
                    + "（继续 fire_at/engage、reload、strafe 或 retreat）；不要重复反射刚做过的动作。"
                    + "不要用聊天文字复述战况：最多一句 10 字以内的报点，能不写就不写。";
    /** 有宏观指令（pvp always / 持续交战）时的强制提示。 */
    public static final String DIRECTIVE_ORDER =
            "战斗指令生效（must_engage=true）：这一轮的第一个工具调用必须是战斗动作。"
                    + "有 <battle_order target_id> → 直接 tacz.gun.fire_at(target_id, {shots=0})"
                    + "（弹匣空则先 tacz.gun.reload()；不在射程/没视线则 tacz.move.pursue(target_id)）。"
                    + "只剩 <battle_order lkp=\"x,y,z\">（目标刚脱视野，10 秒内见过）→ "
                    + "tacz.move.pursue({x=…,y=…,z=…}, {range=4}) 去最后已知位置，到了再重新扫描。"
                    + "不许先 scan/status/聊天/横移，也不许换成 <targets> 里的别的目标。"
                    + "目标暂时失去视野只能 pursue 或走位，严禁转去干活、离开战场、stop_engage 或换目标。"
                    + "只有主人叫停、权限 DENIED、目标死亡且脱战、或 HP 低于撤退线才能结束这场战斗。"
                    + "本轮不要输出战术分析或战况复述：工具调用就是回答；非说不可时 ≤10 字。";

    /** 自动检查间隔（tick）：只看反射是否结束，不需要每 tick 扫。 */
    private static final int SCAN_EVERY_TICKS = 5;
    /** 状态采样间隔（tick）：20t = 1 秒，采样本身只读几个数字。 */
    private static final int SAMPLE_EVERY_TICKS = 20;
    /** bodyState 片段的上限；超出截断，避免把上下文撑爆。 */
    private static final int MAX_FRAGMENTS_CHARS = 1500;
    /** 受枪伤推送的兜底间隔：同一枪手 10 秒内只推一次。 */
    private static final int HURT_PUSH_GAP_TICKS = 200;

    /** 上一次扫描时反射是否在驱动这具身体（用来检测 true → false）。 */
    private static final Map<UUID, Boolean> REFLEX_WAS = new HashMap<>();
    /** 上次成功推送的 gameTime。 */
    private static final Map<UUID, Long> LAST_SENT_AT = new HashMap<>();
    /** 上次成功推送的摘要（trigger + 字符数 + 是否有目标）。 */
    private static final Map<UUID, String> LAST_SENT = new HashMap<>();
    /** 上次没发出去的原因（节流/没目标/预算/PVP off…）。 */
    private static final Map<UUID, String> LAST_SKIP = new HashMap<>();
    /** 上次推送时的快照（去重 + 变化描述）。 */
    private static final Map<UUID, PromptGate.Snapshot> LAST_SNAPSHOT = new HashMap<>();
    /** 每具身体一份 60 秒预算。 */
    private static final Map<UUID, PromptGate.Budget> BUDGETS = new HashMap<>();
    /** 受枪伤推送的节流：按「枪手 + 时间」判断是不是同一场交火。 */
    private static final Map<UUID, Long> LAST_HURT_PUSH = new HashMap<>();
    private static final Map<UUID, Integer> LAST_GUNNER = new HashMap<>();

    private static int scanClock;

    private PromptRelay() {
    }

    /** 由 {@link NumenTacz} 在 TACZ 在场时调用。 */
    public static void install() {
        MinecraftForge.EVENT_BUS.addListener(PromptRelay::onServerTick);
    }

    /** 一次推送的结果，给命令层做聊天栏回报。 */
    public record Sent(boolean ok, String xml, int chars, boolean hasTargets, String note) {
        public Sent(boolean ok, String xml, int chars, boolean hasTargets) {
            this(ok, xml, chars, hasTargets, ok ? "已送达" : "推送失败");
        }
    }

    // ------------------------------------------------------------------ 触发

    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        scanClock++;
        MinecraftServer server = event.getServer();
        if (server == null) {
            return;
        }
        boolean sample = scanClock % SAMPLE_EVERY_TICKS == 0;
        boolean scan = scanClock % SCAN_EVERY_TICKS == 0;
        if (!sample && !scan) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!(player instanceof NumenPlayer companion)) {
                continue;
            }
            // Q2-c：战斗中给客户端聊天闸口续期（单机/局域网同 JVM 生效，专用服务器 fail-open）
            if (sample) {
                try {
                    ChatArming.tick(companion);
                } catch (RuntimeException | LinkageError ignored) {
                    // 聊天闸口续期失败绝不影响 tick
                }
            }
            if (!TaczConfig.promptAutoSend() || !scan) {
                continue;
            }
            boolean active;
            try {
                active = CombatReflex.isActive(companion);
            } catch (RuntimeException | LinkageError broken) {
                continue; // TACZ/反射不可用时静默跳过，绝不影响 tick 循环
            }
            boolean was = REFLEX_WAS.getOrDefault(companion.getUUID(), false);
            REFLEX_WAS.put(companion.getUUID(), active);
            // 只认 true → false：反射刚把方向盘交回模型，正是它该重新决策的时刻
            if (was && !active) {
                autoSend(companion);
            }
        }
        if (sample) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player instanceof NumenPlayer companion && TaczConfig.promptAutoSend()) {
                    statePush(companion);
                }
            }
        }
    }

    /**
     * 状态变化驱动的静默快照（Q2 核心）：替代原来「每 60 tick 必推一次」的定时器。
     *
     * <p>只有 {@link PromptGate#assess} 认为「变了」且预算允许时才真正投递；
     * 稳态交战时通常 15~30 秒才一帧，而且默认不叫醒模型。
     */
    private static void statePush(NumenPlayer companion) {
        try {
            if (!BattleOrder.mustEngage(companion)) {
                return;
            }
            boolean fighting = CombatReflex.isActive(companion) || CombatSession.active(companion);
            if (!fighting) {
                return;
            }
            PromptGate.Snapshot snapshot = snapshot(companion);
            UUID id = companion.getUUID();
            long now = gameTime(companion);
            Long lastAt = LAST_SENT_AT.get(id);
            long since = lastAt == null ? Long.MAX_VALUE : now - lastAt;
            PromptGate.Verdict verdict = PromptGate.assess(
                    snapshot, LAST_SNAPSHOT.get(id), since,
                    TaczConfig.promptStateGapTicks(), TaczConfig.promptUrgentBudget(),
                    false, TaczConfig.promptStateUrgent());
            if (!verdict.send()) {
                skip(companion, verdict.reason());
                return;
            }
            PromptGate.Budget budget = budget(companion);
            if (!budget.take(verdict.urgency(), now)) {
                skip(companion, budget.lastDrop());
                return;
            }
            Sent sent = push(companion, TRIGGER_STATE, verdict.urgent());
            if (sent.ok()) {
                LAST_SNAPSHOT.put(id, snapshot);
            }
            NumenTacz.LOG.info("[numen_tacz] 战况快照：{} {}（{}）— {} 字符，预算 {}",
                    companion.getName().getString(),
                    verdict.urgent() ? "URGENT" : "QUIET",
                    verdict.reason(), sent.chars(), budget.describe());
        } catch (RuntimeException | LinkageError broken) {
            LAST_SKIP.put(companion.getUUID(), "状态采样失败：" + broken.getClass().getSimpleName());
        }
    }

    /** 反射结束后的自动推送：受开关 / PVP / 节流 / 有目标四道门槛约束。 */
    private static void autoSend(NumenPlayer companion) {
        if (companion == null || !companion.isAlive()) {
            skip(companion, "她已死亡");
            return;
        }
        if (TaczConfig.pvpEngage() == PvpPolicy.OFF) {
            skip(companion, "PVP 策略为 off");
            return;
        }
        long now = gameTime(companion);
        Long last = LAST_SENT_AT.get(companion.getUUID());
        long gap = TaczConfig.promptAutoSendTicks();
        if (last != null && now - last < gap) {
            skip(companion, "节流中（还剩 " + (gap - (now - last)) + " tick）");
            return;
        }
        PromptGate.Snapshot snapshot = snapshot(companion);
        PromptGate.Snapshot previous = LAST_SNAPSHOT.get(companion.getUUID());
        if (previous != null && previous.equals(snapshot)) {
            skip(companion, "反射结束但状态没变（不重复推）");
            return;
        }
        if (!snapshot.hasTarget()) {
            skip(companion, "没有可打的目标");
            return;
        }
        PromptGate.Budget budget = budget(companion);
        if (!budget.take(PromptGate.Urgency.QUIET, now)) {
            skip(companion, budget.lastDrop());
            return;
        }
        Sent sent = push(companion, TRIGGER_REFLEX_END, false);
        if (sent.ok()) {
            LAST_SNAPSHOT.put(companion.getUUID(), snapshot);
        }
    }

    // ------------------------------------------------------------------ 受枪伤推送

    /**
     * 她刚吃到枪伤：第一次挨枪（或换了枪手）时告诉模型，同一枪手 10 秒内不再重复。
     *
     * <p>反杀本身由反射负责；这里只解决「模型整场收不到一次新目标 id」。
     */
    public static void onGunHurt(NumenPlayer companion) {
        if (companion == null || !TaczConfig.promptAutoSend()) {
            return;
        }
        try {
            if (!BattleOrder.mustEngage(companion)) {
                return;
            }
            UUID id = companion.getUUID();
            long now = gameTime(companion);
            int gunner = -1;
            if (companion.getLastHurtByMob() instanceof Player attacker) {
                gunner = attacker.getId();
            }
            Long last = LAST_HURT_PUSH.get(id);
            Integer lastGunner = LAST_GUNNER.get(id);
            boolean sameGunner = lastGunner != null && lastGunner == gunner;
            boolean first = last == null || !sameGunner;
            if (last != null && now - last < HURT_PUSH_GAP_TICKS) {
                return; // TACZ 连发最多 10 秒一次
            }
            PromptGate.Urgency urgency = first && TaczConfig.promptUrgentBudget() > 0
                    ? PromptGate.Urgency.URGENT : PromptGate.Urgency.QUIET;
            PromptGate.Budget budget = budget(companion);
            if (!budget.take(urgency, now)) {
                skip(companion, budget.lastDrop());
                return;
            }
            LAST_HURT_PUSH.put(id, now);
            LAST_GUNNER.put(id, gunner);
            Sent sent = push(companion, TRIGGER_GUN_HURT, urgency == PromptGate.Urgency.URGENT);
            NumenTacz.LOG.info("[numen_tacz] 受枪伤简报：{} {}（{} 字符，目标={}）",
                    companion.getName().getString(),
                    urgency == PromptGate.Urgency.URGENT ? "URGENT（本场首次挨枪）" : "QUIET",
                    sent.chars(), sent.hasTargets() ? "有" : "无");
        } catch (RuntimeException | LinkageError broken) {
            NumenTacz.LOG.warn("[numen_tacz] 受枪伤简报失败：{}", broken.toString());
        }
    }

    // ------------------------------------------------------------------ 手动 / 强制推送

    /**
     * {@code /taczt prompt send}：立刻把当前局势推给大模型。
     *
     * <p>手动推送不受自动预算与节流限制（这是用户显式要求）；仍会记时间与快照，
     * 避免紧接着的自动推送重复刷一轮。
     */
    public static Sent sendNow(NumenPlayer companion, String trigger) {
        Sent sent = push(companion, trigger, true);
        if (sent.ok()) {
            LAST_SNAPSHOT.put(companion.getUUID(), snapshot(companion));
        }
        return sent;
    }

    /**
     * {@code BattleOrder} 的强制纠正：急件，但**受急件预算约束**。
     *
     * <p>它已经被 {@code stopActive} 叫停过任务，所以即使推送被预算丢掉，
     * 模型下一次自然轮也能看到；这里不再无限叫醒。
     */
    public static Sent enforcePush(NumenPlayer companion, String trigger) {
        long now = gameTime(companion);
        PromptGate.Budget budget = budget(companion);
        if (!budget.take(PromptGate.Urgency.URGENT, now)) {
            skip(companion, budget.lastDrop());
            return new Sent(false, "", 0, false, "急件预算已满：" + budget.lastDrop());
        }
        Sent sent = push(companion, trigger, true);
        if (sent.ok()) {
            LAST_SNAPSHOT.put(companion.getUUID(), snapshot(companion));
        }
        return sent;
    }

    // ------------------------------------------------------------------ 简报内容

    /** 组装 {@code <event kind="tacz_state">}：服务端当前局势 + 一句「你该决策了」。 */
    public static String briefXml(NumenPlayer companion, String trigger) {
        return briefXml(companion, trigger, false);
    }

    public static String briefXml(NumenPlayer companion, String trigger, boolean quiet) {
        String reflex = safe(() -> CombatReflex.describeState(companion), "未知");
        String session = safe(() -> CombatSession.describe(companion), "无");
        String fragments = safe(() -> NumenPlugins.bodyStateFragments(companion), "");
        String who = companion == null ? "" : companion.getName().getString();
        boolean mustEngage = safeBool(() -> BattleOrder.mustEngage(companion));
        return assemble(trigger, TaczConfig.pvpEngage().id(), reflex, session, fragments, who,
                mustEngage ? DIRECTIVE_ORDER : DIRECTIVE_DEFAULT, quiet);
    }

    /**
     * 纯字符串拼装（不引用任何 Minecraft 类型，便于离线自测）。
     *
     * <p>片段（{@code <vitals>/<targets>/<combat>/<gun>/<battle_order>}）**原样**嵌入：
     * 模型认这些标签，转义后就失去意义了；只有属性值需要转义。
     *
     * @param directive 收尾指令；null/blank 时用 {@link #DIRECTIVE_DEFAULT}
     */
    public static String assemble(String trigger, String pvp, String reflex, String session,
                                  String fragments, String who, String directive) {
        return assemble(trigger, pvp, reflex, session, fragments, who, directive, false);
    }

    /**
     * @param quiet 静默投放（urgent=false）：正文会明确告诉模型「这不是叫你立刻行动」，
     *              避免它对着一条延迟到达的快照回一段战况分析
     */
    public static String assemble(String trigger, String pvp, String reflex, String session,
                                  String fragments, String who, String directive, boolean quiet) {
        String body = fragments == null ? "" : fragments.trim();
        if (body.length() > MAX_FRAGMENTS_CHARS) {
            body = body.substring(0, MAX_FRAGMENTS_CHARS) + "…";
        }
        String closing = directive == null || directive.isBlank() ? DIRECTIVE_DEFAULT : directive;
        StringBuilder out = new StringBuilder(512 + body.length());
        out.append("<event kind=\"").append(EVENT_KIND).append('"')
                .append(" trigger=\"").append(attr(trigger)).append('"')
                .append(" delivery=\"").append(quiet ? "quiet" : "urgent").append('"')
                .append(" pvp=\"").append(attr(pvp)).append('"')
                .append(" reflex=\"").append(attr(reflex)).append('"')
                .append(" session=\"").append(attr(session)).append('"');
        if (who != null && !who.isBlank()) {
            out.append(" who=\"").append(attr(who)).append('"');
        }
        out.append(">\n");
        out.append("服务器刚抓的战况快照：<gun> 是你主手的枪与弹药，<targets> 是可以直接开火/追击的目标")
                .append("（半径跟着 pvp_range，最远 48 格），<combat> 是交战摘要，")
                .append("<battle_order> 是主人当前的宏观指令（target_id 就是下一步该打的人）。\n");
        if (quiet) {
            out.append("投递档=quiet：这条不是叫你立刻回话。如果你正忙就别管它；")
                    .append("真要动作就直接调工具，不要用聊天文字复述战况。\n");
        }
        if (!body.isBlank()) {
            out.append(body).append('\n');
        }
        out.append(closing).append('\n');
        out.append("</event>");
        return out.toString();
    }

    /** 兼容旧调用（无宏观指令时视作默认收尾）。 */
    public static String assemble(String trigger, String pvp, String reflex, String session,
                                  String fragments, String who) {
        return assemble(trigger, pvp, reflex, session, fragments, who, null);
    }

    /** 简报里是否真有目标（活目标或 10 秒内的 LKP ghost 都算）。 */
    public static boolean hasTargets(String brief) {
        if (brief == null) {
            return false;
        }
        if (brief.contains("ghost=\"true\"")) {
            return true;
        }
        return brief.contains("<targets") && !brief.contains("<targets count=\"0\"");
    }

    // ------------------------------------------------------------------ 快照

    /** 一帧纯数据快照（给 {@link PromptGate} 判变化）。 */
    private static PromptGate.Snapshot snapshot(NumenPlayer companion) {
        Player found = null;
        int count = 0;
        try {
            found = PvpMemory.nearestThreat(companion);
            count = PvpMemory.candidates(companion).size();
        } catch (RuntimeException | LinkageError ignored) {
            // 候选算不出来就当作没目标；不影响推送本身
        }
        final Player target = found;
        String targetKey = "";
        boolean los = false;
        if (target != null) {
            targetKey = (target instanceof NumenPlayer ? "c:" : "p:") + target.getId();
            los = safeBool(() -> companion.hasLineOfSight(target));
        }
        GunSnapshot gun = null;
        try {
            gun = GunHand.preferred(companion).map(GunHandle::data).orElse(null);
        } catch (RuntimeException | LinkageError ignored) {
            // TACZ 不在场 / 背包瞬时变化：当作空手
        }
        int band = 4;
        try {
            float max = Math.max(1.0F, companion.getMaxHealth());
            band = Math.max(0, Math.min(4, (int) Math.floor(companion.getHealth() / max * 4.0F)));
        } catch (RuntimeException ignored) {
            // 身体没了就保持满档
        }
        int round = 0;
        try {
            round = CombatSession.roundNo(companion);
        } catch (RuntimeException | LinkageError ignored) {
            // 会话不可读就当作第 0 轮
        }
        return new PromptGate.Snapshot(
                targetKey, count,
                gun == null || gun.gunId() == null ? "" : gun.gunId(),
                gun == null ? 0 : gun.magazine(),
                gun == null ? 0 : gun.reserve(),
                los, band, round, target != null);
    }

    // ------------------------------------------------------------------ 状态（给命令层）

    public static String status(NumenPlayer companion) {
        StringBuilder out = new StringBuilder(320);
        out.append("自动推送=").append(TaczConfig.promptAutoSend() ? "开" : "关")
                .append("（反射结束间隔 ").append(TaczConfig.promptAutoSendTicks()).append("t/")
                .append(String.format(Locale.ROOT, "%.1f", TaczConfig.promptAutoSendTicks() / 20.0D)).append("s）")
                .append(" ｜ 快照=")
                .append(TaczConfig.promptStateUrgent() ? "急件（叫醒）" : "静默注入")
                .append("/最小间隔 ").append(TaczConfig.promptStateGapTicks()).append("t")
                .append(" ｜ 预算 急").append(TaczConfig.promptUrgentBudget())
                .append(" 静").append(TaczConfig.promptQuietBudget()).append("/60s")
                .append(" ｜ 旁白=").append(TaczConfig.reflexNarrate() ? "开" : "关");
        if (companion == null) {
            return out.toString();
        }
        UUID id = companion.getUUID();
        long now = gameTime(companion);
        Long last = LAST_SENT_AT.get(id);
        out.append(" ｜ 上次=");
        if (last == null) {
            out.append("无");
        } else {
            out.append(Math.max(0L, now - last)).append("t 前 ")
                    .append(LAST_SENT.getOrDefault(id, ""));
        }
        out.append(" ｜ 本场 ").append(budget(companion).describe());
        PromptGate.Snapshot snapshot = LAST_SNAPSHOT.get(id);
        if (snapshot != null) {
            out.append(" ｜ 快照=").append(snapshot.hasTarget() ? snapshot.target() : "无目标")
                    .append('/').append(snapshot.magazine()).append('+').append(snapshot.reserve());
        }
        String skipped = LAST_SKIP.get(id);
        if (skipped != null) {
            out.append(" ｜ 最近跳过=").append(skipped);
        }
        out.append(" ｜ reflex=").append(safe(() -> CombatReflex.describeState(companion), "未知"))
                .append(" ｜ session=").append(safe(() -> CombatSession.describe(companion), "无"))
                .append("\n  指令=").append(safe(() -> BattleOrder.describeState(companion), "未知"));
        return out.toString();
    }

    /** 给 {@code /taczt prompt send} 的预览：只截前 800 字符，避免刷屏。 */
    public static String preview(String xml) {
        if (xml == null) {
            return "";
        }
        return xml.length() <= 800 ? xml : xml.substring(0, 800) + "…";
    }

    // ------------------------------------------------------------------ 内部

    private static PromptGate.Budget budget(NumenPlayer companion) {
        return BUDGETS.computeIfAbsent(companion.getUUID(),
                ignored -> new PromptGate.Budget(
                        TaczConfig.promptUrgentBudget(), TaczConfig.promptQuietBudget()));
    }

    private static Sent push(NumenPlayer companion, String trigger, boolean urgent) {
        String brief = briefXml(companion, trigger, !urgent);
        boolean hasTargets = hasTargets(brief);
        boolean ok = deliver(companion, trigger, brief, urgent);
        if (ok) {
            remember(companion, trigger, brief);
        }
        return new Sent(ok, brief, brief.length(), hasTargets,
                ok ? (urgent ? "已送达（急件）" : "已投递（静默）") : "推送失败");
    }

    private static boolean deliver(NumenPlayer companion, String trigger, String brief, boolean urgent) {
        if (companion == null) {
            return false;
        }
        try {
            NumenEvents.deliver(companion, new EventQueue.Entry(
                    EVENT_KIND, brief, System.currentTimeMillis(), urgent));
            NumenTacz.LOG.info("[numen_tacz] 战况简报已推送：{}（trigger={}，{} 字符，kind={}，{}）",
                    companion.getName().getString(), trigger, brief.length(), EVENT_KIND,
                    urgent ? "URGENT 叫醒" : "静默（等自然轮）");
            return true;
        } catch (RuntimeException | LinkageError broken) {
            NumenTacz.LOG.warn("[numen_tacz] 战况简报推送失败：{}", broken.toString());
            return false;
        }
    }

    private static void remember(NumenPlayer companion, String trigger, String brief) {
        if (companion == null) {
            return;
        }
        UUID id = companion.getUUID();
        LAST_SENT_AT.put(id, gameTime(companion));
        LAST_SENT.put(id, trigger + "，" + brief.length() + " 字符，"
                + (hasTargets(brief) ? "有目标" : "无目标"));
        LAST_SKIP.remove(id);
    }

    private static void skip(NumenPlayer companion, String why) {
        if (companion != null) {
            LAST_SKIP.put(companion.getUUID(), why);
        }
    }

    private static long gameTime(NumenPlayer companion) {
        try {
            return companion.level().getGameTime();
        } catch (RuntimeException | LinkageError broken) {
            return 0L;
        }
    }

    private static String safe(Supplier<String> read, String fallback) {
        try {
            String value = read.get();
            return value == null ? fallback : value;
        } catch (RuntimeException | LinkageError broken) {
            return fallback;
        }
    }

    private static boolean safeBool(Supplier<Boolean> read) {
        try {
            return Boolean.TRUE.equals(read.get());
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    /** 只转义属性值；正文片段保持原样（模型要认 {@code <targets>} 这些标签）。 */
    private static String attr(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("\n", " ");
    }
}
