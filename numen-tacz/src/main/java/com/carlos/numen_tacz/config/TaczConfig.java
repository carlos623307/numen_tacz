package com.carlos.numen_tacz.config;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.combat.PvpPolicy;
import com.carlos.numen_tacz.combat.WeaponPreference;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * 可配置的战斗策略参数，落在 {@code config/numen_tacz.properties}。
 *
 * <p>全部可在运行时改（`/taczt auto on`、`/taczt pref melee`、模型调 `tacz.gun.*`），
 * 改完立刻写回文件，重启后保持。
 *
 * <p>为什么不用 ForgeConfigSpec：这里只有 4 个值，而且需要被「运行时命令 / 大模型 API」
 * 直接修改；properties 手改也最方便测试。
 */
public final class TaczConfig {
    private static final String FILE_NAME = "numen_tacz.properties";

    private static final String KEY_AUTO_ENGAGE = "auto_engage";
    private static final String KEY_DEFAULT_PREFERENCE = "default_preference";
    private static final String KEY_MIN_GUN_RANGE = "min_gun_range";
    private static final String KEY_MAX_GUN_RANGE = "max_gun_range";
    private static final String KEY_RESPAWN_AT_BED = "respawn_at_bed";
    private static final String KEY_RESPAWN_RELOAD = "respawn_reload";
    private static final String KEY_PVP_ENGAGE = "pvp_engage";
    private static final String KEY_PVP_RANGE = "pvp_range";
    private static final String KEY_PVP_RETREAT_HP = "pvp_retreat_hp";
    private static final String KEY_PVP_SURVIVAL = "pvp_survival";
    private static final String KEY_COMBAT_REFLEX = "combat_reflex";
    private static final String KEY_ALLOW_MATURE_CROP_BREAK = "allow_mature_crop_break";
    private static final String KEY_REFLEX_INTERLEAVE_FIRE = "reflex_interleave_fire";
    private static final String KEY_REFLEX_DODGE_TICKS = "reflex_dodge_ticks";
    private static final String KEY_REFLEX_SHORT_BURST = "reflex_short_burst";
    private static final String KEY_PVP_SUSTAIN_FIRE = "pvp_sustain_fire";
    private static final String KEY_PVP_SUSTAIN_MAX_TICKS = "pvp_sustain_max_ticks";
    private static final String KEY_PVP_RELOAD_BELOW = "pvp_reload_below";
    private static final String KEY_PROMPT_AUTOSEND = "prompt_autosend";
    private static final String KEY_PROMPT_AUTOSEND_TICKS = "prompt_autosend_ticks";
    private static final String KEY_ORDER_ENFORCE = "order_enforce";
    private static final String KEY_ORDER_ENFORCE_TICKS = "order_enforce_ticks";
    // 2026-11-22 §H7.19：任务①（模型选枪锁）+ 任务②（被瞄还击/边打边移）+ 任务③（追击豁免）
    private static final String KEY_RESPECT_MODEL_WEAPON = "respect_model_weapon";
    private static final String KEY_RETURN_FIRE_ON_AIM = "return_fire_on_aim";
    private static final String KEY_REFLEX_SCOOT = "reflex_scoot";
    private static final String KEY_REFLEX_SCOOT_RANGE = "reflex_scoot_range";
    private static final String KEY_PURSUE_FLEE_EXEMPT = "pursue_flee_exempt";
    private static final String KEY_PURSUE_EXEMPT_RETREAT = "pursue_exempt_retreat";
    private static final String KEY_PURSUE_ABORT_HP = "pursue_abort_hp";
    /** Q2：战况快照是否叫醒模型（false = 静默注入，下一次自然轮才看到）。 */
    private static final String KEY_PROMPT_STATE_URGENT = "prompt_state_urgent";
    /** Q2：两帧自动快照的最小间隔（tick）。 */
    private static final String KEY_PROMPT_STATE_GAP_TICKS = "prompt_state_gap_ticks";
    /** Q2：每 60 秒静默投放上限。 */
    private static final String KEY_PROMPT_QUIET_BUDGET = "prompt_quiet_budget";
    /** Q2：每 60 秒急件投放上限。 */
    private static final String KEY_PROMPT_URGENT_BUDGET = "prompt_urgent_budget";
    /** Q2：是否发 reflex 旁白事件（CombatReflex / PvpSurvival）。 */
    private static final String KEY_REFLEX_NARRATE = "reflex_narrate";
    /** Q2：聊天栏硬闸口（客户端截断/静音）。 */
    private static final String KEY_CHAT_GUARD = "chat_guard";
    private static final String KEY_CHAT_GUARD_MAX_CHARS = "chat_guard_max_chars";
    private static final String KEY_CHAT_GUARD_COMBAT_CHARS = "chat_guard_combat_chars";
    private static final String KEY_CHAT_GUARD_COOLDOWN_MS = "chat_guard_cooldown_ms";
    private static final String KEY_CHAT_GUARD_MIN_PASS_CHARS = "chat_guard_min_pass_chars";
    /** Q1：同伴互打总开关。 */
    private static final String KEY_PVP_TARGET_COMPANIONS = "pvp_target_companions";
    /** Q1：同伴互打同意策略（true = 仅同主人 / 已同意）。 */
    private static final String KEY_PVP_COMPANION_CONSENT = "pvp_companion_consent";
    /** Q1：对同伴同伴的索敌半径（格）。 */
    private static final String KEY_PVP_FFA_RANGE = "pvp_ffa_range";
    /** Q1：anything 是否允许打自己的主人。 */
    private static final String KEY_PVP_FFA_OWNER = "pvp_ffa_owner";
    /** Q1：N 次/5 分钟同伴互杀熔断（0 = 关）。 */
    private static final String KEY_PVP_FFA_KILL_TRIP = "pvp_ffa_kill_trip";
    // ---------------------------------------------------------------- P1 贴身雷达（2026-11-29 第二轮）
    /** 10 格贴身警戒总开关。 */
    private static final String KEY_POINT_BLANK_REFLEX = "point_blank_reflex";
    /** 触发半径（格）。 */
    private static final String KEY_POINT_BLANK_RANGE = "point_blank_range";
    /** 释放半径（滞回，避免边界抖动）。 */
    private static final String KEY_POINT_BLANK_RELEASE_RANGE = "point_blank_release_range";
    /** HP ≤ 此值不触发贴身雷达（交给撤退本能）。 */
    private static final String KEY_POINT_BLANK_MIN_HP = "point_blank_min_hp";
    /** 4<HP≤pvp_retreat_hp 时，贴身雷达是否压过 PvpSurvival。 */
    private static final String KEY_POINT_BLANK_OVERRIDES_RETREAT = "point_blank_overrides_retreat";
    /** 一轮贴身交战结束后的重触发冷却。 */
    private static final String KEY_POINT_BLANK_COOLDOWN_TICKS = "point_blank_cooldown_ticks";
    // ---------------------------------------------------------------- P2 受击盲躲（2026-11-29 第二轮）
    /** 找不到射手时的盲躲时长（tick，0 = 关闭盲躲）。 */
    private static final String KEY_BLIND_EVADE_TICKS = "blind_evade_ticks";
    /** 盲躲/受击回击的索敌半径（0 = 跟随 pvp_range）。 */
    private static final String KEY_BLIND_EVADE_SCAN_RADIUS = "blind_evade_scan_radius";
    /** 配置结构版本：改动默认值的迁移靠它，只升不降。 */
    private static final String KEY_CONFIG_VERSION = "config_version";
    /** 当前配置结构版本；2 = 2026-11-29 Q2/Q1 默认值（静默推送、降频、同伴互打键）。 */
    private static final int CONFIG_VERSION = 2;

