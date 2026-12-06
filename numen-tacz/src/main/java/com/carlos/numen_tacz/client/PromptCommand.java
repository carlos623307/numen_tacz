package com.carlos.numen_tacz.client;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.agent.llm.ConvoState;
import com.dwinovo.numen.agent.loop.ModelRequest;
import com.dwinovo.numen.agent.provider.IToolSpec;
import com.dwinovo.numen.agent.request.AgentRequestContext;
import com.dwinovo.numen.agent.request.RuntimeState;
import com.dwinovo.numen.client.agent.AgentLoopRegistry;
import com.dwinovo.numen.client.agent.EntityAgentLoop;
import com.dwinovo.numen.client.agent.NumenRoster;
import com.dwinovo.numen.script.Modules;
import com.google.gson.Gson;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * 客户端 {@code /taczt prompt [名字]}：把**真正要发给大模型的下一次请求**完整写成文件。
 *
 * <h2>为什么是客户端命令</h2>
 * numen 的 agent loop（{@link EntityAgentLoop}）跑在客户端：system prompt、历史、
 * 技能索引、API 文档、tools 都在这里组装。服务端根本看不到，所以只有客户端才能打印「完整上下文」。
 *
 * <h2>取到请求的方式</h2>
 * 不复制 numen 的组装逻辑，而是直接用它自己的入口：
 * <pre>
 *   runtime.xml() + convo.snapshot() + personaText() + Modules.of(uuid)
 *     → AgentRequestContext.turn(...) → ModelRequest
 * </pre>
 * 其中 {@code runtime} / {@code convo} / {@code personaText} 是 numen 的私有成员，用反射读取；
 * 这是与固定 numen 版本（0.1.4.1）绑定的调试工具，失败时退回服务端 {@code /taczt prompt}
 * （只有运行期上下文，没有 system prompt/历史）。
 *
 * <p>输出文件：{@code config/numen_tacz_prompt.txt}（UTF-8）。
 *
 * <p>P0-Debug：{@code /taczt prompt send|toggle|on|off|status} 在本类里只做**转发**
 * （客户端命令会遮蔽服务端同名子命令），真正的推送/开关在服务端
 * {@link com.carlos.numen_tacz.command.PromptRelay}。
 */
public final class PromptCommand {
    private static final String FILE_NAME = "numen_tacz_prompt.txt";

    private PromptCommand() {
    }

    /** 由 {@link NumenTacz} 在客户端构造期调用。 */
    public static void install() {
        MinecraftForge.EVENT_BUS.addListener(PromptCommand::register);
    }

