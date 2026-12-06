package com.carlos.numen_tacz.farming;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.permission.Action;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 成熟农作物破坏的权限放行（P1+ 体验修复）。
 *
 * <p>numen 的工厂默认规则是：
 * <pre>
 * break(!placed & !self_placed & ...)   ALLOW
 * break(placed)                         ASK
 * </pre>
 * 玩家种下的麦子会被记成 {@code placed}，于是成熟后 {@code numen.work.dig} 只能走
 * “问主人”的 ASK 分支；如果主人没看到/没回答，她就“碰都碰不了”。
 *
 * <p>{@link com.carlos.numen_tacz.mixin.GateMixin} 只做一件事：<b>成熟作物</b>的破坏
 * 如果被判定为 ASK，就改成 ALLOW；**DENY 不覆盖**（主人显式禁止的仍然禁止），
 * 不成熟作物也不放行。{@code use_block(*)} 本来就是 ALLOW，不需要动。
 */
public final class CropAccess {
    private static final AtomicBoolean LOGGED = new AtomicBoolean();

    private CropAccess() {
    }

    public static boolean isMatureCrop(Action action) {
        if (action == null || action.kind() != Action.Kind.BREAK) {
            return false;
        }
        BlockState state = action.state();
        if (state == null || state.isAir()) {
            return false;
        }
        try {
            if (state.getBlock() instanceof CropBlock) {
                return state.getValue(CropBlock.AGE) >= CropBlock.MAX_AGE;
            }
            if (state.getBlock() instanceof NetherWartBlock) {
                return state.getValue(NetherWartBlock.AGE) >= NetherWartBlock.MAX_AGE;
            }
            if (state.getBlock() instanceof CocoaBlock) {
                return state.getValue(CocoaBlock.AGE) >= CocoaBlock.MAX_AGE;
            }
        } catch (RuntimeException ignored) {
            // 自定义作物/属性不匹配时不明白放行
        }
        return false;
    }

    public static void noteAllowed(Action action) {
        if (LOGGED.compareAndSet(false, true)) {
            BlockState state = action == null ? null : action.state();
            String what = state == null ? "crop" : state.getBlock().toString();
            NumenTacz.LOG.info("[numen_tacz] 农作物权限：成熟作物 {} 的破坏从 ASK 改为 ALLOW（DENY 不覆盖）", what);
        }
    }
}