    /** 主动索敌总开关（本能层的）。 */
    private static volatile boolean autoEngage = true;
    /** 没被显式指定过武器的假人用什么偏好。 */
    private static volatile WeaponPreference defaultPreference = WeaponPreference.AUTO;
    /** 比这个距离更近就改用近战（枪贴脸不好使，而且容易打到自己人）。 */
    private static volatile double minGunRange = 3.0D;
    /** 比这个距离更远就不主动开枪（默认站位环上限 24）。 */
    private static volatile double maxGunRange = 24.0D;
    /** 死亡后优先在床/重生锚的绑定点复活；校验失败才回退主人身边。 */
    private static volatile boolean respawnAtBed = true;
    /** 复活后自动把主手枪的弹匣从备弹补满（不凭空生成备弹）。 */
    private static volatile boolean respawnReload = true;
    /** PVP 本能：off / retaliate / always；默认只还手。 */
    private static volatile PvpPolicy pvpEngage = PvpPolicy.RETALIATE;
    /** 主动/还手时搜索玩家的半径（格）。P3：下限 48、上限 64。 */
    private static volatile double pvpRange = 64.0D;
    /** 血量（真实 HP，不是护甲后的有效血量）低到这个值，PvpSurvival 才接管撤退。 */
    private static volatile double pvpRetreatHp = 6.0D;
    /** 是否启用 PVP 低血撤退 reflex。 */
    private static volatile boolean pvpSurvival = true;
    /** 是否启用 P3 底层战斗反射（受枪伤/被瞄准先横移、必要时还击）。 */
    private static volatile boolean combatReflex = true;
    /** 成熟农作物破坏被判定为 ASK 时改成 ALLOW（DENY 不覆盖）。 */
    private static volatile boolean allowMatureCropBreak = true;
    /** P0-1：反射是否在横移间隙穿插开火（false = 旧的「躲完再打」节奏，只做兼容）。 */
    private static volatile boolean reflexInterleaveFire = true;
    /** P0-1：每个横移小段的 tick 数（2~4；第一段固定 2 保证 3 tick 内第一枪）。 */
    private static volatile int reflexDodgeTicks = 3;
    /** P0-1：移动点射的发数（1~2）。 */
    private static volatile int reflexShortBurst = 2;
    /** P0-2：PVP 会话/枪伤/forceGuns 时打空/打死为止（false = 仍用短点射）。 */
    private static volatile boolean pvpSustainFire = true;
    /** P0-2：持续射击的硬上限 tick（默认 160 = 8 秒）。 */
    private static volatile int pvpSustainMaxTicks = 160;
    /** P0-2：弹匣低于这个比例（0~1）时优先换弹；0 表示不主动换。 */
    private static volatile double pvpReloadBelow = 0.2D;
    /**
     * P0-Debug：战斗反射结束时，是否自动把 {@code <targets>/<gun>} 战况简报推给大模型。
     *
     * <p>{@code /taczt prompt toggle} 改的就是这个值；只影响提示词推送，不参与任何战斗判定。
     */
    private static volatile boolean promptAutoSend = true;
    /** 同一同伴两次自动推送的最小间隔（tick，20~2400；默认 600 = 30 秒）。 */
    private static volatile int promptAutoSendTicks = 600;
    /**
     * 宏观战斗指令（{@code pvp always} / 持续交战会话）生效时，是否强制校验并纠正模型的离场任务。
     *
     * <p>只叫停「跑去干别的」的模型任务并重新推送战况简报；不修改任何战斗逻辑。
     */
    private static volatile boolean orderEnforce = true;
    /** 同一同伴两次强制纠正的最小间隔（tick，20~600；默认 200 = 10 秒）。 */
    private static volatile int orderEnforceTicks = 200;
    /**
     * 任务①：是否尊重「模型选枪 / 主手有枪」这两条硬锁。
     *
     * <p>{@code true}（默认）：模型 {@code tacz.gun.equip} 过枪，或主手就是可用枪时，
     * 底层不再按距离强制换近战；{@code false} 退回 2026-11-22 之前的行为（贴脸收枪）。
     */
    private static volatile boolean respectModelWeapon = true;
    /**
     * 任务②：被玩家举镜瞄准（AimProbe 确认）且视线通、弹道可达时，是否**同 tick** 授权还击。
     *
     * <p>关掉后回到旧行为：只横移，不挨枪（gunHurt）/没有持续交战时不开火。
     */
    private static volatile boolean returnFireOnAim = true;
    /** 任务②：持续射击时，被瞄着且距离 ≥ {@link #reflexScootRange} 就保持移动（边打边移）。 */
    private static volatile boolean reflexScoot = true;
    /** 任务②：低于这个距离就站定连发（精度优先）。4~32，默认 12。 */
    private static volatile double reflexScootRange = 12.0D;
    /** 任务③：追击 LKP 期间是否屏蔽 FleeChain（逃跑本能）。 */
    private static volatile boolean pursueFleeExempt = true;
    /** 任务③：追击 LKP 期间是否同时屏蔽 PvpSurvival 的低血撤退。 */
    private static volatile boolean pursueExemptRetreat = true;
    /**
     * 任务③：追击中血量低到这个值就主动放弃追击、把方向盘交还逃跑本能。
     *
     * <p>{@code 0} = 永不放弃（彻底豁免，风险自负）；默认 2 只保命。
     */
    private static volatile double pursueAbortHp = 2.0D;

    // ---------------------------------------------------------------- Q2（2026-11-29 止血）

