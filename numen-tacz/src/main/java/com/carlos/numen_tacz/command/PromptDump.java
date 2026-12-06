package com.carlos.numen_tacz.command;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.api.NumenPlugins;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.TaskRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * 服务端兜底的提示词快照。
 *
 * <p>真正「发送给大模型」的完整请求（system prompt + 历史 + tools）在客户端
 * {@code client/PromptCommand} 里重建；本类只负责在没有客户端命令时（专用服/客户端命令失效）
 * 把服务器这一侧能看到的 {@code <runtime_state>} 原样写出来，重点是：
 * <ul>
 *   <li>{@code <targets>} / {@code <vitals>} / {@code <gun>} —— 本 mod 的 body state 片段；</li>
 *   <li>{@code <current_task>} / {@code <inventory>} / {@code <effects>} / {@code <riding>} ——
 *       与 numen {@code RuntimeState} 同构的上下文；</li>
 *   <li>不含 system prompt/技能/历史（那些在客户端，服务端看不到）。</li>
 * </ul>
 */
public final class PromptDump {
    private static final String FILE_NAME = "numen_tacz_prompt_server.txt";

    private PromptDump() {
    }

    public record Result(Path file, int chars, boolean hasTargets, String runtime) {
    }

    /** 生成并写入 {@code config/numen_tacz_prompt_server.txt}。 */
    public static Result writeServerSide(NumenPlayer her) {
        String runtime = runtimeXml(her);
        StringBuilder out = new StringBuilder(runtime.length() + 512);
        out.append("===== numen_tacz /taczt prompt（服务端兜底）=====\n");
        out.append("companion=").append(her.getName().getString())
                .append(" (").append(her.getUUID()).append(")\n");
        out.append("note=这不是完整请求：system prompt / 历史 / 工具 schema 在客户端，")
                .append("单机请用客户端的 /taczt prompt 生成 numen_tacz_prompt.txt。\n");
        out.append("has_targets=").append(runtime.contains("<targets")).append('\n');
        out.append("----- RUNTIME STATE -----\n");
        out.append(runtime).append('\n');
        Path file = FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
        } catch (IOException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 写提示词快照失败：{}", broken.toString());
        }
        return new Result(file, out.length(), runtime.contains("<targets"), runtime);
    }

    /** 与 numen {@code RuntimeState.xml()} 同构（不含 body state 之外的客户端内容）。 */
    public static String runtimeXml(NumenPlayer her) {
        StringBuilder body = new StringBuilder(512);
        body.append(currentTaskXml(her));
        body.append(inventoryXml(her));
        body.append(effectsXml(her));
        body.append(ridingXml(her));
        body.append(NumenPlugins.bodyStateFragments(her));
        return body.isEmpty() ? "" : "<runtime_state>" + body + "</runtime_state>";
    }

    private static String currentTaskXml(NumenPlayer her) {
        TaskRecord record = CompanionTickDispatcher.currentTaskFor(her.getUUID());
        if (record == null) {
            return "";
        }
        long now = her.level().getGameTime();
        long elapsed = record.getStartedGameTime() >= 0L ? Math.max(0L, now - record.getStartedGameTime()) / 20L : 0L;
        return "<current_task id=\"" + xml(record.publicId()) + "\" tool=\"" + xml(record.getToolName())
                + "\" state=\"running\" elapsed_s=\"" + elapsed + "\">"
                + xml(record.describe()) + "</current_task>";
    }

    private static String inventoryXml(NumenPlayer her) {
        Map<String, Integer> totals = new TreeMap<>();
        int empty = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = her.getInventory().getItem(slot);
            if (stack == null || stack.isEmpty()) {
                empty++;
                continue;
            }
            totals.merge(itemId(stack), stack.getCount(), Integer::sum);
        }
        StringBuilder items = new StringBuilder();
        for (Map.Entry<String, Integer> entry : totals.entrySet()) {
            if (items.length() > 0) {
                items.append(", ");
            }
            items.append(entry.getKey()).append(" x").append(entry.getValue());
        }
        return "<inventory>Everything your body carries right now, totalled across all 36 backpack slots.\n"
                + "carrying=" + (items.length() == 0 ? "nothing" : items)
                + "\nempty slots=" + empty + " of 36"
                + "\nholding (already counted above)=main " + itemId(her.getMainHandItem())
                + ", off " + itemId(her.getOffhandItem()) + "</inventory>";
    }

    private static String effectsXml(NumenPlayer her) {
        List<String> out = new ArrayList<>();
        for (MobEffectInstance effect : her.getActiveEffects()) {
            String id = BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect()).toString();
            String left = effect.isInfiniteDuration() ? "infinite" : (effect.getDuration() / 20) + "s left";
            out.add(id + (effect.getAmplifier() > 0 ? " " + (effect.getAmplifier() + 1) : "") + " (" + left + ")");
        }
        return out.isEmpty() ? "" : "<effects>" + String.join(", ", out) + "</effects>";
    }

    private static String ridingXml(NumenPlayer her) {
        Entity vehicle = her.getVehicle();
        if (vehicle == null) {
            return "";
        }
        return "<riding>" + vehicle.getType().toShortString() + " (entity id " + vehicle.getId() + ")</riding>";
    }

    private static String itemId(ItemStack stack) {
        return stack.isEmpty() ? "(empty)" : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    private static String xml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
