package com.carlos.numen_tacz.command;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.chat.ChatArming;
import com.carlos.numen_tacz.chat.ChatGuard;
import com.carlos.numen_tacz.combat.AutoEngage;
import com.carlos.numen_tacz.combat.BattleOrder;
import com.carlos.numen_tacz.combat.BodyVitals;
import com.carlos.numen_tacz.combat.CombatReflex;
import com.carlos.numen_tacz.combat.CombatSession;
import com.carlos.numen_tacz.combat.CompanionTargets;
import com.carlos.numen_tacz.combat.FleeGuard;
import com.carlos.numen_tacz.combat.Impact;
import com.carlos.numen_tacz.combat.LastKnown;
import com.carlos.numen_tacz.combat.PvpMemory;
import com.carlos.numen_tacz.combat.PvpPolicy;
import com.carlos.numen_tacz.combat.PvpSurvival;
import com.carlos.numen_tacz.combat.PointBlank;
import com.carlos.numen_tacz.combat.WeaponPolicy;
import com.carlos.numen_tacz.combat.WeaponPreference;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.DebugFight;
import com.carlos.numen_tacz.gun.GunAim;
import com.carlos.numen_tacz.gun.GunHand;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.carlos.numen_tacz.gun.GunStack;
import com.carlos.numen_tacz.gun.MixinProbe;
import com.carlos.numen_tacz.gun.ShotQueue;
import com.carlos.numen_tacz.gun.TaczGate;
import com.carlos.numen_tacz.respawn.RespawnAnchor;
import com.carlos.numen_tacz.tactical.PursueExemption;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Hotbar;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.TaskRecord;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * 调试命令 {@code /taczt ...}。
 *
 * <ul>
 *   <li>{@code ping} —— 模组是否加载</li>
 *   <li>{@code status} —— 手上/背包里的枪</li>
 *   <li>{@code equip} —— 把自己手上的枪（和两组弹药）复制给最近的同伴</li>
 *   <li>{@code shoot} —— 让最近的同伴对你准星指着的实体开一枪</li>
 *   <li>{@code shoot <target>} —— 指定目标</li>
 * </ul>
 */
public final class TaczCommand {
    private static final int MAX_LISTED_GUNS = 5;
    private static final double COMPANION_RANGE = 64.0D;
    private static final double LOOK_RANGE = 32.0D;