    /**
     * 战况快照是否叫醒模型。
     *
     * <p>{@code false}（默认）= <b>静默注入</b>：事件照常进队列，但由模型下一次自然轮
     * （主人说话 / 任务结束 / 攒够条数）带走，不再单独开一轮。
     * 这是 2026-11-29 内测「一场 PVP 叫醒 40~60 次」的直接开关。
     */
    private static volatile boolean promptStateUrgent = false;
    /** 两帧自动快照的最小间隔（tick，100~1200；默认 300 = 15 秒）。 */
    private static volatile int promptStateGapTicks = 300;
    /** 每 60 秒最多投递多少个静默件（1~40；默认 4）。 */
    private static volatile int promptQuietBudget = 4;
    /** 每 60 秒最多投递多少个急件（0~20；默认 2；0 = 只有手动/强制纠正能叫醒）。 */
    private static volatile int promptUrgentBudget = 2;
    /** 是否发 reflex 旁白事件（默认关：它不叫醒，但会占队列、提前触发「攒够条数」）。 */
    private static volatile boolean reflexNarrate = false;

    // ---------------------------------------------------------------- Q2 聊天栏硬闸口

    /** 聊天栏硬闸口总开关（客户端 Mixin 读它；false = 完全放行）。 */
    private static volatile boolean chatGuard = true;
    /** 普通状态下单条聊天上限（10~200；默认 40 字，超出截断）。 */
    private static volatile int chatGuardMaxChars = 40;
    /** 战斗中单条聊天上限（4~60；默认 12 字，超出截断）。 */
    private static volatile int chatGuardCombatChars = 12;
    /** 同一同伴两条「叙述型」消息的最小间隔（毫秒，500~30000；默认 5000）。 */
    private static volatile int chatGuardCooldownMs = 5000;
    /** 不超过这个字数的短句永远放行（0~40；默认 10 = 报点/应答不受冷却限制）。 */
    private static volatile int chatGuardMinPassChars = 10;

    // ---------------------------------------------------------------- Q1（2026-11-29 同伴互殴）

    /** 同伴互打总开关（{@code pvp always} 下也生效；默认关 = 升级后行为不变）。 */
    private static volatile boolean pvpTargetCompanions = false;
    /** true = 只允许同一主人的同伴互打（跨主人需对方 {@code /taczt pvp consent on}）。 */
    private static volatile boolean pvpCompanionConsent = true;
    /** 对同伴目标的索敌半径（格，8~64；默认 48 = 内测要求的 48 格）。 */
    private static volatile double pvpFfaRange = 48.0D;
    /** {@code anything} 是否允许打自己的主人（默认否，沿用“主人先动手才还手”）。 */
    private static volatile boolean pvpFfaOwner = false;
    /** 同一对同伴 N 次/5 分钟击杀就熔断（0 = 关；默认 3）。 */
    private static volatile int pvpFfaKillTrip = 3;

    // ---------------------------------------------------------------- P1 贴身雷达

    /** 10 格贴身警戒（最高优先级肌肉反射）总开关。 */
    private static volatile boolean pointBlankReflex = true;
    /** 触发半径（格，4~16；默认 10）。 */
    private static volatile double pointBlankRange = 10.0D;
    /** 释放半径（格，必须 ≥ 触发半径；默认 12 = 滞回 2 格）。 */
    private static volatile double pointBlankReleaseRange = 12.0D;
    /** HP ≤ 此值不触发（默认 4；用户 2026-11-29 指定）。 */
    private static volatile double pointBlankMinHp = 4.0D;
    /** 4<HP≤pvp_retreat_hp 时，贴身雷达压过 PvpSurvival 撤退。 */
    private static volatile boolean pointBlankOverridesRetreat = true;
    /** 一轮贴身交战结束后的重触发冷却（tick，0~100；默认 10）。 */
    private static volatile int pointBlankCooldownTicks = 10;

    // ---------------------------------------------------------------- P2 受击盲躲

    /** 找不到射手时的盲躲时长（tick，0=关闭；默认 12 = 0.6 秒）。 */
    private static volatile int blindEvadeTicks = 12;
    /** 盲躲/受击回击的索敌半径（0 = 跟随 pvp_range；默认 0）。 */
    private static volatile double blindEvadeScanRadius = 0.0D;

    private static volatile boolean loaded;
    /** 已读到的配置结构版本（0 = 旧文件）。 */
    private static volatile int configVersion;

    private TaczConfig() {
    }

    public static Path file() {
        return FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
    }

