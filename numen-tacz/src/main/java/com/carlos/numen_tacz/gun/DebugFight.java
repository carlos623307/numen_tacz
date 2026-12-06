package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.core.combat.Loadout;
import com.dwinovo.numen.core.combat.Menace;
import com.dwinovo.numen.core.task.combat.AttackCompanionTask;
import com.dwinovo.numen.core.task.combat.AttackTaskRecord;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.permission.Permission;
import com.dwinovo.numen.permission.Verdict;
import com.dwinovo.numen.task.Task;
import com.dwinovo.numen.task.TaskResult;
import com.dwinovo.numen.task.TaskState;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.event.TickEvent;

/**
 * 调试用：绕过模型和本能，直接给假人创建一个「攻击某个实体」的战斗任务并每 tick 驱动它。
 *
 * <p>用途：验证 Step 3/4 的集成是否工作。因为真实触发链路依赖
 * {@code MobDefenseChain} 的条件（怪要正在追她且距离够近），测试时很难稳定复现；
 * 这个命令直接造一个 {@link AttackCompanionTask}，行为与模型调用
 * {@code numen.fight.attack(id)} 完全一致。
 *
 * <h2>清场（Chain）</h2>
 * 一只僵尸倒下后，numen 的任务会正常 SUCCESS 结束；但测试时我们想看她把一片都清掉。
 * 所以这里加了「续战」：一轮结束、周围 {@value #CHAIN_RADIUS} 格内还有敌对生物，
 * 就自动挑最近的（跳过刚才那个）再开一轮，最多 {@value #MAX_CHAIN} 轮 / 4 分钟。
 *
 * <p>同一时间只允许一个调试战斗，避免和 numen 自己的任务抢控制权。
 *
 * <p><b>开战前先说清楚</b>：这场由枪械接管还是原版近战接管、她有没有武器、血量够不够。
 */
public final class DebugFight {
    /** 单轮战斗最多 60 秒。 */
    private static final int MAX_TICKS = 1200;
    /** 一次「清场」最多 4 分钟。 */
    private static final int MAX_SESSION_TICKS = 4800;
    /** 最多连续打几只。 */
    private static final int MAX_CHAIN = 10;
    /** 续战索敌半径。 */
    private static final double CHAIN_RADIUS = 24.0D;
    private static final double TOO_HURT = 8.0D;

    private static Session current;

    private DebugFight() {
    }

    public static boolean busy() {
        return current != null;
    }

