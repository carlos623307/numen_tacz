package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.dwinovo.numen.entity.InputDriver;
import com.dwinovo.numen.entity.NumenPlayer;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * P2（2026-11-29 第二轮）：<b>受击记忆</b>——「我被谁、从哪个方向打了」。
 *
 * <h2>为什么需要它</h2>
 * 原来 {@code CombatReflex.onHurt} 只在「攻击者能被解析成玩家」时才记 {@code GUN_HURT}；
 * 一旦攻击者解析失败（TACZ 弹丸没有 owner、射手被打死、切维度），
 * {@code canRun} 会每 tick 直接 {@code deny("有枪伤记忆但找不到枪手")}，
 * 直到 60 tick（3 秒）记忆过期 —— 这就是实测里「中远距离背后中枪后傻愣几秒」。
 *
 * <p>现在把「受击」本身记下来，<b>无论攻击者是否可解析</b>：
 * <ol>
 *   <li>{@link DamageSource#getSourcePosition()}（弹丸命中位置）——背身中枪也能知道子弹从哪来；</li>
 *   <li>攻击者实体的眼位 —— 能解析时最准；</li>
 *   <li>{@link LastKnown} 的最后已知位置 —— 都没了时的兜底方向。</li>
 * </ol>
 * 这三个来源构成 {@link #facePoint}，用于<b>受击当 tick 强制转身</b>与盲躲避敌。
 *
 * <h2>只读边界</h2>
 * 除 {@link #faceNow}（只设朝向，不改速度/不改任务）外，本类不改任何战斗状态。
 */
public final class Impact {
    /** 记忆时长（tick）：5 秒，比 GUN_HURT 的 3 秒长，覆盖「换弹/走位后再露头」。 */
    private static final int MEMORY_TICKS = 100;
    /** 盲躲避敌时，弹道来向附近多远内的玩家算「射手本人」。 */
    private static final double SOURCE_MATCH_RANGE = 8.0D;

    private static final Map<UUID, Entry> MEMORY = new HashMap<>();

    private Impact() {
    }

    /**
     * 一次受击。
     *
     * @param attackerId 攻击者实体 id（-1 = 解析失败）
     * @param kind       伤害源分类（GUN / MELEE / …，来自 {@link ThreatSource}）
     * @param sourcePos  弹道来向（{@link DamageSource#getSourcePosition()}，可能为 null）
     * @param gun        是否"枪类"伤害（分类失败但弹丸是枪弹时也记 true）
     * @param atTick     受击 tick
     * @param untilTick  记忆截止 tick
     */
    public record Entry(int attackerId, String kind, Vec3 sourcePos, boolean gun,
                        long atTick, long untilTick) {
        public boolean fresh(long now) {
            return now <= untilTick;
        }

        public boolean hasAttacker() {
            return attackerId >= 0;
        }
    }

    /**
     * 记一次受击（{@code onHurt} 调用，**永远不因为 attacker == null 而丢弃**）。
     *
     * @param attacker 能解析出来的攻击者；null 时仍会记录弹道来向
     * @param kind     {@link ThreatSource.Info#kind()} 的名字；null 用 "OTHER"
     * @param gunLike  是否枪类伤害（弹丸类型判定，不依赖攻击者）
     */
    public static void note(NumenPlayer victim, DamageSource source, Player attacker, String kind,
                            boolean gunLike) {
        if (victim == null) {
            return;
        }
        try {
            long now = victim.level().getGameTime();
            Vec3 sourcePos = null;
            if (source != null) {
                try {
                    sourcePos = source.getSourcePosition();
                } catch (RuntimeException ignored) {
                    // 某些自定义伤害源不实现位置，忽略
                }
            }
            if (sourcePos == null && attacker != null) {
                sourcePos = attacker.getEyePosition();
            }
            int attackerId = attacker == null ? -1 : attacker.getId();
            MEMORY.put(victim.getUUID(),
                    new Entry(attackerId, kind == null ? "OTHER" : kind, sourcePos, gunLike, now,
                            now + MEMORY_TICKS));
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 受击记忆写入失败：{}", broken.toString());
        }
    }

    /** 兼容旧签名（默认按 kind 判断是否枪类）。 */
    public static void note(NumenPlayer victim, DamageSource source, Player attacker, String kind) {
        note(victim, source, attacker, kind, "GUN".equals(kind));
    }

    /** 最近一次仍在有效期内（5 秒）的受击。 */
    public static Optional<Entry> latest(NumenPlayer victim) {
        if (victim == null) {
            return Optional.empty();
        }
        Entry entry = MEMORY.get(victim.getUUID());
        if (entry == null) {
            return Optional.empty();
        }
        try {
            if (!entry.fresh(victim.level().getGameTime())) {
                MEMORY.remove(victim.getUUID());
                return Optional.empty();
            }
        } catch (RuntimeException broken) {
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    /**
     * 受击瞬间的转向锚点：攻击者眼位 → 弹道来向 → LKP → 空。
     *
     * <p>受击当 tick 就 {@link #faceNow}：背身中枪也能立刻转头，不再等反射被选中。
     */
    public static Vec3 facePoint(NumenPlayer victim, Entry entry) {
        if (victim == null) {
            return null;
        }
        if (entry != null && entry.hasAttacker()) {
            try {
                var entity = victim.level().getEntity(entry.attackerId());
                if (entity != null && entity.level() == victim.level()) {
                    return entity.getEyePosition();
                }
            } catch (RuntimeException ignored) {
                // 读不到实体就退到弹道来向
            }
        }
        if (entry != null && entry.sourcePos() != null) {
            return entry.sourcePos();
        }
        try {
            return LastKnown.latest(victim)
                    .filter(ghost -> ghost.sameDimension(victim))
                    .map(ghost -> new Vec3(ghost.x(), ghost.y(), ghost.z()))
                    .orElse(null);
        } catch (RuntimeException | LinkageError broken) {
            return null;
        }
    }

    /** 受击当 tick 强制转身（只设朝向，不改速度/任务）。 */
    public static void faceNow(NumenPlayer victim) {
        if (victim == null) {
            return;
        }
        try {
            Vec3 point = latest(victim).map(entry -> facePoint(victim, entry)).orElse(null);
            if (point != null) {
                InputDriver.face(victim, point);
            }
        } catch (RuntimeException | LinkageError broken) {
            // 转向失败不影响任何战斗逻辑
        }
    }

    /** 解析出「打我的人」（活着、同维度）。 */
    public static Player resolveAttacker(NumenPlayer victim, Entry entry) {
        if (victim == null || entry == null || !entry.hasAttacker()) {
            return null;
        }
        try {
            var entity = victim.level().getEntity(entry.attackerId());
            if (entity instanceof Player player && player.isAlive() && !player.isRemoved()
                    && player.level() == victim.level() && player != victim) {
                return player;
            }
        } catch (RuntimeException ignored) {
            // 实体被移除/换维度
        }
        return null;
    }

    /**
     * 盲躲避敌：优先射手本人；其次（受限模式）弹道来向附近的可见玩家；再次全半径最近合法玩家。
     *
     * @param restricted true = retaliate 模式：只打射手本人 / 弹道来向 {@value #SOURCE_MATCH_RANGE}
     *                   格内的可见玩家，绝不朝陌生方向开火
     */
    public static Player findAggressor(NumenPlayer victim, Entry entry, boolean restricted) {
        if (victim == null) {
            return null;
        }
        Player resolved = resolveAttacker(victim, entry);
        if (resolved != null && PointBlank.rejectTarget(victim, resolved, true) == null) {
            return resolved;
        }
        double range = restricted
                ? SOURCE_MATCH_RANGE
                : TaczConfig.blindEvadeScanRadius();
        Vec3 anchor = restricted
                ? (entry != null && entry.sourcePos() != null ? entry.sourcePos()
                        : facePoint(victim, entry))
                : null;
        try {
            List<? extends Player> players = victim.level().players();
            Player best = null;
            double bestDistance = Double.MAX_VALUE;
            for (Player player : players) {
                if (player == null || player == victim) {
                    continue;
                }
                double distance = victim.distanceTo(player);
                if (restricted) {
                    if (anchor == null) {
                        continue; // 连方向都没有：受限模式不乱打
                    }
                    if (distance > TaczConfig.blindEvadeScanRadius()
                            || player.distanceToSqr(anchor) > range * range) {
                        continue;
                    }
                } else if (distance > range) {
                    continue;
                }
                if (PointBlank.rejectTarget(victim, player, true) != null) {
                    continue;
                }
                if (distance < bestDistance) {
                    best = player;
                    bestDistance = distance;
                }
            }
            return best;
        } catch (RuntimeException | LinkageError broken) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 纯逻辑（离线自测）

    /**
     * 扫视角度：找不到任何方向时，按 0°/120°/240° 循环转头搜索。
     *
     * @param step 第几步（从 0 开始）
     * @return 相对当前朝向上叠加的 yaw 偏移（度）
     */
    public static double sweepYaw(int step) {
        int index = Math.floorMod(step, 3);
        return switch (index) {
            case 1 -> 120.0D;
            case 2 -> 240.0D;
            default -> 0.0D;
        };
    }

    /** 从 A 到 B 的朝向角（度，Minecraft 约定：-Z 为 0，顺时针）。 */
    public static double bearing(double fromX, double fromZ, double toX, double toZ) {
        double dx = toX - fromX;
        double dz = toZ - fromZ;
        if (Math.abs(dx) < 1.0E-6D && Math.abs(dz) < 1.0E-6D) {
            return 0.0D;
        }
        return Math.toDegrees(Math.atan2(dz, dx)) - 90.0D;
    }

    // ------------------------------------------------------------------ 诊断

    /** 一行诊断（给 {@code /taczt reflex}）。 */
    public static String describe(NumenPlayer victim) {
        Optional<Entry> latest = latest(victim);
        if (latest.isEmpty()) {
            return "无受击记忆";
        }
        Entry entry = latest.get();
        long now = victim.level().getGameTime();
        StringBuilder out = new StringBuilder(140);
        out.append("受击=").append(entry.kind());
        out.append(entry.hasAttacker() ? "（实体 #" + entry.attackerId() + "）" : "（实体未知）");
        if (entry.sourcePos() != null) {
            out.append(String.format(Locale.ROOT, " 来向=%.1f,%.1f,%.1f",
                    entry.sourcePos().x, entry.sourcePos().y, entry.sourcePos().z));
        } else {
            out.append(" 来向=未知");
        }
        out.append(" ").append(Math.max(0L, now - entry.atTick())).append("t 前");
        Player resolved = resolveAttacker(victim, entry);
        out.append(" ｜ 解析=").append(resolved == null ? "失败" : resolved.getName().getString());
        return out.toString();
    }

    public static void clear(NumenPlayer victim) {
        if (victim != null) {
            MEMORY.remove(victim.getUUID());
        }
    }

    public static void clearAll() {
        MEMORY.clear();
    }
}
