package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.tactical.StrafeMotion;
import com.dwinovo.numen.core.combat.Menace;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.Task;
import com.dwinovo.numen.task.TaskRecord;
import com.dwinovo.numen.task.TaskState;
import com.dwinovo.numen.task.reflex.Reflex;
import net.minecraft.world.entity.LivingEntity;

/**
 * 多轮战斗的驱动器（P3，顺序 28）。
 *
 * <p>它不直接开火，只做三件事：
 * <ol>
 *   <li>盯着 {@link CombatSession} 里模型自己的 {@code engage} 记录：目标死了/超时就进入警戒；</li>
 *   <li>警戒期间每 tick 找目标：玩家按 UUID 追踪（复活后 entity id 变了也能找到），
 *       找不到就找新敌人；找到就启动下一轮 {@code AttackCompanionTask}；</li>
 *   <li>一轮结束后不立刻清仇恨，而是再进入 10 秒警戒，形成“多轮自持”。</li>
 * </ol>
 *
 * <p>优先级 28：Flee(25)/PvpSurvival(26) 仍然优先；CombatReflex(24) 的闪避也优先。
 * 它只在没有模型前台任务时驱动，模型随时可以用 {@code numen.task.stop}（初始 engage）
 * 或 {@code tacz.gun.stop_engage()}（持续会话）把方向盘拿回去。
 *
 * <p>HP≤6 或有效血量≤8 时不抢方向盘（交给 Flee/PvpSurvival），会话保留，回血后继续。
 */
public final class CombatDirector implements Task, Reflex {
    public static final String ID = "tacz_combat_session";

    @Override
    public boolean canRun(NumenPlayer companion) {
        CombatSession.Session session = CombatSession.session(companion);
        if (session == null) {
            return false;
        }
        // 方向盘互斥（P0-1）：反射正在横移/开火时，绝不让 Director 再插一套连发。
        // 反射自己就负责「边躲边打」；等它 finish（含 60 秒交还）再接管。
        if (CombatReflex.isActive(companion)) {
            return false;
        }
        session.syncModelRecord(companion);
        session = CombatSession.session(companion);
        if (session == null) {
            return false;
        }
        long now = companion.level().getGameTime();
        if (session.deadlinePassed(now)) {
            CombatSession.stop(companion, "显式交战达到时长上限");
            return false;
        }
        if (companion.getHealth() <= TaczConfig.pvpRetreatHp() || Menace.outmatched(companion)) {
            return false;
        }
        // 模型自己的 engage 还在跑：由 numen 的前台任务处理，不要重复
        if (session.modelPending()) {
            return false;
        }
        if (currentTaskBlocks(companion, session)) {
            return false;
        }
        if (session.hasRound()) {
            return true;
        }
        if (!session.isAlerting(now)) {
            // LKP：最后一次看见还不到 10 秒 → 保留会话，让模型用 pursue 追最后位置。
            // 只有确认死亡、跨维度、或超过 10 秒没有再次看见，才彻底脱战。
            if (CombatSession.keepAliveByLkp(companion)) {
                return true;
            }
            CombatSession.stop(companion, "最后一次看见超过 10 秒，脱战");
            return false;
        }
        if (!session.canRetry(now)) {
            return false;
        }
        LivingEntity target = session.resolve(companion);
        if (target == null) {
            target = session.replacement(companion);
        }
        return target != null && worthAutoStart(companion, target);
    }

    /**
     * 底层要不要自动开下一轮。
     *
     * <p>目标就在眼前（≤32 格或有视线）→ 照旧自动开打；只剩「最后已知位置」时，
     * 交给模型 {@code tacz.move.pursue} 决定，不替它追（用户 2026-11-21 口径：
     * LKP 是模型可用的信息，不是底层自动追杀的许可）。
     */
    private static boolean worthAutoStart(NumenPlayer companion, LivingEntity target) {
        if (target == null) {
            return false;
        }
        try {
            return companion.distanceTo(target) <= 32.0D || companion.hasLineOfSight(target);
        } catch (RuntimeException | LinkageError broken) {
            return true;
        }
    }

    @Override
    public TaskState tick(NumenPlayer companion) {
        CombatSession.Session session = CombatSession.session(companion);
        if (session == null) {
            return TaskState.RUNNING;
        }
        // 反射可能在本 tick 之前抢到方向盘：她正在打，Director 不重复开火/走位
        if (CombatReflex.isActive(companion)) {
            return TaskState.RUNNING;
        }
        session.syncModelRecord(companion);
        session = CombatSession.session(companion);
        if (session == null) {
            return TaskState.RUNNING;
        }
        long now = companion.level().getGameTime();
        if (session.deadlinePassed(now)) {
            CombatSession.stop(companion, "显式交战达到时长上限");
            return TaskState.RUNNING;
        }
        if (session.hasRound()) {
            // 本轮结束会在 finishRound 里进入警戒，下一 tick 重新找目标
            session.tickRound(companion);
            return TaskState.RUNNING;
        }
        if (currentTaskBlocks(companion, session)) {
            return TaskState.RUNNING;
        }
        if (!session.isAlerting(now) || !session.canRetry(now)) {
            return TaskState.RUNNING;
        }
        LivingEntity target = session.resolve(companion);
        if (target == null) {
            target = session.replacement(companion);
        }
        if (target != null && worthAutoStart(companion, target)) {
            session.startRound(companion, target);
        }
        return TaskState.RUNNING;
    }

    @Override
    public void stop(NumenPlayer companion, StopReason why) {
        CombatSession.Session session = CombatSession.session(companion);
        if (session == null) {
            return;
        }
        session.pauseRound(companion, why);
        NumenTacz.LOG.info("[numen_tacz] 持续交战暂让位（{}），会话保留", why);
    }

    private static TaskRecord currentTask(NumenPlayer companion) {
        return CompanionTickDispatcher.currentTaskFor(companion.getUUID());
    }

    /**
     * 模型前台任务是否应该让位。
     *
     * <p>显式 engage 是「直到指令结束」的强指令：普通任务（走位、种地、别的 fight）不会
     * 让会话停摆；只有模型显式下达的躲/撤才让位。自动警戒则所有模型任务都让位。
     */
    private static boolean currentTaskBlocks(NumenPlayer companion, CombatSession.Session session) {
        // sync 任务不在 currentTaskFor 里：模型/反射已经在横移时，让它们先把这一段做完
        if (StrafeMotion.isActive(companion)) {
            return true;
        }
        TaskRecord current = currentTask(companion);
        if (current == null) {
            return false;
        }
        if (!session.explicitMode()) {
            return true;
        }
        String tool = current.getToolName();
        if (tool == null) {
            return false;
        }
        return tool.equals("tacz.move.strafe")
                || tool.equals("tacz.move.retreat")
                || tool.equals("numen.move.flee");
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String name() {
        return ID;
    }

    @Override
    public String describe() {
        return "多轮持续交战：模型显式 engage 或非主人 PVP 击杀后，目标死亡不立刻清仇恨，"
                + "进入 10 秒警戒搜索；玩家复活或新敌人出现会立刻重锁，直到目标脱战/指令结束。";
    }
}
