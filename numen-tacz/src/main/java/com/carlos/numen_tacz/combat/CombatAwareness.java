package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.GunCombat;
import com.carlos.numen_tacz.gun.GunStack;
import com.carlos.numen_tacz.gun.TaczGate;
import com.dwinovo.numen.entity.NumenPlayer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/**
 * 每轮注入给大模型的「战场感官」：{@code <targets>} + {@code <combat>}。
 *
 * <h2>为什么需要它</h2>
 * {@code BodyVitals} 只告诉模型「她自己」的血量/饥饿，{@code TaczApi.bodyState} 只告诉它「手里的枪」。
 * 模型看不到 24 格内谁在逼近、谁拿着枪、谁正在举镜瞄她 —— 于是只能等主人报点，或者等受伤事件，
 * 反应天然慢半拍（用户说的“后手接招”）。
 *
 * <p>这个片段把目标的 **id / 类型 / 名字 / 距离 / 血量 / 手持武器 / 是否正在瞄准她** 直接送进提示词，
 * 模型下一轮就能直接 {@code tacz.gun.fire_at(id, {shots = 3})} / {@code tacz.move.strafe()} /
 * {@code tacz.move.pursue(id)}，不用先花一次 {@code numen.scan.entities}。
 *
 * <h2>token 预算</h2>
 * 最多展开 3 个目标（按「正在瞄准 > 有枪威胁 > 距离」排序），其余只给 {@code count}；
 * 没有目标时只输出一个空标签。这样每轮多几十到一百多字符，不会把 36 格背包/全部实体展开。
 *
 * <p>只读：不改任何游戏状态，也不改 {@link PvpMemory} 的愤怒值/阈值。
 */
public final class CombatAwareness {
    /** 用户拍板的感官半径（格）。 */
    public static final double RANGE = 24.0D;
    /** 展开给模型的目标数上限；再多只报数量。 */
    public static final int MAX_TARGETS = 3;
    /** last_attacker 也只在这么远内才展开。 */
    private static final double ATTACKER_RANGE = 32.0D;
    /** 感官半径的上限：P3 2026-11-22 从 48 提到 64（远处枪手也要进提示词）。 */
    private static final double MAX_RANGE_CAP = 64.0D;
    /** 提示词里最多列 2 个 LKP ghost，避免 token 膨胀。 */
    private static final int MAX_GHOSTS = 2;

    private CombatAwareness() {
    }

    /**
     * 本轮实际扫描半径 = max(24, pvp_range)，上限 64。
     *
     * <p>2026-11-21 实测：PVP 里 B0MBIES 在 27 / 31.7 / 35.3 / 41.7 格开枪打她，
     * 而 {@code <targets>} 只扫 24 格 —— 模型那一轮看到的是 {@code count="0"}，
     * {@code PromptRelay} 也因此判定“没有目标”而不推送简报。现在与 {@code pvp_range}
     * （默认 64、下限 48）对齐；仍然只展开 3 个，其余用 {@code <others>} 压距离。
     */
    public static double effectiveRange(NumenPlayer her) {
        try {
            return Math.min(MAX_RANGE_CAP, Math.max(RANGE, TaczConfig.pvpRange()));
        } catch (RuntimeException | LinkageError broken) {
            return RANGE;
        }
    }

    /** {@code contributeBodyState} 的回调；出错返回空串，绝不阻塞状态同步。 */
    public static String describe(NumenPlayer her) {
        try {
            List<Snapshot> targets = scan(her);
            StringBuilder out = new StringBuilder(320);
            out.append("<targets count=\"").append(targets.size())
                    .append("\" shown=\"").append(Math.min(targets.size(), MAX_TARGETS))
                    .append("\" range=\"").append(fmt(effectiveRange(her))).append('"');
            List<LastKnown.Ghost> ghosts = ghostsNotIn(her, targets);
            if (!ghosts.isEmpty()) {
                out.append(" ghosts=\"").append(ghosts.size()).append('"');
            }
            out.append('>');
            for (int i = 0; i < targets.size() && i < MAX_TARGETS; i++) {
                appendTarget(out, targets.get(i));
            }
            // 超出展开上限的敌人：至少把「名字:距离」压缩列出，满足“所有敌对玩家距离”的需求
            if (targets.size() > MAX_TARGETS) {
                out.append("<others>");
                for (int i = MAX_TARGETS; i < targets.size() && i < MAX_TARGETS + 5; i++) {
                    Snapshot extra = targets.get(i);
                    out.append(xml(extra.name)).append(':').append(fmt(extra.distance)).append(' ');
                }
                out.append("</others>");
            }
            // LKP：目标不在 24/48 格内或已经看不见了，但 10 秒内见过 → 给模型一个可追的点
            for (int i = 0; i < ghosts.size() && i < MAX_GHOSTS; i++) {
                appendGhost(out, her, ghosts.get(i));
            }
            out.append("</targets>");
            appendCombat(out, her, targets);
            return out.toString();
        } catch (RuntimeException broken) {
            // 感官算不出来不能影响 numen 的 prompt 组装
            return "";
        }
    }

