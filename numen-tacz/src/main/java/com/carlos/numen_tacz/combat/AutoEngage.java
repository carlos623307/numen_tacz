package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.combat.PvpMemory;
import com.carlos.numen_tacz.gun.GunCombat;
import com.carlos.numen_tacz.gun.GunStates;
import com.dwinovo.numen.core.combat.Loadout;
import com.dwinovo.numen.core.combat.Menace;
import com.dwinovo.numen.core.task.combat.AttackCompanionTask;
import com.dwinovo.numen.core.task.combat.AttackTaskRecord;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.permission.Permission;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.Task;
import com.dwinovo.numen.task.TaskRecord;
import com.dwinovo.numen.task.TaskState;
import com.dwinovo.numen.task.reflex.Reflex;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;

/**
 * 主动索敌本能（Reflex）：闲下来的时候自己去找附近敌人打。
 *
 * <h2>安全锁（Guard）—— 这是最关键的部分</h2>
 * numen 的 {@code TaskSelector} 会**先问本能、再问模型任务**，所以本能一旦
 * {@code canRun} 就真的会把方向盘抢过来。因此这里必须非常保守：
 *
 * <ol>
 *   <li>{@link TaczConfig#autoEngage()} 总开关关掉就永不触发（模型/玩家可随时停）；</li>
 *   <li>{@code companion.reflexPaused(ID)} —— 模型可以用 pauseReflex 显式让我们闭嘴；</li>
 *   <li>已经有自己的战斗任务 → 继续打（COMBAT 状态）；</li>
 *   <li><b>模型有活就不许动</b>：{@link CompanionTickDispatcher#currentTaskFor} 非空
 *       （跟随、挖矿、建设……），或者 {@link TaskActivity} 看到别的任务刚 tick 过；</li>
 *   <li>附近真的有敌对生物，而且原版权限允许攻击它。</li>
 * </ol>
 *
 * <p>换句话说：**只在她真的闲着（IDLE）或者已经在打（COMBAT）的时候接管**。
 *
 * <h2>被抢占后的冷却（HANDOFF §6.5 方案 A）</h2>
 * numen 的 {@code TaskSelector} 里 Flee(25) 永远排在我们(35)前面，敌人一追她，
 * 逃跑本能就会把我们顶掉。以前顶掉后下一 tick 我们立刻又接战，于是形成
 * 「接战 200ms → 被抢 → 再接战」的心跳，聊天栏刷屏、人也原地打转。
 *
 * <p>现在 {@link #stop} 收到 {@link StopReason#PREEMPTED} 时记一个
 * {@link #PREEMPT_COOLDOWN_TICKS} tick 的冷却：这段时间里 {@link #canRun} 直接返回 false，
 * 让 Flee/回血先把话说完；冷却结束后才会重新索敌。<b>逃跑仍然优先，安全不变。</b>
 *
 * <p>模型显式命令（{@code tacz.gun.engage}）走的是 numen 的前台任务，不经过这个本能，
 * 所以不受冷却影响。
 *
 * <h2>打完一只会自动找下一只</h2>
 * 每轮只锁一个目标；目标倒下后 {@code fight} 结束，下一次 tick 会重新索敌，
 * 所以空闲时她会把附近清干净 —— 这正好也是「清场」在真实游戏里的实现。
 */
public final class AutoEngage implements Task, Reflex {
    public static final String ID = "tacz_auto_engage";

    /** 被抢占后的冷却：60 tick（3 秒）内不自动接战。 */
    public static final int PREEMPT_COOLDOWN_TICKS = 60;

    /** 单轮战斗时限：2 分钟。 */
    private static final long ROUND_TICKS = 2400L;
    /** 一个目标失败后先跳过它多久（避免对着卡住的怪无限重开）。 */
    private static final int SKIP_TICKS = 200;
    /** PVP 目标失败后的重接战间隔：只等 1 秒，不再死等 10 秒。 */
    private static final int PVP_REENGAGE_TICKS = 20;
    /** 判定「别的任务刚跑过」的时间窗。 */
    private static final int FOREIGN_WINDOW_TICKS = 3;
    /** 聊天栏节流：接战/被打断消息最快每 5 秒一条；日志不受影响。 */
    private static final int CHAT_GAP_TICKS = 100;

