package com.carlos.numen_tacz.mixin;

import com.carlos.numen_tacz.combat.TaskActivity;
import com.carlos.numen_tacz.gun.GunCombat;
import com.carlos.numen_tacz.gun.GunStates;
import com.carlos.numen_tacz.gun.MixinProbe;
import com.dwinovo.numen.core.FailureType;
import com.dwinovo.numen.core.task.base.AbstractCompanionTask;
import com.dwinovo.numen.core.task.combat.AttackCompanionTask;
import com.dwinovo.numen.core.task.combat.AttackTaskRecord;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.task.TaskRecord;
import com.dwinovo.numen.task.TaskState;
import java.util.Set;
import java.util.stream.Collectors;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 战斗 tick 的最开头，先让枪械层判断本 tick 是否接管、顺便把枪切到主手；
 * 另外把一条「说了等于没说」的失败文案换成能定位问题的版本。
 *
 * <p>之所以插在父类 {@code tick(NumenPlayer)} 而不是子类 {@code onTick()}：
 * 子类里拿不到 {@code player} 字段，而 {@code tick} 的参数就是同伴本体，最干净。
 *
 * <p>只对 {@link AttackCompanionTask} 生效 —— 挖矿、赶路、建造这些任务完全不碰枪。
 */
@Mixin(value = AbstractCompanionTask.class, remap = false)
public abstract class AbstractCompanionTaskMixin {
    /** 原版 {@code AttackCompanionTask.finish()} 里那句看不出原因的失败文案。 */
    @Unique
    private static final String NUMEN_TACZ_VAGUE_FAIL = "none of the requested entity ids could be attacked";

    @Shadow
    @Final
    protected TaskRecord r;

    @Shadow
    protected abstract void fail(String why, FailureType t, String hint);

    /** 给 {@link MixinProbe} 反射自检用：目标类里存在这个方法就说明注入成功。 */
    @Unique
    private static String numenTacz$marker() {
        return "installed";
    }

    @Inject(method = "tick", at = @At("HEAD"), remap = false)
    private void numenTacz$tickHead(NumenPlayer companion, CallbackInfoReturnable<TaskState> cir) {
        MixinProbe.noteTaskTick(this);
        // 记「这具身体刚刚在跑谁的任务」，主动索敌本能靠它判断该不该让位
        TaskActivity.note(companion, this, companion.level().getGameTime());

        if (!(((Object) this) instanceof AttackCompanionTask)) {
            return;
        }
        GunCombat.begin(companion, GunStates.of(this));
    }

    /**
     * 把 {@code none of the requested entity ids could be attacked} 换成真正的原因。
     *
     * <p>这条文案是 {@code AttackCompanionTask.finish()} 的兜底分支，触发条件几乎只有一个：
     * 目标在 {@code surveyField} 里被标成 unreachable（或者干脆没进过 foes），所以
     * {@code defeated()} 为空、{@code refused()} 也为空。只改文案，不改任何判定逻辑。
     */
    @Inject(
            method = "fail(Ljava/lang/String;Lcom/dwinovo/numen/core/FailureType;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void numenTacz$clarifyFail(String why, FailureType type, CallbackInfo ci) {
        if (!NUMEN_TACZ_VAGUE_FAIL.equals(why) || !(this.r instanceof AttackTaskRecord record)) {
            return;
        }
        Set<Integer> unreachable = record.unreachable();
        if (unreachable.isEmpty()) {
            return;
        }

        String ids = unreachable.stream().map(String::valueOf).collect(Collectors.joining(", "));
        ci.cancel();
        fail("could not get to entity " + ids
                + ": pathfinding kept failing and there is no ranged weapon to fall back on,"
                + " so the attack was called off. She may be stuck — move her or clear a way through,"
                + " then try again", type, null);
    }
}
