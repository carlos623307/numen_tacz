package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.tactical.TacticalGoal;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.permission.Permission;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

/**
 * P1（2026-11-29 第二轮）：<b>10 格贴身警戒</b>——「看到就开火」的最高优先级传感器。
 *
 * <h2>为什么需要它</h2>
 * 原有反射只有两个触发源：{@code GUN_HURT}（已经挨枪）与 {@link AimProbe}（对方正在精确瞄她）。
 * 敌人贴到 10 格内时，如果对方还没开枪、也没举镜，两个条件都不成立 ——
 * 她要等挨打或等模型下令才反应。近距离 3~10 格，这几百毫秒就是致命的。
 *
 * <h2>它是什么 / 不是什么</h2>
 * <ul>
 *   <li>它是一个<b>传感器</b>，不是新的反射链：只回答「现在要不要立刻打他、打谁」，
 *       真正的横移/开火由 {@link CombatReflex} 现有的状态机执行；</li>
 *   <li><b>完全不调用 AimProbe</b>（用户要求：贴身不需要对方先瞄准）；</li>
 *   <li>只在 {@code pvp_engage = always / anything} 下生效 —— 也就是说
 *       {@code retaliate}（默认）行为一个字节都不变；</li>
 *   <li>HP ≤ {@code point_blank_min_hp}（默认 4）时完全不触发，交给 PvpSurvival/Flee。</li>
 * </ul>
 *
 * <h2>判定顺序</h2>
 * 开关/模式 → HP 门槛 → 冷却 → 距离 ≤ 10 → 视线通 → 有可用枪 → 权限 ALLOW。
 * 目标的合法性（创造/旁观/死亡/维度/同伴同意/主人保护）在 {@link #rejectTarget} 里，
 * 与 Q1 的 {@link CompanionTargets} 共用同一套同意规则。
 */
public final class PointBlank {
    /** 重触发冷却：打完一轮后这么久内不再抢方向盘。 */
    private static final Map<UUID, Long> COOLDOWN_UNTIL = new HashMap<>();
    /** 最近一次「为什么没触发」，给 /taczt reflex 看。 */
    private static final Map<UUID, String> LAST_SKIP = new HashMap<>();
    /** 最近一次锁定的目标 id（诊断用）。 */
    private static final Map<UUID, Integer> LAST_TARGET = new HashMap<>();

    /**
     * 纯判定输入（离线自测可以直接构造，不碰任何 Minecraft 类型）。
     *
     * @param huntsAll   {@code pvp_engage} 是否是 always/anything
     * @param switchOn   配置 {@code point_blank_reflex}
     * @param hp         真实血量
     * @param minHp      {@code point_blank_min_hp}
     * @param trigger    触发半径
     * @param distance   目标距离
     * @param los        视线是否通畅
     * @param hasGun     是否有可用枪
     * @param candidateOk 候选是否已过目标合法性 + 权限（{@link #scan} 的结果）
     * @param cooling    是否在重触发冷却里
     */
    public record Inputs(boolean switchOn, boolean huntsAll, double hp, double minHp,
                         double trigger, double distance, boolean los, boolean hasGun,
                         boolean candidateOk, boolean cooling) {
    }

    /**
     * 一次判定。
     *
     * @param trigger 是否触发贴身雷达
     * @param reason  人话原因（日志/诊断）
     */
    public record Decision(boolean trigger, String reason) {
    }

    /**
     * 一次完整判定（含要打谁）。
     *
     * @param trigger 是否触发
     * @param reason  原因
     * @param target  要打的目标（{@code trigger=false} 时为 null）
     */
    public record Hit(boolean trigger, String reason, Player target) {
    }

    private PointBlank() {
    }

