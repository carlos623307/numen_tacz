package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.command.PromptRelay;
import com.carlos.numen_tacz.config.TaczConfig;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.TaskRecord;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

/**
 * 宏观战斗指令（P0-Debug）：{@code /taczt pvp always} 或持续交战会话生效时，
 * **模型不得擅自脱离战斗**。
 *
 * <h2>两层保证</h2>
 * <ol>
 *   <li><b>提示词层</b>：每轮注入 {@code <battle_order must_engage="true" …>}（含当前目标 id/名字/距离），
 *       并在 {@link PromptRelay} 的战况简报里追加「下一步必须是战斗动作」的强制提示；</li>
 *   <li><b>状态校验层</b>（本类的 tick 监听）：一旦发现模型正在跑「离场/杂务」任务
 *       （{@code numen.work.* / numen.build.* / numen.move.to / 存箱子…}），立刻
 *       <b>叫停该任务</b>并用 urgent 战况简报把模型拉回战斗。</li>
 * </ol>
 *
 * <h2>边界（只读 + 只调公开入口）</h2>
 * 不修改 {@code CombatReflex} / {@code GunShot} / {@code GunCombat} / {@code ShotQueue} /
 * {@code FireAtTask} / {@code CombatDirector} / {@code CombatSession} / {@code StrafeMotion} /
 * {@code MoveApi} / {@code AimProbe}；只用 {@link CombatSession#active}、
 * {@link PvpMemory#candidates}、{@link CompanionTickDispatcher#stopActive} 这些公开入口。
 *
 * <h2>允许的「脱战」</h2>
 * 主人叫停（{@code /taczt pvp off} / {@code stop_engage} / {@code auto_engage(false)}）、
 * 权限 DENIED、HP ≤ {@code pvp_retreat_hp}（交给 PvpSurvival/Flee）、目标死亡且会话结束。
 * 这些情况 {@link #mustEngage} 会变 false，或本来就由别的 reflex 优先。
 */
public final class BattleOrder {
    /** 检查间隔（tick）。 */
    private static final int ENFORCE_EVERY_TICKS = 10;

    /**
     * 「跑去干别的」的任务前缀：命中就强制叫停。
     *
     * <p>刻意用**黑名单**而不是白名单：只拦「明显离场」的杂务，不误伤
     * {@code tacz.*}（战斗 API）、{@code numen.fight.*}（近战）、{@code numen.inv.eat}（边打边吃）、
     * {@code numen.task.*}（查状态/停任务）等。
     */
    private static final List<String> OFF_FIGHT_PREFIXES = List.of(
            "numen.work.",
            "numen.build.",
            "numen.use.",
            "numen.craft.",
            "numen.inv.drop",
            "numen.inv.store",
            "numen.inv.give",
            "numen.inv.put",
            "numen.move.to",
            "numen.move.goto",
            "numen.move.follow",
            "numen.move.stay",
            "numen.move.patrol",
            "numen.move.home");

    /** 上次强制纠正的时间。 */
    private static final Map<UUID, Long> LAST_ENFORCED = new HashMap<>();
    /** 上次被叫停的任务（给 /taczt order 看）。 */
    private static final Map<UUID, String> LAST_VIOLATION = new HashMap<>();

    private static int scanClock;

    private BattleOrder() {
    }

    /** 由 {@link NumenTacz} 在 TACZ 在场时调用。 */
    public static void install() {
        MinecraftForge.EVENT_BUS.addListener(BattleOrder::onServerTick);
    }

    // ------------------------------------------------------------------ 指令状态

