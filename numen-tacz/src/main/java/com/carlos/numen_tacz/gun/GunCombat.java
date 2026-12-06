package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.combat.CombatSession;
import com.carlos.numen_tacz.combat.CompanionTargets;
import com.carlos.numen_tacz.combat.PvpMemory;
import com.carlos.numen_tacz.combat.WeaponPolicy;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Hotbar;
import java.util.Optional;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

/**
 * 战斗任务里的枪械总控，是 Mixin 注入点与枪械实现之间唯一的桥。
 *
 * <p>每个 tick 的流程：
 * <ol>
 *   <li>{@link #begin}（注入 {@code AbstractCompanionTask.tick} 头部）：
 *       判断这个假人本 tick 是否由枪械接管；主手不是枪就尝试从背包切一把过来；</li>
 *   <li>{@link #tick}（注入 {@code AttackCompanionTask.shootAt} 头部）：
 *       推进连发状态机，抬枪 / 等冷却 / 开火 / 换弹全在里面；</li>
 *   <li>其余注入点（surveyField / actionAgainst / 站位环 / tickWeapon）
 *       读 {@link GunState#active} 决定要不要改写原版决策。</li>
 * </ol>
 *
 * <p><b>安全退化</b>：只要没有 TACZ、没有枪、或枪和备弹都空了，{@code active} 就是 false，
 * 上述所有注入点都会原样放行，行为与没装这个 mod 完全一致。
 */
public final class GunCombat {
    /** 枪的站位环：太近容易被近战打断，太远超出有效射程。 */
    public static final double MIN_RANGE = 8.0D;
    public static final double MAX_RANGE = 24.0D;

    /**
     * 枪械模式下 {@code surveyField} 的索敌半径。
     *
     * <p>原版是写死的 12 格：如果站位环放到 24 格而索敌还是 12 格，
     * 她会一边后退一边「看不见」目标，战斗直接判 DONE。所以两者必须一起放大。
     */
    public static final double SCAN_RANGE = MAX_RANGE + 4.0D;

    private static final int SWITCH_RETRY_TICKS = 20;
    /** 射界被挡而收枪的冷静期：60 tick = 3 秒，够原版走近/换位置。 */
    private static final int BLOCKED_COOLDOWN_TICKS = 60;
    private static final java.util.Set<String> FAILED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 供静态注入点（{@code AttackPlan.actionAgainst}）读取的「本 tick 是否枪械战斗」。 */
    private static boolean gunTickActive;
    /**
     * 本 tick 的“枪械意图”。冷却期 {@code gunTickActive=false}，但 {@code intentRanged=true}；
     * AttackPlan.actionAgainst 必须靠它继续走 BOW，否则会翻回 SKIRMISH/近战。
     */
    private static boolean gunIntentActive;

    private GunCombat() {
    }

    public static boolean gunTickActive() {
        return gunTickActive;
    }

    public static boolean gunIntentActive() {
        return gunIntentActive;
    }

    /**
     * 只看一眼：这场战斗会不会由枪械接管（不改任何状态）。
     *
     * <p>判定与 {@link #begin} 一致：主手是「有弹 / 有备弹可换」的枪，或者背包里有一把这样的枪。
     * 给 {@code /taczt fight} 的预检和 {@link DebugFight} 的战后归因用 ——
     * 没有可用枪时这里返回 empty，意味着本场战斗完全由原版逻辑驱动。
     */
    public static Optional<GunHandle> wouldUse(ServerPlayer player) {
        if (player == null || !TaczGate.present()) {
            return Optional.empty();
        }
        // 2026-11-22（任务①）：模型用 tacz.gun.equip 选过的枪优先，其次是主手、
        // 最后才是“排序最好的一把”。FleeGuard 的 armed 判定与 judgeNoPath 都走这里，
        // 保持和真正开火时同一把枪。
        return GunHand.preferred(player);
    }

    /** 每个战斗 tick 开头调用。 */
    public static boolean begin(ServerPlayer player, GunState state) {
        try {
            return begin0(player, state);
        } catch (RuntimeException failure) {
            failOnce("准备枪械状态", failure);
            state.active = false;
            gunTickActive = false;
            return false;
        }
    }

