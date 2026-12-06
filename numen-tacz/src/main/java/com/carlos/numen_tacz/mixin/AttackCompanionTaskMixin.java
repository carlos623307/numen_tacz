package com.carlos.numen_tacz.mixin;

import com.carlos.numen_tacz.combat.PvpMemory;
import com.carlos.numen_tacz.gun.GunCombat;
import com.carlos.numen_tacz.gun.GunState;
import com.carlos.numen_tacz.gun.GunStates;
import com.carlos.numen_tacz.gun.MeleePathGrace;
import com.dwinovo.numen.core.combat.Battlefield;
import com.dwinovo.numen.core.combat.Loadout;
import com.dwinovo.numen.core.task.combat.AttackCompanionTask;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.search.Goal;
import com.dwinovo.numen.task.TaskState;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 战斗任务的四个枪械注入点。
 *
 * <table>
 *   <tr><th>注入点</th><th>作用</th></tr>
 *   <tr><td>{@code surveyField} @ModifyArg</td><td>枪模式下索敌半径 12 → 28（与站位环同步放大）</td></tr>
 *   <tr><td>{@code surveyField} RETURN</td><td>有可用枪时把 {@code hasRanged} 补成 true，
 *       这样 {@code AttackPlan} 才会选远程分支</td></tr>
 *   <tr><td>{@code skirmishInner/Outer} RETURN</td><td>枪的站位环 8~24 格（原版弓是 8~12）</td></tr>
 *   <tr><td>{@code tickWeapon} HEAD</td><td>枪模式下不把主手换成剑去挥砍</td></tr>
 *   <tr><td>{@code shootAt} HEAD</td><td>接管开火，交给 {@link GunCombat} 的连发状态机</td></tr>
 *   <tr><td>{@code judgeNoPath} HEAD</td><td><b>与枪无关</b>：寻路失败一次不再立刻判死目标，
 *       给 {@link MeleePathGrace} 的 3 秒宽限期（近战退化路径的修复，见 HANDOFF §6.1）</td></tr>
 * </table>
 *
 * <p>所有注入都以 {@code state.active} 为前提；没有枪/没有弹药时一律放行原版逻辑。
 */
@Mixin(value = AttackCompanionTask.class, remap = false)
public abstract class AttackCompanionTaskMixin {
    @Shadow
    private Entity target;

    @Shadow
    private boolean bowFighting;

    /**
     * 枪械模式下把索敌半径从写死的 12 格放大到 {@link GunCombat#SCAN_RANGE}。
     *
     * <p>不改这个的话：站位环让假人退到 12 格外，而 {@code surveyField} 只看得见 12 格，
     * 它会以为场上没敌人，直接结束战斗。
     */
    @ModifyArg(
            method = "surveyField",
            at = @At(value = "INVOKE",
                    target = "Lcom/dwinovo/numen/core/combat/Menace;hostilesAround(Lnet/minecraft/world/entity/Entity;D)Ljava/util/List;"),
            index = 1,
            remap = false)
    private double numenTacz$scanRadius(double radius) {
        return GunStates.of(this).active ? GunCombat.SCAN_RANGE : radius;
    }

    @Inject(method = "surveyField", at = @At("RETURN"), cancellable = true, remap = false)
    private void numenTacz$surveyField(CallbackInfoReturnable<Battlefield> cir) {
        GunState state = GunStates.of(this);
        // 记下当前目标：武器策略要拿它算距离（「太近就改近战」靠这个）。
        state.target = this.target;

        Battlefield field = cir.getReturnValue();
        if (field == null) {
            return;
        }

        boolean rangedPlan = state.active || state.intentRanged;

        // PVP：玩家 foe 的 engaging 在 numen 里恒为 false（玩家不是 Mob），导致
        // 低血 HAZARD 把“正在被玩家打”误判成“没人接战”。这里只改玩家，不动 Mob。
        List<Battlefield.Foe> foes = field.foes();
        boolean engagingChanged = false;
        if (state.player instanceof NumenPlayer companion && !foes.isEmpty()) {
            List<Battlefield.Foe> rewritten = new ArrayList<>(foes.size());
            for (Battlefield.Foe foe : foes) {
                boolean engaging = foe.engaging();
                if (!engaging) {
                    Entity entity = companion.level().getEntity(foe.id());
                    if (entity instanceof Player player && PvpMemory.isEngaging(companion, player)) {
                        engaging = true;
                        engagingChanged = true;
                    }
                }
                rewritten.add(engaging == foe.engaging() ? foe : new Battlefield.Foe(
                        foe.id(), foe.distance(), foe.explosive(), foe.armed(), engaging,
                        foe.reachable(), foe.authorized()));
            }
            if (engagingChanged) {
                foes = rewritten;
            }
        }

        boolean needRanged = rangedPlan && !field.hasRanged();
        if (!needRanged && !engagingChanged) {
            return;
        }
        cir.setReturnValue(new Battlefield(
                field.effectiveHealth(),
                field.meleeReach(),
                field.hasMelee(),
                field.hasRanged() || needRanged,
                foes));
    }