    /** 第一次用到时读一次；读失败就用默认值，不阻止游戏启动。 */
    public static synchronized void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        Path path = file();
        if (!Files.exists(path)) {
            save();
            return;
        }
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            properties.load(in);
        } catch (IOException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 读取配置失败，用默认值：{}", broken.toString());
            return;
        }

        autoEngage = Boolean.parseBoolean(properties.getProperty(KEY_AUTO_ENGAGE, Boolean.toString(autoEngage)));
        defaultPreference = WeaponPreference.parse(properties.getProperty(KEY_DEFAULT_PREFERENCE))
                .orElse(defaultPreference);
        minGunRange = readDouble(properties, KEY_MIN_GUN_RANGE, minGunRange);
        maxGunRange = readDouble(properties, KEY_MAX_GUN_RANGE, maxGunRange);
        respawnAtBed = Boolean.parseBoolean(properties.getProperty(KEY_RESPAWN_AT_BED, Boolean.toString(respawnAtBed)));
        respawnReload = Boolean.parseBoolean(properties.getProperty(KEY_RESPAWN_RELOAD, Boolean.toString(respawnReload)));
        pvpEngage = PvpPolicy.parse(properties.getProperty(KEY_PVP_ENGAGE, pvpEngage.id())).orElse(pvpEngage);
        // P3（2026-11-22）：PVP 感知/索敌半径下限 48、上限 64。
        // 老配置里写 24/32 也按 48 用，避免「敌人 40 格外开枪、她完全看不见」。
        double configuredPvpRange = readDouble(properties, KEY_PVP_RANGE, pvpRange);
        pvpRange = Math.max(48.0D, Math.min(64.0D, configuredPvpRange));
        boolean pvpRangeClamped = Math.abs(pvpRange - configuredPvpRange) > 1.0E-6D;
        if (pvpRangeClamped) {
            NumenTacz.LOG.warn("[numen_tacz] pvp_range={} 超出 [48,64]，按 {} 使用",
                    configuredPvpRange, pvpRange);
        }
        pvpRetreatHp = readDouble(properties, KEY_PVP_RETREAT_HP, pvpRetreatHp);
        pvpSurvival = Boolean.parseBoolean(properties.getProperty(KEY_PVP_SURVIVAL, Boolean.toString(pvpSurvival)));
        combatReflex = Boolean.parseBoolean(properties.getProperty(KEY_COMBAT_REFLEX, Boolean.toString(combatReflex)));
        allowMatureCropBreak = Boolean.parseBoolean(properties.getProperty(KEY_ALLOW_MATURE_CROP_BREAK, Boolean.toString(allowMatureCropBreak)));
        reflexInterleaveFire = Boolean.parseBoolean(properties.getProperty(KEY_REFLEX_INTERLEAVE_FIRE, Boolean.toString(reflexInterleaveFire)));
        reflexDodgeTicks = readInt(properties, KEY_REFLEX_DODGE_TICKS, reflexDodgeTicks, 2, 4);
        reflexShortBurst = readInt(properties, KEY_REFLEX_SHORT_BURST, reflexShortBurst, 1, 2);
        pvpSustainFire = Boolean.parseBoolean(properties.getProperty(KEY_PVP_SUSTAIN_FIRE, Boolean.toString(pvpSustainFire)));
        pvpSustainMaxTicks = readInt(properties, KEY_PVP_SUSTAIN_MAX_TICKS, pvpSustainMaxTicks, 60, 600);
        pvpReloadBelow = readDouble(properties, KEY_PVP_RELOAD_BELOW, pvpReloadBelow);
        pvpReloadBelow = Math.max(0.0D, Math.min(1.0D, pvpReloadBelow));
        promptAutoSend = Boolean.parseBoolean(properties.getProperty(KEY_PROMPT_AUTOSEND, Boolean.toString(promptAutoSend)));
        promptAutoSendTicks = readInt(properties, KEY_PROMPT_AUTOSEND_TICKS, promptAutoSendTicks, 20, 2400);
        orderEnforce = Boolean.parseBoolean(properties.getProperty(KEY_ORDER_ENFORCE, Boolean.toString(orderEnforce)));
        orderEnforceTicks = readInt(properties, KEY_ORDER_ENFORCE_TICKS, orderEnforceTicks, 20, 600);
        respectModelWeapon = Boolean.parseBoolean(properties.getProperty(
                KEY_RESPECT_MODEL_WEAPON, Boolean.toString(respectModelWeapon)));
        returnFireOnAim = Boolean.parseBoolean(properties.getProperty(
                KEY_RETURN_FIRE_ON_AIM, Boolean.toString(returnFireOnAim)));
        reflexScoot = Boolean.parseBoolean(properties.getProperty(
                KEY_REFLEX_SCOOT, Boolean.toString(reflexScoot)));
        reflexScootRange = readDouble(properties, KEY_REFLEX_SCOOT_RANGE, reflexScootRange);
        reflexScootRange = Math.max(4.0D, Math.min(32.0D, reflexScootRange));
        pursueFleeExempt = Boolean.parseBoolean(properties.getProperty(
                KEY_PURSUE_FLEE_EXEMPT, Boolean.toString(pursueFleeExempt)));
        pursueExemptRetreat = Boolean.parseBoolean(properties.getProperty(
                KEY_PURSUE_EXEMPT_RETREAT, Boolean.toString(pursueExemptRetreat)));
        pursueAbortHp = readDouble(properties, KEY_PURSUE_ABORT_HP, pursueAbortHp);
        pursueAbortHp = Math.max(0.0D, Math.min(20.0D, pursueAbortHp));

        // ---------------- Q2：静默注入 / 预算 / 旁白 / 聊天闸口 ----------------
        promptStateUrgent = Boolean.parseBoolean(properties.getProperty(
                KEY_PROMPT_STATE_URGENT, Boolean.toString(promptStateUrgent)));
        promptStateGapTicks = readInt(properties, KEY_PROMPT_STATE_GAP_TICKS,
                promptStateGapTicks, 100, 1200);
        promptQuietBudget = readInt(properties, KEY_PROMPT_QUIET_BUDGET, promptQuietBudget, 1, 40);
        promptUrgentBudget = readInt(properties, KEY_PROMPT_URGENT_BUDGET, promptUrgentBudget, 0, 20);
        reflexNarrate = Boolean.parseBoolean(properties.getProperty(
                KEY_REFLEX_NARRATE, Boolean.toString(reflexNarrate)));
        chatGuard = Boolean.parseBoolean(properties.getProperty(
                KEY_CHAT_GUARD, Boolean.toString(chatGuard)));
        chatGuardMaxChars = readInt(properties, KEY_CHAT_GUARD_MAX_CHARS, chatGuardMaxChars, 10, 200);
        chatGuardCombatChars = readInt(properties, KEY_CHAT_GUARD_COMBAT_CHARS,
                chatGuardCombatChars, 4, 60);
        chatGuardCooldownMs = readInt(properties, KEY_CHAT_GUARD_COOLDOWN_MS,
                chatGuardCooldownMs, 500, 30000);
        chatGuardMinPassChars = readInt(properties, KEY_CHAT_GUARD_MIN_PASS_CHARS,
                chatGuardMinPassChars, 0, 40);

        // ---------------- Q1：同伴互殴 ----------------
        pvpTargetCompanions = Boolean.parseBoolean(properties.getProperty(
                KEY_PVP_TARGET_COMPANIONS, Boolean.toString(pvpTargetCompanions)));
        pvpCompanionConsent = Boolean.parseBoolean(properties.getProperty(
                KEY_PVP_COMPANION_CONSENT, Boolean.toString(pvpCompanionConsent)));
        pvpFfaRange = readDouble(properties, KEY_PVP_FFA_RANGE, pvpFfaRange);
        pvpFfaRange = Math.max(8.0D, Math.min(64.0D, pvpFfaRange));
        pvpFfaOwner = Boolean.parseBoolean(properties.getProperty(
                KEY_PVP_FFA_OWNER, Boolean.toString(pvpFfaOwner)));
        pvpFfaKillTrip = readInt(properties, KEY_PVP_FFA_KILL_TRIP, pvpFfaKillTrip, 0, 100);

        // ---------------- P1：10 格贴身雷达 ----------------
        pointBlankReflex = Boolean.parseBoolean(properties.getProperty(
                KEY_POINT_BLANK_REFLEX, Boolean.toString(pointBlankReflex)));
        pointBlankRange = readDouble(properties, KEY_POINT_BLANK_RANGE, pointBlankRange);
        pointBlankRange = Math.max(4.0D, Math.min(16.0D, pointBlankRange));
        pointBlankReleaseRange = readDouble(properties, KEY_POINT_BLANK_RELEASE_RANGE,
                pointBlankReleaseRange);
        pointBlankReleaseRange = Math.max(pointBlankRange, Math.min(24.0D, pointBlankReleaseRange));
        pointBlankMinHp = readDouble(properties, KEY_POINT_BLANK_MIN_HP, pointBlankMinHp);
        pointBlankMinHp = Math.max(0.0D, Math.min(20.0D, pointBlankMinHp));
        pointBlankOverridesRetreat = Boolean.parseBoolean(properties.getProperty(
                KEY_POINT_BLANK_OVERRIDES_RETREAT, Boolean.toString(pointBlankOverridesRetreat)));
        pointBlankCooldownTicks = readInt(properties, KEY_POINT_BLANK_COOLDOWN_TICKS,
                pointBlankCooldownTicks, 0, 100);

        // ---------------- P2：受击盲躲 ----------------
        blindEvadeTicks = readInt(properties, KEY_BLIND_EVADE_TICKS, blindEvadeTicks, 0, 60);
        blindEvadeScanRadius = readDouble(properties, KEY_BLIND_EVADE_SCAN_RADIUS, blindEvadeScanRadius);
        blindEvadeScanRadius = Math.max(0.0D, Math.min(64.0D, blindEvadeScanRadius));

        // 配置结构迁移（只升不降）：版本 2 之前的老文件里 prompt_autosend_ticks=200 /
        // order_enforce_ticks=60 是「话唠」的默认值，必须跟着新默认值走，否则 Q2 白改。
        configVersion = readInt(properties, KEY_CONFIG_VERSION, 0, 0, 999);
        boolean migrated = false;
        if (configVersion < 2) {
            int fromVersion = configVersion;
            int beforeSend = promptAutoSendTicks;
            int beforeEnforce = orderEnforceTicks;
            promptAutoSendTicks = Math.max(promptAutoSendTicks, 600);
            orderEnforceTicks = Math.max(orderEnforceTicks, 200);
            migrated = true;
            configVersion = 2;
            NumenTacz.LOG.info("[numen_tacz] 配置迁移 v{} → v2：自动推送 {}→{}t，强制纠正 {}→{}t"
                            + "（静默注入={}，预算={}/{}）",
                    fromVersion, beforeSend, promptAutoSendTicks,
                    beforeEnforce, orderEnforceTicks, promptStateUrgent,
                    promptQuietBudget, promptUrgentBudget);
        }
        NumenTacz.LOG.info("[numen_tacz] 配置：主动索敌={} 默认偏好={} 枪械距离={}~{} 绑定点重生={} 复活换弹={} PVP={} 范围={} 撤退血线={} 低血撤退={} 战斗反射={} 成熟作物放行={} 交织开火={} 横移段={}t 移动点射={}发 持续射击={}/{}t 换弹阈值={} 战况简报自动推送={}/{}t 战斗指令强制={}/{}t 模型选枪锁={} 被瞄还击={} 边打边移={}/{}格 追击豁免={}/撤退={}/放弃血线={} 静默注入={}/{}t/预算{}急{}静 旁白={} 聊天闸口={}（{}字/战斗{}字/{}ms） 同伴互打={}（consent={} 半径={} anything打主人={} 熔断={}）",
                autoEngage, defaultPreference.id(), minGunRange, maxGunRange, respawnAtBed, respawnReload,
                pvpEngage.id(), pvpRange, pvpRetreatHp, pvpSurvival, combatReflex, allowMatureCropBreak,
                reflexInterleaveFire, reflexDodgeTicks, reflexShortBurst, pvpSustainFire, pvpSustainMaxTicks,
                pvpReloadBelow, promptAutoSend, promptAutoSendTicks, orderEnforce, orderEnforceTicks,
                respectModelWeapon, returnFireOnAim, reflexScoot, reflexScootRange,
                pursueFleeExempt, pursueExemptRetreat, pursueAbortHp,
                promptStateUrgent, promptStateGapTicks, promptUrgentBudget, promptQuietBudget,
                reflexNarrate, chatGuard, chatGuardMaxChars, chatGuardCombatChars, chatGuardCooldownMs,
                pvpTargetCompanions, pvpCompanionConsent, pvpFfaRange, pvpFfaOwner, pvpFfaKillTrip);
        // 老配置文件没有 P2/P1/P3/P0 的新键：补写一次，方便用户手改
        if (!properties.containsKey(KEY_RESPAWN_AT_BED) || !properties.containsKey(KEY_RESPAWN_RELOAD)
                || !properties.containsKey(KEY_PVP_ENGAGE) || !properties.containsKey(KEY_PVP_RANGE)
                || !properties.containsKey(KEY_PVP_RETREAT_HP) || !properties.containsKey(KEY_PVP_SURVIVAL)
                || !properties.containsKey(KEY_COMBAT_REFLEX)
                || !properties.containsKey(KEY_ALLOW_MATURE_CROP_BREAK)
                || !properties.containsKey(KEY_REFLEX_INTERLEAVE_FIRE)
                || !properties.containsKey(KEY_REFLEX_DODGE_TICKS)
                || !properties.containsKey(KEY_REFLEX_SHORT_BURST)
                || !properties.containsKey(KEY_PVP_SUSTAIN_FIRE)
                || !properties.containsKey(KEY_PVP_SUSTAIN_MAX_TICKS)
                || !properties.containsKey(KEY_PVP_RELOAD_BELOW)
                || !properties.containsKey(KEY_PROMPT_AUTOSEND)
                || !properties.containsKey(KEY_PROMPT_AUTOSEND_TICKS)
                || !properties.containsKey(KEY_ORDER_ENFORCE)
                || !properties.containsKey(KEY_ORDER_ENFORCE_TICKS)
                || !properties.containsKey(KEY_RESPECT_MODEL_WEAPON)
                || !properties.containsKey(KEY_RETURN_FIRE_ON_AIM)
                || !properties.containsKey(KEY_REFLEX_SCOOT)
                || !properties.containsKey(KEY_REFLEX_SCOOT_RANGE)
                || !properties.containsKey(KEY_PURSUE_FLEE_EXEMPT)
                || !properties.containsKey(KEY_PURSUE_EXEMPT_RETREAT)
                || !properties.containsKey(KEY_PURSUE_ABORT_HP)
                || !properties.containsKey(KEY_PROMPT_STATE_URGENT)
                || !properties.containsKey(KEY_PROMPT_STATE_GAP_TICKS)
                || !properties.containsKey(KEY_PROMPT_QUIET_BUDGET)
                || !properties.containsKey(KEY_PROMPT_URGENT_BUDGET)
                || !properties.containsKey(KEY_REFLEX_NARRATE)
                || !properties.containsKey(KEY_CHAT_GUARD)
                || !properties.containsKey(KEY_CHAT_GUARD_MAX_CHARS)
                || !properties.containsKey(KEY_CHAT_GUARD_COMBAT_CHARS)
                || !properties.containsKey(KEY_CHAT_GUARD_COOLDOWN_MS)
                || !properties.containsKey(KEY_CHAT_GUARD_MIN_PASS_CHARS)
                || !properties.containsKey(KEY_PVP_TARGET_COMPANIONS)
                || !properties.containsKey(KEY_PVP_COMPANION_CONSENT)
                || !properties.containsKey(KEY_PVP_FFA_RANGE)
                || !properties.containsKey(KEY_PVP_FFA_OWNER)
                || !properties.containsKey(KEY_PVP_FFA_KILL_TRIP)
                || !properties.containsKey(KEY_POINT_BLANK_REFLEX)
                || !properties.containsKey(KEY_POINT_BLANK_RANGE)
                || !properties.containsKey(KEY_POINT_BLANK_RELEASE_RANGE)
                || !properties.containsKey(KEY_POINT_BLANK_MIN_HP)
                || !properties.containsKey(KEY_POINT_BLANK_OVERRIDES_RETREAT)
                || !properties.containsKey(KEY_POINT_BLANK_COOLDOWN_TICKS)
                || !properties.containsKey(KEY_BLIND_EVADE_TICKS)
                || !properties.containsKey(KEY_BLIND_EVADE_SCAN_RADIUS)
                || !properties.containsKey(KEY_CONFIG_VERSION)
                || migrated
                || pvpRangeClamped) {
            save();
        }
    }

    public static synchronized void save() {
        Properties properties = new Properties();
        properties.setProperty(KEY_AUTO_ENGAGE, Boolean.toString(autoEngage));
        properties.setProperty(KEY_DEFAULT_PREFERENCE, defaultPreference.id());
        properties.setProperty(KEY_MIN_GUN_RANGE, Double.toString(minGunRange));
        properties.setProperty(KEY_MAX_GUN_RANGE, Double.toString(maxGunRange));
        properties.setProperty(KEY_RESPAWN_AT_BED, Boolean.toString(respawnAtBed));
        properties.setProperty(KEY_RESPAWN_RELOAD, Boolean.toString(respawnReload));
        properties.setProperty(KEY_PVP_ENGAGE, pvpEngage.id());
        properties.setProperty(KEY_PVP_RANGE, Double.toString(pvpRange));
        properties.setProperty(KEY_PVP_RETREAT_HP, Double.toString(pvpRetreatHp));
        properties.setProperty(KEY_PVP_SURVIVAL, Boolean.toString(pvpSurvival));
        properties.setProperty(KEY_COMBAT_REFLEX, Boolean.toString(combatReflex));
        properties.setProperty(KEY_ALLOW_MATURE_CROP_BREAK, Boolean.toString(allowMatureCropBreak));
        properties.setProperty(KEY_REFLEX_INTERLEAVE_FIRE, Boolean.toString(reflexInterleaveFire));
        properties.setProperty(KEY_REFLEX_DODGE_TICKS, Integer.toString(reflexDodgeTicks));
        properties.setProperty(KEY_REFLEX_SHORT_BURST, Integer.toString(reflexShortBurst));
        properties.setProperty(KEY_PVP_SUSTAIN_FIRE, Boolean.toString(pvpSustainFire));
        properties.setProperty(KEY_PVP_SUSTAIN_MAX_TICKS, Integer.toString(pvpSustainMaxTicks));
        properties.setProperty(KEY_PVP_RELOAD_BELOW, Double.toString(pvpReloadBelow));
        properties.setProperty(KEY_PROMPT_AUTOSEND, Boolean.toString(promptAutoSend));
        properties.setProperty(KEY_PROMPT_AUTOSEND_TICKS, Integer.toString(promptAutoSendTicks));
        properties.setProperty(KEY_ORDER_ENFORCE, Boolean.toString(orderEnforce));
        properties.setProperty(KEY_ORDER_ENFORCE_TICKS, Integer.toString(orderEnforceTicks));
        properties.setProperty(KEY_RESPECT_MODEL_WEAPON, Boolean.toString(respectModelWeapon));
        properties.setProperty(KEY_RETURN_FIRE_ON_AIM, Boolean.toString(returnFireOnAim));
        properties.setProperty(KEY_REFLEX_SCOOT, Boolean.toString(reflexScoot));
        properties.setProperty(KEY_REFLEX_SCOOT_RANGE, Double.toString(reflexScootRange));
        properties.setProperty(KEY_PURSUE_FLEE_EXEMPT, Boolean.toString(pursueFleeExempt));
        properties.setProperty(KEY_PURSUE_EXEMPT_RETREAT, Boolean.toString(pursueExemptRetreat));
        properties.setProperty(KEY_PURSUE_ABORT_HP, Double.toString(pursueAbortHp));
        properties.setProperty(KEY_PROMPT_STATE_URGENT, Boolean.toString(promptStateUrgent));
        properties.setProperty(KEY_PROMPT_STATE_GAP_TICKS, Integer.toString(promptStateGapTicks));
        properties.setProperty(KEY_PROMPT_QUIET_BUDGET, Integer.toString(promptQuietBudget));
        properties.setProperty(KEY_PROMPT_URGENT_BUDGET, Integer.toString(promptUrgentBudget));
        properties.setProperty(KEY_REFLEX_NARRATE, Boolean.toString(reflexNarrate));
        properties.setProperty(KEY_CHAT_GUARD, Boolean.toString(chatGuard));
        properties.setProperty(KEY_CHAT_GUARD_MAX_CHARS, Integer.toString(chatGuardMaxChars));
        properties.setProperty(KEY_CHAT_GUARD_COMBAT_CHARS, Integer.toString(chatGuardCombatChars));
        properties.setProperty(KEY_CHAT_GUARD_COOLDOWN_MS, Integer.toString(chatGuardCooldownMs));
        properties.setProperty(KEY_CHAT_GUARD_MIN_PASS_CHARS, Integer.toString(chatGuardMinPassChars));
        properties.setProperty(KEY_PVP_TARGET_COMPANIONS, Boolean.toString(pvpTargetCompanions));
        properties.setProperty(KEY_PVP_COMPANION_CONSENT, Boolean.toString(pvpCompanionConsent));
        properties.setProperty(KEY_PVP_FFA_RANGE, Double.toString(pvpFfaRange));
        properties.setProperty(KEY_PVP_FFA_OWNER, Boolean.toString(pvpFfaOwner));
        properties.setProperty(KEY_PVP_FFA_KILL_TRIP, Integer.toString(pvpFfaKillTrip));
        properties.setProperty(KEY_POINT_BLANK_REFLEX, Boolean.toString(pointBlankReflex));
        properties.setProperty(KEY_POINT_BLANK_RANGE, Double.toString(pointBlankRange));
        properties.setProperty(KEY_POINT_BLANK_RELEASE_RANGE, Double.toString(pointBlankReleaseRange));
        properties.setProperty(KEY_POINT_BLANK_MIN_HP, Double.toString(pointBlankMinHp));
        properties.setProperty(KEY_POINT_BLANK_OVERRIDES_RETREAT, Boolean.toString(pointBlankOverridesRetreat));
        properties.setProperty(KEY_POINT_BLANK_COOLDOWN_TICKS, Integer.toString(pointBlankCooldownTicks));
        properties.setProperty(KEY_BLIND_EVADE_TICKS, Integer.toString(blindEvadeTicks));
        properties.setProperty(KEY_BLIND_EVADE_SCAN_RADIUS, Double.toString(blindEvadeScanRadius));
        properties.setProperty(KEY_CONFIG_VERSION, Integer.toString(CONFIG_VERSION));
        Path path = file();
        try {
            Files.createDirectories(path.getParent());
            try (OutputStream out = Files.newOutputStream(path)) {
                properties.store(out, "numen_tacz — 战斗策略（可运行时修改）");
            }
        } catch (IOException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 保存配置失败：{}", broken.toString());
        }
    }

    private static double readDouble(Properties properties, String key, double fallback) {
        String text = properties.getProperty(key);
        if (text == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int readInt(Properties properties, String key, int fallback, int min, int max) {
        String text = properties.getProperty(key);
        if (text == null) {
            return fallback;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(text.trim())));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    public static boolean autoEngage() {
        load();
        return autoEngage;
    }

    public static void setAutoEngage(boolean enabled) {
        load();
        autoEngage = enabled;
    }

    public static WeaponPreference defaultPreference() {
        load();
        return defaultPreference;
    }

    public static void setDefaultPreference(WeaponPreference preference) {
        load();
        defaultPreference = preference == null ? WeaponPreference.AUTO : preference;
    }

    public static double minGunRange() {
        load();
        return minGunRange;
    }

    public static double maxGunRange() {
        load();
        return maxGunRange;
    }

    public static void setRanges(double min, double max) {
        load();
        minGunRange = Math.max(0.0D, min);
        maxGunRange = Math.max(minGunRange, max);
    }

    public static boolean respawnAtBed() {
        load();
        return respawnAtBed;
    }

    public static void setRespawnAtBed(boolean enabled) {
        load();
        respawnAtBed = enabled;
    }

    public static boolean respawnReload() {
        load();
        return respawnReload;
    }

    public static void setRespawnReload(boolean enabled) {
        load();
        respawnReload = enabled;
    }

    public static PvpPolicy pvpEngage() {
        load();
        return pvpEngage;
    }

    public static void setPvpEngage(PvpPolicy policy) {
        load();
        pvpEngage = policy == null ? PvpPolicy.RETALIATE : policy;
    }

    public static double pvpRange() {
        load();
        return pvpRange;
    }

    public static double pvpRetreatHp() {
        load();
        return pvpRetreatHp;
    }

    public static boolean pvpSurvival() {
        load();
        return pvpSurvival;
    }

    public static void setPvpSurvival(boolean enabled) {
        load();
        pvpSurvival = enabled;
    }

    public static boolean combatReflex() {
        load();
        return combatReflex;
    }

    public static void setCombatReflex(boolean enabled) {
        load();
        combatReflex = enabled;
    }

    public static boolean allowMatureCropBreak() {
        load();
        return allowMatureCropBreak;
    }

    public static void setAllowMatureCropBreak(boolean enabled) {
        load();
        allowMatureCropBreak = enabled;
    }

    // ---------------------------------------------------------------- P0-1 / P0-2 火力调度

    /** 反射是否在横移间隙穿插开火（P0-1）。 */
    public static boolean reflexInterleaveFire() {
        load();
        return reflexInterleaveFire;
    }

    public static void setReflexInterleaveFire(boolean enabled) {
        load();
        reflexInterleaveFire = enabled;
    }

    /** 每个横移小段的 tick 数，2~4（P0-1）；第一段固定 2，保证 3 tick 内第一枪。 */
    public static int reflexDodgeTicks() {
        load();
        return Math.max(2, Math.min(4, reflexDodgeTicks));
    }

    public static void setReflexDodgeTicks(int ticks) {
        load();
        reflexDodgeTicks = Math.max(2, Math.min(4, ticks));
    }

    /** 移动点射发数，1~2（P0-1）。 */
    public static int reflexShortBurst() {
        load();
        return Math.max(1, Math.min(2, reflexShortBurst));
    }

    public static void setReflexShortBurst(int shots) {
        load();
        reflexShortBurst = Math.max(1, Math.min(2, shots));
    }

    /** PVP 会话/枪伤/forceGuns 时持续射击（P0-2）。 */
    public static boolean pvpSustainFire() {
        load();
        return pvpSustainFire;
    }

    public static void setPvpSustainFire(boolean enabled) {
        load();
        pvpSustainFire = enabled;
    }

    /** 持续射击硬上限（tick，60~600；默认 160 = 8 秒）。 */
    public static int pvpSustainMaxTicks() {
        load();
        return Math.max(60, Math.min(600, pvpSustainMaxTicks));
    }

    public static void setPvpSustainMaxTicks(int ticks) {
        load();
        pvpSustainMaxTicks = Math.max(60, Math.min(600, ticks));
    }

    /** 弹匣低于这个比例（0~1）时优先换弹；0 = 不主动换。 */
    public static double pvpReloadBelow() {
        load();
        return Math.max(0.0D, Math.min(1.0D, pvpReloadBelow));
    }

    public static void setPvpReloadBelow(double ratio) {
        load();
        pvpReloadBelow = Math.max(0.0D, Math.min(1.0D, ratio));
    }

    // ---------------------------------------------------------------- P0-Debug：战况简报推送

    /** 反射结束时是否自动把 {@code <targets>/<gun>} 简报推给大模型。 */
    public static boolean promptAutoSend() {
        load();
        return promptAutoSend;
    }

    public static void setPromptAutoSend(boolean enabled) {
        load();
        promptAutoSend = enabled;
    }

    /** 同一同伴两次自动推送的最小间隔（tick，20~2400）。 */
    public static int promptAutoSendTicks() {
        load();
        return Math.max(20, Math.min(2400, promptAutoSendTicks));
    }

    public static void setPromptAutoSendTicks(int ticks) {
        load();
        promptAutoSendTicks = Math.max(20, Math.min(2400, ticks));
    }

    // ---------------------------------------------------------------- 宏观战斗指令强制

    /** 宏观指令（pvp always / 持续交战）下，是否强制纠正「跑去干别的」的模型任务。 */
    public static boolean orderEnforce() {
        load();
        return orderEnforce;
    }

    public static void setOrderEnforce(boolean enabled) {
        load();
        orderEnforce = enabled;
    }

    /** 同一同伴两次强制纠正的最小间隔（tick，20~600）。 */
    public static int orderEnforceTicks() {
        load();
        return Math.max(20, Math.min(600, orderEnforceTicks));
    }

    public static void setOrderEnforceTicks(int ticks) {
        load();
        orderEnforceTicks = Math.max(20, Math.min(600, ticks));
    }

    // ---------------------------------------------------------------- §H7.19 任务①②③

    /** 任务①：尊重「模型选枪 / 主手有枪」硬锁（false = 旧行为）。 */
    public static boolean respectModelWeapon() {
        load();
        return respectModelWeapon;
    }

    public static void setRespectModelWeapon(boolean enabled) {
        load();
        respectModelWeapon = enabled;
    }

    /** 任务②：被举镜瞄准 + 视线通 + 弹道可达 → 同 tick 授权还击。 */
    public static boolean returnFireOnAim() {
        load();
        return returnFireOnAim;
    }

    public static void setReturnFireOnAim(boolean enabled) {
        load();
        returnFireOnAim = enabled;
    }

    /** 任务②：持续射击时被瞄着就保持移动。 */
    public static boolean reflexScoot() {
        load();
        return reflexScoot;
    }

    public static void setReflexScoot(boolean enabled) {
        load();
        reflexScoot = enabled;
    }

    /** 任务②：低于这个距离站定连发（4~32 格）。 */
    public static double reflexScootRange() {
        load();
        return Math.max(4.0D, Math.min(32.0D, reflexScootRange));
    }

    public static void setReflexScootRange(double range) {
        load();
        reflexScootRange = Math.max(4.0D, Math.min(32.0D, range));
    }

    /** 任务③：追击 LKP 期间屏蔽 FleeChain。 */
    public static boolean pursueFleeExempt() {
        load();
        return pursueFleeExempt;
    }

    public static void setPursueFleeExempt(boolean enabled) {
        load();
        pursueFleeExempt = enabled;
    }

    /** 任务③：追击 LKP 期间同时屏蔽 PvpSurvival 撤退。 */
    public static boolean pursueExemptRetreat() {
        load();
        return pursueExemptRetreat;
    }

    public static void setPursueExemptRetreat(boolean enabled) {
        load();
        pursueExemptRetreat = enabled;
    }

    /** 任务③：追击中血量 ≤ 该值就放弃追击（0 = 永不放弃）。 */
    public static double pursueAbortHp() {
        load();
        return Math.max(0.0D, Math.min(20.0D, pursueAbortHp));
    }

    public static void setPursueAbortHp(double hp) {
        load();
        pursueAbortHp = Math.max(0.0D, Math.min(20.0D, hp));
    }

    // ---------------------------------------------------------------- Q2

    /** 战况快照是否叫醒模型（false = 静默注入，默认）。 */
    public static boolean promptStateUrgent() {
        load();
        return promptStateUrgent;
    }

    public static void setPromptStateUrgent(boolean enabled) {
        load();
        promptStateUrgent = enabled;
    }

    /** 两帧自动快照的最小间隔（tick）。 */
    public static int promptStateGapTicks() {
        load();
        return Math.max(100, Math.min(1200, promptStateGapTicks));
    }

    /** 每 60 秒静默件上限。 */
    public static int promptQuietBudget() {
        load();
        return Math.max(1, Math.min(40, promptQuietBudget));
    }

    /** 每 60 秒急件上限（0 = 只有手动/强制纠正能叫醒）。 */
    public static int promptUrgentBudget() {
        load();
        return Math.max(0, Math.min(20, promptUrgentBudget));
    }

    /** 是否发 reflex 旁白事件。 */
    public static boolean reflexNarrate() {
        load();
        return reflexNarrate;
    }

    public static void setReflexNarrate(boolean enabled) {
        load();
        reflexNarrate = enabled;
    }

    /** 聊天栏硬闸口总开关。 */
    public static boolean chatGuard() {
        load();
        return chatGuard;
    }

    public static void setChatGuard(boolean enabled) {
        load();
        chatGuard = enabled;
    }

    /** 普通状态单条聊天上限（字）。 */
    public static int chatGuardMaxChars() {
        load();
        return Math.max(10, Math.min(200, chatGuardMaxChars));
    }

    /** 战斗中单条聊天上限（字）。 */
    public static int chatGuardCombatChars() {
        load();
        return Math.max(4, Math.min(60, chatGuardCombatChars));
    }

    /** 两条叙述型消息的最小间隔（毫秒）。 */
    public static int chatGuardCooldownMs() {
        load();
        return Math.max(500, Math.min(30000, chatGuardCooldownMs));
    }

    /** 不超过这个字数永远放行。 */
    public static int chatGuardMinPassChars() {
        load();
        return Math.max(0, Math.min(40, chatGuardMinPassChars));
    }

    // ---------------------------------------------------------------- Q1

    /** 同伴互打总开关。 */
    public static boolean pvpTargetCompanions() {
        load();
        return pvpTargetCompanions;
    }

    public static void setPvpTargetCompanions(boolean enabled) {
        load();
        pvpTargetCompanions = enabled;
    }

    /** true = 只允许同一主人 / 已同意的同伴互打。 */
    public static boolean pvpCompanionConsent() {
        load();
        return pvpCompanionConsent;
    }

    /** 对同伴目标的索敌半径（格）。 */
    public static double pvpFfaRange() {
        load();
        return Math.max(8.0D, Math.min(64.0D, pvpFfaRange));
    }

    /** anything 是否允许打自己的主人。 */
    public static boolean pvpFfaOwner() {
        load();
        return pvpFfaOwner;
    }

    /** 同一对同伴 N 次/5 分钟熔断（0 = 关）。 */
    public static int pvpFfaKillTrip() {
        load();
        return Math.max(0, Math.min(100, pvpFfaKillTrip));
    }

    /** 配置结构版本（给命令/日志看）。 */
    public static int configVersion() {
        load();
        return configVersion;
    }

    // ---------------------------------------------------------------- P1 贴身雷达

    /** 10 格贴身警戒总开关（只对 always / anything 生效，见 {@code PvpPolicy.huntsAll()}）。 */
    public static boolean pointBlankReflex() {
        load();
        return pointBlankReflex;
    }

    public static void setPointBlankReflex(boolean enabled) {
        load();
        pointBlankReflex = enabled;
    }

    /** 触发半径（格）。 */
    public static double pointBlankRange() {
        load();
        return Math.max(4.0D, Math.min(16.0D, pointBlankRange));
    }

    /** 释放半径（滞回，≥ 触发半径）。 */
    public static double pointBlankReleaseRange() {
        load();
        return Math.max(pointBlankRange(), Math.min(24.0D, pointBlankReleaseRange));
    }

    /** HP ≤ 此值不触发贴身雷达。 */
    public static double pointBlankMinHp() {
        load();
        return Math.max(0.0D, Math.min(20.0D, pointBlankMinHp));
    }

    /** 4<HP≤pvp_retreat_hp 时是否压过 PvpSurvival。 */
    public static boolean pointBlankOverridesRetreat() {
        load();
        return pointBlankOverridesRetreat;
    }

    /** 一轮贴身交战结束后的重触发冷却（tick）。 */
    public static int pointBlankCooldownTicks() {
        load();
        return Math.max(0, Math.min(100, pointBlankCooldownTicks));
    }

    // ---------------------------------------------------------------- P2 受击盲躲

    /** 找不到射手时的盲躲时长（tick，0 = 关闭）。 */
    public static int blindEvadeTicks() {
        load();
        return Math.max(0, Math.min(60, blindEvadeTicks));
    }

    /** 盲躲/受击回击的索敌半径（0 = 跟随 pvp_range）。 */
    public static double blindEvadeScanRadius() {
        load();
        double configured = Math.max(0.0D, Math.min(64.0D, blindEvadeScanRadius));
        return configured <= 0.0D ? pvpRange() : configured;
    }
}