    /** 是否具备贴身雷达的前提（配置 + 模式）。 */
    public static boolean enabled() {
        try {
            return TaczConfig.pointBlankReflex() && TaczConfig.pvpEngage().huntsAll();
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    /**
     * 纯判定：这一帧要不要触发贴身雷达。
     *
     * <p>顺序刻意从「最便宜、最不该放行」到「最贵」：模式 → HP → 冷却 → 距离 → 视线 → 枪 → 权限。
     */
    public static Decision decide(Inputs in) {
        if (in == null) {
            return new Decision(false, "无输入");
        }
        if (!in.switchOn()) {
            return new Decision(false, "point_blank_reflex=false");
        }
        if (!in.huntsAll()) {
            return new Decision(false, "只在 always/anything 生效");
        }
        if (in.hp() <= in.minHp()) {
            return new Decision(false, String.format(Locale.ROOT,
                    "HP %.1f ≤ %.1f（交给撤退本能）", in.hp(), in.minHp()));
        }
        if (in.cooling()) {
            return new Decision(false, "重触发冷却中");
        }
        if (in.distance() > in.trigger()) {
            return new Decision(false, String.format(Locale.ROOT,
                    "最近目标 %.1f 格 > %.0f 格", in.distance(), in.trigger()));
        }
        if (!in.los()) {
            return new Decision(false, "视线被挡");
        }
        if (!in.hasGun()) {
            return new Decision(false, "没有可用枪");
        }
        if (!in.candidateOk()) {
            return new Decision(false, "没有合法目标（权限/同意/视线）");
        }
        return new Decision(true, String.format(Locale.ROOT,
                "贴身 %.1f 格（HP %.1f，视线通）", in.distance(), in.hp()));
    }

    /**
     * 扫描 10 格内最近的可攻击目标。
     *
     * @return 没有合法目标返回空；目标按距离升序里第一个过 {@link #rejectTarget} 的
     */
    public static Optional<Player> scan(NumenPlayer companion, double range) {
        if (companion == null) {
            return Optional.empty();
        }
        Player best = null;
        double bestDistance = Double.MAX_VALUE;
        String firstReject = null;
        try {
            for (Player player : companion.level().players()) {
                if (player == null || player == companion) {
                    continue;
                }
                double distance = companion.distanceTo(player);
                if (distance > range) {
                    continue;
                }
                String reason = rejectTarget(companion, player, true);
                if (reason != null) {
                    if (firstReject == null) {
                        firstReject = player.getName().getString() + "：" + reason;
                    }
                    continue;
                }
                if (distance < bestDistance) {
                    best = player;
                    bestDistance = distance;
                }
            }
        } catch (RuntimeException | LinkageError broken) {
            LAST_SKIP.put(companion.getUUID(), "扫描失败：" + broken.getClass().getSimpleName());
            return Optional.empty();
        }
        if (best == null) {
            LAST_SKIP.put(companion.getUUID(), firstReject == null ? "10 格内没有人" : firstReject);
            return Optional.empty();
        }
        return Optional.of(best);
    }

    /**
     * 这个玩家能不能被贴身雷达锁定（{@code null} = 可以）。
     *
     * <p>纯判定，不做「有没有枪/冷却」这类自身状态检查，便于 {@link Impact} 复用。
     */
    public static String rejectTarget(NumenPlayer companion, Player player, boolean requireLos) {
        if (player == null || player == companion) {
            return "自身";
        }
        if (!player.isAlive() || player.isRemoved()) {
            return "已死亡";
        }
        if (player.isCreative() || player.isSpectator()) {
            return "创造/旁观";
        }
        if (player.level() != companion.level()) {
            return "不同维度";
        }
        if (player instanceof NumenPlayer other) {
            // Q1 的同意/击杀抑制/熔断全部复用，不另写一套
            String reason = CompanionTargets.reject(companion, other);
            if (reason != null) {
                return "同伴：" + reason;
            }
        } else if (isOwner(companion, player) && !ownerMayBeAttacked(companion, player)) {
            return "主人未威胁她（pvp_ffa_owner=false）";
        }
        if (requireLos) {
            try {
                if (!companion.hasLineOfSight(player)) {
                    return "视线被挡";
                }
            } catch (RuntimeException | LinkageError broken) {
                return "视线判定失败";
            }
        }
        try {
            if (!Permission.judge(companion, Action.attack(player)).allowed()) {
                return "权限 DENY";
            }
        } catch (RuntimeException broken) {
            return "权限判定异常";
        }
        return null;
    }

    /** 现在要不要触发（含冷却/HP/枪/最近目标），并给出要打的人。 */
    public static Hit evaluate(NumenPlayer companion) {
        if (companion == null) {
            return new Hit(false, "无身体", null);
        }
        UUID id = companion.getUUID();
        long now = now(companion);
        Long cooling = COOLDOWN_UNTIL.get(id);
        boolean coolingNow = cooling != null && now < cooling;

        double hp = companion.getHealth();
        double minHp = TaczConfig.pointBlankMinHp();
        if (hp <= minHp) {
            return remember(companion, new Hit(false, String.format(Locale.ROOT,
                    "HP %.1f ≤ %.1f（交给撤退本能）", hp, minHp), null));
        }
        if (!TaczConfig.pointBlankOverridesRetreat() && hp <= TaczConfig.pvpRetreatHp()) {
            return remember(companion, new Hit(false, String.format(Locale.ROOT,
                    "HP %.1f ≤ 撤退线 %.1f，撤退优先", hp, TaczConfig.pvpRetreatHp()), null));
        }
        // 顺序很重要：先扫人（便宜），有人了再扫背包找枪（36 格扫描，每 tick 不做）
        Optional<Player> target = scan(companion, TaczConfig.pointBlankRange());
        if (target.isEmpty()) {
            return new Hit(false, LAST_SKIP.getOrDefault(id, "10 格内没有合法目标"), null);
        }
        Optional<GunHandle> gun = TacticalGoal.usableGun(companion);
        Inputs inputs = new Inputs(
                TaczConfig.pointBlankReflex(),
                enabled(),
                hp,
                minHp,
                TaczConfig.pointBlankRange(),
                target.map(player -> (double) companion.distanceTo(player)).orElse(Double.MAX_VALUE),
                safeLos(companion, target.get()),
                gun.isPresent(),
                true,
                coolingNow);
        Decision decision = decide(inputs);
        if (decision.trigger() && target.isPresent()) {
            LAST_TARGET.put(id, target.get().getId());
            LAST_SKIP.remove(id);
            return new Hit(true, decision.reason(), target.get());
        }
        return remember(companion, new Hit(false, decision.reason(), null));
    }

    /** 雷达命中时最近一次的目标（诊断用）。 */
    public static String describeTarget(NumenPlayer companion) {
        Integer id = companion == null ? null : LAST_TARGET.get(companion.getUUID());
        if (id == null) {
            return "无";
        }
        return "#" + id;
    }

    /** 一轮贴身交战结束：进入重触发冷却。 */
    public static void noteEngagementOver(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        int cooldown = TaczConfig.pointBlankCooldownTicks();
        COOLDOWN_UNTIL.put(companion.getUUID(), now(companion) + Math.max(0, cooldown));
    }

    /** 释放判定（滞回）：目标还该不该继续由贴身雷达接管。 */
    public static boolean stillEngaged(NumenPlayer companion, Player threat) {
        if (companion == null || threat == null) {
            return false;
        }
        if (!threat.isAlive() || threat.isRemoved() || threat.level() != companion.level()) {
            return false;
        }
        if (companion.getHealth() <= TaczConfig.pointBlankMinHp()) {
            return false;
        }
        double distance = companion.distanceTo(threat);
        if (distance > TaczConfig.pointBlankReleaseRange()) {
            return false;
        }
        try {
            if (!companion.hasLineOfSight(threat)) {
                return false;
            }
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
        // 权限/合法性每 tick 复核一次：主人收回权限、同伴被熔断时立刻释放
        return rejectTarget(companion, threat, false) == null;
    }

    /** 一行诊断（{@code /taczt reflex}）。 */
    public static String describe(NumenPlayer companion) {
        if (companion == null) {
            return "无";
        }
        StringBuilder out = new StringBuilder(160);
        out.append("贴身雷达=").append(enabled() ? "开" : "关")
                .append("（").append(TaczConfig.pvpEngage().id()).append("，≤")
                .append(String.format(Locale.ROOT, "%.0f", TaczConfig.pointBlankRange()))
                .append(" 格，释放 ")
                .append(String.format(Locale.ROOT, "%.0f", TaczConfig.pointBlankReleaseRange()))
                .append(" 格，HP>")
                .append(String.format(Locale.ROOT, "%.0f", TaczConfig.pointBlankMinHp()))
                .append("，压过撤退=").append(TaczConfig.pointBlankOverridesRetreat() ? "是" : "否")
                .append("）");
        String skip = LAST_SKIP.get(companion.getUUID());
        if (skip != null) {
            out.append(" ｜ 最近=").append(skip);
        }
        Long cooling = COOLDOWN_UNTIL.get(companion.getUUID());
        long now = now(companion);
        if (cooling != null && now < cooling) {
            out.append(" ｜ 冷却 ").append(cooling - now).append("t");
        }
        return out.toString();
    }

    public static void forget(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        COOLDOWN_UNTIL.remove(companion.getUUID());
        LAST_SKIP.remove(companion.getUUID());
        LAST_TARGET.remove(companion.getUUID());
    }

    // ------------------------------------------------------------------ 内部

    private static Hit remember(NumenPlayer companion, Hit hit) {
        if (!hit.trigger()) {
            LAST_SKIP.put(companion.getUUID(), hit.reason());
        }
        return hit;
    }

    private static boolean safeLos(NumenPlayer companion, Player player) {
        try {
            return companion.hasLineOfSight(player);
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    private static boolean isOwner(NumenPlayer companion, Player player) {
        try {
            ServerPlayer owner = companion.resolveOwnerPlayer();
            return owner != null && owner.getUUID().equals(player.getUUID());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** 主人保护：{@code pvp_ffa_owner=true} 或主人正在威胁她时，才允许打主人。 */
    private static boolean ownerMayBeAttacked(NumenPlayer companion, Player owner) {
        try {
            return TaczConfig.pvpFfaOwner() || BattleOrder.ownerIsThreat(companion, owner);
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    private static long now(NumenPlayer companion) {
        try {
            return companion.level().getGameTime();
        } catch (RuntimeException broken) {
            return 0L;
        }
    }
}
