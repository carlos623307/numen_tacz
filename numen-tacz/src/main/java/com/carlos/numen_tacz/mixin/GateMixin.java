package com.carlos.numen_tacz.mixin;

import com.carlos.numen_tacz.combat.CompanionTargets;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.farming.CropAccess;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.permission.Gate;
import com.dwinovo.numen.permission.Verdict;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 权限层放行（两件事，都只把 {@code ASK} 改成 {@code ALLOW}）：
 *
 * <h2>1. 成熟农作物（P1+ 体验修复）</h2>
 * <ul>
 *   <li>不覆盖 {@code DENY}（主人显式禁止的规则仍然生效）；</li>
 *   <li>不成熟作物 / 非作物方块不碰；</li>
 *   <li>{@code break(placed)}、{@code break(self_placed)} 等 ASK 才会被改写。</li>
 * </ul>
 *
 * <h2>2. 同伴互打（Q1，2026-11-29）</h2>
 * 工厂规则默认 {@code attack(!owned & !named & !villager)} 对同伴是 ALLOW，所以
 * 大多数情况下 numen 权限层本来就不拦。但一旦目标同伴挂过命名牌（{@code NAMED} →
 * {@code ASK}）或主人自定义规则把它变成 ASK，{@code AttackCompanionTask.cleared()} /
 * {@code AutoEngage.nearest()} / {@code CombatReflex.canReturnFire()} 三处会一起卡住。
 *
 * <p>这里只对「{@link Action.Kind#ATTACK} 的目标是 numen 同伴」且
 * {@link CompanionTargets#allowedByUuid} 通过的情况放行 ASK；{@code DENY} 一律不覆盖。
 * 默认 {@code pvp_target_companions=false} 时这个方法直接 return，行为与今天完全一致。
 *
 * <p>{@code Gate.judgeLive} 是实际开工前 {@code DigCompanionTask.permit(Action.breakBlock)}
 * 走的路径；{@code Gate.judge} 是规划/校验路径，两个都放行才不会“规划能过、动手中被拒”。
 */
@Mixin(value = Gate.class, remap = false)
public abstract class GateMixin {
    /** Gate 的发起者（同伴 UUID）；权限层只有 UUID，没有实体。 */
    @Shadow
    @Final
    private UUID actor;

    @Inject(method = "judgeLive", at = @At("RETURN"), cancellable = true, remap = false)
    private void numenTacz$judgeLive(Action action, ServerLevel level,
                                     CallbackInfoReturnable<Verdict> cir) {
        allowMatureCrop(action, cir);
        allowCompanionAttack(action, cir);
    }

    @Inject(method = "judge", at = @At("RETURN"), cancellable = true, remap = false)
    private void numenTacz$judge(Action action, BlockGetter view,
                                 CallbackInfoReturnable<Verdict> cir) {
        allowMatureCrop(action, cir);
        allowCompanionAttack(action, cir);
    }

    private static void allowMatureCrop(Action action, CallbackInfoReturnable<Verdict> cir) {
        Verdict verdict = cir.getReturnValue();
        if (verdict == null || !verdict.asks()) {
            return;
        }
        if (!TaczConfig.allowMatureCropBreak() || !CropAccess.isMatureCrop(action)) {
            return;
        }
        cir.setReturnValue(Verdict.allow());
        CropAccess.noteAllowed(action);
    }

    private void allowCompanionAttack(Action action, CallbackInfoReturnable<Verdict> cir) {
        if (action == null || action.kind() != Action.Kind.ATTACK) {
            return;
        }
        Verdict verdict = cir.getReturnValue();
        if (verdict == null || !verdict.asks()) {
            return; // ALLOW 不用管，DENY 不覆盖（主人显式禁止仍然有效）
        }
        Entity target = action.entity();
        if (target == null) {
            return;
        }
        if (!CompanionTargets.enabled() || !CompanionTargets.allowedByUuid(this.actor, target)) {
            return;
        }
        cir.setReturnValue(Verdict.allow());
    }
}