    @Inject(method = "skirmishOuter", at = @At("RETURN"), cancellable = true, remap = false)
    private void numenTacz$skirmishOuter(CallbackInfoReturnable<Double> cir) {
        GunState state = GunStates.of(this);
        if (this.bowFighting && (state.active || state.intentRanged)) {
            cir.setReturnValue(GunCombat.MAX_RANGE);
        }
    }

    @Inject(method = "skirmishInner", at = @At("RETURN"), cancellable = true, remap = false)
    private void numenTacz$skirmishInner(CallbackInfoReturnable<Double> cir) {
        GunState state = GunStates.of(this);
        if (this.bowFighting && (state.active || state.intentRanged)) {
            cir.setReturnValue(GunCombat.MIN_RANGE);
        }
    }

    @Inject(method = "tickWeapon", at = @At("HEAD"), cancellable = true, remap = false)
    private void numenTacz$tickWeapon(Battlefield field, CallbackInfo ci) {
        GunState state = GunStates.of(this);
        if (this.bowFighting && (state.active || state.intentRanged)) {
            ci.cancel();
        }
    }

    @Inject(method = "shootAt", at = @At("HEAD"), cancellable = true, remap = false)
    private void numenTacz$shootAt(Loadout loadout, CallbackInfoReturnable<TaskState> cir) {
        GunState state = GunStates.of(this);
        if (!state.active) {
            // 冷静期/换弹：保持远程计划，先等枪；不要落回原版 closeIn/近战
            if (state.intentRanged) {
                cir.setReturnValue(TaskState.RUNNING);
            }
            return;
        }
        if (GunCombat.tick(this.target, state)) {
            cir.setReturnValue(TaskState.RUNNING);
        }
    }

    /**
     * P1 走位看门狗：目标移动/LOS 被挡时，先清掉旧 nav（返回 null 会让 driveApproach
     * 调 stopNav），或用临时站位目标绕侧。真正的重建发生在下一 tick 的 driveApproach。
     */
    @Inject(method = "standoffGoal", at = @At("RETURN"), cancellable = true, remap = false)
    private void numenTacz$standoffGoal(CallbackInfoReturnable<Goal> cir) {
        GunState state = GunStates.of(this);
        if (state.player == null) {
            return;
        }
        if (state.watchdog != null && state.watchdog.consumeRepath(state)) {
            cir.setReturnValue(null);
            return;
        }
        if (state.forcedGoal != null
                && state.player.level().getGameTime() <= state.forcedUntil) {
            cir.setReturnValue(state.forcedGoal);
        }
    }

    /**
     * 近战退化路径的补丁：原版只要寻路失败<b>一次</b>、且自己没有任何远程手段，
     * 就会 {@code record.unreachable(id)}，把目标打成终态 —— 整场战斗当场结束。
     *
     * <p>这正是 HANDOFF §6.1「没枪时不近战」的实测真因：僵尸在 5.6 格外，她在 3 个 tick 内
     * 寻路失败一次，任务就报 {@code none of the requested entity ids could be attacked} 退出了，
     * 而当时 {@code AttackPlan} 已经正确选了 SKIRMISH（近战）。
     *
     * <p>这里只做「延迟判死」：同一目标 3 秒内反复走不到才放行原版，避免瞬时失败直接毁掉整场战斗。
     * 与枪械无关，没有枪时同样生效。
     */
    @Inject(method = "judgeNoPath", at = @At("HEAD"), cancellable = true, remap = false)
    private void numenTacz$judgeNoPath(Entity foe, CallbackInfo ci) {
        // 有可用 TACZ 枪时，不能因为 Loadout.hasRanged()==false 就判“走不到、没有弹道”。
        // 交给看门狗/任务超时处理；没有枪时才走原版 + MeleePathGrace。
        GunState state = GunStates.of(this);
        if (state.player != null && GunCombat.wouldUse(state.player).isPresent()) {
            ci.cancel();
            return;
        }
        if (MeleePathGrace.shouldDefer(this, foe)) {
            ci.cancel();
        }
    }
}
