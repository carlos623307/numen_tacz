package com.carlos.numen_tacz.combat;

import com.dwinovo.numen.entity.NumenPlayer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

/**
 * LKP（Last Known Position，最后已知位置）追踪。
 *
 * <h2>为什么需要它</h2>
 * 2026-11-21 假人 222 的实战反馈：目标一脱离视野 / 跑出射程，战斗状态马上被清掉，
 * 模型下一轮只能看到空 {@code <targets>}，于是一个人站在原地「忘掉」刚才的对手。
 * 现在每个同伴维护一张 10 秒的目标位置表：
 * <ul>
 *   <li><b>只在真的看见时更新</b>：{@link #see} 由「视线通畅的扫描」「反射里看见威胁」
 *       「追击中看见目标」「刚被谁打中」四处调用，隔着墙的当前位置不会刷新；</li>
 *   <li><b>10 秒过期</b>：{@link #TTL_TICKS}=200；到期自动移除；</li>
 *   <li><b>进提示词</b>：{@code <targets>} 里以 {@code ghost="true" lkp="x,y,z" age="3.4s"}
 *       出现，模型可以 {@code tacz.move.pursue({x=..,y=..,z=..})} 追到那个点再重新扫描；</li>
 *   <li><b>可被追击任务刷新</b>：{@link #find}/{@link #nearestTo} 让 {@code PursueTask}
 *       在追击途中把目标点更新到“最新一次看见”的位置（2026-11-22 任务③）。</li>
 * </ul>
 *
 * <p>只读：不驱动任何任务、不改战斗状态，只是记忆。
 */
public final class LastKnown {
    /** 保留 200 tick = 10 秒（用户口径）。 */
    public static final int TTL_TICKS = 200;
    /** 每具身体最多记 8 个目标，防止长期混战无限膨胀。 */
    private static final int MAX_GHOSTS = 8;

    private static final Map<UUID, Map<String, Ghost>> GHOSTS = new ConcurrentHashMap<>();

    private LastKnown() {
    }

    /**
     * 一个「最后看见」的目标。
     *
     * @param key       稳定键：玩家是 {@code p:<uuid>}，其它实体是 {@code e:<entityId>}
     * @param dimension 看见时所在的维度；跨维度的目标不写入，也不参与追击
     */
    public record Ghost(String key, String name, String kind, boolean player, UUID playerId, int entityId,
                        double x, double y, double z, long seenTick, float hp,
                        ResourceKey<Level> dimension) {
        public long age(NumenPlayer her) {
            return Math.max(0L, now(her) - this.seenTick);
        }

        public double distanceTo(NumenPlayer her) {
            try {
                return Math.sqrt(her.distanceToSqr(this.x, this.y, this.z));
            } catch (RuntimeException broken) {
                return 0.0D;
            }
        }

        public boolean fresh(NumenPlayer her) {
            return age(her) <= TTL_TICKS;
        }

        public String pos() {
            return String.format(Locale.ROOT, "%.1f,%.1f,%.1f", this.x, this.y, this.z);
        }

        /** 这条记忆是不是她当前维度里的（跨维度时不能拿坐标去追）。 */
        public boolean sameDimension(NumenPlayer her) {
            if (her == null || this.dimension == null) {
                return false;
            }
            try {
                return this.dimension.equals(her.level().dimension());
            } catch (RuntimeException broken) {
                return false;
            }
        }
    }

    /**
     * 看见一个目标：更新它的最后已知位置。
     *
     * @param visible 必须是真的看见（LOS 通 / 刚被打中 / 追击中看见）；false 时不刷新，
     *                避免隔着墙“全知”地更新位置
     */
    public static void see(NumenPlayer her, LivingEntity target, boolean visible) {
        if (!visible || her == null || target == null || !target.isAlive() || target.isRemoved()) {
            return;
        }
        try {
            // 跨维度不记：否则追到一半拿“另一个世界”的坐标去寻路，任务会直接失败
            if (target.level() != her.level()) {
                return;
            }
            String key = keyOf(target);
            long now = now(her);
            Ghost ghost = new Ghost(key,
                    target.getName().getString(),
                    target instanceof Player ? "player" : "mob",
                    target instanceof Player,
                    target instanceof Player player ? player.getUUID() : null,
                    target.getId(), target.getX(), target.getY(), target.getZ(), now,
                    target.getHealth(), target.level().dimension());
            Map<String, Ghost> map = GHOSTS.computeIfAbsent(her.getUUID(), ignored -> new ConcurrentHashMap<>());
            map.put(key, ghost);
            prune(her, map);
        } catch (RuntimeException | LinkageError broken) {
            // 记忆失败绝不能影响战斗
        }
    }

