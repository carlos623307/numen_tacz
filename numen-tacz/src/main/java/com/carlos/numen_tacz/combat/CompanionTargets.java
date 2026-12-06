package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.dwinovo.numen.api.CompanionEvent;
import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.entity.NumenPlayer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

/**
 * Q1（2026-11-29）：「假人互殴」的唯一裁决点。
 *
 * <h2>为什么单独一个类</h2>
 * 原来 {@code PvpMemory.allowed} / {@code BattleOrder.usable} / {@code CombatAwareness.scan} /
 * {@code CombatReflex.onHurt,detect} 各自写了一遍 {@code instanceof NumenPlayer → false}。
 * 与其五处各改一套，不如把「能不能打这个同伴」收敛到这里，五道闸门只做<b>引用</b>：
 * 以后调同意策略、调击杀抑制，只改这一个文件。
 *
 * <h2>三道同意闸门（先同意，再打架）</h2>
 * <ol>
 *   <li><b>总开关</b>：{@code pvp_target_companions=true} 或 {@code pvp_engage=anything}；</li>
 *   <li><b>consent</b>（默认开）：只允许<b>同一主人</b>的同伴互打；跨主人必须目标主人
 *       用 {@code /taczt pvp consent on} 显式同意，且目标主人必须在线；</li>
 *   <li><b>熔断</b>：同一对同伴 5 分钟内互杀 N 次（默认 3）→ 自动暂停同伴互打，
 *       聊天栏 + ERROR 日志告警；{@code /taczt pvp anything} 可解封。</li>
 * </ol>
 *
 * <h2>防 Grief（防无限互杀卡服）</h2>
 * <ul>
 *   <li><b>击杀抑制</b>：杀掉某个同伴后，同一对组合 10 秒内不再自动锁定它；
 *       连续击杀会指数升级（10s → 30s → 120s 上限）；</li>
 *   <li><b>复活和平窗</b>：目标复活后 15 秒内不可被锁定，杜绝蹲复活点；</li>
 *   <li><b>主人保护</b>：{@code pvp_ffa_owner=false} 时，{@code anything} 也不会主动打自己主人
 *       （主人先动手仍然还手，沿用现成的 ownerIsThreat 逻辑）；</li>
 *   <li><b>只锁一个</b>：{@code CombatSession} 一次一个目标，不会全场混战。</li>
 * </ul>
 *
 * <p>本类只做判定与记账，<b>不启动任何任务、不改任何战斗逻辑</b>。
 */
public final class CompanionTargets {
    /** 首次击杀后的抑制（tick）。 */
    private static final int SUPPRESS_BASE_TICKS = 200;
    /** 连续击杀的抑制上限（tick）。 */
    private static final int SUPPRESS_MAX_TICKS = 2400;
    /** 复活后的和平窗（tick）。 */
    private static final int RESPAWN_PEACE_TICKS = 300;
    /** 击杀计数窗口（tick）：5 分钟。 */
    private static final int KILL_WINDOW_TICKS = 6000;

    /** 目标复活后的和平截止 tick。 */
    private static final Map<UUID, Long> PEACE_UNTIL = new HashMap<>();
    /** 组合 → 击杀抑制截止 tick。 */
    private static final Map<String, Long> SUPPRESS_UNTIL = new HashMap<>();
    /** 组合 → 击杀记录。 */
    private static final Map<String, KillRecord> KILLS = new HashMap<>();
    /** 目标 → 最近一个用枪/近战打过它的同伴（死亡归因用；HURT 一定早于 DEATH）。 */
    private static final Map<UUID, UUID> LAST_ATTACKER = new HashMap<>();
    /** 目标主人显式同意的同伴 UUID（运行时，不落盘）。 */
    private static final Set<UUID> CONSENT = new HashSet<>();

    private static volatile boolean paused;
    private static volatile String pauseReason = "";
    private static volatile String lastReject = "";
    private static volatile String lastTrip = "";

    private CompanionTargets() {
    }

    /** 由 {@link NumenTacz} 调用（本类不依赖 TACZ，缺席也注册，便于日志/归因始终准确）。 */
    public static void install(NumenApi numen) {
        numen.on(CompanionEvent.HURT, CompanionTargets::onHurt);
        numen.on(CompanionEvent.DEATH, CompanionTargets::onDeath);
        numen.on(CompanionEvent.SPAWN, CompanionTargets::onSpawn);
    }