    /** 一行给人看的摘要，给 {@code /taczt pvp} / 日志用。 */
    public static String summary(NumenPlayer her) {
        try {
            List<Snapshot> targets = scan(her);
            if (targets.isEmpty()) {
                return "24 格内没有目标";
            }
            Snapshot top = targets.get(0);
            return top.name + "（" + fmt(top.distance) + " 格，"
                    + (top.aiming ? "正在瞄她" : top.attacked ? "刚打过她" : "未瞄准")
                    + "，武器 " + top.weapon + "）";
        } catch (RuntimeException broken) {
            return "读不到";
        }
    }

    private static List<Snapshot> scan(NumenPlayer her) {
        List<Snapshot> out = new ArrayList<>();
        ServerPlayer owner = safeOwner(her);
        double range = effectiveRange(her);
        for (LivingEntity entity : her.level().getEntitiesOfClass(
                LivingEntity.class,
                her.getBoundingBox().inflate(range),
                candidate -> candidate != her && candidate.isAlive() && candidate.isPickable()
                        && (candidate instanceof Enemy || candidate instanceof Player))) {
            if (entity instanceof NumenPlayer other && !CompanionTargets.allowed(her, other)) {
                // Q1（2026-11-29）：同伴互打默认关闭 / 未同意 / 被击杀抑制时，
                // 仍然不把别的 numen 同伴当敌人（行为与今天完全一致）。
                continue;
            }
            if (entity instanceof Player player && (player.isCreative() || player.isSpectator())) {
                continue;
            }
            double distance = her.distanceTo(entity);
            if (distance > range) {
                continue;
            }
            Snapshot snapshot = new Snapshot();
            snapshot.entity = entity;
            snapshot.name = entity.getName().getString();
            snapshot.distance = distance;
            snapshot.hp = entity.getHealth();
            snapshot.maxHp = entity.getMaxHealth();
            snapshot.weapon = weaponOf(entity);
            snapshot.kind = entity instanceof NumenPlayer ? "companion"
                    : entity instanceof Player ? "player" : "mob";
            snapshot.companionOwner = entity instanceof NumenPlayer other ? ownerNameOf(other) : "";
            snapshot.los = her.hasLineOfSight(entity);
            // LKP：只有真的看见（或已贴脸）才更新最后已知位置；隔着墙不刷新
            LastKnown.see(her, entity, snapshot.los || distance <= 6.0D);
            snapshot.owner = owner != null && entity.getUUID().equals(owner.getUUID());
            if (entity instanceof Player player) {
                snapshot.aiming = aimingAt(her, player);
                // attacked_me：枪械伤害不经过 Player.attack()，只看 getLastHurtMob 会永远是 false；
                // 两边都看（她刚被谁打 + 谁刚打了她）才覆盖 TACZ 弹丸。
                snapshot.attacked = player == her.getLastHurtByMob()
                        || player.getLastHurtMob() == her;
                snapshot.anger = (int) Math.round(PvpMemory.anger(her, player));
                snapshot.gunThreat = PvpMemory.forceGuns(her, player);
            } else if (entity instanceof Mob mob) {
                snapshot.aiming = mob.getTarget() == her;
            }
            out.add(snapshot);
        }
        out.sort(Comparator
                .comparing((Snapshot s) -> !s.aiming)
                .thenComparing(s -> !s.gunThreat)
                .thenComparingDouble(s -> s.distance));
        return out;
    }

    /** 10 秒内见过、但现在不在活目标列表里的目标（跑出范围/躲到墙后）。 */
    private static List<LastKnown.Ghost> ghostsNotIn(NumenPlayer her, List<Snapshot> targets) {
        List<LastKnown.Ghost> out = new ArrayList<>();
        for (LastKnown.Ghost ghost : LastKnown.ghosts(her)) {
            boolean live = false;
            for (Snapshot snapshot : targets) {
                if (snapshot.entity.getId() == ghost.entityId()) {
                    live = true;
                    break;
                }
            }
            if (!live) {
                out.add(ghost);
            }
        }
        return out;
    }

    /** {@code <t kind="player" name="Steve" ghost="true" lkp="x,y,z" age="3.4s" dist="41.2"/>} */
    private static void appendGhost(StringBuilder out, NumenPlayer her, LastKnown.Ghost ghost) {
        out.append("<t kind=\"").append(ghost.kind()).append('"')
                .append(" name=\"").append(xml(ghost.name())).append('"')
                .append(" ghost=\"true\"")
                .append(" lkp=\"").append(ghost.pos()).append('"')
                .append(" age=\"").append(String.format(Locale.ROOT, "%.1f", ghost.age(her) / 20.0D))
                .append("s\"")
                .append(" dist=\"").append(fmt(ghost.distanceTo(her))).append('"')
                .append("/>");
    }