    private static boolean begin0(ServerPlayer player, GunState state) {
        state.player = player;

        if (!TaczGate.present()) {
            state.intentRanged = false;
            gunIntentActive = false;
            return deactivate(state);
        }

        Optional<GunHandle> main = GunHand.mainHand(player);
        Optional<GunHandle> usableMain = main.filter(GunCombat::usable);

        // 武器策略是唯一裁决点：偏好（auto/ranged/melee）× 距离 × 弹药 × 模型选枪。
        // 先算意图，再看冷静期：这样 3 秒 shootCooldown 里 intentRanged 仍为 true，
        // 注入点不会翻回近战/原版 8~12 环，看门狗才有机会换位置。
        //
        // 2026-11-22（任务①）：候选枪与自动切枪都改用 GunHand.preferred ——
        // 模型用 equip 选的枪必须优先，之前这里用 bestUsable 会把模型的选择覆盖掉。
        Optional<GunHandle> preferred = GunHand.preferred(player);
        GunSnapshot candidate = preferred.map(GunHandle::data).orElse(null);
        boolean wasRanged = state.lastRanged != null && state.lastRanged;
        WeaponPolicy.Decision decision = WeaponPolicy.decide(
                player, candidate, distanceToTarget(player, state), wasRanged);

        // 动态愤怒分级（P1+）：目标是玩家时，怒值低强制近战/空手；怒值高允许拔枪。
        // 单条 PVP 规则只在这里落地，WeaponPolicy 保持“唯一裁决点”的通用性。
        //
        // 2026-11-22（任务①）：这里曾经是「底层夺回武器权」的第二处——
        // 模型刚 equip 的枪会被 anger 分级强制收走。现在两条豁免：
        //   1) 被对方举镜瞄准（任务②的通行证）→ 保持枪械还击；
        //   2) 模型显式选枪 → 跳过愤怒降级（模型的选择高于底层的礼仪规则）。
        if (state.target instanceof Player targetPlayer && player instanceof NumenPlayer companion) {
            if (targetPlayer instanceof NumenPlayer other && CompanionTargets.allowed(companion, other)) {
                // Q1（2026-11-29）：同伴目标没有"愤怒值"这回事（没被打过就没有怒），
                // 但双方都是带枪的假人 —— 不套用玩家那套愤怒降级，否则贴脸会被改成近战。
                decision = new WeaponPolicy.Decision(candidate != null,
                        candidate == null ? "同伴目标，但没有可用枪" : "同伴目标 → 允许用枪");
            } else if (CombatSession.isGunfight(companion, targetPlayer)) {
                // 显式 engage / 击杀后的持续交战：第二轮不能因为 anger 归零就改挥拳
                decision = new WeaponPolicy.Decision(candidate != null,
                        candidate == null ? "持续交战，但没有可用枪" : "持续交战指令，使用枪械");
            } else if (PvpMemory.aimedAtMe(companion, targetPlayer) && candidate != null) {
                decision = new WeaponPolicy.Decision(true,
                        "被 " + targetPlayer.getName().getString()
                                + " 举镜瞄准 → 保持枪械还击（底层不收回）");
            } else if (WeaponPolicy.modelChoseGun(companion) && candidate != null) {
                decision = new WeaponPolicy.Decision(true,
                        "模型已选枪 → 跳过 PVP 愤怒降级（底层不夺权）");
            } else if (PvpMemory.meleeOnly(companion, targetPlayer)) {
                decision = new WeaponPolicy.Decision(false, "PVP 愤怒值低，只用近战/空手");
            } else if (PvpMemory.forceGuns(companion, targetPlayer) && candidate != null) {
                decision = new WeaponPolicy.Decision(true, "PVP 愤怒值高，拔枪反击");
            }
        }
        state.decision = decision.reason();
        state.intentRanged = decision.ranged();
        gunIntentActive = decision.ranged();
        // 只在「用枪 ↔ 近战」翻转时打一条，不然距离每 tick 变一次会把日志刷爆
        if (state.lastRanged == null || state.lastRanged != decision.ranged()) {
            state.lastRanged = decision.ranged();
            NumenTacz.LOG.info("[numen_tacz] 武器决策：{}（{}）", decision.reason(), player.getName().getString());
        }
        if (!decision.ranged()) {
            state.intentRanged = false;
            gunIntentActive = false;
            return deactivate(state);
        }

        // 枪械走位看门狗：目标移动/射界被挡/自己卡住时设置 repathNow/forcedGoal。
        // 放在冷静期判断之前，冷静期也要能重新规划走位。
        if (state.watchdog == null) {
            state.watchdog = new CombatWatchdog();
        }
        state.watchdog.tick(player, state.target, state);

        // 刚刚因为射界被挡收枪：这 3 秒不接管开火，但保持远程计划 + 允许走位
        if (player.level().getGameTime() < state.gunCooldownUntil) {
            state.decision = "射界冷静期，暂不接管（保持远程计划）";
            return deactivate(state);
        }

        if (usableMain.isPresent()) {
            return activate(state);
        }

        // 主手不是可用的枪：尝试从背包切一把（每 20 tick 最多试一次，避免刷包）
        if (!player.isUsingItem() && player.tickCount - state.lastSwitchTick >= SWITCH_RETRY_TICKS) {
            Optional<GunHandle> better = GunHand.preferred(player);
            if (better.isPresent() && !sameSlot(main, better.get().slot())) {
                state.lastSwitchTick = player.tickCount;
                try {
                    Hotbar.hold(player, better.get().slot());
                } catch (RuntimeException broken) {
                    failOnce("切换主手武器", broken);
                }
            }
        }
        return deactivate(state);
    }

