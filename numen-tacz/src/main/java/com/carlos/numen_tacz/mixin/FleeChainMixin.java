package com.carlos.numen_tacz.mixin;

import com.carlos.numen_tacz.combat.FleeGuard;
import com.dwinovo.numen.core.task.chain.FleeChain;
import com.dwinovo.numen.entity.NumenPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 方案 E：让 FleeChain 把 TACZ 枪算进 {@code armed}（HANDOFF §6.5.1）。
 *
 * <p>目标方法：
 * <pre>
 * private static boolean mustBreakOff(NumenPlayer companion) {
 *     Loadout loadout = Loadout.forTarget(companion, companion);
 *     return AttackPlan.breakOff(Menace.effectiveHealth(companion),
 *             loadout.hasMelee() || loadout.hasRanged(), !chasers(companion).isEmpty());
 * }
 * </pre>
 * 返回值只在「血少」或「空手 + 被追」时为 true。我们把后一种情况改掉：
 * 她身上有可用的 TACZ 枪 → {@link FleeGuard#suppress} 返回 true → 改成 false。
 * 血少的情况 {@code FleeGuard} 会主动放行，所以「真要逃命时还是会逃」。
 *
 * <p>为什么不直接改 {@code Loadout}：{@code hasMelee()/hasRanged()} 还被
 * {@code AttackPlan.actionAgainst}、{@code tickWeapon}、{@code shootAt} 用来选原版武器，
 * 让它们对 TACZ 枪返回 true 会把原版弓弩/近战逻辑带歪。这里只改「要不要逃」一个布尔值，
 * 影响面最小。
 *
 * <p>目标类是 numen 自己的类（非 Minecraft 类），所以 {@code remap = false}。
 */
@Mixin(value = FleeChain.class, remap = false)
public abstract class FleeChainMixin {
    /** 给 {@code MixinProbe} 反射自检用：目标类里有这个方法就说明本 Mixin 真的应用了。 */
    @Unique
    private static String numenTacz$fleeMarker() {
        return "installed";
    }

    @Inject(method = "mustBreakOff", at = @At("RETURN"), cancellable = true, remap = false)
    private static void numenTacz$mustBreakOff(NumenPlayer companion,
                                               CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            return; // 本来就不想逃（或者已经血少），不动
        }
        if (FleeGuard.suppress(companion)) {
            cir.setReturnValue(false);
        }
    }
}