    private static void appendTarget(StringBuilder out, Snapshot s) {        out.append("<t id=\"").append(s.entity.getId()).append('"')
                .append(" kind=\"").append(s.kind).append('"')
                .append(" name=\"").append(xml(s.name)).append('"')
                .append(" dist=\"").append(fmt(s.distance)).append('"')
                .append(" hp=\"").append(fmt(s.hp)).append('"')
                .append(" max_hp=\"").append(fmt(s.maxHp)).append('"')
                .append(" weapon=\"").append(xml(s.weapon)).append('"')
                .append(" aiming_me=\"").append(s.aiming).append('"');
        if (s.attacked) {
            out.append(" attacked_me=\"true\"");
        }
        if (s.owner) {
            out.append(" owner=\"true\"");
        }
        if ("companion".equals(s.kind) && !s.companionOwner.isEmpty()) {
            out.append(" companion_owner=\"").append(xml(s.companionOwner)).append('"');
        }
        if ("player".equals(s.kind) || "companion".equals(s.kind)) {
            out.append(" anger=\"").append(s.anger).append('"');
            if (s.gunThreat) {
                out.append(" gun_threat=\"true\"");
            }
        }
        out.append(" los=\"").append(s.los ? "clear" : "blocked").append("\"/>");
    }

    private static void appendCombat(StringBuilder out, NumenPlayer her, List<Snapshot> targets) {
        String threat = "none";
        if (!targets.isEmpty()) {
            if (targets.get(0).gunThreat) {
                threat = "gun_threat";
            } else if (targets.get(0).aiming) {
                threat = "aimed";
            } else if (targets.get(0).attacked) {
                threat = "melee";
            }
        }
        LivingEntity lastAttacker = her.getLastHurtByMob();
        out.append("<combat threat=\"").append(threat).append('"')
                .append(" contacts=\"").append(targets.size()).append('"')
                .append(CombatSession.promptAttrs(her));
        if (!targets.isEmpty()) {
            Snapshot top = targets.get(0);
            out.append(" top=\"").append(top.entity.getId()).append('"')
                    .append(" in_ring=\"").append(top.distance >= GunCombat.MIN_RANGE
                            && top.distance <= GunCombat.MAX_RANGE).append('"');
        }
        if (lastAttacker != null && lastAttacker != her) {
            out.append(" last_attacker=\"").append(xml(lastAttacker.getName().getString())).append('"');
            if (lastAttacker.level() == her.level()) {
                double distance = her.distanceTo(lastAttacker);
                out.append(" last_attacker_dist=\"").append(fmt(distance)).append('"');
                out.append(" last_attacker_aiming=\"")
                        .append(lastAttacker instanceof Player player && aimingAt(her, player)).append('"');
            }
        }
        // LKP：最近一个 10 秒内见过的位置，模型可以直接 pursue 过去再重新扫描
        LastKnown.latest(her).ifPresent(ghost -> out
                .append(" lkp_name=\"").append(xml(ghost.name())).append('"')
                .append(" lkp_pos=\"").append(ghost.pos()).append('"')
                .append(" lkp_age=\"").append(String.format(Locale.ROOT, "%.1f", ghost.age(her) / 20.0D))
                .append("s\""));
        out.append("/>");
    }

    /** 玩家是否正在用远程武器瞄她（精确 ADS + 射线，见 {@link AimProbe}）。 */
    private static boolean aimingAt(NumenPlayer her, Player player) {
        return AimProbe.aimedAt(player, her);
    }

    private static String weaponOf(LivingEntity entity) {
        ItemStack main = entity.getMainHandItem();
        if (main.isEmpty()) {
            return "fist";
        }
        if (TaczGate.present()) {
            try {
                var gun = GunStack.read(main, null);
                if (gun.isPresent()) {
                    return gun.get().gunId();
                }
            } catch (RuntimeException | LinkageError ignored) {
                // 退回普通物品 id
            }
        }
        return BuiltInRegistries.ITEM.getKey(main.getItem()).toString();
    }

    private static ServerPlayer safeOwner(NumenPlayer her) {
        try {
            return her.resolveOwnerPlayer();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** 同伴目标的主人显示名（读不到就给空串，绝不抛进提示词组装）。 */
    private static String ownerNameOf(NumenPlayer companion) {
        try {
            ServerPlayer owner = companion.resolveOwnerPlayer();
            return owner == null ? "" : owner.getName().getString();
        } catch (RuntimeException | LinkageError ignored) {
            return "";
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

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    /** 扫描时先算好，排序/渲染不再重复读实体。 */
    private static final class Snapshot {
        private LivingEntity entity;
        private String kind = "mob";
        private String name = "";
        private double distance;
        private float hp;
        private float maxHp;
        private String weapon = "fist";
        private boolean aiming;
        private boolean attacked;
        private boolean owner;
        /** 目标是同伴时，它主人的名字（{@code <t kind="companion" companion_owner="…">}）。 */
        private String companionOwner = "";
        private boolean gunThreat;
        private boolean los;
        private int anger;
    }
}
