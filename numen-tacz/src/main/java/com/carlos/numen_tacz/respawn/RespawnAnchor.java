package com.carlos.numen_tacz.respawn;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.TaczGate;
import com.dwinovo.numen.api.CompanionEvent;
import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.entity.CompanionRegistry;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.event.NumenEvents;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * numen 假人的「死亡重生点」修复（P2）。
 *
 * <h2>问题</h2>
 * 床 / {@code /spawnpoint} 其实已经把重生点写进了假人的 {@code ServerPlayer} 字段，并随
 * playerdata 保存；但 numen 的 {@code Companions.respawnDead} 只用
 * {@code owner.level() + owner.position()}，从不读这些字段。结果就是：床设了也白设，
 * 一死就回主人身边。
 *
 * <h2>做法</h2>
 * 不去 Mixin {@code setRespawnPosition}，也不写 NBT。利用 numen 公开的
 * {@link CompanionEvent#SPAWN}：{@code CompanionFactory.spawn} 已经 load 完 playerdata
 * 并 fire 了 SPAWN，此时 body 的 respawn 字段就是床的坐标。我们只做两件事：
 *
 * <ol>
 *   <li>只处理「死亡复活」：{@code CompanionRegistry.Entry.diedAt() > 0}。
 *       新召唤 / 普通 respawn 的 {@code diedAt == 0}，不传送，避免把新召唤的假人扔回旧床；</li>
 *   <li>校验绑定点：维度存在、区块加载、床/重生锚还在（forced 时放宽）、上方 1.8 格无碰撞、
 *       脚下有支撑。通过才 {@code teleportTo}；失败保留 numen 原来的「回主人身边」并写日志。</li>
 * </ol>
 *
 * <p>为什么不用 Mixin {@code Companions.respawnDead}：SPAWN 在 {@code respawnDead} 的
 * 同一次调用栈里、{@code markAlive()} 之前触发，时机正好；用公开事件比注入私有方法稳。
 * 如果以后 numen 改了 spawn 流程导致时机不对，再退回 Mixin 方案。
 *
 * <p>所有调用都在服务器主线程；TACZ 不参与本类的重生点逻辑。
 */
public final class RespawnAnchor {
    /** 床 / 重生锚的 `tacz_respawned` 事件类型（注册在 {@link #install}）。 */
    public static final String EVENT_RESPAWNED = "tacz_respawned";

    private static final double HALF_WIDTH = 0.3D;
    private static final double BODY_HEIGHT = 1.8D;

    private RespawnAnchor() {
    }

    /** 由 {@code NumenPlugins.register("tacz", ...)} 调用；与 TACZ 是否存在无关。 */
    public static void install(NumenApi numen) {
        try {
            numen.registerEventType(EVENT_RESPAWNED, false);
        } catch (RuntimeException alreadyThere) {
            // 事件类型是全局单例；重复注册/别的世界复用同一个 JVM 时不要因此拖垮整段注册
            NumenTacz.LOG.warn("[numen_tacz] 事件 {} 已登记，跳过：{}", EVENT_RESPAWNED, alreadyThere.toString());
        }
        numen.on(CompanionEvent.SPAWN, RespawnAnchor::onSpawn);
    }

    /**
     * {@link CompanionEvent#SPAWN} 回调：只处理死亡后的复活。
     *
     * <p>SPAWN 也会在首次召唤、手动 respawn、服务器重启恢复时触发；用 diedAt 区分，
     * 避免把「刚召唤到主人身边」的假人传送到上一次死前绑的床。
     */
    private static void onSpawn(NumenPlayer body) {
        try {
            if (body == null || !TaczConfig.respawnAtBed()) {
                return;
            }
            MinecraftServer server = body.getServer();
            if (server == null) {
                return;
            }

            CompanionRegistry.Entry entry = CompanionRegistry.get(server).find(body.getUUID());
            if (entry == null || entry.diedAt() <= 0L) {
                return; // 不是死亡复活
            }

            BlockPos point = body.getRespawnPosition();
            if (point == null) {
                NumenTacz.LOG.info("[numen_tacz] 重生点：{} 没有绑定点，按 numen 默认回主人身边",
                        body.getName().getString());
                return;
            }

            ResourceKey<Level> dimension = body.getRespawnDimension();
            ServerLevel level = dimension == null ? null : server.getLevel(dimension);
            if (level == null) {
                NumenTacz.LOG.warn("[numen_tacz] 重生点：{} 的绑定维度 {} 不存在，回退主人身边",
                        body.getName().getString(), dimension == null ? "null" : dimension.location());
                return;
            }

            // 绑定点所在区块未必加载；重生是低频操作，这里同步加载一次是值得的。
            if (!level.isLoaded(point)) {
                level.getChunkAt(point);
            }

            boolean forced = body.isRespawnForced();
            if (!isRespawnBlock(level, point) && !forced) {
                NumenTacz.LOG.info("[numen_tacz] 重生点：{} 的绑定点 {} 已不是床/重生锚（forced=false），回退主人身边",
                        body.getName().getString(), coords(point));
                return;
            }

            Vec3 spot = standingSpot(level, body, point);
            if (spot == null) {
                NumenTacz.LOG.info("[numen_tacz] 重生点：{} 的绑定点 {} 没有站立空间（被方块堵住），回退主人身边",
                        body.getName().getString(), coords(point));
                return;
            }

            body.teleportTo(level, spot.x, spot.y, spot.z, body.getYRot(), 0.0F);
            NumenTacz.LOG.info("[numen_tacz] 重生点：{} 在绑定点 {} @ {} 复活（{}）",
                    body.getName().getString(), coords(point), dimension.location(),
                    forced ? "forced" : "床/重生锚");

            notifyOwner(body, point, dimension);
            emitRespawned(body, point, dimension);

            if (TaczConfig.respawnReload()) {
                try {
                    if (TaczGate.present()) {
                        RespawnReload.schedule(body);
                    }
                } catch (Throwable broken) {
                    // 自动换弹失败不能影响复活本身
                    NumenTacz.LOG.warn("[numen_tacz] 复活后自动换弹排程失败：{}", broken.toString());
                }
            }
        } catch (Throwable broken) {
            // 重生回调里任何异常都不能把 numen 的 spawn 流程弄崩
            NumenTacz.LOG.error("[numen_tacz] 处理绑定点重生时出错（本次保留 numen 默认行为）", broken);
        }
    }

    /**
     * 绑定点上方 1.8 格是否站得下，脚下是否有支撑。
     *
     * <p>床/重生锚本身占一格（床的碰撞高度约 0.56），所以从 {@code point.above()} 起算，
     * 而不是把脚放进床里；这比原版 +0.1 略高，但视觉上就是站在床上，且不会卡进方块。
     */
    private static Vec3 standingSpot(ServerLevel level, NumenPlayer body, BlockPos point) {
        BlockPos feet = point.above();
        if (!hasSupport(level, feet)) {
            return null;
        }
        AABB box = new AABB(
                feet.getX() + HALF_WIDTH, feet.getY(), feet.getZ() + HALF_WIDTH,
                feet.getX() + 1.0D - HALF_WIDTH, feet.getY() + BODY_HEIGHT,
                feet.getZ() + 1.0D - HALF_WIDTH);
        if (!level.noCollision(body, box)) {
            return null;
        }
        return new Vec3(feet.getX() + 0.5D, feet.getY(), feet.getZ() + 0.5D);
    }

    /** 脚下至少要有碰撞体积（床/锚/地板），避免 forced 点变成空中坠落。 */
    private static boolean hasSupport(ServerLevel level, BlockPos feet) {
        BlockPos below = feet.below();
        BlockState state = level.getBlockState(below);
        return !state.getCollisionShape(level, below).isEmpty();
    }

    /** 绑定点是不是还能用的床/重生锚（重生锚还要有充能）。forced 时允许方块已消失，但仍要过站立校验。 */
    private static boolean isRespawnBlock(ServerLevel level, BlockPos point) {
        BlockState state = level.getBlockState(point);
        if (state.is(BlockTags.BEDS)) {
            return true;
        }
        if (state.getBlock() instanceof RespawnAnchorBlock) {
            return state.getValue(RespawnAnchorBlock.CHARGE) > 0;
        }
        return false;
    }

    private static void notifyOwner(NumenPlayer body, BlockPos point, ResourceKey<Level> dimension) {
        try {
            ServerPlayer owner = body.resolveOwnerPlayer();
            if (owner != null) {
                owner.sendSystemMessage(Component.literal("[numen_tacz] "
                        + body.getName().getString() + " 在绑定的重生点复活："
                        + coords(point) + " @ " + dimension.location()));
            }
        } catch (RuntimeException ignored) {
            // 主人可能离线/切维度，聊天失败不影响复活
        }
    }

    private static void emitRespawned(NumenPlayer body, BlockPos point, ResourceKey<Level> dimension) {
        try {
            NumenEvents.emit(body, EVENT_RESPAWNED,
                    Map.of("x", Integer.toString(point.getX()),
                            "y", Integer.toString(point.getY()),
                            "z", Integer.toString(point.getZ()),
                            "dimension", dimension.location().toString()),
                    "你重生在绑定的重生点 " + coords(point) + "（" + dimension.location() + "）。"
                            + "如果主人不在身边，这是你自己的床，不是主人把你丢下了。",
                    false);
        } catch (RuntimeException broken) {
            // 事件发不出去不影响复活；事件类型已在 install 注册
            NumenTacz.LOG.warn("[numen_tacz] 发送 tacz_respawned 事件失败：{}", broken.toString());
        }
    }

    /** {@code /taczt respawn} 的一行描述。 */
    public static String describe(NumenPlayer body) {
        if (body == null) {
            return "没有同伴";
        }
        BlockPos point = body.getRespawnPosition();
        if (point == null) {
            return "未绑定重生点（死亡后回主人身边）";
        }
        ResourceKey<Level> dimension = body.getRespawnDimension();
        MinecraftServer server = body.getServer();
        ServerLevel level = dimension == null || server == null ? null : server.getLevel(dimension);
        String state;
        if (level == null) {
            state = "维度不存在";
        } else if (!level.isLoaded(point)) {
            state = "区块未加载（重生时会尝试加载）";
        } else if (isRespawnBlock(level, point)) {
            state = "床/重生锚";
        } else {
            state = body.isRespawnForced() ? "方块已消失（forced）" : "床/重生锚已消失";
        }
        return "绑定点 " + coords(point) + " @ "
                + (dimension == null ? "?" : dimension.location())
                + "（" + state + (body.isRespawnForced() ? "，forced=true" : "") + "）";
    }

    private static String coords(BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }
}
