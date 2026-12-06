package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.GunCombat;
import com.carlos.numen_tacz.gun.GunLoadout;
import com.carlos.numen_tacz.gun.GunStates;
import com.carlos.numen_tacz.tactical.PursueExemption;
import com.dwinovo.numen.agent.script.ErrorKind;
import com.dwinovo.numen.api.CompanionEvent;
import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.core.task.combat.AttackCompanionTask;
import com.dwinovo.numen.core.task.combat.AttackTaskRecord;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.permission.Permission;
import com.dwinovo.numen.task.TaskRecord;
import com.dwinovo.numen.task.TaskState;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * 多轮战斗的「持续会话」（P3 第二轮实测后新增）。
 *
 * <h2>为什么需要它</h2>
 * numen 的 {@code AttackCompanionTask} 是「打到目标倒下就结束」：
 * 玩家一死，任务 SUCCESS，模型拿到的 {@code task_finished} 也是成功；等玩家复活，
 * 没有任何状态会再把她拉回战斗。表现就是「打完一轮就站桩」。
 *
 * <p>本类只保存「这场架还没完」这个事实：
 * <ul>
 *   <li><b>EXPLICIT</b>：{@code tacz.gun.engage(Steve)} 创建的会话。模型不叫停就一直持续；
 *       目标按 UUID 追踪，Steve 复活（新 entity id）也能立刻重新锁定；</li>
 *   <li><b>AUTO_ALERT</b>：自动还手击杀非主人玩家后进入的 10 秒警戒；目标复活/新敌人出现
 *       就重新交战。杀主人不建会话，保留 P1+ 的击杀抑制。</li>
 * </ul>
 *
 * <p>目标的「死亡 → 5~10 秒警戒 → 复活/新敌人重锁」由 {@link CombatDirector} 每 tick 驱动。
 * 这里不直接开火，也不改 P1+ 的愤怒值阈值；只在会话内把「已经开打的玩家」视为
 * 允许用枪（{@link #isGunfight}），避免击杀后 anger 归零导致第二轮只用拳头。
 */
public final class CombatSession {
    /** 目标死亡/脱战后的警戒搜索时间：10 秒。 */
    public static final int ALERT_TICKS = 200;
    /** 显式 engage 的总时长上限：5 分钟；模型可随时 stop_engage。 */
    public static final long EXPLICIT_MAX_TICKS = 6000L;
    /** 单轮战斗的 deadline：60 秒；到点进入警戒/重开一轮。 */
    public static final long ROUND_TICKS = 1200L;
    /** 一轮启动失败（没权限/没路径）后的重试间隔。 */
    private static final int RETRY_TICKS = 40;
    /** 重锁/替代目标搜索半径：至少 24，PVP 用 48。 */
    private static final double REPLACEMENT_RANGE = 32.0D;

    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private CombatSession() {
    }

    /** 由 {@code NumenPlugins.register("tacz", ...)} 调用。 */
    public static void install(NumenApi numen) {
        numen.on(CompanionEvent.DEATH, CombatSession::onDeath);
        numen.on(CompanionEvent.REMOVE, CombatSession::onDeath);
    }

    /** {@code tacz.gun.engage(id)}：模型显式下令，目标死亡后仍按 UUID 追踪。 */
    public static void beginExplicit(NumenPlayer her, Entity target, AttackTaskRecord record) {
        if (her == null || target == null) {
            return;
        }
        clear(her, "新的 engage 指令替换");
        Session session = new Session();
        session.mode = Mode.EXPLICIT;
        session.remember(her, target);
        session.modelRecord = record;
        session.createdAt = now(her);
        session.deadline = now(her) + EXPLICIT_MAX_TICKS;
        SESSIONS.put(her.getUUID(), session);
        NumenTacz.LOG.info("[numen_tacz] 持续交战开始（显式）：{} → {}，目标死亡后警戒 {} 秒并追踪复活",
                her.getName().getString(), session.targetName, ALERT_TICKS / 20);
    }

    /**
     * 自动还手击杀非主人玩家后进入警戒。主人不建会话，保留 P1+ 的击杀抑制，
     * 防止“无脑循环杀主人”。
     */
    public static void beginAutoAlert(NumenPlayer her, Player target) {
        if (her == null || target == null || isOwner(her, target)) {
            return;
        }
        Session old = SESSIONS.get(her.getUUID());
        if (old != null && old.mode == Mode.EXPLICIT) {
            return; // 显式指令优先
        }
        clear(her, "新的自动警戒替换");
        Session session = new Session();
        session.mode = Mode.AUTO_ALERT;
        session.remember(her, target);
        session.alertUntil = now(her) + ALERT_TICKS;
        SESSIONS.put(her.getUUID(), session);
        NumenTacz.LOG.info("[numen_tacz] 持续交战警戒（自动）：{} 被击杀，{} 秒内等待复活/新敌人",
                session.targetName, ALERT_TICKS / 20);
    }

    /** 当前会话是否允许对这名玩家使用枪械（显式指令，或非主人的持续警戒）。 */
    public static boolean isGunfight(NumenPlayer her, Player target) {
        if (her == null || target == null) {
            return false;
        }
        Session session = SESSIONS.get(her.getUUID());
        if (session == null || session.targetUuid == null
                || !session.targetUuid.equals(target.getUUID())) {
            return false;
        }
        return session.mode == Mode.EXPLICIT || !session.ownerTarget;
    }

    public static boolean isExplicit(NumenPlayer her, Player target) {
        Session session = SESSIONS.get(her.getUUID());
        return session != null && session.mode == Mode.EXPLICIT
                && session.targetUuid != null && session.targetUuid.equals(target.getUUID());
    }

    /** 模型主动停火/指令结束。返回是否真的停掉了一个会话。 */
    public static boolean stop(NumenPlayer her, String why) {
        if (her == null) {
            return false;
        }
        Session session = SESSIONS.remove(her.getUUID());
        if (session == null) {
            return false;
        }
        session.stop(her, why);
        NumenTacz.LOG.info("[numen_tacz] 持续交战结束：{}（{}）", her.getName().getString(), why);
        return true;
    }

    public static void clear(NumenPlayer her, String why) {
        stop(her, why);
    }

    public static boolean active(NumenPlayer her) {
        return her != null && SESSIONS.containsKey(her.getUUID());
    }

    static Session session(NumenPlayer her) {
        return her == null ? null : SESSIONS.get(her.getUUID());
    }

    private static void onDeath(NumenPlayer her) {
        if (her != null) {
            stop(her, "她死亡/移除");
            LastKnown.forget(her);
            GunLoadout.clear(her);
            WeaponPolicy.forget(her);
            // 任务③：死亡后追击豁免必须彻底清掉（numen 的 dropNoResult 不会走 cleanup）
            PursueExemption.forget(her);
        }
    }

    /**
     * LKP 续命：目标最后一次被看见还不到 {@link #ALERT_TICKS} 时，把警戒期延长到
     * 「最后看见 +10 秒」，而不是按本轮结束时间立刻脱战。
     *
     * <p>用户 2026-11-21 要求：目标脱离视野/超射程不能马上清空战斗状态；只有确认死亡、
     * 跨维度、或最后一次看见超过 10 秒，才彻底结束。返回 true 表示会话还在（Director 别停）。
     */
    public static boolean keepAliveByLkp(NumenPlayer her) {
        Session session = session(her);
        if (session == null || her == null) {
            return false;
        }
        long seen = session.lastSeenTick(her);
        if (seen <= 0L) {
            return false;
        }
        long now = now(her);
        if (now - seen > ALERT_TICKS) {
            return false;
        }
        session.alertUntil = Math.max(session.alertUntil, seen + ALERT_TICKS);
        return true;
    }

    /** 当前会话轮次（没有会话返回 0）。给 {@code PromptGate} 的变化检测用，只读。 */
    public static int roundNo(NumenPlayer her) {
        Session session = session(her);
        return session == null ? 0 : session.roundNo;
    }

    /** 给 {@code <combat>} 标签与诊断用。 */
    public static String promptAttrs(NumenPlayer her) {        Session session = session(her);
        if (session == null) {
            return "";
        }
        long now = now(her);
        StringBuilder out = new StringBuilder();
        out.append(" session=\"").append(session.mode.id).append('"')
                .append(" session_target=\"").append(xml(session.targetName)).append('"')
                .append(" round=\"").append(session.roundNo).append('"');
        if (session.round == null && session.alertUntil > now) {
            out.append(" alert_s=\"").append((session.alertUntil - now) / 20).append('"');
        }
        return out.toString();
    }

    public static String describe(NumenPlayer her) {
        Session session = session(her);
        if (session == null) {
            return "无";
        }
        long now = now(her);
        String state;
        if (session.round != null) {
            state = "第 " + session.roundNo + " 轮交战中";
        } else if (session.alertUntil > now) {
            state = "警戒搜索（" + (session.alertUntil - now) / 20 + "s）";
        } else {
            state = "等待重试";
        }
        return session.mode.id + " → " + session.targetName + "，" + state;
    }

    private static boolean isOwner(NumenPlayer her, Player target) {
        try {
            ServerPlayer owner = her.resolveOwnerPlayer();
            return owner != null && owner.getUUID().equals(target.getUUID());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static long now(NumenPlayer her) {
        return her.level().getGameTime();
    }

    private static String xml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    private enum Mode {
        EXPLICIT("explicit"),
        AUTO_ALERT("auto");

        private final String id;

        Mode(String id) {
            this.id = id;
        }
    }

    static final class Session {
        private Mode mode = Mode.AUTO_ALERT;
        private UUID targetUuid;
        private int targetId = -1;
        private String targetName = "";
        private boolean ownerTarget;
        private AttackTaskRecord modelRecord;
        private AttackCompanionTask round;
        private AttackTaskRecord roundRecord;
        private long alertUntil;
        private long nextTryAt;
        private long deadline;
        private long createdAt;
        private int roundNo;

        /** 目标实体（玩家按 UUID 取当前 body，复活后 entity id 会变）。 */
        LivingEntity resolve(NumenPlayer her) {
            long now = now(her);
            if (targetUuid != null) {
                ServerPlayer player = her.getServer() == null ? null
                        : her.getServer().getPlayerList().getPlayer(targetUuid);
                if (player == null || !player.isAlive() || player.isRemoved()
                        || player.isCreative() || player.isSpectator()
                        || player.level() != her.level()) {
                    return null;
                }
                targetId = player.getId();
                targetName = player.getName().getString();
                return player;
            }
            Entity entity = her.level().getEntity(targetId);
            return entity instanceof LivingEntity living && living.isAlive() && !living.isRemoved()
                    ? living : null;
        }

        /** 目标不在了，找一个新敌人（优先最近的敌对生物；玩家只取允许攻击的 PVP 候选）。 */
        LivingEntity replacement(NumenPlayer her) {
            // 玩家目标按 UUID 追踪：在警戒窗口里优先等本人复活，绝不要因为附近有怪
            // 就把 engage(Steve) 的会话换成打僵尸，否则 Steve 复活后会话已经丢了。
            if (targetUuid != null) {
                return null;
            }
            double range = Math.max(REPLACEMENT_RANGE, TaczConfig.pvpRange());
            List<LivingEntity> candidates = her.level().getEntitiesOfClass(
                    LivingEntity.class,
                    her.getBoundingBox().inflate(Math.min(range, 48.0D)),
                    entity -> entity instanceof Enemy && entity != her && entity.isAlive());
            LivingEntity best = candidates.stream()
                    .filter(entity -> Permission.judge(her, Action.attack(entity)).allowed())
                    .min(Comparator.comparingDouble(her::distanceToSqr))
                    .orElse(null);
            if (best != null) {
                return best;
            }
            if (TaczConfig.pvpEngage() != PvpPolicy.OFF) {
                for (Player player : PvpMemory.candidates(her)) {
                    if (isOwner(her, player)) {
                        continue; // 自动警戒不追主人
                    }
                    if (player.isAlive() && player.distanceTo(her) <= range
                            && Permission.judge(her, Action.attack(player)).allowed()) {
                        return player;
                    }
                }
            }
            return null;
        }

        void remember(NumenPlayer her, Entity entity) {
            targetId = entity.getId();
            targetUuid = entity instanceof Player player ? player.getUUID() : null;
            targetName = entity.getName().getString();
            ownerTarget = entity instanceof Player player && isOwner(her, player);
        }

        /** 这个会话目标最后一次被看见的 tick（LKP）；0 = 没有记录。 */
        long lastSeenTick(NumenPlayer her) {
            if (targetUuid != null) {
                return LastKnown.player(her, targetUuid).map(LastKnown.Ghost::seenTick).orElse(0L);
            }
            for (LastKnown.Ghost ghost : LastKnown.ghosts(her)) {
                if (ghost.entityId() == targetId) {
                    return ghost.seenTick();
                }
            }
            return 0L;
        }

        /** 检查模型自己的 engage 记录：取消/替换就清会话；成功/超时进入警戒。 */
        void syncModelRecord(NumenPlayer her) {
            if (modelRecord == null) {
                return;
            }
            TaskState state = modelRecord.getState();
            long now = now(her);
            // engage 的 Job 可能还没被 dispatcher 放进 TaskSlot（权限准备/排队）；
            // 60 tick 还停在 PENDING 就当作没启动，避免会话永远卡住。
            if (state == TaskState.PENDING && now - createdAt > 60L) {
                modelRecord = null;
                CombatSession.stop(her, "engage 任务没有启动（权限/排队失败）");
                return;
            }
            if (!state.isTerminal()) {
                return;
            }
            TaskRecord.StopCause cause = modelRecord.getStopCause();
            var lastResult = modelRecord.getResult();
            modelRecord = null;
            if (cause != null) {
                CombatSession.stop(her, "模型停止/替换了 engage（" + cause + "）");
                return;
            }
            if (lastResult != null && !lastResult.success() && lastResult.kind() == ErrorKind.DENIED) {
                CombatSession.stop(her, "engage 攻击权限被拒绝");
                return;
            }
            long seen = lastSeenTick(her);
            alertUntil = Math.max(now + ALERT_TICKS, seen > 0L ? seen + ALERT_TICKS : 0L);
            nextTryAt = now;
            NumenTacz.LOG.info("[numen_tacz] 持续交战：本轮结束（{}），进入 {} 秒警戒搜索",
                    state, ALERT_TICKS / 20);
        }

        boolean hasRound() {
            return round != null;
        }

        boolean modelPending() {
            return modelRecord != null;
        }

        boolean explicitMode() {
            return mode == Mode.EXPLICIT;
        }

        /** 让位（Flee/反射/模型任务）：只松开方向盘，不结束会话。 */
        void pauseRound(NumenPlayer her, com.dwinovo.numen.task.Task.StopReason why) {
            if (round != null) {
                try {
                    round.stop(her, why);
                } catch (RuntimeException ignored) {
                    // 身体可能已经没了
                }
            }
            try {
                her.controls().releaseAll();
            } catch (RuntimeException ignored) {
                // 同上
            }
        }

        boolean isAlerting(long now) {
            return round == null && alertUntil > now;
        }

        boolean deadlinePassed(long now) {
            return mode == Mode.EXPLICIT && deadline > 0L && now > deadline;
        }

        boolean canRetry(long now) {
            return round == null && now >= nextTryAt;
        }

        void startRound(NumenPlayer her, LivingEntity target) {
            long now = now(her);
            remember(her, target);
            AttackTaskRecord record = new AttackTaskRecord(
                    "tacz_session", "session-" + now, now + ROUND_TICKS,
                    List.of(target.getId()), false);
            AttackCompanionTask task = new AttackCompanionTask(her, record);
            try {
                task.start(her);
            } catch (RuntimeException broken) {
                NumenTacz.LOG.error("[numen_tacz] 持续交战启动失败（{} tick 后重试）", RETRY_TICKS, broken);
                alertUntil = now + ALERT_TICKS;
                nextTryAt = now + RETRY_TICKS;
                return;
            }
            this.round = task;
            this.roundRecord = record;
            this.roundNo++;
            this.alertUntil = 0L;
            NumenTacz.LOG.info("[numen_tacz] 持续交战：第 {} 轮 → {}（id={}，{} 格）",
                    this.roundNo, target.getName().getString(), target.getId(),
                    String.format(java.util.Locale.ROOT, "%.1f", her.distanceTo(target)));
        }

        boolean tickRound(NumenPlayer her) {
            if (round == null) {
                return false;
            }
            // 直接 tick 的任务不经过 TaskSlot 的 deadline，自己补上，避免卡死一轮
            if (roundRecord != null && now(her) >= roundRecord.getDeadlineGameTime()) {
                finishRound(her, TaskState.TIMEOUT);
                return true;
            }
            TaskState state = round.tick(her);
            if (state == TaskState.RUNNING) {
                return true;
            }
            finishRound(her, state);
            return true;
        }

        void finishRound(NumenPlayer her, TaskState state) {
            AttackCompanionTask ended = this.round;
            this.round = null;
            this.roundRecord = null;
            var result = (com.dwinovo.numen.task.TaskResult) null;
            if (ended != null) {
                GunCombat.reset(GunStates.of(ended));
                GunStates.drop(ended);
                try {
                    result = ended.result(state);
                } catch (RuntimeException ignored) {
                    // 结果拿不到不影响会话
                }
            }
            try {
                her.controls().releaseAll();
            } catch (RuntimeException ignored) {
                // 身体可能已经没了
            }
            if (result != null && !result.success() && result.kind() == ErrorKind.DENIED) {
                CombatSession.stop(her, "本轮攻击权限被拒绝");
                return;
            }
            long now = now(her);
            long seen = lastSeenTick(her);
            this.alertUntil = Math.max(now + ALERT_TICKS, seen > 0L ? seen + ALERT_TICKS : 0L);
            this.nextTryAt = now + (state == TaskState.FAILED ? RETRY_TICKS : 0L);
            NumenTacz.LOG.info("[numen_tacz] 持续交战：第 {} 轮结束（{}），{} 秒警戒搜索",
                    this.roundNo, state, ALERT_TICKS / 20);
        }

        void stop(NumenPlayer her, String why) {
            AttackCompanionTask ended = this.round;
            this.round = null;
            this.roundRecord = null;
            if (ended != null) {
                GunCombat.reset(GunStates.of(ended));
                GunStates.drop(ended);
                try {
                    ended.stop(her, com.dwinovo.numen.task.Task.StopReason.REPLACED);
                    ended.result(TaskState.CANCELLED);
                } catch (RuntimeException ignored) {
                    // 身体可能已经没了
                }
            }
            try {
                her.controls().releaseAll();
            } catch (RuntimeException ignored) {
                // 同上
            }
        }
    }
}
