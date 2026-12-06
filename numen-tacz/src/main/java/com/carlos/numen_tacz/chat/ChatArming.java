package com.carlos.numen_tacz.chat;

import com.carlos.numen_tacz.combat.BattleOrder;
import com.carlos.numen_tacz.combat.CombatReflex;
import com.carlos.numen_tacz.combat.CombatSession;
import com.carlos.numen_tacz.config.TaczConfig;
import com.dwinovo.numen.entity.NumenPlayer;

/**
 * Q2（2026-11-29）：把"这具身体正在战斗"送给聊天闸口（{@link ChatGuard}）。
 *
 * <h2>它怎么工作</h2>
 * 服务端每 20 tick 检查一次反射/会话/宏观指令，战斗中就 {@code ChatGuard.arm(uuid, 3s)}；
 * 脱战/死亡就 {@code disarm}。客户端 Mixin 只读 {@link ChatGuard#armed} 判断是不是战斗态。
 *
 * <h2>跨端说明（fail-open）</h2>
 * 单机/局域网：客户端与服务端在同一个 JVM，静态表直接共享 → 战斗态精确生效。
 * 专用服务器：客户端拿不到服务端状态，{@code armed=false} → 闸口退化为
 * "40 字上限 + 5 秒冷却"这一档，仍然能拦战报，只是不会收紧到 12 字。**绝不误伤。**
 *
 * <p>本类只读战斗状态，不启动/停止任何反射，也不改任何战斗决策。
 */
public final class ChatArming {
    /** 续期窗口：比 20t 检查间隔长，避免边界抖动。 */
    private static final long WINDOW_MS = ChatGuard.ARM_WINDOW_MS;

    private ChatArming() {
    }

    /** 由 {@code PromptRelay} 每 20 tick 调用一次。 */
    public static void tick(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        if (!TaczConfig.chatGuard()) {
            return;
        }
        String key = key(companion);
        try {
            if (!companion.isAlive()) {
                ChatGuard.disarm(key);
                return;
            }
            boolean fighting = false;
            try {
                fighting = CombatReflex.isActive(companion);
            } catch (RuntimeException | LinkageError ignored) {
                // 反射不可读就只看下面两条
            }
            if (!fighting) {
                try {
                    fighting = CombatSession.active(companion);
                } catch (RuntimeException | LinkageError ignored) {
                    // 会话不可读就只看宏观指令
                }
            }
            if (!fighting) {
                try {
                    // pvp always / 持续交战：整场都算战斗态（说话只允许报点）
                    fighting = BattleOrder.mustEngage(companion);
                } catch (RuntimeException | LinkageError ignored) {
                    // 读不到就按非战斗态处理
                }
            }
            if (fighting) {
                ChatGuard.arm(key, WINDOW_MS);
            } else {
                ChatGuard.disarm(key);
            }
        } catch (RuntimeException ignored) {
            // 续期失败绝不影响 tick，闸口按非战斗态（更宽松）工作
        }
    }

    /** 闸口用的键：同伴名（numen 的 ChatLines.companion 只有名字）。 */
    public static String key(NumenPlayer companion) {
        try {
            return companion.getName().getString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }
}