    private TaczCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("taczt")
                .then(Commands.literal("ping").executes(TaczCommand::ping))
                .then(Commands.literal("mixin").executes(TaczCommand::mixin))
                .then(Commands.literal("status").executes(TaczCommand::status))
                .then(Commands.literal("equip").executes(TaczCommand::equip))
                .then(Commands.literal("fight").executes(TaczCommand::fight))
                .then(Commands.literal("auto")
                        .executes(TaczCommand::autoStatus)
                        .then(Commands.literal("on").executes(ctx -> setAuto(ctx, true)))
                        .then(Commands.literal("off").executes(ctx -> setAuto(ctx, false))))
                .then(Commands.literal("pref")
                        .executes(TaczCommand::prefStatus)
                        .then(Commands.argument("mode", StringArgumentType.word())
                                .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                        List.of("auto", "ranged", "melee"), builder))
                                .executes(TaczCommand::setPreference)))
                .then(Commands.literal("guard").executes(TaczCommand::guard))
                .then(Commands.literal("pvp")
                        .executes(TaczCommand::pvpStatus)
                        .then(Commands.literal("consent")
                                .executes(ctx -> setConsent(ctx, true))
                                .then(Commands.literal("on").executes(ctx -> setConsent(ctx, true)))
                                .then(Commands.literal("off").executes(ctx -> setConsent(ctx, false))))
                        .then(Commands.argument("mode", StringArgumentType.word())
                                .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                        List.of("off", "retaliate", "always", "anything", "stop"), builder))
                                .executes(TaczCommand::setPvp)))
                .then(Commands.literal("reflex").executes(TaczCommand::reflex))
                .then(Commands.literal("chat")
                        .executes(TaczCommand::chatStatus)
                        .then(Commands.literal("reset").executes(TaczCommand::chatReset)))
                .then(Commands.literal("pursue").executes(TaczCommand::pursueStatus))
                .then(Commands.literal("respawn").executes(TaczCommand::respawn))
                .then(Commands.literal("order")
                        .executes(TaczCommand::orderStatus)
                        .then(Commands.literal("on").executes(ctx -> setOrderEnforce(ctx, true)))
                        .then(Commands.literal("off").executes(ctx -> setOrderEnforce(ctx, false))))
                .then(Commands.literal("prompt")
                        .executes(TaczCommand::prompt)
                        .then(Commands.literal("send")
                                .executes(TaczCommand::promptSend)
                                .then(Commands.argument("target", StringArgumentType.greedyString())
                                        .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                                companionSuggestions(ctx.getSource()), builder))
                                        .executes(TaczCommand::promptSendTo)))
                        .then(Commands.literal("toggle")
                                .executes(ctx -> setPromptAuto(ctx, !TaczConfig.promptAutoSend())))
                        .then(Commands.literal("on").executes(ctx -> setPromptAuto(ctx, true)))
                        .then(Commands.literal("off").executes(ctx -> setPromptAuto(ctx, false)))
                        .then(Commands.literal("status").executes(TaczCommand::promptStatus)))
                .then(Commands.literal("shoot")
                        .executes(TaczCommand::shootAuto)
                        .then(Commands.argument("target", EntityArgument.entity())
                                .executes(TaczCommand::shootAtEntity))));
    }

    // ---------------------------------------------------------------- 武器策略 / 本能

    /** 最近的同伴；没有就报错返回 null。 */
    private static NumenPlayer requireCompanion(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        NumenPlayer companion = nearestCompanion(player).orElse(null);
        if (companion == null) {
            error(source, "64 格内没有 numen 同伴（先 /numen player summon）");
        }
        return companion;
    }

    private static int autoStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        boolean on = TaczConfig.autoEngage();
        String line = "主动索敌：" + (on ? "开" : "关") + " ｜ " + AutoEngage.guardState(companion)
                + " ｜ 附近 24 格敌对生物 " + AutoEngage.hostilesNear(companion, 24.0D) + " 个";
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(on ? ChatFormatting.GREEN : ChatFormatting.GRAY), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    private static int setAuto(CommandContext<CommandSourceStack> ctx, boolean enabled) {
        TaczConfig.setAutoEngage(enabled);
        TaczConfig.save();
        String line = "主动索敌已" + (enabled ? "开启" : "关闭") + "（全局）";
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(enabled ? ChatFormatting.GREEN : ChatFormatting.YELLOW), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    private static int prefStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String line = companion.getName().getString() + " 的武器偏好：" + WeaponPolicy.describe(companion)
                + "（默认 " + TaczConfig.defaultPreference().id() + "）";
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private static int setPreference(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        String text = StringArgumentType.getString(ctx, "mode");
        WeaponPreference wanted = WeaponPreference.parse(text).orElse(null);
        if (wanted == null) {
            error(ctx.getSource(), "只认 auto / ranged / melee，收到的是 \"" + text + "\"");
            return 0;
        }
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        WeaponPolicy.set(companion, wanted);
        String line = companion.getName().getString() + " 的武器偏好 → " + wanted.id()
                + (wanted == WeaponPreference.AUTO ? "（已释放模型选枪锁，底层重新按距离/弹药裁决）" : "");
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(ChatFormatting.GREEN), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    /** 任务③：查看 LKP 记忆、当前追击任务与逃跑豁免状态。 */
    private static int pursueStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        String task = current == null ? "无" : current.getToolName() + "（" + current.describe() + "）";
        StringBuilder ghosts = new StringBuilder();
        for (LastKnown.Ghost ghost : LastKnown.ghosts(companion)) {
            if (ghosts.length() > 0) {
                ghosts.append("；");
            }
            ghosts.append(ghost.name()).append(' ').append(ghost.pos())
                    .append("（")
                    .append(String.format(java.util.Locale.ROOT, "%.1f", ghost.age(companion) / 20.0D))
                    .append("s 前）");
        }
        String line = "当前任务=" + task
                + " ｜ 追击豁免=" + PursueExemption.describe(companion)
                + " ｜ 放弃血线=" + TaczConfig.pursueAbortHp()
                + " ｜ 屏蔽低血撤退=" + TaczConfig.pursueExemptRetreat()
                + " ｜ LKP：" + (ghosts.length() == 0 ? "无" : ghosts.toString());
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] 追击：" + line)
                .withStyle(ChatFormatting.AQUA), false);
        NumenTacz.LOG.info("[numen_tacz] 追击状态：{}", line);
        return 1;
    }

    private static int guard(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String line = AutoEngage.guardState(companion)
                + " ｜ 身体 " + BodyVitals.summary(companion)
                + " ｜ 偏好 " + WeaponPolicy.describe(companion)
                + " ｜ 附近 24 格敌对生物 " + AutoEngage.hostilesNear(companion, 24.0D) + " 个"
                + " ｜ numen 眼里：" + AutoEngage.numenWeaponView(companion)
                + " ｜ Flee 判定：" + FleeGuard.describe(companion)
                + " ｜ 追击豁免：" + PursueExemption.describe(companion);
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] 本能状态：" + line)
                .withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    /** P1：PVP 索敌调试状态。 */
    private static int pvpStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        String task = current == null ? "无"
                : current.getToolName() + "（" + current.publicId() + "）";
        String line = "PVP 策略=" + TaczConfig.pvpEngage().id()
                + " ｜ 主动索敌=" + (TaczConfig.autoEngage() ? "开" : "关")
                + " ｜ 本能=" + AutoEngage.guardState(companion)
                + " ｜ " + CompanionTargets.describe(companion)
                + " ｜ " + PointBlank.describe(companion)
                + " ｜ " + Impact.describe(companion)
                + " ｜ 记忆：" + PvpMemory.describe(companion)
                + " ｜ 候选 " + PvpMemory.candidates(companion).size() + " 个"
                + " ｜ 低血撤退=" + PvpSurvival.describeState(companion)
                + " ｜ 战斗反射=" + CombatReflex.describeState(companion)
                + " ｜ 火力=" + (TaczConfig.pvpSustainFire()
                        ? "持续到空/死（上限 " + TaczConfig.pvpSustainMaxTicks() + "t）"
                        : "短点射 " + TaczConfig.reflexShortBurst() + " 发")
                + " ｜ 持续交战=" + CombatSession.describe(companion)
                + " ｜ 当前任务=" + task;
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(ChatFormatting.AQUA), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    private static int setPvp(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String mode = StringArgumentType.getString(ctx, "mode");
        String text = mode == null ? "" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        boolean stop = "stop".equals(text);
        PvpPolicy wanted = stop ? PvpPolicy.OFF : PvpPolicy.parse(text).orElse(null);
        if (wanted == null) {
            error(ctx.getSource(), "PVP 策略只认 off / retaliate / always / anything / stop，收到的是 \"" + mode + "\"");
            return 0;
        }
        TaczConfig.setPvpEngage(wanted);
        TaczConfig.save();
        if (wanted == PvpPolicy.OFF) {
            PvpMemory.clear(companion);
            PvpSurvival.forget(companion);
            CombatSession.clear(companion, "/taczt pvp off");
            CompanionTargets.forget(companion);
        }
        if (wanted == PvpPolicy.ANYTHING) {
            // anything = always + 同伴互打：顺手解除上一轮的熔断，让测试可以继续
            CompanionTargets.resume();
        }
        String line = "PVP 策略 → " + wanted.id()
                + (wanted == PvpPolicy.OFF ? "（已清空目标记忆，停止自动还手）" : "")
                + (wanted == PvpPolicy.ANYTHING
                        ? "（无差别索敌：含同伴，半径 "
                                + String.format(java.util.Locale.ROOT, "%.0f", TaczConfig.pvpFfaRange())
                                + " 格；已解除熔断）"
                        : "")
                + (stop ? "，已按 stop 处理" : "");
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(wanted == PvpPolicy.OFF ? ChatFormatting.YELLOW : ChatFormatting.GREEN), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    /** {@code /taczt pvp consent [on|off]}：让最近同伴同意/拒绝被其他同伴攻击（跨主人场景）。 */
    private static int setConsent(CommandContext<CommandSourceStack> ctx, boolean on) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        CompanionTargets.consent(companion, on);
        String line = "同伴互打同意：" + companion.getName().getString() + " → " + (on ? "开" : "关")
                + "（" + CompanionTargets.describe(companion) + "）";
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(on ? ChatFormatting.GREEN : ChatFormatting.YELLOW), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    // ---------------------------------------------------------------- Q2：聊天栏硬闸口

    /** {@code /taczt chat}：看聊天闸口的计数（截断/静音）。 */
    private static int chatStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String line = ChatArming.key(companion) + " ｜ " + ChatGuard.describe(ChatArming.key(companion));
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(ChatFormatting.AQUA), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    /** {@code /taczt chat reset}：清空截断/静音计数与冷却。 */
    private static int chatReset(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        ChatGuard.reset(ChatArming.key(companion));
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] 聊天闸口计数/冷却已清空")
                .withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    /** P3：诊断战斗反射为什么没触发（瞄准点积、TACZ 举镜、模型任务、冷却）。 */
    private static int reflex(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String text = CombatReflex.debug(companion);
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] 战斗反射：\n" + text)
                .withStyle(ChatFormatting.AQUA), false);
        NumenTacz.LOG.info("[numen_tacz] 战斗反射诊断：\n{}", text);
        return 1;
    }

    /** P2：查看绑定点重生 + 复活自动换弹的当前策略。 */
    private static int respawn(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String weapon = TaczGate.present()
                ? GunHand.mainHand(companion).map(gun -> gun.data().summary()).orElse("主手不是枪")
                : "没有 TACZ";
        String line = companion.getName().getString() + "：" + RespawnAnchor.describe(companion)
                + " ｜ 死亡行为：" + (TaczConfig.respawnAtBed() ? "绑定点优先，校验失败回退主人" : "回退主人")
                + " ｜ 复活自动换弹：" + (TaczConfig.respawnReload() ? "开（从备弹补满弹匣）" : "关")
                + " ｜ 主手：" + weapon;
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(ChatFormatting.AQUA), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    /** P3：把服务器可见的上下文写成文件，并打印 <targets> 预览（客户端命令的兜底）。 */
    private static int prompt(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenTacz.LOG.info("[numen_tacz] 服务端收到 /taczt prompt（导出快照）");
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        PromptDump.Result result = PromptDump.writeServerSide(companion);
        String head = "提示词快照（服务端）→ " + result.file()
                + " ｜ " + result.chars() + " 字符 ｜ <targets> " + (result.hasTargets() ? "有" : "无");
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + head)
                .withStyle(ChatFormatting.AQUA), false);
        int start = result.runtime().indexOf("<targets");
        if (start >= 0) {
            int end = result.runtime().indexOf("</targets>", start);
            String targets = result.runtime().substring(start, end < 0 ? result.runtime().length() : end + "</targets>".length());
            ctx.getSource().sendSuccess(() -> Component.literal(targets).withStyle(ChatFormatting.GRAY), false);
        } else {
            ctx.getSource().sendSuccess(() -> Component.literal("  24 格内没有目标；<targets> 为空")
                    .withStyle(ChatFormatting.GRAY), false);
        }
        ctx.getSource().sendSuccess(() -> Component.literal(
                        "  单机请用客户端 /taczt prompt 生成完整请求（system prompt + 历史 + tools）")
                .withStyle(ChatFormatting.DARK_GRAY), false);
        NumenTacz.LOG.info("[numen_tacz] {}", head);
        return 1;
    }

    /** P0-Debug：立刻把当前 {@code <targets>/<gun>} 战况简报推给大模型（最近的同伴）。 */
    private static int promptSend(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenTacz.LOG.info("[numen_tacz] 服务端收到 /taczt prompt send（无目标）");
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        return sendBrief(ctx, companion);
    }

    /**
     * {@code /taczt prompt send <目标>}：指定同伴推送简报。
     *
     * <p>目标可以是**名字**（不区分大小写）、**实体 id**（数字）或 **UUID**；
     * 省略时 = 你 64 格内最近的同伴。
     */
    private static int promptSendTo(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        String token = StringArgumentType.getString(ctx, "target");
        NumenTacz.LOG.info("[numen_tacz] 服务端收到 /taczt prompt send 目标=\"{}\"（可用名字/实体id/UUID）", token);
        NumenPlayer companion = resolveCompanion(ctx.getSource(), token);
        if (companion == null) {
            return 0;
        }
        return sendBrief(ctx, companion);
    }

    private static int sendBrief(CommandContext<CommandSourceStack> ctx, NumenPlayer companion) {
        PromptRelay.Sent sent = PromptRelay.sendNow(companion, PromptRelay.TRIGGER_MANUAL);
        if (!sent.ok()) {
            error(ctx.getSource(), "战况简报推送失败（看 logs/latest.log 里的「战况简报推送失败」）");
            return 0;
        }
        String head = "战况简报已推送给大模型（" + companion.getName().getString() + "）｜ "
                + sent.chars() + " 字符 ｜ <targets> "
                + (sent.hasTargets() ? "有" : "无（24 格内没有目标）");
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + head)
                .withStyle(ChatFormatting.GREEN), false);
        String preview = PromptRelay.preview(sent.xml());
        if (!preview.isBlank()) {
            ctx.getSource().sendSuccess(() -> Component.literal(preview).withStyle(ChatFormatting.GRAY), false);
        }
        NumenTacz.LOG.info("[numen_tacz] {}", head);
        return 1;
    }

    /** P0-Debug：宏观战斗指令（必须继续交战）的状态 + 强制纠正开关。 */
    private static int orderStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenTacz.LOG.info("[numen_tacz] 服务端收到 /taczt order");
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String line = "战斗指令：" + BattleOrder.describeState(companion)
                + " ｜ 当前 PVP 策略=" + TaczConfig.pvpEngage().id();
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(ChatFormatting.AQUA), false);
        ctx.getSource().sendSuccess(() -> Component.literal(
                        "  含义：必须交战=是 时，模型转去干活/离开战场会被叫停并强制重新决策；"
                                + "可用 /taczt order on|off 开关")
                .withStyle(ChatFormatting.DARK_GRAY), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    private static int setOrderEnforce(CommandContext<CommandSourceStack> ctx, boolean enabled) {
        TaczConfig.setOrderEnforce(enabled);
        TaczConfig.save();
        String line = "战斗指令强制纠正 → " + (enabled ? "开" : "关")
                + "（发现模型跑去干活/离场时叫停任务并推送战况简报；间隔 "
                + TaczConfig.orderEnforceTicks() + " tick）";
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(enabled ? ChatFormatting.GREEN : ChatFormatting.GRAY), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    /** P0-Debug：开/关「反射结束自动推送战况简报」。 */
    private static int setPromptAuto(CommandContext<CommandSourceStack> ctx, boolean enabled) {
        TaczConfig.setPromptAutoSend(enabled);
        TaczConfig.save();
        String line = "自动推送战况简报 → " + (enabled ? "开" : "关")
                + "（触发：战斗反射结束；间隔 " + TaczConfig.promptAutoSendTicks() + " tick）"
                + (enabled ? "" : "；手动 /taczt prompt send 仍然可用");
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(enabled ? ChatFormatting.GREEN : ChatFormatting.GRAY), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    /** P0-Debug：看自动推送的开关 / 上次发送 / 上次跳过原因。 */
    private static int promptStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        NumenTacz.LOG.info("[numen_tacz] 服务端收到 /taczt prompt status");
        NumenPlayer companion = requireCompanion(ctx.getSource());
        if (companion == null) {
            return 0;
        }
        String line = PromptRelay.status(companion);
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + line)
                .withStyle(ChatFormatting.AQUA), false);
        ctx.getSource().sendSuccess(() -> Component.literal(
                        "  用法：/taczt prompt send ｜ toggle ｜ on ｜ off ｜ status ｜（裸 prompt = 导出完整请求文件）")
                .withStyle(ChatFormatting.DARK_GRAY), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    private static int mixin(CommandContext<CommandSourceStack> ctx) {
        String text = MixinProbe.describe();
        ctx.getSource().sendSuccess(() -> Component.literal("[numen_tacz] " + text), false);
        NumenTacz.LOG.info("[numen_tacz] {}", text);
        return MixinProbe.mixinInstalled() ? 1 : 0;
    }

    /** 调试用：直接给最近的同伴造一个「攻击最近敌对生物」的战斗任务，绕过模型与本能。 */
    private static int fight(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayerOrException();
        if (!requireTacz(source)) {
            return 0;
        }
        if (!MixinProbe.mixinInstalled()) {
            error(source, "Mixin 没有注入，战斗集成不可能生效；先排查 numen_tacz.mixins.json");
            return 0;
        }

        NumenPlayer companion = nearestCompanion(player).orElse(null);
        if (companion == null) {
            error(source, "64 格内没有 numen 同伴（先 /numen player summon）");
            return 0;
        }
        if (DebugFight.busy()) {
            error(source, "已经有一个调试战斗在跑了");
            return 0;
        }

        Optional<LivingEntity> target = nearestHostile(companion, 32.0D);
        if (target.isEmpty()) {
            error(source, "同伴 32 格内没有敌对生物");
            return 0;
        }

        String hand = GunHand.mainHand(companion)
                .map(gun -> gun.data().gunId() + " 弹匣 " + gun.data().magazine() + " 备弹 " + gun.data().reserve())
                .orElse("主手没有枪");
        boolean started = DebugFight.start(companion, target.get(), message ->
                source.sendSuccess(() -> Component.literal(message).withStyle(ChatFormatting.GRAY), false));
        if (!started) {
            error(source, "调试战斗启动失败");
            return 0;
        }

        String line = "调试战斗开始：" + companion.getName().getString()
                + " 攻击 " + target.get().getName().getString()
                + "（同伴主手：" + hand + "）";
        source.sendSuccess(() -> Component.literal("[numen_tacz] " + line).withStyle(ChatFormatting.GOLD), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    private static int ping(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().sendSuccess(
                () -> Component.literal("[numen_tacz] pong —— 模组已加载"
                        + "（numen=" + NumenTacz.versionOf("numen")
                        + "，tacz=" + NumenTacz.versionOf("tacz") + "）"),
                false);
        NumenTacz.LOG.info("[numen_tacz] /taczt ping 被执行");
        return 1;
    }

    private static int status(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayerOrException();

        if (!requireTacz(source)) {
            return 0;
        }

        Optional<GunHandle> main = GunHand.mainHand(player);
        if (main.isPresent()) {
            GunHandle handle = main.get();
            source.sendSuccess(() -> Component.literal("[numen_tacz] 主手 " + handle.data().gunId()
                    + "（槽位 " + handle.slot() + "）").withStyle(ChatFormatting.AQUA), false);
            source.sendSuccess(() -> Component.literal("  " + handle.data().summary())
                    .withStyle(ChatFormatting.GRAY), false);
            source.sendSuccess(() -> Component.literal("  " + handle.data().flags())
                    .withStyle(ChatFormatting.DARK_GRAY), false);
            NumenTacz.LOG.info("[numen_tacz] status: {}", handle.data().summary());
            return 1;
        }

        ItemStack held = player.getMainHandItem();
        String heldId = held.isEmpty()
                ? "空手"
                : BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
        source.sendSuccess(() -> Component.literal("[numen_tacz] 主手不是枪：" + heldId)
                .withStyle(ChatFormatting.YELLOW), false);

        List<GunHandle> guns = GunHand.scan(player);
        if (guns.isEmpty()) {
            source.sendSuccess(() -> Component.literal("  背包里也没有 TACZ 枪械")
                    .withStyle(ChatFormatting.GRAY), false);
            return 0;
        }

        source.sendSuccess(() -> Component.literal("  背包里有 " + guns.size() + " 把枪：")
                .withStyle(ChatFormatting.GRAY), false);
        for (int i = 0; i < guns.size() && i < MAX_LISTED_GUNS; i++) {
            GunHandle gun = guns.get(i);
            String line = "   - [槽位 " + gun.slot() + "] " + gun.data().summary();
            source.sendSuccess(() -> Component.literal(line).withStyle(ChatFormatting.DARK_GRAY), false);
        }
        return 1;
    }

    private static int equip(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayerOrException();
        if (!requireTacz(source)) {
            return 0;
        }

        ItemStack held = player.getMainHandItem();
        Optional<GunSnapshot> gun = GunStack.read(held, player);
        if (gun.isEmpty()) {
            error(source, "你主手不是 TACZ 枪，先拿一把在手上");
            return 0;
        }

        Optional<NumenPlayer> companionOpt = nearestCompanion(player);
        if (companionOpt.isEmpty()) {
            error(source, "64 格内没有 numen 同伴（先 /numen player summon）");
            return 0;
        }
        NumenPlayer companion = companionOpt.get();

        ItemStack copy = held.copy();
        if (!companion.getInventory().add(copy)) {
            error(source, "同伴背包满了，给不进去");
            return 0;
        }
        int slot = findGunSlot(companion, gun.get().gunId());
        if (slot >= 0) {
            Hotbar.hold(companion, slot);
        }
        int ammo = GunStack.copyAmmoTo(player, companion, held, 2);

        String line = "已把 " + gun.get().gunId() + " 给 " + companion.getName().getString()
                + "（槽位 " + slot + "，附带 " + ammo + " 组弹药）";
        source.sendSuccess(() -> Component.literal("[numen_tacz] " + line).withStyle(ChatFormatting.GREEN), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    private static int shootAuto(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        NumenPlayer companion = nearestCompanion(player).orElse(null);
        if (companion == null) {
            error(ctx.getSource(), "64 格内没有 numen 同伴（先 /numen player summon）");
            return 0;
        }
        if (!requireTacz(ctx.getSource())) {
            return 0;
        }

        // 1) 准星指着实体 → 就打它（玩家显式意图优先）
        HitResult hit = player.pick(LOOK_RANGE, 0.0F, false);
        if (hit instanceof EntityHitResult entityHit && isValidTarget(entityHit.getEntity(), player, companion)) {
            return queueShot(ctx, entityHit.getEntity(), companion, "准星");
        }

        // 2) 否则退回到「同伴身边最近的敌对生物」——测试时准星稍微偏一点也能打
        Optional<LivingEntity> nearest = nearestHostile(companion, LOOK_RANGE);
        if (nearest.isPresent()) {
            return queueShot(ctx, nearest.get(), companion, "最近的敌对生物");
        }

        error(ctx.getSource(), "准星没指着实体，同伴 " + (int) LOOK_RANGE + " 格内也没有敌对生物");
        return 0;
    }

    private static int shootAtEntity(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        NumenPlayer companion = nearestCompanion(player).orElse(null);
        if (companion == null) {
            error(ctx.getSource(), "64 格内没有 numen 同伴（先 /numen player summon）");
            return 0;
        }
        Entity target = EntityArgument.getEntity(ctx, "target");
        if (!isValidTarget(target, player, companion)) {
            error(ctx.getSource(), "这个目标不能打（是同伴自己或你自己）");
            return 0;
        }
        return queueShot(ctx, target, companion, "指定目标");
    }

    private static int queueShot(CommandContext<CommandSourceStack> ctx, Entity target,
                                 NumenPlayer companion, String how) {
        CommandSourceStack source = ctx.getSource();

        Optional<GunHandle> gun = GunHand.mainHand(companion);
        if (gun.isEmpty()) {
            error(source, companion.getName().getString() + " 主手没有枪；先 /taczt equip");
            return 0;
        }

        boolean queued = ShotQueue.submit(companion, target, message ->
                source.sendSuccess(() -> Component.literal(message).withStyle(ChatFormatting.GRAY), false));
        if (!queued) {
            error(source, "射击队列满了，稍等一下");
            return 0;
        }

        String line = companion.getName().getString() + " 正在用 " + gun.get().data().gunId()
                + " 瞄准 " + target.getName().getString()
                + "（" + how + "，距离 " + Math.round(companion.distanceTo(target)) + " 格）";
        if (!hasLineOfSight(companion, target)) {
            line = line + "｜⚠ 中间隔着方块，子弹可能被挡";
        }
        final String message = line;
        source.sendSuccess(() -> Component.literal("[numen_tacz] " + message + "…").withStyle(ChatFormatting.GOLD), false);
        NumenTacz.LOG.info("[numen_tacz] {}", line);
        return 1;
    }

    /** 同伴眼睛到目标眼睛之间有没有实体方块挡着。 */
    private static boolean hasLineOfSight(LivingEntity from, Entity target) {
        HitResult hit = from.level().clip(new ClipContext(
                from.getEyePosition(),
                GunAim.aimPoint(target),
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                from));
        return hit.getType() == HitResult.Type.MISS;
    }

    private static boolean requireTacz(CommandSourceStack source) {
        if (TaczGate.present()) {
            return true;
        }
        error(source, "没有检测到 TACZ，枪械功能不可用");
        return false;
    }

    private static Optional<NumenPlayer> nearestCompanion(ServerPlayer player) {
        return player.level()
                .getEntitiesOfClass(NumenPlayer.class, player.getBoundingBox().inflate(COMPANION_RANGE))
                .stream()
                .filter(NumenPlayer::isAlive)
                .min(Comparator.comparingDouble((NumenPlayer companion) -> player.distanceToSqr(companion)));
    }

    /**
     * 解析「目标同伴」：省略 → 最近的同伴；数字 → 实体 id；UUID → 在线玩家；其它 → 名字（不区分大小写）。
     *
     * <p>专门给 {@code /taczt prompt send <目标>} 用：大模型/玩家手里通常只有名字或实体 id。
     */
    private static NumenPlayer resolveCompanion(CommandSourceStack source, String token) throws CommandSyntaxException {
        if (token == null || token.isBlank()) {
            return requireCompanion(source);
        }
        String cleaned = token.trim();
        if (cleaned.length() >= 2 && cleaned.startsWith("\"") && cleaned.endsWith("\"")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        MinecraftServer server = source.getServer();
        if (server == null) {
            error(source, "没有服务器实例（这条命令要在游戏里执行）");
            return null;
        }
        try {
            int id = Integer.parseInt(cleaned);
            for (ServerLevel level : server.getAllLevels()) {
                Entity entity = level.getEntity(id);
                if (entity instanceof NumenPlayer companion && companion.isAlive()) {
                    return companion;
                }
            }
        } catch (NumberFormatException ignored) {
            // 不是实体 id，继续按 UUID / 名字找
        }
        try {
            UUID uuid = UUID.fromString(cleaned);
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player instanceof NumenPlayer companion && companion.isAlive()) {
                return companion;
            }
        } catch (IllegalArgumentException ignored) {
            // 不是 UUID
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof NumenPlayer companion && companion.isAlive()
                    && companion.getName().getString().equalsIgnoreCase(cleaned)) {
                return companion;
            }
        }
        error(source, "没找到同伴 \"" + cleaned + "\"；可用：" + companionList(server)
                + "（也可以填实体 id；不带参数 = 最近 64 格内的同伴）");
        return null;
    }

    /** {@code prompt send} 的目标补全：名字 + 实体 id。 */
    private static List<String> companionSuggestions(CommandSourceStack source) {
        List<String> out = new ArrayList<>();
        MinecraftServer server = source.getServer();
        if (server == null) {
            return out;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof NumenPlayer companion && companion.isAlive()) {
                out.add(companion.getName().getString());
                out.add(Integer.toString(companion.getId()));
            }
        }
        return out;
    }

    private static String companionList(MinecraftServer server) {
        StringBuilder out = new StringBuilder();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof NumenPlayer companion && companion.isAlive()) {
                if (out.length() > 0) {
                    out.append("、");
                }
                out.append(companion.getName().getString()).append('(').append(companion.getId()).append(')');
            }
        }
        return out.length() == 0 ? "（没有在线的同伴）" : out.toString();
    }

    /** 同伴身边最近的敌对生物（僵尸/骷髅/苦力怕/史莱姆…都实现 {@link Enemy}）。 */
    private static Optional<LivingEntity> nearestHostile(NumenPlayer companion, double range) {
        return companion.level()
                .getEntitiesOfClass(LivingEntity.class, companion.getBoundingBox().inflate(range),
                        entity -> entity instanceof Enemy && entity != companion && entity.isAlive())
                .stream()
                .min(Comparator.comparingDouble((LivingEntity hostile) -> companion.distanceToSqr(hostile)));
    }

    private static boolean isValidTarget(Entity target, ServerPlayer player, NumenPlayer companion) {
        return target != null && target != player && target != companion && target.isAlive();
    }

    private static int findGunSlot(NumenPlayer companion, String gunId) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = companion.getInventory().getItem(slot);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            Optional<GunSnapshot> snapshot = GunStack.read(stack, companion);
            if (snapshot.isPresent() && snapshot.get().gunId().equals(gunId)) {
                return slot;
            }
        }
        return -1;
    }

    private static void error(CommandSourceStack source, String message) {
        source.sendFailure(Component.literal("[numen_tacz] " + message));
        NumenTacz.LOG.warn("[numen_tacz] {}", message);
    }
}