    /** 到上一 tick 目标的距离；没有目标返回 -1（策略里当作「还没锁定」）。 */
    private static double distanceToTarget(ServerPlayer player, GunState state) {
        Entity target = state.target;
        if (target == null || !target.isAlive() || target.level() != player.level()) {
            return -1.0D;
        }
        return player.distanceTo(target);
    }

    /**
     * 推进当前目标的连发。
     *
     * @return true 表示已经接管（调用方应 return RUNNING 并跳过原版弓弩逻辑）
     */
    public static boolean tick(Entity target, GunState state) {
        if (!state.active || state.player == null || target == null) {
            return false;
        }
        try {
            return tick0(target, state);
        } catch (RuntimeException failure) {
            failOnce("推进连发", failure);
            state.active = false;
            state.burst = null;
            state.burstTarget = null;
            gunTickActive = false;
            return true;
        }
    }

    private static boolean tick0(Entity target, GunState state) {
        // 目标死亡/移除时立刻取消排队中的连发，绝不打空气
        if (target == null || target.isRemoved() || !target.isAlive()) {
            if (state.burst != null) {
                state.burst.abort();
            }
            state.burst = null;
            state.burstTarget = null;
            state.active = false;
            state.intentRanged = false;
            gunTickActive = false;
            gunIntentActive = false;
            return false;
        }
        if (state.burst == null || state.burstTarget != target) {
            if (state.burst != null) {
                state.burst.abort();
            }
            state.burst = GunShot.burst(state.player, target);
            state.burstTarget = target;
        }

        GunShot burst = state.burst;
        int shotsBefore = burst.shotsFired();
        GunShot.Result result = burst.tick();
        if (burst.shotsFired() > shotsBefore && state.player != null) {
            state.lastShotTick = state.player.level().getGameTime();
        }
        if (result.finished()) {
            String summary = burst.summary();
            burst.abort(); // 收枪 + 取消举镜
            state.burst = null;
            state.burstTarget = null;
            state.active = false;
            if (result.blockedOut()) {
                state.gunCooldownUntil = state.player.level().getGameTime() + BLOCKED_COOLDOWN_TICKS;
                NumenTacz.LOG.info("[numen_tacz] 射界被挡，收枪 {} 秒交给走位/近战：{}",
                        BLOCKED_COOLDOWN_TICKS / 20, result.message());
            } else {
                NumenTacz.LOG.info("[numen_tacz] 枪械停止，让位原版：{}（{}）", result.message(), summary);
            }
        }
        // 只有仍然处于枪械模式才让注入点取消原版逻辑；
        // 本轮刚刚结束（没弹/目标没了）就立刻放行，本 tick 就让原版接管，不留空窗。
        return state.active;
    }

    /** 任务结束/被抢占时清理，避免残留引用。 */
    public static void reset(GunState state) {
        if (state.burst != null) {
            state.burst.abort();
        }
        state.burst = null;
        state.burstTarget = null;
        state.active = false;
        state.intentRanged = false;
        gunTickActive = false;
        gunIntentActive = false;
        state.repathNow = false;
        state.forcedGoal = null;
        state.forcedUntil = 0L;
        state.lastShotTick = 0L;
        state.watchdog = null;
        state.player = null;
    }

    private static boolean usable(GunHandle handle) {
        GunSnapshot gun = handle.data();
        return gun.loaded() || gun.canReload();
    }

    private static boolean sameSlot(Optional<GunHandle> main, int slot) {
        return main.isPresent() && main.get().slot() == slot;
    }

    private static boolean activate(GunState state) {
        if (!state.active || state.lastShotTick <= 0L) {
            // 新一轮接管：给看门狗一个“最近开过火”的起点，避免一进来就判定 40 tick 没开火
            state.lastShotTick = state.player == null ? 0L : state.player.level().getGameTime();
        }
        state.active = true;
        gunTickActive = true;
        gunIntentActive = true;
        return true;
    }

    private static boolean deactivate(GunState state) {
        state.active = false;
        gunTickActive = false;
        return false;
    }

    /** 出错只记一次，避免每 tick 刷屏把日志撑爆。 */
    private static void failOnce(String what, RuntimeException failure) {
        if (FAILED.add(what)) {
            NumenTacz.LOG.error("[numen_tacz] {} 出错，枪械逻辑本 tick 让位给原版", what, failure);
        }
    }
}