    public static boolean start(NumenPlayer companion, Entity target, Consumer<String> feedback) {
        if (busy()) {
            return false;
        }

        // 提前把 numen 的权限判定跑一遍：不通过就直接说原因，
        // 而不是让它启动后抛一句看不出所以然的英文。
        Verdict verdict = Permission.judge(companion, Action.attack(target));
        if (!verdict.allowed()) {
            feedback.accept("[numen_tacz] 原版权限拒绝攻击这个目标：" + verdict.reason()
                    + "（先让它攻击假人一下，或用模型走 numen.fight.attack 的同意流程）");
            return false;
        }

        Optional<GunHandle> gun = GunCombat.wouldUse(companion);
        for (String line : preflight(companion, target, gun)) {
            feedback.accept("[numen_tacz] " + line);
        }

        Session session = new Session(companion, feedback);
        if (!begin(session, target)) {
            return false;
        }
        current = session;
        return true;
    }

    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || current == null) {
            return;
        }
        Session session = current;
        session.sessionTicks++;
        session.ticks++;

        TaskState state;
        try {
            state = session.task.tick(session.companion);
        } catch (RuntimeException failure) {
            finish(session, List.of("调试战斗出错：" + failure));
            NumenTacz.LOG.error("[numen_tacz] 调试战斗出错", failure);
            return;
        }

        if (!state.isTerminal()) {
            if (session.sessionTicks > MAX_SESSION_TICKS) {
                session.task.stop(session.companion, Task.StopReason.PREEMPTED);
                finish(session, List.of("清场超时（" + (MAX_SESSION_TICKS / 20) + " 秒），累计击杀 " + session.kills + " 只"));
            } else if (session.ticks > MAX_TICKS) {
                session.task.stop(session.companion, Task.StopReason.PREEMPTED);
                TaskResult ignored = null;
                endRound(session, TaskState.TIMEOUT, ignored,
                        "单轮超时（" + (MAX_TICKS / 20) + " 秒）");
            }
            return;
        }

        endRound(session, state, session.task.result(state), state.name());
    }

    /** 一轮战斗结束：结算、报原因、决定要不要接着打下一只。 */
    private static void endRound(Session session, TaskState state, TaskResult result, String fallback) {
        AttackTaskRecord record = session.record;
        int killed = record == null ? 0 : record.defeated().size();
        session.kills += killed;
        session.chains++;

        List<String> lines = new ArrayList<>();
        String message = result == null ? fallback : result.message();
        lines.add("调试战斗结束：" + state + " - " + message + "（本轮击杀 " + killed + "）");
        lines.addAll(explain(session, state, result));

        Optional<LivingEntity> next = nextTarget(session);
        if (next.isPresent() && session.chains < MAX_CHAIN) {
            LivingEntity foe = next.get();
            lines.add("续战：附近还有敌对生物，下一个目标 "
                    + foe.getName().getString() + "（第 " + (session.chains + 1) + " 轮）");
            send(session.feedback, lines);
            if (!begin(session, foe)) {
                finish(session, List.of("续战启动失败，本轮清场结束（累计击杀 " + session.kills + " 只）"));
            }
            return;
        }

        if (next.isPresent()) {
            lines.add("清场暂停：附近还有敌对生物，但已经打了 " + session.chains + " 轮（上限 " + MAX_CHAIN + "）"
                    + "；累计击杀 " + session.kills + " 只");
        } else if (anyHostileLeft(session)) {
            lines.add("清场结束：附近还有敌对生物，但都打不到或者没权限；累计击杀 " + session.kills + " 只");
        } else {
            lines.add("清场完成：累计击杀 " + session.kills + " 只，附近 " + (int) CHAIN_RADIUS + " 格内没有敌对生物了");
        }
        finish(session, lines);
    }

    /** 开一轮新的攻击任务。 */
    private static boolean begin(Session session, Entity target) {
        long now = session.companion.level().getGameTime();
        AttackTaskRecord record = new AttackTaskRecord(
                "taczt", "cmd-" + now, now + MAX_TICKS, List.of(target.getId()), false);
        AttackCompanionTask task = new AttackCompanionTask(session.companion, record);
        try {
            task.start(session.companion);
        } catch (RuntimeException failure) {
            send(session.feedback, List.of("创建战斗任务失败：" + failure));
            NumenTacz.LOG.error("[numen_tacz] 创建调试战斗任务失败", failure);
            return false;
        }
        session.task = task;
        session.record = record;
        session.target = target;
        session.ticks = 0;
        session.gunTaken = GunCombat.wouldUse(session.companion).isPresent();
        return true;
    }

    /**
     * 下一个目标：附近还没倒下的敌对生物里最近的那个。
     *
     * <p>排除本轮刚打完的目标（它可能只是「走不到」而没死，不能反复挑它），
     * 顺便把权限过不去的目标也跳过 —— 否则续战会立刻以同样的原因失败。
     */
    private static Optional<LivingEntity> nextTarget(Session session) {
        NumenPlayer companion = session.companion;
        return companion.level()
                .getEntitiesOfClass(LivingEntity.class,
                        companion.getBoundingBox().inflate(CHAIN_RADIUS),
                        entity -> entity instanceof Enemy
                                && entity != companion
                                && entity != session.target
                                && entity.isAlive()
                                && Permission.judge(companion, Action.attack(entity)).allowed())
                .stream()
                .min(Comparator.comparingDouble(companion::distanceToSqr));
    }

    private static boolean anyHostileLeft(Session session) {
        NumenPlayer companion = session.companion;
        return !companion.level()
                .getEntitiesOfClass(LivingEntity.class,
                        companion.getBoundingBox().inflate(CHAIN_RADIUS),
                        entity -> entity instanceof Enemy && entity != companion && entity.isAlive())
                .isEmpty();
    }

    /**
     * 开战前的体检：这场由谁接管、她有什么武器、血量够不够。
     *
     * <p>「枪械层=让位」这一行就是「没枪时不近战」这条 Bug 的验收依据：
     * 没有可用枪时枪械层必须是让位状态，战斗回到原版近战逻辑。
     */
    private static List<String> preflight(NumenPlayer companion, Entity target, Optional<GunHandle> gun) {
        List<String> lines = new ArrayList<>();
        Loadout loadout = Loadout.forTarget(companion, target);
        int hp = (int) Math.round(Menace.effectiveHealth(companion));

        String melee = loadout.hasMelee()
                ? itemName(loadout.melee().stack()) + "（槽 " + loadout.melee().slot() + "）"
                : "无";
        String ranged = loadout.hasRanged()
                ? itemName(loadout.ranged().stack()) + "（槽 " + loadout.ranged().slot() + "）"
                : "无";
        String layer = gun
                .map(handle -> "接管 " + handle.data().gunId()
                        + "（弹匣 " + handle.data().magazine() + " 备弹 " + handle.data().reserve() + "）")
                .orElse("让位（没有可用的枪，本场交给原版近战）");

        lines.add("战斗预检：近战=" + melee + " 远程=" + ranged + " ｜ 有效血量=" + hp + " ｜ 枪械层=" + layer);

        if (gun.isEmpty() && !loadout.hasMelee() && !loadout.hasRanged()) {
            lines.add("⚠ 她身上一件武器都没有（近战/枪/弓都没有），只能空手；先给她一把剑更靠谱");
        }
        if (hp <= TOO_HURT) {
            lines.add("⚠ 有效血量 " + hp + " ≤ " + (int) TOO_HURT
                    + "：numen 在没人缠着她时会判「伤太重不宜再战」；先治疗/吃东西更稳");
        }
        return lines;
    }

    /** 战斗结束后把 numen 的失败码翻译成人话，别再让「枪」背锅。 */
    private static List<String> explain(Session session, TaskState state, TaskResult result) {
        List<String> lines = new ArrayList<>();
        if (state != TaskState.FAILED || session.record == null) {
            return lines;
        }

        AttackTaskRecord record = session.record;
        if (!record.unreachable().isEmpty()) {
            lines.add("原因：目标 " + ids(record.unreachable()) + " 被判「走不到」——寻路连续失败"
                    + (session.gunTaken ? "" : "，她也没有远程手段可以隔着打")
                    + "。枪械层本场" + (session.gunTaken ? "已接管" : "从未接管（active 恒为 false，注入点全部放行）")
                    + "；先确认她没被卡住/埋住，再重试");
        } else if (!record.refused().isEmpty()) {
            lines.add("原因：原版权限拒绝——" + record.refused());
        } else if (!record.lost().isEmpty()) {
            lines.add("原因：目标 " + ids(record.lost()) + " 已经不存在了（被别人杀了或消失了）");
        }
        return lines;
    }

    private static void finish(Session session, List<String> lines) {
        try {
            session.companion.controls().releaseAll();
        } catch (RuntimeException ignored) {
            // 假人可能已经被移除
        }
        send(session.feedback, lines);
        current = null;
    }

    private static void send(Consumer<String> feedback, List<String> lines) {
        for (String line : lines) {
            try {
                feedback.accept("[numen_tacz] " + line);
            } catch (RuntimeException ignored) {
                // 命令执行者可能已经离线
            }
        }
    }

    private static String ids(Set<Integer> entityIds) {
        return entityIds.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }

    private static String itemName(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
    }

    private static final class Session {
        private final NumenPlayer companion;
        private final Consumer<String> feedback;
        private AttackCompanionTask task;
        private AttackTaskRecord record;
        private Entity target;
        private boolean gunTaken;
        private int ticks;
        private int sessionTicks;
        private int chains;
        private int kills;

        private Session(NumenPlayer companion, Consumer<String> feedback) {
            this.companion = companion;
            this.feedback = feedback;
        }
    }
}
