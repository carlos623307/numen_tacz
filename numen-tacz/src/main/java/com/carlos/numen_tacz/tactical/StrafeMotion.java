package com.carlos.numen_tacz.tactical;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.entity.InputDriver;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Controls;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.Vec3;

/**
 * 横移的「肌肉」：给 {@code tacz.move.strafe} 和 {@code CombatReflex} 共用。
 *
 * <h2>为什么不能只按 A/D</h2>
 * 假人持枪时会被 TACZ 的 {@code Gun Speed Modifier} 减速；原版走路速度下 8 tick 只能挪
 * 1.3~1.5 格，躲不开子弹。这里做三件事：
 * <ol>
 *   <li><b>临时移速加成</b>：给 {@code Attributes.MOVEMENT_SPEED} 加一个 transient
 *       {@code +0.085} 的 ADDITION（约从 0.10 → 0.185，比疾跑还快），结束/被抢占时精确移除；</li>
 *   <li><b>跳跃横移</b>：按住 JUMP，让她在横移时起跳，弹道更难命中；</li>
 *   <li><b>起步横向冲量</b>：前两 tick 追加一个很小的侧向 push，弥补服务端输入到物理的 1 tick 延迟。</li>
 * </ol>
 *
 * <p>只改「她自己」的移速属性，不改全局物理；所有加成都有唯一 UUID，{@link #stop} 一定移除，
 * 不会残留到下一次任务/复活。
 */
public final class StrafeMotion {
    /** 唯一 UUID：只标记「横移加速」，不会和 TACZ / 药水 / 装备的 modifier 冲突。 */
    private static final UUID BOOST_ID = UUID.fromString("6f1a3d2e-9c4b-4a7e-8b2d-2f5c7e9a1b3d");
    private static final String BOOST_NAME = "numen_tacz strafe burst";
    /** 基础 0.10；+0.085 后约 0.185，接近「疾跑 + 跳跃」的爆发。 */
    private static final double BOOST = 0.085D;
    /** 起步侧向冲量（每 tick 一次，只在前两 tick）。 */
    private static final double IMPULSE = 0.055D;
    /** 每隔几 tick 重新起跳一次（按住会让落地后连续跳，这里做成有节奏的跳）。 */
    private static final int JUMP_EVERY = 4;
    /**
     * 加速标记的保鲜期：最后一次 begin/tick 之后这么久没有刷新，就视为**残留状态锁**并自动清掉。
     *
     * <p>2026-11-21 实测：任务被抢占/身体换壳时，modifier 可能留在这具身体上；而
     * {@link com.carlos.numen_tacz.combat.CombatReflex#canRun} 以前只要看到这个标记就
     * 认为「模型正在 strafe」而拒绝触发 —— 表现就是被枪打中还站着不动。
     * 40 tick（2 秒）足够覆盖任何真实的 strafe 段（最长 40 tick），又不会让残留永久锁死反射。
     */
    private static final int STALE_TICKS = 40;
    /** 每具身体最后一次刷新加速的 gameTime（只在“标记仍存在”时有意义）。 */
    private static final Map<UUID, Long> REFRESHED_AT = new HashMap<>();

    private StrafeMotion() {
    }

    /**
     * 开始横移：加移速、按方向键、可选跳跃、面向目标。
     *
     * @param left  true = 向左（A），false = 向右（D）
     * @param face  要持续面向的目标；null 表示保持当前朝向
     * @param jump  是否跳跃横移
     */
    public static void begin(NumenPlayer player, boolean left, Entity face, boolean jump) {
        stop(player);
        addBoost(player);
        REFRESHED_AT.put(player.getUUID(), now(player));
        player.controls().press(left ? Controls.Key.LEFT : Controls.Key.RIGHT);
        if (jump) {
            player.controls().press(Controls.Key.JUMP);
        }
        if (face != null && face.isAlive() && face.level() == player.level()) {
            InputDriver.face(player, face.getEyePosition());
        }
        pushLateral(player, left);
    }