    /** 我们自己开的战斗任务，供 {@link TaskActivity} 区分「是本能还是模型」。 */
    private static final Set<Object> OURS = Collections.newSetFromMap(new WeakHashMap<>());

    /**
     * 每具身体「被抢占后到什么时候为止不自动接战」（世界时间）。
     *
     * <p>用静态表而不是实例字段，是为了让 {@link #guardState}（命令的静态入口）也能看到冷却；
     * 过期条目在查询时顺手清掉。只在服务器主线程访问。
     */
    private static final Map<UUID, Long> PREEMPTED_UNTIL = new HashMap<>();

    private AttackCompanionTask fight;
    private int fightTargetId = -1;
    private boolean fightTargetPlayer;
    private UUID fightTargetUuid;
    private String fightTargetName = "";
    private int skipId = -1;
    private long skipUntil;
    /** 本轮开始的世界时间：AutoEngage 直接 tick 任务，绕过了 TaskSlot 的 deadline，这里自己补。 */
    private long fightStartedAt;
    /** 上次记进日志的「让位理由」，只在理由变化时打一条，避免刷屏。 */
    private String guardReason;
    private long guardLoggedAt;
    /** 聊天栏节流的时间戳（世界时间）：上一条聊天 / 上一次被打断。 */
    private long lastChatAt;
    private long lastInterruptAt;

    public static boolean isOurs(Object task) {
        return task != null && OURS.contains(task);
    }

    @Override
    public boolean canRun(NumenPlayer companion) {
        String blocked = guard(companion);
        if (blocked != null) {
            noteGuard(companion, blocked);
            return false;
        }
        if (this.fight != null) {
            return true; // 已经在打（COMBAT），继续
        }
        return nearest(companion) != null;
    }

    /**
     * 安全锁：能不能接管。返回 null 表示可以，否则是「为什么不让动」的人类可读理由。
     *
     * <p>这些理由会进日志和 `/taczt guard`，这样「她为什么不动」永远有答案。
     */
    private String guard(NumenPlayer companion) {
        if (!TaczConfig.autoEngage()) {
            return "总开关 tacz.auto_engage 关着";
        }
        if (companion.reflexPaused(ID)) {
            return "被显式 pauseReflex 按住";
        }
        // 主人用 /taczt pvp off 或模型 auto_engage(false) 叫停时，正在打的 PVP 架也要停，
        // 不能因为 this.fight != null 就继续追着主人打。
        if (this.fight != null && this.fightTargetPlayer && TaczConfig.pvpEngage() == PvpPolicy.OFF) {
            return "PVP 策略已关闭，停止还手";
        }
        // §6.5 方案 A：刚被 Flee 之类抢走 → 3 秒内不重新接战（只拦「开新架」，不拦正在打的）。
        // PVP 还手例外：玩家还在打/刚打完，不能被 3 秒冷却拖成“站桩”。
        if (this.fight == null && cooldownLeft(companion) >= 0L && !PvpMemory.hasActiveThreat(companion)) {
            return "刚被抢，冷却中（暂不自动接战）";
        }
        // 模型有活 → 一律让位（跟随、挖矿、吃食物…），包括我们正在打的那一架
        if (modelBusy(companion)) {
            return "模型正在指挥（让位）";
        }
        // PVP 低血：交给 PvpSurvival 撤 3 秒；AutoEngage 不在这个血量开新架
        if (this.fight == null && PvpMemory.hasActiveThreat(companion)
                && companion.getHealth() <= TaczConfig.pvpRetreatHp()) {
            return String.format("PVP 血量 %.1f ≤ %.0f，交给撤退", companion.getHealth(), TaczConfig.pvpRetreatHp());
        }
        // 没在打的时候，伤太重就不主动开新架 —— 交给 Flee/回血，别送。
        // 但 PVP 威胁例外：6~8 有效血量之间仍允许还手（PvpSurvival 负责 ≤6）。
        if (this.fight == null && Menace.outmatched(companion) && !PvpMemory.hasActiveThreat(companion)) {
            return String.format("伤太重（有效血量 %.0f ≤ 8），先撤", Menace.effectiveHealth(companion));
        }
        return null;
    }

