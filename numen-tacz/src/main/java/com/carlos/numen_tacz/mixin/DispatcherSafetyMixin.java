package com.carlos.numen_tacz.mixin;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.agent.script.ApiReply;
import com.dwinovo.numen.agent.script.JsonValues;
import com.dwinovo.numen.sdk.ApiFunction;
import com.dwinovo.numen.sdk.Dispatcher;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 防止「API 返回值编码失败」把整个服务端 tick 循环带崩（HANDOFF §H7.15）。
 *
 * <h2>为什么需要它</h2>
 * 2026-11-21 实测崩溃栈（丢物品时）：
 * <pre>
 * IllegalArgumentException: object is not an instance of declaring class
 *   at RecordCodec.read(RecordCodec.java:180)      ← accessor.invoke(value)
 *   at RecordCodec.encode(RecordCodec.java:151)    ← read(f.component, value)
 *   at Dispatcher.value(Dispatcher.java:226)       ← fn.returns().encode(value)
 *   at Pending.deliver → ServerCall.settle → CompanionBrain.shipResults
 *   at CompanionTickDispatcher.tick → 服务端 tick
 * </pre>
 * 这不是 ItemStack 的空指针，而是 **numen 结果编码器** 在「声明的返回类型」与
 * 「任务实际返回的对象」不一致时抛出的 IAE（{@code fn.returns()} 的 RecordCodec 去
 * {@code invoke} 一个别的类的对象）。原版 {@code Dispatcher.value} 只 catch
 * {@code ClassCastException}，这个 IAE 会直接冒到服务端 tick → 服务器崩溃。
 *
 * <h2>做法</h2>
 * 在 {@code Dispatcher.value} 头部接管：
 * <ol>
 *   <li>先按原逻辑编码（行为完全一致）；</li>
 *   <li>一旦抛 {@link RuntimeException}，记录「函数名 + 值的类 + 原因」（同一组合只记一次），
 *       然后返回 {@code ApiReply.value(null)} —— 模型这一条 API 结果为空，但**服务端不会崩**。</li>
 * </ol>
 *
 * <p>注入用 {@code require = 0}：万一 numen 改了这个私有方法，注入失败也只是少一层保护，
 * 不会因为 Mixin 失败而崩游戏。
 */
@Mixin(value = Dispatcher.class, remap = false)
public abstract class DispatcherSafetyMixin {
    /** 已记录过的「函数/类型」组合，避免每 tick 刷屏（懒初始化，避免依赖 Mixin 合并静态初始化）。 */
    @Unique
    private static Set<String> numenTacz$warned;

    /** 给 {@code MixinProbe} 自检用：目标类里有这个方法就说明本 Mixin 真的应用了。 */
    @Unique
    private static String numenTacz$dispatchMarker() {
        return "installed";
    }

    @Inject(method = "value", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void numenTacz$guardValue(ApiFunction fn, Object value,
                                             CallbackInfoReturnable<JsonObject> cir) {
        try {
            Object lua = fn.returns().encode(value);
            cir.setReturnValue(ApiReply.value(JsonValues.toJson(lua)));
        } catch (RuntimeException broken) {
            String fnName = fn == null ? "?" : fn.fullName();
            String valueType = value == null ? "null" : value.getClass().getName();
            try {
                Set<String> warned = numenTacz$warned;
                if (warned == null) {
                    warned = ConcurrentHashMap.newKeySet();
                    numenTacz$warned = warned;
                }
                if (warned.add(fnName + " -> " + valueType)) {
                    NumenTacz.LOG.error("[numen_tacz] API 返回值编码失败，已降级为空结果（防止服务端崩溃）："
                            + "函数={} 返回值类型={} 原因={}", fnName, valueType, broken.toString(), broken);
                }
            } catch (RuntimeException ignored) {
                // 连日志都失败时也绝不能再抛
            }
            cir.setReturnValue(ApiReply.value((JsonElement) null));
        }
    }
}