    /** 刚被打中：枪手的位置一定是已知的（即使这一刻隔着墙）。 */
    public static void hurtBy(NumenPlayer her, LivingEntity attacker) {
        see(her, attacker, true);
    }

    /** 当前还没过期的 ghost，按「最近看见」排序。 */
    public static List<Ghost> ghosts(NumenPlayer her) {
        if (her == null) {
            return List.of();
        }
        Map<String, Ghost> map = GHOSTS.get(her.getUUID());
        if (map == null || map.isEmpty()) {
            return List.of();
        }
        prune(her, map);
        List<Ghost> out = new ArrayList<>(map.values());
        out.sort(Comparator.comparingLong((Ghost g) -> -g.seenTick()));
        return out;
    }

    public static Optional<Ghost> latest(NumenPlayer her) {
        return ghosts(her).stream().findFirst();
    }

    /** 某个玩家 UUID 的 ghost（会话判断用）。 */
    public static Optional<Ghost> player(NumenPlayer her, UUID targetUuid) {
        if (targetUuid == null) {
            return Optional.empty();
        }
        return ghosts(her).stream()
                .filter(g -> targetUuid.equals(g.playerId()))
                .findFirst();
    }

    /** 按稳定键取一条还没过期的记忆（追击任务刷新用）。 */
    public static Optional<Ghost> find(NumenPlayer her, String key) {
        if (her == null || key == null) {
            return Optional.empty();
        }
        Map<String, Ghost> map = GHOSTS.get(her.getUUID());
        if (map == null) {
            return Optional.empty();
        }
        Ghost ghost = map.get(key);
        if (ghost == null) {
            return Optional.empty();
        }
        if (!ghost.fresh(her)) {
            map.remove(key, ghost);
            return Optional.empty();
        }
        return Optional.of(ghost);
    }

    /**
     * 离某个坐标最近、且在同一维度内的一条记忆（±{@code tolerance} 格）。
     *
     * <p>模型调 {@code tacz.move.pursue({x,y,z})} 时只给坐标，不给实体 id；
     * 追击任务用它在启动时反查“这是在追谁”，之后才能持续刷新到同一目标的新位置。
     */
    public static Optional<Ghost> nearestTo(NumenPlayer her, double x, double y, double z, double tolerance) {
        if (her == null) {
            return Optional.empty();
        }
        double max = Math.max(0.5D, tolerance);
        Ghost best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Ghost ghost : ghosts(her)) {
            if (!ghost.sameDimension(her)) {
                continue;
            }
            double dx = ghost.x() - x;
            double dy = ghost.y() - y;
            double dz = ghost.z() - z;
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (distance <= max && distance < bestDistance) {
                best = ghost;
                bestDistance = distance;
            }
        }
        return Optional.ofNullable(best);
    }

    /** 最近一次「看见任何目标」的 tick；从没看见过返回 0。 */
    public static long lastSeenTick(NumenPlayer her) {
        return latest(her).map(Ghost::seenTick).orElse(0L);
    }

    public static boolean hasFresh(NumenPlayer her) {
        return latest(her).map(g -> g.fresh(her)).orElse(false);
    }

    public static void forget(NumenPlayer her) {
        if (her != null) {
            GHOSTS.remove(her.getUUID());
        }
    }

    /** 稳定键：玩家按 UUID，其它实体按 entityId。 */
    public static String keyOf(LivingEntity target) {
        return target instanceof Player player ? "p:" + player.getUUID() : "e:" + target.getId();
    }

    private static void prune(NumenPlayer her, Map<String, Ghost> map) {
        long now = now(her);
        map.entrySet().removeIf(entry -> now - entry.getValue().seenTick() > TTL_TICKS);
        while (map.size() > MAX_GHOSTS) {
            String oldest = null;
            long oldestTick = Long.MAX_VALUE;
            for (Map.Entry<String, Ghost> entry : map.entrySet()) {
                if (entry.getValue().seenTick() < oldestTick) {
                    oldestTick = entry.getValue().seenTick();
                    oldest = entry.getKey();
                }
            }
            if (oldest == null) {
                break;
            }
            map.remove(oldest);
        }
    }

    private static long now(NumenPlayer her) {
        try {
            return her.level().getGameTime();
        } catch (RuntimeException broken) {
            return 0L;
        }
    }
}