    /** 让位理由只在变化时记一条日志，不刷屏。 */
    private void noteGuard(NumenPlayer companion, String reason) {
        long now = companion.level().getGameTime();
        if (reason.equals(this.guardReason) || now - this.guardLoggedAt < 20L) {
            return;
        }
        this.guardReason = reason;
        this.guardLoggedAt = now;
        NumenTacz.LOG.info("[numen_tacz] 主动索敌让位：{}", reason);
    }

    @Override
    public TaskState tick(NumenPlayer companion) {
        if (this.fight != null) {
            // 长 PVP 轮次里持续刷新“交战”记忆，避免 10 秒记忆窗口在打斗中途过期
            if (this.fightTargetPlayer && this.fightTargetId >= 0) {
                Entity target = companion.level().getEntity(this.fightTargetId);
                if (target instanceof Player player) {
                    PvpMemory.noteFight(companion, player);
                }
            }
            long now = companion.level().getGameTime();
            if (this.fightStartedAt > 0L && now - this.fightStartedAt > ROUND_TICKS) {
                NumenTacz.LOG.info("[numen_tacz] 主动索敌本轮超时（{} 秒），重开一轮", ROUND_TICKS / 20);
                end(companion, TaskState.TIMEOUT);
                return TaskState.RUNNING;
            }
            TaskState state = this.fight.tick(companion);
            if (state != TaskState.RUNNING) {
                end(companion, state);
            }
            return TaskState.RUNNING;
        }

        if (guard(companion) != null) {
            return TaskState.RUNNING;
        }
        this.guardReason = null;
        Entity target = nearest(companion);
        if (target != null) {
            begin(companion, target);
        }
        return TaskState.RUNNING;
    }

    private void begin(NumenPlayer companion, Entity target) {
        long now = companion.level().getGameTime();
        AttackTaskRecord record = new AttackTaskRecord(
                ID, "reflex-" + now, now + ROUND_TICKS, List.of(target.getId()), false);
        AttackCompanionTask task = new AttackCompanionTask(companion, record);
        try {
            task.start(companion);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.error("[numen_tacz] 主动索敌启动失败（这个目标先跳过 10 秒）", broken);
            this.skipId = target.getId();
            this.skipUntil = now + SKIP_TICKS;
            return;
        }
        OURS.add(task);
        this.fight = task;
        this.fightStartedAt = now;
        this.fightTargetId = target.getId();
        this.fightTargetPlayer = target instanceof Player;
        this.fightTargetUuid = target instanceof Player player ? player.getUUID() : null;
        this.fightTargetName = target.getName().getString();
        if (target instanceof Player player) {
            PvpMemory.noteFight(companion, player);
        }
        String distance = String.format(java.util.Locale.ROOT, "%.1f", companion.distanceTo(target));
        NumenTacz.LOG.info("[numen_tacz] 主动索敌：目标 {}（{} 格）{}，偏好 {}",
                target.getName().getString(), distance,
                this.fightTargetPlayer ? " [PVP 还手]" : "", WeaponPolicy.describe(companion));
        // 刚被抢过就先别喊「接战」——否则每 3 秒一轮的循环还是会把聊天栏刷满
        notifyEngage(companion, (this.fightTargetPlayer ? "PVP 还手：" : "主动索敌：")
                + target.getName().getString()
                + "（" + distance + " 格）· 偏好 " + WeaponPolicy.describe(companion));
    }

