package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.dwinovo.numen.api.CompanionEvent;
import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.core.task.combat.AttackTaskRecord;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.permission.Permission;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.TaskRecord;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * PVP 目标记忆（P1）。
 *
 * <p>为什么需要它：numen 的 {@code AutoEngage}/{@code MobDefense}/{@code FleeChain} 眼里只有
 * {@code Enemy}/{@code Mob}，玩家从来不在候选里。PVP 只能靠模型一次性
 * {@code tacz.gun.engage}，任务一结束就没人重新锁玩家——这就是“打完一回合站原地”的根因。
 *
 * <p>本类只做三件事：
 * <ol>
 *   <li>订阅 {@link CompanionEvent#HURT}，记录“谁打过我”；</li>
 *   <li>每个 server tick 扫一遍正在进行的 {@link AttackTaskRecord}，记录“谁正在和我交战”；</li>
 *   <li>给 {@link AutoEngage} 提供候选：只在 {@code retaliate} 策略下，且目标仍在
 *       {@code pvp_range} 内、还活着、权限允许。</li>
 * </ol>
 *
 * <p>防“无脑循环杀主人”：目标被击杀后 {@link #KILL_SUPPRESS_TICKS} 内不再自动锁他；
 * 主人再次动手（{@code HURT}）会立刻解除抑制。主人想让住手也可以让模型调
 * {@code tacz.gun.auto_engage(false)} 或 {@code /taczt pvp off}。
 */
public final class PvpMemory {
    /** 被打后记住多久（200 tick = 10 秒）。 */
    private static final int HURT_MEMORY_TICKS = 200;
    /** 交战结束后记住多久，给“后撤再追”留时间。 */
    private static final int FIGHT_MEMORY_TICKS = 200;
    /** 判定“正在接战”的窗口，给 Battlefield.engaging 用。 */
    private static final int ENGAGING_TICKS = 100;
    /** 击杀后抑制多久（200 tick = 10 秒），避免反复杀主人。 */
    private static final int KILL_SUPPRESS_TICKS = 200;
    /** 多久没有任何动静就彻底忘掉（600 tick = 30 秒）。 */
    private static final long FORGET_TICKS = 600L;

    /** 愤怒值阈值：低于 WARN 只警告不还手；低于 GUN 强制近战/空手；达到 GUN 允许拔枪。 */
    public static final double WARN_ANGER = 15.0D;
    public static final double GUN_ANGER = 55.0D;
    /** 每 tick 自然衰减；200 tick 没新伤害约降 20 点。 */
    private static final double ANGER_DECAY_PER_TICK = 0.1D;
    /** 短期内连续受伤的连击窗口。 */
    private static final int COMBO_WINDOW_TICKS = 100;
    /** 指令伤害的高警戒持续时间。 */
    private static final int COMMAND_ALERT_TICKS = 200;

    private static final Map<UUID, Map<UUID, Entry>> MEMORY = new HashMap<>();
    /** 每具身体上一次“被谁打”的时间戳，防止每 tick 轮询把 lastHurtTick 刷新成永久记忆。 */
    private static final Map<UUID, Integer> LAST_HURT_STAMP = new HashMap<>();
    /** 指令伤害（/kill、/damage）没有攻击者，单独记一条高警戒。 */
    private static final Map<UUID, CommandAlert> COMMAND_ALERT = new HashMap<>();
    /** 死亡/清空后的和平窗口：忽略旧 body 上残留的 lastHurtByMob，避免复活立刻继承旧愤怒。 */
    private static final Map<UUID, Long> PEACE_UNTIL = new HashMap<>();
    /**
     * 「被举镜瞄准」的敌意通行证（2026-11-22 任务②）。
     *
     * <p>为什么单独一张表、而不是塞进 {@link Entry}：用户明确要求**不改愤怒值/阈值/衰减**。
     * 被瞄是“正在进行时的敌意”，不是伤害，涨怒值会破坏 P1+ 的既有分级；
     * 但底层反射与 {@code GunCombat} 两处都必须知道它——否则会出现
     * 「反射刚授权开火 → 任务层按低愤怒把枪收走」的跨层打架。
     *
     * <p>body UUID → 玩家 UUID → 截止 gameTime。
     */
    private static final Map<UUID, Map<UUID, Long>> AIMED_AT = new HashMap<>();
    /** 通行证有效期：100 tick = 5 秒（足够覆盖一次反射 + 下一次任务 tick）。 */
    public static final int AIM_INTENT_TICKS = 100;

    private PvpMemory() {
    }

    /** 由 {@code NumenPlugins.register("tacz", ...)} 调用；与 TACZ 是否存在无关。 */
    public static void install(NumenApi numen) {
        numen.on(CompanionEvent.HURT, PvpMemory::onHurt);
        // 任务四：她死亡/复活后清空愤怒与记忆，恢复和平；除非再次被激怒。
        numen.on(CompanionEvent.DEATH, PvpMemory::onDeath);
    }

    private static void onHurt(CompanionEvent.Hurt hurt) {
        try {
            NumenPlayer companion = hurt.companion();
            if (companion == null || hurt.source() == null) {
                return;
            }
            Entity attacker = hurt.source().getEntity();
            if (attacker == null) {
                attacker = hurt.source().getDirectEntity();
            }
            if (attacker instanceof Player player && player != companion) {
                ThreatSource.Info info = ThreatSource.classify(player, hurt.source());
                noteHurt(companion, player, info, hurt.amount());
                // LKP：刚打中她的人，位置就是已知的（枪弹/近战都一样）
                LastKnown.hurtBy(companion, player);
                return;
            }
            // 指令伤害没有攻击者：单独记高警戒，用于日志/`/taczt pvp`；不凭空锁定某个玩家。
            if (ThreatSource.isCommand(hurt.source())) {
                noteCommand(companion, hurt.source());
            }
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] PVP 记忆处理受伤事件失败：{}", broken.toString());
        }
    }

    /** server tick：把模型正在打的玩家也记成“交战”，并清理过期条目。 */
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) {
            return;
        }
        long now = server.overworld().getGameTime();

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!(player instanceof NumenPlayer companion)) {
                continue;
            }
            try {
                // 兜底：某些弹道/自定义伤害源的 DamageSource.getEntity() 可能不是玩家，
                // 但原版 LivingEntity 的 lastHurtByMob 是射手。只在新一次受伤（时间戳变化）时记录，
                // 避免每 tick 刷新 lastHurtTick、也避免击杀抑制被旧记录解除。
                LivingEntity lastAttacker = companion.getLastHurtByMob();
                boolean peaceful = now < PEACE_UNTIL.getOrDefault(companion.getUUID(), 0L);
                if (!peaceful && lastAttacker instanceof Player attackerPlayer && attackerPlayer != companion) {
                    int stamp = companion.getLastHurtByMobTimestamp();
                    Integer previous = LAST_HURT_STAMP.put(companion.getUUID(), stamp);
                    if (previous == null || previous != stamp) {
                        noteHurt(companion, attackerPlayer);
                    }
                }

                TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
                if (current instanceof AttackTaskRecord attack) {
                    for (int id : attack.entityIds) {
                        Entity target = companion.level().getEntity(id);
                        if (target instanceof Player foe && foe != companion && foe.isAlive()) {
                            noteFight(companion, foe);
                        }
                    }
                }

                Map<UUID, Entry> entries = MEMORY.get(companion.getUUID());
                if (entries == null) {
                    continue;
                }
                entries.entrySet().removeIf(entry -> {
                    Entry e = entry.getValue();
                    long last = Math.max(Math.max(e.lastSeenTick, e.lastHurtTick), e.lastFightTick);
                    return now - last > FORGET_TICKS && now >= e.suppressedUntil;
                });
                // 被瞄通行证：过期的清掉，避免长期混战后无限膨胀
                Map<UUID, Long> aimed = AIMED_AT.get(companion.getUUID());
                if (aimed != null) {
                    aimed.entrySet().removeIf(entry -> now > entry.getValue());
                    if (aimed.isEmpty()) {
                        AIMED_AT.remove(companion.getUUID());
                    }
                }
            } catch (RuntimeException broken) {
                NumenTacz.LOG.warn("[numen_tacz] PVP 记忆刷新失败（{}），本 tick 跳过这具身体",
                        broken.toString());
            }
        }
    }

    /** 兜底（没有 DamageSource）：按玩家当前主手分类。 */
    public static void noteHurt(NumenPlayer companion, Player player) {
        noteHurt(companion, player, ThreatSource.currentHand(player), 0.0F);
    }

    /**
     * 记录一次玩家伤害并累愤怒值。
     *
     * <p>权重：空手 2 / 非致命物品 5 / 近战 12~15 / 弓弩 30 / 枪械 40 / 指令 100；
     * 100 tick 内连续命中按 +30%/次 连击加成；单次 ≥10 的伤害额外 +10。
     */
    public static void noteHurt(NumenPlayer companion, Player player, ThreatSource.Info info, float amount) {
        if (companion == null || player == null || info == null) {
            return;
        }
        Entry entry = entry(companion, player);
        long now = now(companion);
        double before = angerValue(entry, now);
        PEACE_UNTIL.remove(companion.getUUID());
        entry.name = player.getName().getString();
        entry.lastPos = player.position();
        entry.lastSeenTick = now;
        entry.lastHurtTick = now;
        entry.lastKind = info.kind();
        entry.lastLabel = info.label();
        entry.suppressedUntil = 0L; // 再次动手 → 解除击杀抑制
        entry.killedAt = 0L;

        boolean recent = entry.lastHitTick > 0L && now - entry.lastHitTick <= COMBO_WINDOW_TICKS;
        entry.combo = recent ? Math.min(8, entry.combo + 1) : 1;
        entry.lastHitTick = now;

        double gain = info.weight() * (1.0D + 0.3D * (entry.combo - 1));
        if (amount >= 10.0F) {
            gain += 10.0D; // 重击（枪/重武器/暴击）额外加怒
        }
        double after = Math.min(100.0D, before + gain);
        entry.anger = after;
        entry.lastAngerTick = now;
        entry.peakAnger = Math.max(entry.peakAnger, after);
        if (info.kind() == ThreatSource.Kind.GUN) {
            entry.gunThreat = true;
        }

        String state = stateText(after, entry);
        NumenTacz.LOG.info("[numen_tacz] PVP 愤怒：{} 被 {} 用 {} 打了 {}，+{} → {}/100（{}，连击 {}）",
                companion.getName().getString(), entry.name, info.label(),
                String.format(Locale.ROOT, "%.1f", amount), String.format(Locale.ROOT, "%.1f", gain),
                Math.round(after), state, entry.combo);

        if (after < WARN_ANGER) {
            warnOnce(companion, player, entry, now, after);
        }
    }

    private static void warnOnce(NumenPlayer companion, Player player, Entry entry, long now, double anger) {
        if (entry.lastWarnTick > 0L && now - entry.lastWarnTick < 100L) {
            return;
        }
        entry.lastWarnTick = now;
        try {
            if (player instanceof ServerPlayer attacker) {
                attacker.sendSystemMessage(Component.literal("[numen_tacz] "
                        + companion.getName().getString() + "：别打了，再打我就还手了。（怒 "
                        + Math.round(anger) + "/100）"));
            }
        } catch (RuntimeException ignored) {
            // 玩家离线/聊天失败不影响记忆
        }
        NumenTacz.LOG.info("[numen_tacz] PVP 警告：{} 对 {} 只警告不还手（怒 {}/100）",
                companion.getName().getString(), entry.name, Math.round(anger));
    }

    public static void noteFight(NumenPlayer companion, Player player) {
        Entry entry = entry(companion, player);
        long now = now(companion);
        entry.name = player.getName().getString();
        entry.lastPos = player.position();
        entry.lastSeenTick = now;
        entry.lastFightTick = now;
        entry.killedAt = 0L; // 模型/本能重新开打，说明这是新一轮
    }

    /**
     * 一轮战斗结束时刷新记忆。
     *
     * @param targetUuid 玩家 UUID；不是玩家传 null
     * @param killed     目标是否被击杀/已被判定 defeated
     */
    public static void noteFightEnd(NumenPlayer companion, UUID targetUuid, boolean killed) {
        if (targetUuid == null) {
            return;
        }
        Map<UUID, Entry> entries = MEMORY.get(companion.getUUID());
        if (entries == null) {
            return;
        }
        Entry entry = entries.get(targetUuid);
        if (entry == null) {
            return;
        }
        long now = now(companion);
        entry.lastFightTick = now;
        entry.lastSeenTick = now;
        if (killed) {
            entry.suppressedUntil = now + KILL_SUPPRESS_TICKS;
            entry.killedAt = now;
            // 打赢一轮后恢复和平：再次被激怒会从 0 重新累积，不会因为上一轮的高愤怒直接拔枪。
            entry.anger = 0.0D;
            entry.gunThreat = false;
            entry.combo = 0;
            entry.lastAngerTick = now;
        }
    }

    /** 手动让某个玩家在一段时间内不被自动锁定（调试/命令用）。 */
    public static void suppress(NumenPlayer companion, Player player, int ticks) {
        Entry entry = entry(companion, player);
        entry.suppressedUntil = now(companion) + Math.max(0, ticks);
    }

    /** 当前是否“正在和她交战”（给玩家 foe 的 engaging 修正用）。 */
    public static boolean isEngaging(NumenPlayer companion, Player player) {
        Entry entry = find(companion, player);
        if (entry == null) {
            return false;
        }
        long now = now(companion);
        return (entry.lastHurtTick >= 0L && now - entry.lastHurtTick <= ENGAGING_TICKS)
                || (entry.lastFightTick >= 0L && now - entry.lastFightTick <= ENGAGING_TICKS);
    }

    /** 给 AutoEngage 用的候选玩家，最近的在前。 */
    public static List<Player> candidates(NumenPlayer companion) {
        PvpPolicy policy = TaczConfig.pvpEngage();
        if (policy == PvpPolicy.OFF || !TaczConfig.autoEngage()) {
            return List.of();
        }
        MinecraftServer server = companion.getServer();
        if (server == null) {
            return List.of();
        }
        long now = now(companion);
        double range = Math.max(8.0D, TaczConfig.pvpRange());
        List<Player> out = new ArrayList<>();

        if (policy.huntsAll()) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (allowed(companion, player, range)) {
                    out.add(player);
                }
            }
        } else {
            Map<UUID, Entry> entries = MEMORY.get(companion.getUUID());
            if (entries == null) {
                return List.of();
            }
            for (Map.Entry<UUID, Entry> raw : entries.entrySet()) {
                Entry entry = raw.getValue();
                if (now < entry.suppressedUntil) {
                    continue;
                }
                // 击杀过一次后，只有“主人再次打她”才算新的一轮；仅仅“交战记忆还在”
                // 不足以让她复活后继续追着主人杀。
                if (entry.killedAt > 0L && entry.lastHurtTick < entry.killedAt) {
                    continue;
                }
                boolean hurtRecently = entry.lastHurtTick >= 0L
                        && now - entry.lastHurtTick <= HURT_MEMORY_TICKS;
                boolean foughtRecently = entry.lastFightTick >= 0L
                        && now - entry.lastFightTick <= FIGHT_MEMORY_TICKS;
                if (!hurtRecently && !foughtRecently) {
                    continue;
                }
                // 动态分级：怒值不到 WARN 只警告，不进 AutoEngage 候选。
                double anger = angerValue(entry, now);
                if (anger < WARN_ANGER) {
                    continue;
                }
                // 低烈度（空手/近战）只在贴脸范围内还手，不为一拳追 40 格；
                // 枪械/高愤怒才允许 pvp_range 的远距离追击。
                double effectiveRange = (entry.gunThreat || anger >= GUN_ANGER)
                        ? range : Math.min(range, 8.0D);
                ServerPlayer player = server.getPlayerList().getPlayer(raw.getKey());
                if (player != null && allowed(companion, player, effectiveRange)) {
                    out.add(player);
                }
            }
        }

        out.sort(Comparator.comparingDouble(companion::distanceToSqr));
        return out;
    }

    public static boolean hasActiveThreat(NumenPlayer companion) {
        return !candidates(companion).isEmpty();
    }

    public static Player nearestThreat(NumenPlayer companion) {
        List<Player> list = candidates(companion);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 某个玩家是否在记忆里（调试/日志）。 */
    public static boolean isTracked(NumenPlayer companion, Player player) {
        return find(companion, player) != null;
    }

    /** 一行给人看的记忆，给 {@code /taczt pvp} 用。 */
    public static String describe(NumenPlayer companion) {
        Map<UUID, Entry> entries = MEMORY.get(companion.getUUID());
        long now = now(companion);
        StringBuilder out = new StringBuilder();
        if (entries == null || entries.isEmpty()) {
            out.append("无（retaliate：只记录打过她/正在和她交战的玩家）");
        } else {
            List<Entry> list = new ArrayList<>(entries.values());
            list.sort(Comparator.comparingLong((Entry e) -> -Math.max(e.lastHurtTick, e.lastFightTick)));
            int shown = 0;
            for (Entry entry : list) {
                if (shown >= 3) {
                    break;
                }
                ServerPlayer player = companion.getServer() == null ? null
                        : companion.getServer().getPlayerList().getPlayer(entry.uuid);
                boolean online = player != null && player.isAlive();
                double distance = online ? companion.distanceTo(player) : -1.0D;
                if (shown > 0) {
                    out.append("；");
                }
                out.append(entry.name == null ? entry.uuid.toString() : entry.name);
                if (online) {
                    out.append(String.format(Locale.ROOT, " %.1f格", distance));
                } else {
                    out.append(" 离线/已死");
                }
                double anger = angerValue(entry, now);
                out.append(String.format(Locale.ROOT, " 怒 %.0f/100（%s", anger, stateText(anger, entry)));
                if (entry.lastLabel != null && !entry.lastLabel.isBlank()) {
                    out.append("，上次 ").append(entry.lastLabel);
                }
                out.append("；").append(ages(now, entry)).append("）");
                shown++;
            }
        }
        CommandAlert alert = COMMAND_ALERT.get(companion.getUUID());
        if (alert != null && now - alert.at <= COMMAND_ALERT_TICKS) {
            out.append("；指令伤害 ").append(Math.max(0L, now - alert.at) / 20).append("s 前");
        }
        Map<UUID, Long> aimed = AIMED_AT.get(companion.getUUID());
        if (aimed != null) {
            long live = aimed.values().stream().filter(until -> until >= now).count();
            if (live > 0L) {
                out.append("；被瞄通行证 ").append(live).append(" 人（可还击）");
            }
        }
        return out.toString();
    }

    /** 当前对某个玩家的愤怒值（已按时间衰减）。 */
    public static double anger(NumenPlayer companion, Player player) {
        Entry entry = find(companion, player);
        return entry == null ? 0.0D : angerValue(entry, now(companion));
    }

    /** 愤怒低但已过警告线：只能近战/空手，不许拔枪。 */
    public static boolean meleeOnly(NumenPlayer companion, Player player) {
        Entry entry = find(companion, player);
        if (entry == null) {
            return false;
        }
        double anger = angerValue(entry, now(companion));
        return anger >= WARN_ANGER && anger < GUN_ANGER && !entry.gunThreat;
    }

    /** 枪械伤害过，或愤怒达到 GUN：允许拔枪反击。 */
    public static boolean forceGuns(NumenPlayer companion, Player player) {
        Entry entry = find(companion, player);
        if (entry == null) {
            return false;
        }
        return entry.gunThreat || angerValue(entry, now(companion)) >= GUN_ANGER;
    }

    // ---------------------------------------------------------------- 被瞄通行证（任务②）

    /**
     * 记一次「他正举镜瞄着她」。
     *
     * <p>由 {@link CombatReflex} 在 AimProbe 确认命中时调用；只刷新时间戳，
     * **不动 anger / gunThreat / 阈值**。它是 {@link #aimedAtMe} 的唯一写入点。
     */
    public static void noteAimedAt(NumenPlayer companion, Player player) {
        if (companion == null || player == null) {
            return;
        }
        try {
            long until = now(companion) + AIM_INTENT_TICKS;
            AIMED_AT.computeIfAbsent(companion.getUUID(), ignored -> new HashMap<>())
                    .put(player.getUUID(), until);
        } catch (RuntimeException ignored) {
            // 通行证写失败不能影响反射本身
        }
    }

    /** 这名玩家最近 5 秒内是否举镜瞄过她（跨层的“可以还击”通行证）。 */
    public static boolean aimedAtMe(NumenPlayer companion, Player player) {
        if (companion == null || player == null) {
            return false;
        }
        Map<UUID, Long> map = AIMED_AT.get(companion.getUUID());
        if (map == null) {
            return false;
        }
        Long until = map.get(player.getUUID());
        if (until == null) {
            return false;
        }
        long now = now(companion);
        if (now > until) {
            map.remove(player.getUUID());
            return false;
        }
        return true;
    }

    /** 通行证还剩几 tick（诊断用；0 = 没有）。 */
    public static long aimedRemaining(NumenPlayer companion, Player player) {
        if (companion == null || player == null) {
            return 0L;
        }
        Map<UUID, Long> map = AIMED_AT.get(companion.getUUID());
        if (map == null) {
            return 0L;
        }
        Long until = map.get(player.getUUID());
        if (until == null) {
            return 0L;
        }
        return Math.max(0L, until - now(companion));
    }

    /** 只警告不还手（怒值 < WARN）。 */
    public static boolean warnOnly(NumenPlayer companion, Player player) {
        Entry entry = find(companion, player);
        return entry == null || angerValue(entry, now(companion)) < WARN_ANGER;
    }

    /** 她死亡时清空愤怒/记忆；复活后和平，除非再次被激怒。 */
    private static void onDeath(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        clear(companion);
        PvpSurvival.forget(companion);
        AutoEngage.forget(companion);
        // 死亡保存 playerdata 前把旧“谁打过我”清掉，避免复活后的 fallback 读到旧攻击者
        try {
            companion.setLastHurtByMob(null);
            companion.setLastHurtMob(null);
        } catch (RuntimeException ignored) {
            // 某些版本/状态可能不允许，清记忆本身仍然有效
        }
        NumenTacz.LOG.info("[numen_tacz] PVP：{} 死亡，愤怒/记忆清空；复活后恢复和平",
                companion.getName().getString());
    }

    /** 指令伤害（/kill、/damage）没有攻击者：记高警戒，不凭空锁定某个玩家。 */
    private static void noteCommand(NumenPlayer companion, DamageSource source) {
        long now = now(companion);
        String label = source == null ? "指令伤害" : "指令伤害（" + source.getMsgId() + "）";
        COMMAND_ALERT.put(companion.getUUID(), new CommandAlert(now, label));
        NumenTacz.LOG.info("[numen_tacz] PVP 指令伤害：{} 受到 {}，进入高警戒 {} 秒（无攻击者，不自动锁人）",
                companion.getName().getString(), label, COMMAND_ALERT_TICKS / 20);
    }

    private static String stateText(double anger, Entry entry) {
        if (anger < WARN_ANGER) {
            return "警告，不还手";
        }
        if (entry.gunThreat || anger >= GUN_ANGER) {
            return "真实威胁，允许拔枪";
        }
        return "低烈度，只用近战/空手";
    }

    private static double angerValue(Entry entry, long now) {
        if (entry.anger <= 0.0D) {
            return 0.0D;
        }
        double loss = Math.max(0L, now - entry.lastAngerTick) * ANGER_DECAY_PER_TICK;
        return Math.max(0.0D, entry.anger - loss);
    }

    public static void clear(NumenPlayer companion) {
        if (companion != null) {
            MEMORY.remove(companion.getUUID());
            LAST_HURT_STAMP.remove(companion.getUUID());
            COMMAND_ALERT.remove(companion.getUUID());
            AIMED_AT.remove(companion.getUUID());
            // 旧 body 可能还挂着 lastHurtByMob；给 10 秒和平窗口，覆盖 100 tick 复活延迟。
            PEACE_UNTIL.put(companion.getUUID(),
                    companion.level().getGameTime() + 200L);
        }
    }

    public static void clearAll() {
        MEMORY.clear();
        LAST_HURT_STAMP.clear();
        COMMAND_ALERT.clear();
        AIMED_AT.clear();
        PEACE_UNTIL.clear();
    }

    private static boolean allowed(NumenPlayer companion, Player player, double range) {
        if (player == null || player == companion || !player.isAlive()
                || player.isCreative() || player.isSpectator()) {
            return false;
        }
        if (player instanceof NumenPlayer other) {
            // Q1（2026-11-29）：同伴互打是可选扩展，判定全部收敛到 CompanionTargets
            // （总开关 / consent / 距离 / 击杀抑制 / 复活和平窗 / 熔断）。
            // 它自己的 Permission 不走 numen 的规则表：同伴之间不是"玩家打玩家"。
            return CompanionTargets.allowed(companion, other);
        }
        if (player.level() != companion.level()) {
            return false;
        }
        if (companion.distanceTo(player) > range) {
            return false;
        }
        try {
            return Permission.judge(companion, Action.attack(player)).allowed();
        } catch (RuntimeException broken) {
            return false;
        }
    }

    private static Entry entry(NumenPlayer companion, Player player) {
        return MEMORY
                .computeIfAbsent(companion.getUUID(), ignored -> new HashMap<>())
                .computeIfAbsent(player.getUUID(), uuid -> new Entry(uuid));
    }

    private static Entry find(NumenPlayer companion, Player player) {
        Map<UUID, Entry> entries = MEMORY.get(companion.getUUID());
        return entries == null ? null : entries.get(player.getUUID());
    }

    private static long now(NumenPlayer companion) {
        return companion.level().getGameTime();
    }

    private static String ages(long now, Entry entry) {
        StringBuilder out = new StringBuilder();
        if (entry.lastHurtTick >= 0L) {
            out.append("被打 ").append(Math.max(0L, now - entry.lastHurtTick) / 20).append("s 前");
        }
        if (entry.lastFightTick >= 0L) {
            if (out.length() > 0) {
                out.append("，");
            }
            out.append("交战 ").append(Math.max(0L, now - entry.lastFightTick) / 20).append("s 前");
        }
        if (entry.killedAt > 0L && entry.lastHurtTick < entry.killedAt) {
            if (out.length() > 0) {
                out.append("，");
            }
            out.append("击杀后等它再动手");
        } else if (now < entry.suppressedUntil) {
            if (out.length() > 0) {
                out.append("，");
            }
            out.append("击杀抑制 ").append((entry.suppressedUntil - now) / 20).append("s");
        }
        return out.length() == 0 ? "无记录" : out.toString();
    }

    private static record CommandAlert(long at, String label) {
    }

    private static final class Entry {
        final UUID uuid;
        String name = "";
        Vec3 lastPos = Vec3.ZERO;
        long lastHurtTick = -1L;
        long lastFightTick = -1L;
        long lastSeenTick;
        long suppressedUntil;
        long killedAt;
        /** 当前愤怒值（存储值；读取时按 lastAngerTick 衰减）。 */
        double anger;
        double peakAnger;
        long lastAngerTick;
        long lastHitTick;
        int combo;
        long lastWarnTick;
        boolean gunThreat;
        ThreatSource.Kind lastKind;
        String lastLabel = "";

        Entry(UUID uuid) {
            this.uuid = uuid;
        }
    }
}
