package com.carlos.numen_tacz.mixin;

import com.carlos.numen_tacz.gun.GunCombat;
import com.dwinovo.numen.core.combat.AttackPlan;
import com.dwinovo.numen.core.combat.Battlefield;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 让「枪械战斗」优先走远程分支。
 *
 * <p>原版 {@code actionAgainst} 在「敌人没武器 + 追得到 + 自己有近战武器」时会选 SKIRMISH。
 * 假人手里拿着枪时我们更希望它站远点开枪，所以在返回值上直接改成 BOW。
 *
 * <p>注入是静态的，靠 {@link GunCombat#gunTickActive()} 得知「当前正在 tick 的这个假人是否用枪」；
 * 服务器主线程里 {@code onTick → surveyField → decide → actionAgainst} 是同一调用栈，
 * 所以这个标记永远不会串到别的同伴身上。
 */
@Mixin(value = AttackPlan.class, remap = false)
public abstract class AttackPlanMixin {
    @Inject(method = "actionAgainst", at = @At("RETURN"), cancellable = true, remap = false)
    private static void numenTacz$actionAgainst(Battlefield field, Battlefield.Foe foe,
                                                CallbackInfoReturnable<AttackPlan.Action> cir) {
        if ((GunCombat.gunTickActive() || GunCombat.gunIntentActive()) && field.hasRanged()) {
            cir.setReturnValue(AttackPlan.Action.BOW);
        }
    }
}