    /** 每 tick 调一次：保持面向、节奏跳跃、前两 tick 补侧向冲量。 */
    public static void tick(NumenPlayer player, boolean left, Entity face, boolean jump, int ticks) {
        REFRESHED_AT.put(player.getUUID(), now(player));
        if (face != null && face.isAlive() && face.level() == player.level()) {
            InputDriver.face(player, face.getEyePosition());
        }
        if (jump) {
            if (ticks % JUMP_EVERY <= 1) {
                player.controls().press(Controls.Key.JUMP);
            } else {
                player.controls().release(Controls.Key.JUMP);
            }
        }
        if (ticks <= 1) {
            pushLateral(player, left);
        }
    }

    /** 结束横移：松键 + 移除移速加成（必须幂等，被抢占/死亡都要能调）。 */
    public static void stop(NumenPlayer player) {
        if (player == null) {
            return;
        }
        REFRESHED_AT.remove(player.getUUID());
        try {
            player.controls().release(Controls.Key.LEFT);
            player.controls().release(Controls.Key.RIGHT);
            player.controls().release(Controls.Key.JUMP);
        } catch (RuntimeException ignored) {
            // 身体可能已经没了
        }
        try {
            AttributeInstance speed = player.getAttribute(Attributes.MOVEMENT_SPEED);
            if (speed != null) {
                speed.removeModifier(BOOST_ID);
            }
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 移除横移加速失败：{}", broken.toString());
        }
    }

    /** 是否正处于“横移加速”状态（模型正在执行 strafe 任务时也能被战斗反射看见）。 */
    public static boolean isActive(NumenPlayer player) {
        if (player == null) {
            return false;
        }
        try {
            AttributeInstance speed = player.getAttribute(Attributes.MOVEMENT_SPEED);
            if (speed == null || speed.getModifier(BOOST_ID) == null) {
                REFRESHED_AT.remove(player.getUUID());
                return false;
            }
            Long refreshed = REFRESHED_AT.get(player.getUUID());
            long now = now(player);
            if (refreshed == null || now - refreshed > STALE_TICKS) {
                // 残留状态锁：没有任务在刷新它（任务结束/被抢占/残留 modifier）→ 主动清掉
                NumenTacz.LOG.info("[numen_tacz] 清理残留横移加速（{} tick 未刷新，视为无 strafe 任务）",
                        refreshed == null ? "从未" : String.valueOf(now - refreshed));
                stop(player);
                return false;
            }
            return true;
        } catch (RuntimeException broken) {
            return false;
        }
    }

    /** 这具身体现在是否真的有一把「横移加速」在生效（含残留；调试/日志用，不清理）。 */
    public static boolean hasBoost(NumenPlayer player) {
        if (player == null) {
            return false;
        }
        try {
            AttributeInstance speed = player.getAttribute(Attributes.MOVEMENT_SPEED);
            return speed != null && speed.getModifier(BOOST_ID) != null;
        } catch (RuntimeException broken) {
            return false;
        }
    }

    private static long now(NumenPlayer player) {
        try {
            return player.level().getGameTime();
        } catch (RuntimeException broken) {
            return 0L;
        }
    }

    private static void addBoost(NumenPlayer player) {
        try {
            AttributeInstance speed = player.getAttribute(Attributes.MOVEMENT_SPEED);
            if (speed == null) {
                return;
            }
            // 先清旧的，避免重复 add 抛异常/叠加
            speed.removeModifier(BOOST_ID);
            speed.addTransientModifier(new AttributeModifier(
                    BOOST_ID, BOOST_NAME, BOOST, AttributeModifier.Operation.ADDITION));
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 添加横移加速失败（仍按原速走）：{}", broken.toString());
        }
    }

    private static void pushLateral(NumenPlayer player, boolean left) {
        try {
            Vec3 look = player.getLookAngle();
            Vec3 lateral = left
                    ? new Vec3(look.z, 0.0D, -look.x)
                    : new Vec3(-look.z, 0.0D, look.x);
            if (lateral.lengthSqr() < 1.0E-6D) {
                return;
            }
            lateral = lateral.normalize();
            player.push(lateral.x * IMPULSE, 0.0D, lateral.z * IMPULSE);
        } catch (RuntimeException ignored) {
            // 物理/碰撞状态异常时只是少一点冲量
        }
    }
}