    private static void register(RegisterClientCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("taczt")
                .then(Commands.literal("prompt")
                        .executes(ctx -> dump(ctx, null))
                        // P0-Debug：这五个是**服务端**命令（配置/反射/目标都在服务端）。
                        // 必须先注册成 literal，否则会被下面的 greedy "name" 当成同伴名吃掉。
                        .then(Commands.literal("send")
                                .executes(ctx -> forward(ctx, "send"))
                                .then(Commands.argument("target", StringArgumentType.greedyString())
                                        .executes(ctx -> forward(ctx,
                                                "send " + StringArgumentType.getString(ctx, "target")))))
                        .then(Commands.literal("toggle").executes(ctx -> forward(ctx, "toggle")))
                        .then(Commands.literal("on").executes(ctx -> forward(ctx, "on")))
                        .then(Commands.literal("off").executes(ctx -> forward(ctx, "off")))
                        .then(Commands.literal("status").executes(ctx -> forward(ctx, "status")))
                        .then(Commands.argument("name", StringArgumentType.greedyString())
                                .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(names(), builder))
                                .executes(ctx -> dump(ctx, StringArgumentType.getString(ctx, "name"))))));
    }

    /**
     * 把 {@code /taczt prompt send|toggle|on|off|status} 转给服务端执行。
     *
     * <p>客户端命令会遮蔽同名服务端子命令，所以这里只做转发；真正的开关、目标扫描、
     * 反射状态都在服务端，只有那边能给出正确的「当前局势」。
     */
    private static int forward(CommandContext<CommandSourceStack> ctx, String sub) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.getConnection() == null) {
            ctx.getSource().sendFailure(Component.literal("[numen_tacz] 还没连上服务器，稍后再试"));
            NumenTacz.LOG.warn("[numen_tacz] 客户端转发失败：没有连接（{}）", sub);
            return 0;
        }
        // 参数是玩家输入的自由文本：清掉换行，保证只发一条命令
        String cleaned = sub == null ? "" : sub.replace('\n', ' ').replace('\r', ' ').trim();
        String command = ("taczt prompt " + cleaned).trim();
        NumenTacz.LOG.info("[numen_tacz] 客户端准备转发 /{}", command);
        try {
            minecraft.getConnection().sendCommand(command);
        } catch (RuntimeException broken) {
            // 以前这里静默失败：聊天栏什么都不显示。现在强制把原因写进聊天栏 + 日志。
            NumenTacz.LOG.error("[numen_tacz] 客户端转发 /{} 失败", command, broken);
            ctx.getSource().sendFailure(Component.literal(
                    "[numen_tacz] 转发 /" + command + " 失败：" + broken.getClass().getSimpleName()
                            + " — " + broken.getMessage() + "（详见 logs/latest.log）"));
            return 0;
        }
        ctx.getSource().sendSuccess(() -> Component.literal(
                        "[numen_tacz] 已发送 /" + command + " 给服务端（若 2 秒内没有任何回显，"
                                + "说明命令没到服务端：看 latest.log 的「客户端准备转发」与「服务端收到」）")
                .withStyle(ChatFormatting.GRAY), false);
        NumenTacz.LOG.info("[numen_tacz] 客户端转发 /{} 完成", command);
        return 1;
    }

    private static int dump(CommandContext<CommandSourceStack> ctx, String name) {
        EntityAgentLoop loop = find(name);
        if (loop == null) {
            String message = "[numen_tacz] " + (name == null || name.isBlank()
                    ? "没有找到已加载的同伴；用 /taczt prompt <名字> 指定（已加载：" + names() + "）"
                    : "没有叫 \"" + name + "\" 的已加载同伴（已加载：" + names() + "）");
            ctx.getSource().sendSuccess(() -> Component.literal(message).withStyle(ChatFormatting.RED), false);
            return 0;
        }
        UUID uuid = loop.entityUuid();
        String who = NumenRoster.instance().name(uuid);
        ModelRequest request;
        try {
            request = build(loop, uuid);
        } catch (Throwable broken) {
            NumenTacz.LOG.error("[numen_tacz] 重建提示词请求失败（反射字段可能随 numen 升级变化）", broken);
            String message = "[numen_tacz] 重建完整请求失败："
                    + broken.getClass().getSimpleName() + " — " + broken.getMessage()
                    + "；可先用服务端 /taczt prompt 看运行期片段";
            ctx.getSource().sendSuccess(() -> Component.literal(message).withStyle(ChatFormatting.RED), false);
            return 0;
        }
        String text = format(request, loop, uuid, who);
        Path file = FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException broken) {
            NumenTacz.LOG.error("[numen_tacz] 写 config/{} 失败", FILE_NAME, broken);
            String message = "[numen_tacz] 写文件失败：" + broken.getMessage();
            ctx.getSource().sendSuccess(() -> Component.literal(message).withStyle(ChatFormatting.RED), false);
            return 0;
        }

        boolean hasTargets = text.contains("<targets");
        String head = "完整提示词 → " + file
                + " ｜ " + text.length() + " 字符 ｜ system " + request.systemPrompt().length()
                + " ｜ 消息 " + request.messages().size() + " 条 ｜ tools " + request.tools().size()
                + " ｜ <targets> " + (hasTargets ? "有" : "无");
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + head)
                .withStyle(ChatFormatting.AQUA), false);
        String runtime = extract(text, "<runtime_state>", "</runtime_state>");
        if (!runtime.isBlank()) {
            String preview = runtime.length() > 900 ? runtime.substring(0, 900) + "…" : runtime;
            ctx.getSource().sendSuccess(() -> Component.literal(preview).withStyle(ChatFormatting.GRAY), false);
        }
        NumenTacz.LOG.info("[numen_tacz] {}", head);
        return 1;
    }

    private static ModelRequest build(EntityAgentLoop loop, UUID uuid) throws ReflectiveOperationException {
        Field runtimeField = EntityAgentLoop.class.getDeclaredField("runtime");
        runtimeField.setAccessible(true);
        RuntimeState runtime = (RuntimeState) runtimeField.get(loop);

        Field convoField = EntityAgentLoop.class.getDeclaredField("convo");
        convoField.setAccessible(true);
        ConvoState convo = (ConvoState) convoField.get(loop);

        Method personaText = EntityAgentLoop.class.getDeclaredMethod("personaText");
        personaText.setAccessible(true);
        String persona = (String) personaText.invoke(loop);

        return AgentRequestContext.turn(
                convo.snapshot(), runtime.xml(), persona, Modules.of(uuid));
    }

    private static String format(ModelRequest request, EntityAgentLoop loop, UUID uuid, String who) {
        StringBuilder out = new StringBuilder(16_384);
        out.append("===== numen_tacz /taczt prompt =====\n");
        out.append("companion=").append(who == null ? "?" : who).append(" (").append(uuid).append(")\n");
        out.append("system_prompt_chars=").append(request.systemPrompt().length()).append('\n');
        out.append("messages=").append(request.messages().size()).append('\n');
        out.append("tools=").append(request.tools().size()).append('\n');
        boolean includesTargets = request.systemPrompt().contains("<targets");
        for (ConvoState.Msg msg : request.messages()) {
            if (msg instanceof ConvoState.Msg.User user && user.content().contains("<targets")) {
                includesTargets = true;
                break;
            }
        }
        out.append("has_targets=").append(includesTargets).append('\n');
        out.append("\n----- SYSTEM PROMPT -----\n");
        out.append(request.systemPrompt()).append("\n\n----- MESSAGES -----\n");
        int index = 0;
        for (ConvoState.Msg msg : request.messages()) {
            out.append("\n[").append(index++).append("] ");
            if (msg instanceof ConvoState.Msg.User user) {
                out.append("USER\n").append(user.content());
            } else if (msg instanceof ConvoState.Msg.Assistant assistant) {
                out.append("ASSISTANT\n").append(assistant.turn().content());
                if (assistant.turn().hasToolCalls()) {
                    out.append('\n');
                    for (var call : assistant.turn().toolCalls()) {
                        out.append("[tool_call] ").append(call.name())
                                .append(" id=").append(call.id())
                                .append(" args=").append(call.arguments()).append('\n');
                    }
                }
            } else if (msg instanceof ConvoState.Msg.Tool tool) {
                out.append("TOOL RESULT id=").append(tool.toolCallId()).append('\n').append(tool.content());
            } else if (msg instanceof ConvoState.Msg.Halt halt) {
                out.append("HALT\n").append(halt.reason());
            } else {
                out.append(msg);
            }
            out.append('\n');
        }
        out.append("\n----- TOOLS -----\n");
        Gson gson = new Gson();
        for (IToolSpec tool : request.tools()) {
            out.append(tool.name()).append(' ');
            try {
                out.append(gson.toJson(tool.parameterSchema()));
            } catch (RuntimeException broken) {
                out.append("<schema unavailable: ").append(broken.getMessage()).append('>');
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static EntityAgentLoop find(String name) {
        List<UUID> uuids = new ArrayList<>(AgentLoopRegistry.loadedEntityUuids());
        if (uuids.isEmpty()) {
            uuids.addAll(NumenRoster.instance().entries().stream().map(NumenRoster.Entry::uuid).toList());
        }
        EntityAgentLoop fallback = null;
        for (UUID uuid : uuids) {
            EntityAgentLoop loop = AgentLoopRegistry.get(uuid).orElse(null);
            if (loop == null) {
                continue;
            }
            if (name != null && !name.isBlank()) {
                String candidate = NumenRoster.instance().name(uuid);
                if (candidate != null && candidate.equalsIgnoreCase(name.strip())) {
                    return loop;
                }
            } else if (fallback == null) {
                fallback = loop;
            }
        }
        return fallback;
    }

    private static List<String> names() {
        List<String> names = new ArrayList<>();
        for (NumenRoster.Entry entry : NumenRoster.instance().entries()) {
            if (entry.name() != null && !entry.name().isBlank()) {
                names.add(entry.name());
            }
        }
        return names;
    }

    private static String extract(String text, String open, String close) {
        int start = text.indexOf(open);
        if (start < 0) {
            return "";
        }
        int end = text.indexOf(close, start);
        return end < 0 ? text.substring(start) : text.substring(start, end + close.length());
    }
}
