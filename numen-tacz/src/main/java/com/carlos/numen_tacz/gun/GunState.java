package com.carlos.numen_tacz.gun;

import com.dwinovo.numen.pathing.search.Goal;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * 一个战斗任务实例自己的枪械状态。
 *
 * <p>由 Mixin 通过 {@link GunStates} 挂在 {@code AttackCompanionTask} 上，
 * 每个任务/每个假人一份，互不干扰。
 */
public final class GunState {
    /** 这个任务所属的假人（begin 时写入）。 */
    public ServerPlayer player;

    /** 本 tick 是否由枪械接管（没有枪、没有弹药时恒为 false，原版逻辑完全不受影响）。 */
    public boolean active;

    /** 当前这一轮连发。 */
    public GunShot burst;

    /** 这一轮连发锁定的目标；目标换了就重开一轮。 */
    public Entity burstTarget;

    /** 上次尝试切枪的 tick，避免每 tick 刷包。 */
    public int lastSwitchTick;

    /** 上一 tick 的战斗目标（surveyField 里写入），给武器策略算距离用。 */
    public Entity target;

    /** 最近一次武器裁决的理由，排查「她为什么拔剑」用。 */
    public String decision;

    /** 上一次裁决是「用枪」还是「近战」；只在翻转时打日志，避免每 tick 刷屏。 */
    public Boolean lastRanged;

    /**
     * 本 tick 的**武器意图**是否远程。
     *
     * <p>与 {@link #active} 的区别：射界被挡/换弹的 3 秒冷静期里 {@code active=false}，
     * 但 {@code intentRanged=true} 仍然成立。所有注入点用 {@code active || intentRanged}
     * 判断，才不会在冷静期翻回近战/原版 8~12 环——这正是“掩体后站着不动”的一半原因。
     */
    public boolean intentRanged;

    /** 本 tick 是否要求重建寻路（站到新的位置）。由 {@link CombatWatchdog} 设置。 */
    public boolean repathNow;

    /** 临时站位目标（绕侧找射界/重新接近），由 {@link CombatWatchdog} 设置。 */
    public Goal forcedGoal;

    /** 临时站位目标到期的世界时间。 */
    public long forcedUntil;

    /** 最近一次开火的世界时间，看门狗用来判断“长时间没开火”。 */
    public long lastShotTick;

    /** 本任务实例的走位看门狗。 */
    public CombatWatchdog watchdog;

    /**
     * 枪「冷静期」到哪个世界时间为止。
     *
     * <p>射界被挡太久时会设上它：这一段时间内不要再接管，让原版近战/走位去换位置，
     * 否则会出现「每 6 秒重开一轮、一轮都不开火」的死循环（2026-11-08 实测）。
     */
    public long gunCooldownUntil;
}
