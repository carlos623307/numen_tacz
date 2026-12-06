package com.carlos.numen_tacz.mixin.client;

import com.carlos.numen_tacz.chat.ChatGuard;
import com.dwinovo.numen.client.chat.ChatLines;
import java.util.UUID;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Q2（2026-11-29）：聊天栏硬闸口（客户端显示层）。
 *
 * <h2>为什么拦在这里</h2>
 * 大模型的输出先经过 numen 的 {@code TurnPresenter.spoke()}，再进
 * {@code ChatLines.companion(name, text)}（最终落到原版 {@code ChatComponent}）。
 * 提示词层只能"劝"，这里是唯一能保证"超长/过频就不显示"的地方。
 * 只拦**显示**：{@code Conversations.heard()} 在 {@code spoke()} 里已经先跑过，
 * 所以对话记忆不受影响。
 *
 * <h2>注入点</h2>
 * <ul>
 *   <li>{@code companion(String name, String text)} —— 最终成稿（含工具轮的短句）；</li>
 *   <li>{@code streaming(UUID, String name, String partial)} —— 流式增量。
 *       它每 tick 都在刷新，是"刷屏"的主力，所以也必须过闸口。</li>
 * </ul>
 * {@code notice()}（系统提示/报错）刻意不拦。
 *
 * <h2>安全设计</h2>
 * <ul>
 *   <li>只注册在 {@code numen_tacz.client.mixins.json} 的 {@code client} 段，
 *       专用服务器不会加载这个类；</li>
 *   <li>所有注入器 {@code require = 0} + 配置 {@code injectors.defaultRequire = 0}：
 *       numen 换版本、方法名变了也只是<b>静默失效</b>，不会崩客户端；</li>
 *   <li>判定层 {@link ChatGuard} fail-open：任何异常都按"原样放行"处理。</li>
 * </ul>
 */
@Mixin(value = ChatLines.class, remap = false)
public abstract class ChatLinesMixin {
    /** 最终成稿：超长截断 / 冷却静音。 */
    @Inject(method = "companion", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void numenTacz$guardCompanion(String name, String text, CallbackInfo ci) {
        if (ChatGuard.bypassing()) {
            return;
        }
        ChatGuard.Decision decision = ChatGuard.judge(name, text, false);
        switch (decision.action()) {
            case MUTE -> ci.cancel();
            case TRUNCATE -> {
                ci.cancel();
                String cut = decision.text();
                if (cut != null && !cut.isBlank()) {
                    ChatGuard.withBypass(() -> ChatLines.companion(name, cut));
                }
            }
            default -> {
                // PASS：交还原版逻辑
            }
        }
    }

    /** 流式增量：只截断不静音（静音会让聊天栏那一行"冻住"）。 */
    @Inject(method = "streaming", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void numenTacz$guardStreaming(UUID companion, String name, String partial,
                                                 CallbackInfo ci) {
        if (ChatGuard.bypassing()) {
            return;
        }
        ChatGuard.Decision decision = ChatGuard.judge(name, partial, true);
        if (decision.action() != ChatGuard.Action.TRUNCATE) {
            return;
        }
        ci.cancel();
        String cut = decision.text();
        if (cut != null && !cut.isBlank()) {
            ChatGuard.withBypass(() -> ChatLines.streaming(companion, name, cut));
        }
    }
}