    private void end(NumenPlayer companion, TaskState state) {
        AttackCompanionTask finished = this.fight;
        boolean pvp = this.fightTargetPlayer;
        UUID pvpUuid = this.fightTargetUuid;
        String pvpName = this.fightTargetName;
        this.fight = null;
        if (finished != null) {
            releaseGun(finished);
            OURS.remove(finished);
            try {
                var result = finished.result(state);
                NumenTacz.LOG.info("[numen_tacz] 主动索敌结束：{} - {}", state,
                        result == null ? "" : result.message());
            } catch (RuntimeException ignored) {
                // 结果拿不到不影响收尾
            }
        }
        try {
            companion.controls().releaseAll();
        } catch (RuntimeException ignored) {
            // 假人可能已经没了
        }

        if (pvp) {
            // 击杀 → 抑制重接战 10 秒，避免反复杀主人；后撤/失败 → 只等 1 秒就重新锁
            PvpMemory.noteFightEnd(companion, pvpUuid, state == TaskState.SUCCESS);
            NumenTacz.LOG.info("[numen_tacz] PVP 一轮结束：{} {}（目标 {}）",
                    state, state == TaskState.SUCCESS ? "已击杀，进入警戒/抑制" : "保留记忆，1 秒后可重接战",
                    pvpName);
            // 非主人击杀：进入持续交战警戒，目标复活/新敌人出现会自动重锁；
            // 主人击杀不建会话，保留 P1+ 的击杀抑制（避免无脑循环杀主人）。
            if (state == TaskState.SUCCESS && pvpUuid != null) {
                var server = companion.getServer();
                var player = server == null ? null : server.getPlayerList().getPlayer(pvpUuid);
                if (player != null) {
                    CombatSession.beginAutoAlert(companion, player);
                }
            }
        } else if (state != TaskState.SUCCESS && this.fightTargetId >= 0) {
            // 非 PVP 的失败目标仍然跳过 10 秒，避免对着卡住的怪无限重开
            this.skipId = this.fightTargetId;
            this.skipUntil = companion.level().getGameTime() + SKIP_TICKS;
        }

        if (pvp && state != TaskState.SUCCESS && this.fightTargetId >= 0) {
            // PVP 失败/超时只跳过 20 tick；PvpMemory 的 lastFight 仍让它成为候选
            this.skipId = this.fightTargetId;
            this.skipUntil = companion.level().getGameTime() + PVP_REENGAGE_TICKS;
        }

        this.fightTargetId = -1;
        this.fightTargetPlayer = false;
        this.fightTargetUuid = null;
        this.fightTargetName = "";
        this.fightStartedAt = 0L;
        notifyOwner(companion, (pvp ? "PVP 一轮结束：" : "主动索敌结束：") + state);
    }

    /** 「模型正在指挥这具身体」——前台任务非空，或者别的任务刚 tick 过。 */
    private static boolean modelBusy(NumenPlayer companion) {
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        if (current != null) {
            return true;
        }
        return TaskActivity.foreignRecently(companion, FOREIGN_WINDOW_TICKS);
    }