    // ------------------------------------------------------------------ 总开关

    /** 同伴互打是否开启（配置或 {@code anything} 策略，且没被熔断暂停）。 */
    public static boolean enabled() {
        if (paused) {
            return false;
        }
        try {
            return TaczConfig.pvpTargetCompanions()
                    || TaczConfig.pvpEngage() == PvpPolicy.ANYTHING;
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    public static boolean paused() {
        return paused;
    }

    public static String pauseReason() {
        return pauseReason;
    }

    /** 解除熔断（{@code /taczt pvp anything} / {@code consent on} 会调）。 */
    public static void resume() {
        paused = false;
        pauseReason = "";
        KILLS.clear();
        SUPPRESS_UNTIL.clear();
        lastTrip = "";
    }

    private static void pause(String why) {
        paused = true;
        pauseReason = why;
        lastTrip = why;
        NumenTacz.LOG.error("[numen_tacz] 同伴互打已熔断：{}（同伴互打暂停，打玩家不受影响；"
                + "用 /taczt pvp anything 或改 pvp_ffa_kill_trip 解封）", why);
    }

    // ------------------------------------------------------------------ 判定

    /**
     * 这个 {@code target} 能不能被 {@code attacker} 当作 PVP 目标。
     *
     * <p>只处理「同为 numen 同伴」的情况：不是同伴返回 {@code false}（调用方自己处理玩家/怪）。
     */
    public static boolean allowed(NumenPlayer attacker, Player target) {
        return reject(attacker, target) == null;
    }

    /**
     * 不允许时的可读原因（{@code null} = 允许）。给 {@code /taczt pvp} 诊断用。
     *
     * <p>顺序刻意从"最不可协商"到"最临时"：开关 → 身份 → 距离 → 同意 → 抑制 → 和平窗。
     */
    public static String reject(NumenPlayer attacker, Player target) {
        String reason = computeReject(attacker, target);
        if (reason != null) {
            lastReject = reason;
        }
        return reason;
    }

    private static String computeReject(NumenPlayer attacker, Player target) {
        if (attacker == null || target == null || attacker == target) {
            return "不是有效目标";
        }
        if (!(target instanceof NumenPlayer victim)) {
            return "不是同伴";
        }
        if (!enabled()) {
            return paused ? "同伴互打已熔断（" + pauseReason + "）" : "同伴互打总开关关闭";
        }
        if (!attacker.isAlive() || attacker.isRemoved()) {
            return "她自己已死亡";
        }
        if (!victim.isAlive() || victim.isRemoved()) {
            return "目标已死亡";
        }
        if (victim.isCreative() || victim.isSpectator()) {
            return "目标不可攻击（创造/旁观）";
        }
        if (victim.level() != attacker.level()) {
            return "不同维度";
        }
        long now = now(attacker);
        double distance = attacker.distanceTo(victim);
        double range = TaczConfig.pvpFfaRange();
        if (distance > range) {
            return String.format(Locale.ROOT, "距离 %.1f > %.0f 格", distance, range);
        }
        String consent = consentReject(attacker, victim);
        if (consent != null) {
            return consent;
        }
        Long suppress = SUPPRESS_UNTIL.get(pairKey(attacker, victim));
        if (suppress != null && now < suppress) {
            return "击杀抑制 " + Math.max(0L, (suppress - now) / 20L) + "s";
        }
        Long peace = PEACE_UNTIL.get(victim.getUUID());
        if (peace != null && now < peace) {
            return "目标刚复活，和平窗 " + Math.max(0L, (peace - now) / 20L) + "s";
        }
        return null;
    }

    /** 同意策略：同主人永远可以；跨主人要目标主人显式 {@code consent on} 且在线。 */
    private static String consentReject(NumenPlayer attacker, NumenPlayer victim) {
        UUID ownerA = ownerOf(attacker);
        UUID ownerB = ownerOf(victim);
        if (ownerA != null && ownerA.equals(ownerB)) {
            return null;
        }
        if (!TaczConfig.pvpCompanionConsent()) {
            // 宽松档：双方主人在线即可（绝不打"孤儿"同伴）
            return attacker.resolveOwnerPlayer() != null && victim.resolveOwnerPlayer() != null
                    ? null : "宽松档要求双方主人都在线";
        }
        if (!CONSENT.contains(victim.getUUID())) {
            return "目标主人未同意（让目标主人执行 /taczt pvp consent on）";
        }
        if (victim.resolveOwnerPlayer() == null) {
            return "目标主人不在线，同意无效";
        }
        return null;
    }

    /** 给 {@code GateMixin} 用：按 UUID 判定（权限层只有 actor UUID，没有实体）。 */
    public static boolean allowedByUuid(UUID attackerUuid, Entity target) {
        if (attackerUuid == null || !(target instanceof NumenPlayer victim)) {
            return false;
        }
        NumenPlayer attacker = player(attackerUuid);
        return attacker != null && allowed(attacker, victim);
    }

    // ------------------------------------------------------------------ 记账

    /** 目标死亡：按"最近打它的同伴"记一次击杀（HURT 一定早于 DEATH，归因可靠）。 */
    private static void onDeath(NumenPlayer victim) {
        if (victim == null) {
            return;
        }
        PEACE_UNTIL.remove(victim.getUUID());
        UUID killerId = LAST_ATTACKER.remove(victim.getUUID());
        if (killerId == null) {
            return;
        }
        NumenPlayer killer = player(killerId);
        if (killer == null) {
            return;
        }
        noteKilled(killer, victim);
    }

    /** 目标复活：给 15 秒和平窗，杜绝蹲复活点。 */
    private static void onSpawn(NumenPlayer body) {
        if (body == null) {
            return;
        }
        try {
            PEACE_UNTIL.put(body.getUUID(), body.level().getGameTime() + RESPAWN_PEACE_TICKS);
        } catch (RuntimeException ignored) {
            // 读不到时间就不设窗口（宁可少防一层，也不能打断复活流程）
        }
    }

    private static void onHurt(CompanionEvent.Hurt hurt) {
        try {
            if (hurt == null || hurt.companion() == null || hurt.source() == null) {
                return;
            }
            Entity attacker = hurt.source().getEntity();
            if (attacker == null) {
                attacker = hurt.source().getDirectEntity();
            }
            if (!(attacker instanceof NumenPlayer)) {
                // TACZ 的弹丸有时只挂在 directEntity 上：退回原版 lastHurtByMob
                LivingEntity last = hurt.companion().getLastHurtByMob();
                if (last instanceof NumenPlayer other) {
                    attacker = other;
                }
            }
            if (attacker instanceof NumenPlayer other && other != hurt.companion()) {
                LAST_ATTACKER.put(hurt.companion().getUUID(), other.getUUID());
            }
        } catch (RuntimeException ignored) {
            // 归因失败只影响"击杀计数"，不影响任何战斗决策
        }
    }

    /**
     * 记一次同伴击杀：指数升级的抑制 + 熔断计数。
     *
     * <p>{@link PvpMemory#noteFightEnd} 的固定 200t 抑制对"两个 always 假人"不够：
     * 它们会在抑制到期后立刻再杀一轮。这里按同一对组合的连续击杀数升级到 10s/30s/120s，
     * 并在 N 次后直接熔断。
     */
    public static void noteKilled(NumenPlayer killer, NumenPlayer victim) {
        if (killer == null || victim == null) {
            return;
        }
        long now = now(killer);
        String key = pairKey(killer, victim);
        KillRecord record = KILLS.computeIfAbsent(key, ignored -> new KillRecord());
        if (now - record.lastKill > KILL_WINDOW_TICKS) {
            record.count = 0;
        }
        record.count++;
        record.lastKill = now;
        int suppress = Math.min(SUPPRESS_MAX_TICKS, SUPPRESS_BASE_TICKS * (1 << Math.min(3, record.count - 1)));
        SUPPRESS_UNTIL.put(key, now + suppress);
        NumenTacz.LOG.info("[numen_tacz] 同伴击杀：{} → {}（第 {} 次，抑制 {}s）",
                killer.getName().getString(), victim.getName().getString(),
                record.count, suppress / 20);
        int trip = TaczConfig.pvpFfaKillTrip();
        if (trip > 0 && record.count >= trip) {
            pause(killer.getName().getString() + " 与 " + victim.getName().getString()
                    + " 在 5 分钟内互杀 " + record.count + " 次");
            notifyOwner(killer, "同伴互打已自动熔断（" + record.count + " 次互杀）。"
                    + "打玩家不受影响；要重新开打请执行 /taczt pvp anything。");
        }
    }

    // ------------------------------------------------------------------ 同意

    /** {@code /taczt pvp consent on}：目标主人同意自家同伴被其他同伴打。 */
    public static void consent(NumenPlayer victim, boolean on) {
        if (victim == null) {
            return;
        }
        if (on) {
            CONSENT.add(victim.getUUID());
            // 同意本身也是"我知道了，继续打"的信号：顺手解除熔断
            if (paused) {
                resume();
            }
        } else {
            CONSENT.remove(victim.getUUID());
        }
        NumenTacz.LOG.info("[numen_tacz] 同伴互打同意：{} → {}", victim.getName().getString(), on ? "开" : "关");
    }

    public static boolean consented(NumenPlayer victim) {
        return victim != null && CONSENT.contains(victim.getUUID());
    }

    public static void forget(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        UUID id = companion.getUUID();
        PEACE_UNTIL.remove(id);
        LAST_ATTACKER.remove(id);
        CONSENT.remove(id);
        SUPPRESS_UNTIL.keySet().removeIf(key -> key.contains(id.toString()));
        KILLS.keySet().removeIf(key -> key.contains(id.toString()));
    }

    // ------------------------------------------------------------------ 诊断

    /** {@code /taczt pvp} 的一行摘要：开关 + 候选数 + 最近拒绝原因。 */
    public static String describe(NumenPlayer attacker) {
        StringBuilder out = new StringBuilder(160);
        out.append("同伴目标=").append(enabled() ? "开" : "关");
        if (paused) {
            out.append("（熔断：").append(pauseReason).append("）");
        }
        out.append("（consent=").append(TaczConfig.pvpCompanionConsent() ? "同主人/已同意" : "双方主人在线")
                .append("，半径 ").append(String.format(Locale.ROOT, "%.0f", TaczConfig.pvpFfaRange()))
                .append(" 格，熔断 ").append(TaczConfig.pvpFfaKillTrip()).append(" 次）");
        if (attacker != null) {
            int allowedCount = 0;
            List<String> rejected = new ArrayList<>(2);
            for (ServerPlayer player : candidates(attacker)) {
                if (player instanceof NumenPlayer other) {
                    String reason = reject(attacker, other);
                    if (reason == null) {
                        allowedCount++;
                    } else if (rejected.size() < 2) {
                        rejected.add(other.getName().getString() + "：" + reason);
                    }
                }
            }
            out.append(" ｜ companion 候选 ").append(allowedCount).append(" 个");
            if (!rejected.isEmpty()) {
                out.append(" ｜ 拒绝：").append(String.join("；", rejected));
            } else if (!lastReject.isEmpty()) {
                out.append(" ｜ 最近拒绝：").append(lastReject);
            }
        }
        return out.toString();
    }

    /** 当前维度里的所有玩家（含 Numen 假人）；给诊断用。 */
    private static List<ServerPlayer> candidates(NumenPlayer attacker) {
        List<ServerPlayer> out = new ArrayList<>();
        try {
            var server = attacker.getServer();
            if (server != null) {
                out.addAll(server.getPlayerList().getPlayers());
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 读不到就空列表
        }
        return out;
    }

    // ------------------------------------------------------------------ 内部

    private static UUID ownerOf(NumenPlayer companion) {
        try {
            return companion.getOwnerUuid();
        } catch (RuntimeException broken) {
            return null;
        }
    }

    private static NumenPlayer player(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        try {
            var server = net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
            if (server == null) {
                return null;
            }
            ServerPlayer found = server.getPlayerList().getPlayer(uuid);
            return found instanceof NumenPlayer companion ? companion : null;
        } catch (RuntimeException | LinkageError broken) {
            return null;
        }
    }

    private static String pairKey(NumenPlayer a, LivingEntity b) {
        String left = a.getUUID().toString();
        String right = b.getUUID().toString();
        return left.compareTo(right) <= 0 ? left + "|" + right : right + "|" + left;
    }

    private static long now(NumenPlayer companion) {
        try {
            return companion.level().getGameTime();
        } catch (RuntimeException broken) {
            return 0L;
        }
    }

    private static void notifyOwner(NumenPlayer companion, String text) {
        try {
            ServerPlayer owner = companion.resolveOwnerPlayer();
            if (owner != null) {
                owner.sendSystemMessage(net.minecraft.network.chat.Component.literal("[numen_tacz] " + text));
            }
        } catch (RuntimeException ignored) {
            // 主人不在线就只留日志
        }
    }

    /** 一对同伴之间的连续击杀记录。 */
    private static final class KillRecord {
        private int count;
        private long lastKill = -1L;
    }
}