    /** 是否有「必须继续交战」的宏观指令。 */
    public static boolean mustEngage(NumenPlayer companion) {
        if (companion == null) {
            return false;
        }
        try {
            if (TaczConfig.pvpEngage().huntsAll()) {
                return true;
            }
            return CombatSession.active(companion);
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    /** 指令来源：主人策略 / 持续交战会话。 */
    public static String source(NumenPlayer companion) {
        try {
            if (TaczConfig.pvpEngage().huntsAll()) {
                return "owner:pvp_always";
            }
            if (CombatSession.active(companion)) {
                return "session:active";
            }
            return "policy:" + TaczConfig.pvpEngage().id();
        } catch (RuntimeException | LinkageError broken) {
            return "policy:?";
        }
    }

    /**
     * 每轮注入给大模型的 {@code <battle_order>}。
     *
     * <p>{@code must_engage="true"} 时还带 {@code target_id/name/dist}，模型可直接
     * {@code tacz.gun.fire_at(target_id)} / {@code tacz.move.pursue(target_id)}。
     */
    public static String describe(NumenPlayer companion) {
        if (companion == null) {
            return "";
        }
        try {
            boolean must = mustEngage(companion);
            Player target = pickTarget(companion);
            StringBuilder out = new StringBuilder(256);
            out.append("<battle_order must_engage=\"").append(must).append('"')
                    .append(" source=\"").append(xml(source(companion))).append('"')
                    .append(" enforce=\"").append(TaczConfig.orderEnforce()).append('"');
            if (target != null) {
                out.append(" target_id=\"").append(target.getId()).append('"')
                        .append(" target_name=\"").append(xml(target.getName().getString())).append('"')
                        .append(" target_dist=\"")
                        .append(String.format(Locale.ROOT, "%.1f", companion.distanceTo(target)))
                        .append('"')
                        .append(" target_hp=\"").append(String.format(Locale.ROOT, "%.1f", target.getHealth()))
                        .append('"')
                        .append(" target_aiming=\"")
                        .append(AimProbe.aimedAt(target, companion))
                        .append('"');
            } else if (must) {
                // LKP：目标暂时不在视野里，但 10 秒内见过 → 给模型一个可追的点
                LastKnown.latest(companion).ifPresent(ghost -> out
                        .append(" lkp=\"").append(ghost.pos()).append('"')
                        .append(" lkp_name=\"").append(xml(ghost.name())).append('"')
                        .append(" lkp_age=\"")
                        .append(String.format(Locale.ROOT, "%.1f", ghost.age(companion) / 20.0D))
                        .append("s\""));
            }
            if (must) {
                out.append(" rule=\"宏观指令生效：下一步必须是战斗动作"
                        + "（tacz.gun.fire_at / tacz.gun.engage / tacz.move.pursue / tacz.move.strafe / 先 reload）；"
                        + "目标暂时失去视野只能 pursue 或走位（只剩 lkp 时用 tacz.move.pursue({x,y,z}) 走最后已知位置），"
                        + "禁止转去干活/离开战场/stop_engage；"
                        + "只有主人叫停、权限 DENIED、目标死亡且脱战、或 HP 低于撤退线才能结束\"");
            }
            out.append("/>");
            return out.toString();
        } catch (RuntimeException | LinkageError broken) {
            return "";
        }
    }

    /** 一行摘要（给 {@code /taczt order} / {@code /taczt pvp}）。 */
    public static String describeState(NumenPlayer companion) {
        if (companion == null) {
            return "无";
        }
        try {
            boolean must = mustEngage(companion);
            Player target = pickTarget(companion);
            String line = "必须交战=" + (must ? "是" : "否")
                    + " ｜ 来源=" + source(companion)
                    + " ｜ 目标=" + (target == null ? "无"
                            : target.getName().getString() + "(" + target.getId() + ") "
                                    + String.format(Locale.ROOT, "%.1f格", companion.distanceTo(target)))
                    + " ｜ 强制纠正=" + (TaczConfig.orderEnforce() ? "开" : "关")
                    + "（间隔 " + TaczConfig.orderEnforceTicks() + "t）";
            String violated = LAST_VIOLATION.get(companion.getUUID());
            Long at = LAST_ENFORCED.get(companion.getUUID());
            if (violated != null && at != null) {
                line = line + " ｜ 上次叫停=" + violated + "（" + Math.max(0L, now(companion) - at) + "t 前）";
            }
            return line;
        } catch (RuntimeException | LinkageError broken) {
            return "读不到";
        }
    }

    // ------------------------------------------------------------------ 状态校验

    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (++scanClock % ENFORCE_EVERY_TICKS != 0) {
            return;
        }
        if (!TaczConfig.orderEnforce()) {
            return;
        }
        MinecraftServer server = event.getServer();
        if (server == null) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!(player instanceof NumenPlayer companion) || !companion.isAlive()) {
                continue;
            }
            try {
                enforce(companion);
            } catch (RuntimeException | LinkageError broken) {
                // 一条身体出问题绝不影响服务器 tick / 其它同伴
                NumenTacz.LOG.warn("[numen_tacz] 战斗指令校验失败（已跳过这次）：{}", broken.toString());
            }
        }
    }

    private static void enforce(NumenPlayer companion) {
        if (!mustEngage(companion)) {
            return;
        }
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        if (current == null) {
            return; // 闲着就交给 AutoEngage / 反射，不在这里重复开战
        }
        String tool = current.getToolName();
        if (tool == null || !isOffFight(tool)) {
            return;
        }
        long now = now(companion);
        Long last = LAST_ENFORCED.get(companion.getUUID());
        int gap = TaczConfig.orderEnforceTicks();
        if (last != null && now - last < gap) {
            return;
        }
        LAST_ENFORCED.put(companion.getUUID(), now);
        LAST_VIOLATION.put(companion.getUUID(), tool);

        // 1) 叫停「跑去干别的」的任务（只停当前任务，不动战斗逻辑）
        try {
            CompanionTickDispatcher.stopActive(companion, TaskRecord.StopCause.TASK_STOP);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 叫停任务失败（继续推送简报）：{}", broken.toString());
        }
        // 2) 立刻把「必须交战」+ 当前局势推给大模型，逼它重新决策
        //    Q2：这条是急件，但受 60 秒急件预算约束（任务已经被叫停，预算用光也不会卡死）
        PromptRelay.Sent sent = PromptRelay.enforcePush(companion, PromptRelay.TRIGGER_ORDER_ENFORCED);
        NumenTacz.LOG.warn("[numen_tacz] 战斗指令强制生效：{} 正在执行 {}（离场/杂务），已叫停并推送战况简报"
                        + "（{} 字符，{}）",
                companion.getName().getString(), tool, sent.chars(), sent.note());
    }

    /** 是否属于「离场/杂务」类任务。 */
    static boolean isOffFight(String tool) {
        if (tool == null) {
            return false;
        }
        String normalized = tool.trim().toLowerCase(Locale.ROOT);
        for (String prefix : OFF_FIGHT_PREFIXES) {
            if (normalized.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ 目标

    /**
     * 当前「应该打」的目标：优先持续交战会话里的目标，其次 PVP 候选，最后同维度最近的合法玩家。
     *
     * <p>只作为提示词里的 {@code target_id} 提示；真正的权限/合法性仍由
     * {@code <targets>} 与 {@code Permission.judge} 决定。
     */
    private static Player pickTarget(NumenPlayer companion) {
        ServerPlayer owner;
        try {
            owner = companion.resolveOwnerPlayer();
        } catch (RuntimeException broken) {
            owner = null;
        }
        boolean must = mustEngage(companion);
        // 0) 主人正在测试/攻击她（瞄她、枪械威胁、刚打中她）且指令要求交战：
        //    主人就是 target —— 以前 usable() 无条件排除 owner，导致 pvp always 下的
        //    <battle_order> 永远没有 target_id，模型只能自己猜。
        if (must && owner != null && ownerIsThreat(companion, owner)) {
            return owner;
        }
        // 1) 持续交战会话锁定的玩家（isGunfight 只对会话目标返回 true）
        for (Player player : companion.level().players()) {
            if (!usable(companion, player, owner, must)) {
                continue;
            }
            try {
                if (CombatSession.isGunfight(companion, player)) {
                    return player;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // 会话状态读不到就继续看候选
            }
        }
        // 2) PVP 候选（pvp always = 所有合法玩家；retaliate = 记忆里的威胁）
        try {
            for (Player player : PvpMemory.candidates(companion)) {
                if (usable(companion, player, owner, must)) {
                    return player;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 候选算不出来就不给目标提示
        }
        // 3) 只在「必须交战」时退回到最近的合法玩家（会话目标可能不在候选里）
        if (!must) {
            return null;
        }
        double range = Math.max(8.0D, TaczConfig.pvpRange());
        Player best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Player player : companion.level().players()) {
            if (!usable(companion, player, owner, true)) {
                continue;
            }
            double distance = companion.distanceTo(player);
            if (distance > range || distance >= bestDistance) {
                continue;
            }
            best = player;
            bestDistance = distance;
        }
        return best;
    }

    /**
     * 主人是否正在威胁她（瞄准 / 已被记为枪械威胁 / 刚打中她）。
     *
     * <p>Q1/P1（2026-11-29）：公开给 {@code PointBlank} / {@code CompanionTargets} 复用，
     * 保证「打主人」的判断只有一处。只读，不产生副作用。
     */
    public static boolean ownerIsThreat(NumenPlayer companion, Player owner) {
        try {
            if (AimProbe.aimedAt(owner, companion)) {
                return true;
            }
            if (PvpMemory.forceGuns(companion, owner)) {
                return true;
            }
            return companion.getLastHurtByMob() == owner;
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    private static boolean usable(NumenPlayer companion, Player player, ServerPlayer owner,
                                  boolean allowOwner) {
        boolean companionTarget = player instanceof NumenPlayer other
                && CompanionTargets.allowed(companion, other);
        return player != null && player != companion
                && (!(player instanceof NumenPlayer) || companionTarget)
                && (allowOwner || player != owner) && player.isAlive() && !player.isRemoved()
                && !player.isCreative() && !player.isSpectator()
                && player.level() == companion.level();
    }

    private static long now(NumenPlayer companion) {
        try {
            return companion.level().getGameTime();
        } catch (RuntimeException broken) {
            return 0L;
        }
    }

    private static String xml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