    /** 最近的、允许攻击的敌对生物或 PVP 目标。 */
    private Entity nearest(NumenPlayer companion) {
        double radius = Math.max(4.0D, TaczConfig.maxGunRange());
        long now = companion.level().getGameTime();
        int skipped = now < this.skipUntil ? this.skipId : -1;

        List<LivingEntity> candidates = new ArrayList<>(companion.level().getEntitiesOfClass(
                LivingEntity.class,
                companion.getBoundingBox().inflate(radius),
                entity -> entity instanceof Enemy && entity != companion && entity.isAlive()));
        // PVP 候选：retaliate 只用“打过她/正在和她交战”的玩家；always 扫描附近玩家。
        // 玩家不受 24 格枪环限制，pvp_range 默认 48，避免对方后撤到 30 格就被忘掉。
        if (TaczConfig.pvpEngage() != PvpPolicy.OFF) {
            for (Player player : PvpMemory.candidates(companion)) {
                if (!candidates.contains(player)) {
                    candidates.add(player);
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(companion::distanceToSqr));

        for (LivingEntity foe : candidates) {
            // PVP 失败只 skip 20 tick（1 秒），非 PVP 失败 skip 200 tick；两者都尊重 skip
            if (foe.getId() == skipped) {
                continue;
            }
            if (Permission.judge(companion, Action.attack(foe)).allowed()) {
                return foe;
            }
        }
        return null;
    }

    /** 附近有没有敌对生物（日志/调试用）。 */
    public static int hostilesNear(NumenPlayer companion, double radius) {
        return companion.level().getEntitiesOfClass(LivingEntity.class,
                companion.getBoundingBox().inflate(radius),
                entity -> entity instanceof Enemy && entity != companion && entity.isAlive()).size();
    }

    // ---------------- Reflex 描述（会进提示词） ----------------

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String describe() {
        return "身边有敌人、或玩家打过你/正在和你交战时，只要没有给它下命令，它会自己挑最近的敌人，"
                + "按当前武器偏好（auto/ranged/melee）打过去；你一旦派给它任务，它会立刻让位。"
                + "默认只还手（retaliate），可以用 tacz.gun.auto_engage(false) 让它住手";
    }

    @Override
    public String name() {
        return ID;
    }

    @Override
    public void stop(NumenPlayer companion, StopReason why) {
        boolean wasFighting = this.fight != null;
        boolean pvp = this.fightTargetPlayer;
        UUID pvpUuid = this.fightTargetUuid;
        if (this.fight != null) {
            // 被抢时也要把枪械状态收干净：否则 TACZ 会一直保持「举镜」，下一条命里继续歪着打
            releaseGun(this.fight);
            this.fight.stop(companion, why);
            OURS.remove(this.fight);
            this.fight = null;
        }
        if (pvp) {
            // 被 PvpSurvival/Flee 抢走时保留“交战过”的记忆，但不算击杀
            PvpMemory.noteFightEnd(companion, pvpUuid, false);
        }
        this.fightTargetId = -1;
        this.fightTargetPlayer = false;
        this.fightTargetUuid = null;
        this.fightTargetName = "";
        try {
            companion.controls().releaseAll();
        } catch (RuntimeException ignored) {
            // 假人可能已经没了
        }
        if (wasFighting) {
            this.lastInterruptAt = companion.level().getGameTime();
            if (why == StopReason.PREEMPTED) {
                // §6.5 方案 A：让位 3 秒再重试，把 200ms 的心跳变成 3 秒的节流
                PREEMPTED_UNTIL.put(companion.getUUID(),
                        companion.level().getGameTime() + PREEMPT_COOLDOWN_TICKS);
                NumenTacz.LOG.info("[numen_tacz] 主动索敌被打断（{}），方向盘交出去了；{} tick 内不再自动接战",
                        why, PREEMPT_COOLDOWN_TICKS);
            } else {
                // 以前这里是静默的 —— 结果「她突然不动了」永远查不出原因
                NumenTacz.LOG.info("[numen_tacz] 主动索敌被打断（{}），方向盘交出去了", why);
            }
            notifyPreempt(companion, why == StopReason.PREEMPTED
                    ? "主动索敌被打断，让位（" + why + "）；" + (PREEMPT_COOLDOWN_TICKS / 20) + " 秒内不自动接战"
                    : "主动索敌被打断，让位（" + why + "）");
        }
    }

    /** 被抢占后还有多少 tick 不接战；返回 {@code -1} 表示当前没有冷却。 */
    private static long cooldownLeft(NumenPlayer companion) {
        UUID id = companion.getUUID();
        Long until = PREEMPTED_UNTIL.get(id);
        if (until == null) {
            return -1L;
        }
        long left = until - companion.level().getGameTime();
        if (left < 0L) {
            PREEMPTED_UNTIL.remove(id);
            return -1L;
        }
        return left;
    }

    /** 任务结束/被抢时把枪械状态收掉（{@link GunCombat#reset} 会取消举镜）。 */
    private static void releaseGun(AttackCompanionTask task) {
        GunCombat.reset(GunStates.of(task));
        GunStates.drop(task);
    }

    /**
     * 接战消息：如果刚被抢过，就先别喊。
     *
     * <p>§6.5 那种「每 3 秒接战一次」的循环里，接战 + 被打断两条消息合起来仍然会把
     * 聊天栏刷满；所以接战消息只在安静一段时间后发，被打断消息见 {@link #notifyPreempt}。
     */
    private void notifyEngage(NumenPlayer companion, String text) {
        long now = companion.level().getGameTime();
        if (now - this.lastInterruptAt < CHAT_GAP_TICKS || now - this.lastChatAt < CHAT_GAP_TICKS) {
            return;
        }
        notifyOwner(companion, text);
    }

    /** 被打断消息：5 秒内最多一条；完整记录仍然逐条进日志。 */
    private void notifyPreempt(NumenPlayer companion, String text) {
        long now = companion.level().getGameTime();
        if (now - this.lastChatAt < CHAT_GAP_TICKS) {
            return;
        }
        notifyOwner(companion, text);
    }

    /** 给主人发一条聊天栏消息——不然本能接管了也没人看得见。 */
    private void notifyOwner(NumenPlayer companion, String text) {
        this.lastChatAt = companion.level().getGameTime();
        try {
            ServerPlayer owner = companion.resolveOwnerPlayer();
            if (owner != null) {
                owner.sendSystemMessage(Component.literal("[numen_tacz] " + text));
            }
        } catch (RuntimeException ignored) {
            // 主人不在线/已离开
        }
    }

    /** 供调试命令看「她现在会不会被本能接管」。 */
    public static String guardState(NumenPlayer companion) {
        if (!TaczConfig.autoEngage()) {
            return "总开关关着";
        }
        if (companion.reflexPaused(ID)) {
            return "被模型 pauseReflex 按住";
        }
        long left = cooldownLeft(companion);
        if (left >= 0L) {
            return "刚被抢，冷却中（还剩 " + left + " tick 不再自动接战）";
        }
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        if (current != null) {
            return "模型在跑任务 " + current.publicId() + "（让位）";
        }
        if (TaskActivity.foreignRecently(companion, FOREIGN_WINDOW_TICKS)) {
            return "有别的任务刚跑过（让位）";
        }
        return "空闲，可接管";
    }

    /**
     * numen 自己眼里的武器 —— 只认原版剑/弓/弩，**不认 TACZ 枪**。
     *
     * <p>为什么值得单独看一眼：{@code FleeChain.mustBreakOff} 的判据是
     * {@code AttackPlan.breakOff(有效血量, armed, 被追)}，而 {@code armed} 就是
     * {@code Loadout.hasMelee() || Loadout.hasRanged()}。她只带 TACZ 枪时这两者都是 false，
     * 于是 numen 认为她「空手」→ 一被追就逃跑（满血也一样）。§6.5 的实测日志正是这样：
     * kar98 有弹、{@code ranged=true}，Flee 照样触发。
     *
     * <p>方案 E 已经用 {@link FleeGuard} + {@code FleeChainMixin} 把这个判定补上了；
     * 这里保留的是 numen 的<b>原始</b>视图，用来对照「它还没看见枪」和「我们已经替它算上」。
     */
    public static String numenWeaponView(NumenPlayer companion) {
        Loadout loadout = Loadout.forTarget(companion, companion);
        return "近战=" + (loadout.hasMelee() ? "有" : "无")
                + " 远程=" + (loadout.hasRanged() ? "有" : "无")
                + "（TACZ 枪不在其中）";
    }

    /** 她死亡/被移除时清掉静态冷却，复活后从和平状态重新开始。 */
    public static void forget(NumenPlayer companion) {
        if (companion != null) {
            PREEMPTED_UNTIL.remove(companion.getUUID());
        }
    }

    /** 逃生：让某个目标在一段时间内不再被选中（测试用）。 */
    public void skip(int entityId) {
        this.skipId = entityId;
        this.skipUntil = Long.MAX_VALUE;
    }
}
