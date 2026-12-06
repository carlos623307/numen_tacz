package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.Ballistics;
import com.carlos.numen_tacz.gun.GunAim;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunShot;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.carlos.numen_tacz.tactical.PursueExemption;
import com.carlos.numen_tacz.tactical.StrafeMotion;
import com.carlos.numen_tacz.tactical.TacticalGoal;
import com.dwinovo.numen.api.CompanionEvent;
import com.dwinovo.numen.api.NumenApi;
import com.dwinovo.numen.core.combat.Menace;
import com.dwinovo.numen.entity.InputDriver;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.event.NumenEvents;
import com.dwinovo.numen.pathing.body.Hotbar;
import com.dwinovo.numen.permission.Action;
import com.dwinovo.numen.permission.Permission;
import com.dwinovo.numen.task.CompanionTickDispatcher;
import com.dwinovo.numen.task.Task;
import com.dwinovo.numen.task.TaskRecord;
import com.dwinovo.numen.task.TaskState;
import com.dwinovo.numen.task.reflex.Reflex;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.Vec3;

/**
 * 底层战斗反射（P3 + P0）：**受枪伤 / 被玩家瞄准时，不等大模型，先动**。
 *
 * <h2>痛点</h2>
 * 大模型一轮要几百毫秒到几秒；等她「想」完要不要还手，玩家已经打出第二枪。
 * 所以把最原始的两件事下沉到 reflex：
 * <ul>
 *   <li><b>被瞄准 / 受枪伤</b> → 立刻加速+跳跃横移，脱离枪线；</li>
 *   <li><b>已经授权（PVP 会话 / forceGuns / 枪伤）</b> → <b>边躲边打</b>，不再「躲完再打」。</li>
 * </ul>
 *
 * <h2>P0-1：tick 交织调度（替代旧的串行状态机）</h2>
 * <pre>
 * begin：立刻判定 authorized（会话 / forceGuns / 枪伤）→ 直接建开火状态机（抬枪）
 *   DODGE(第一段 2 tick，同时推进开火) → 移动点射 1~2 发 → 站定持续连发
 *     → 打空/打死/射界被挡/硬上限 → DODGE(2~4 tick) → 再开火 ...
 * </pre>
 * 旧实现是 {@code STRAFE_TICKS=10 → canReturnFire() → 3 发}：最多 1.5 秒纯横移、
 * 期间一发不打（H7.11.1 实测「复活后只躲不打」）。现在开火状态机在 begin 就启动、
 * 与横移同一 tick 推进，第一枪在第 2~3 tick 就能打出去。
 *
 * <h2>P0-2：PVP 持续火力</h2>
 * 授权后的开火段用 {@code GunShot.volley(..., maxShots=0, maxTicks=pvp_sustain_max_ticks)}：
 * 一直打到 <b>目标死亡 / 弹匣与备弹打空 / 射界被挡 / 硬上限</b> 才停；未授权或关掉
 * {@code pvp_sustain_fire} 时仍是 1~2 发点射。前 {@code reflex_short_burst} 发在移动中打出
 * （保留横移速度、不等 ADS），之后 {@link GunShot#digIn()} 站定连发（散布最小）。
 *
 * <h2>方向盘（与 {@link CombatDirector} 互斥）</h2>
 * 顺序 24，低血时 Flee(25)/PvpSurvival(26) 仍优先。只要本反射 active，
 * {@link CombatDirector#canRun} 直接 false —— 不会出现「反射在躲、任务也在打」的双方向盘，
 * 也不会出现两边都停。模型显式 {@code tacz.move.strafe / retreat / numen.move.flee} 仍然让位。
 *
 * <p>不修改 P1+ 的愤怒值/阈值，也不修改 {@link PvpSurvival}/{@code FleeGuard} 的安全边界、
 * P2 重生/复活换弹、{@link AimProbe} 瞄准检测；只读 {@link PvpMemory#forceGuns} 与
 * {@link CombatSession#isGunfight} 判断「是否已经允许拔枪」。
 */
public final class CombatReflex implements Task, Reflex {
    public static final String ID = "tacz_combat_reflex";

    /** HURT 事件后记住枪手多久（60 tick = 3 秒）。 */
    private static final int GUN_HURT_TICKS = 60;
    /** 单次反射最多持续多久（1200 tick = 60 秒，等于一整轮）；到点交还方向盘。 */
    private static final int REFLEX_MAX_TICKS = 1200;
    /** 交还方向盘时给的冷静期：让 CombatDirector 真的接管一小段时间，避免 2 tick 来回抢。 */
    private static final int HANDOVER_COOLDOWN_TICKS = 20;
    /**
     * 一次反射结束后的冷却。
     *
     * <p>2026-11-21 用户要求：**不许再有残留冷却拦住反射**。原来的 2 tick 会在
     * 「刚打完一轮 → 又挨枪」时吃掉 100ms 的反应时间；现在归零，下一 tick 立刻可以重新触发。
     * 连续开火的节奏由 {@link GunShot} 自己的抬枪/射速/换弹控制，不需要在这里再等。
     */
    private static final int COOLDOWN_TICKS = 0;
    /** 被抢占后的冷却：同样归零，避免和 Flee 来回抢时把反应拖慢。 */
    private static final int PREEMPT_COOLDOWN_TICKS = 0;
    /** 只被瞄准、没授权开火时，最多连续横移几段（3 段；每段 10 tick 的旧节奏也适用）。 */
    private static final int MAX_STRAFE_CHUNKS = 3;
    /** {@code reflex_interleave_fire=false} 时退回的旧横移节奏（10 tick）。 */
    private static final int FALLBACK_STRAFE_TICKS = 10;
    /** P0-2：持续射击最多自动换几次弹匣（之后按「没弹药」收尾）。 */
    private static final int SUSTAIN_MAX_RELOADS = 8;
    /** 只对这么远内的目标做「被瞄准」检测。 */
    private static final double AIM_RANGE = AimProbe.MAX_RANGE;

    /** 每具身体最后一次枪伤：枪手实体 id + 记忆截止 tick。 */
    private static final Map<UUID, GunHurt> GUN_HURT = new HashMap<>();
    /** 反射结束后的冷却。 */
    private static final Map<UUID, Long> COOLDOWN_UNTIL = new HashMap<>();
    /** 正在反射中的身体（值 = 给 /taczt reflex 看的状态文字）。 */
    private static final Map<UUID, String> ACTIVE = new HashMap<>();
    /** 左/右横移交替，避免每次都往同一边撞墙。 */
    private static final Map<UUID, Boolean> STRAFE_LEFT = new HashMap<>();
    /** 上次「没触发」的原因，给 /taczt reflex 与日志用。 */
    private static final Map<UUID, Blocked> BLOCKED = new HashMap<>();
    /** 最后一次吃到枪伤的 gameTime（用来量「受枪伤 → 反射启动」的延迟）。 */
    private static final Map<UUID, Long> LAST_HURT_TICK = new HashMap<>();
    /** P2：盲躲的静态快照（只给 {@code /taczt reflex} 看；真正的状态在实例字段里）。 */
    private static final Map<UUID, BlindInfo> BLIND = new HashMap<>();
    /** P2：已经处理过的受击 atTick（防止同一次受击触发两轮盲躲）。 */
    private static final Map<UUID, Long> BLIND_DONE = new HashMap<>();

    private boolean active;
    /** 现在是否按着横移键（和开火状态机并行，不再互斥）。 */
    private boolean dodging;
    /** 本段（横移段或开火段）已过的 tick。 */
    private int ticks;
    /** 本次反射总共过了几 tick（硬上限用）。 */
    private int totalTicks;
    /** 本段横移多长（第一段固定 2，其它 2~4）。 */
    private int dodgeLength;
    private int chunks;
    private boolean strafeLeft;
    /** 是否已获准还击（会话 / forceGuns / 枪伤）。 */
    private boolean authorized;
    /** 本次开火段是不是「打空/打死为止」。 */
    private boolean sustain;
    /** 开火段是否还在移动点射（前 1~2 发）。 */
    private boolean mobile;
    /** 移动点射的发数。 */
    private int mobileShots;
    private LivingEntity threat;
    private boolean gunHurt;
    /** 只横移、不开火（低血且撤退本能也接不了时保命用）。 */
    private boolean dodgeOnly;
    /** 这一刻对方是否真的在举镜瞄她（任务②：决定“站定打”还是“边打边移”）。 */
    private boolean aimedNow;
    /** 移动射击日志节流：持续交战时不要每 2~4 tick 刷一条。 */
    private long scootLogAt;
    private GunShot shot;
    private PendingThreat pending;
    /** P1（2026-11-29 第二轮）：本次反射由「10 格贴身雷达」触发（不经过 AimProbe）。 */
    private boolean pointBlank;
    /** P2：处于「受击但不知道射手在哪」的盲躲阶段。 */
    private boolean blindEvade;
    /** 盲躲截止 gameTime。 */
    private long blindUntil;
    /** 盲躲扫视步数。 */
    private long blindSweepAt;
    private int blindStep;
    /** 盲躲被"仍在挨枪"延长的次数（最多 2 次，避免无限躲）。 */
    private int blindExtensions;

    /** {@code NumenPlugins.register} 里订阅 HURT；TACZ 缺席时不会注册本类。 */
    public static void install(NumenApi numen) {
        numen.on(CompanionEvent.HURT, CombatReflex::onHurt);
        // 死亡/复活后清掉枪伤记忆与冷却，避免新一条命继承旧反射
        numen.on(CompanionEvent.DEATH, CombatReflex::forget);
    }

    private static void onHurt(CompanionEvent.Hurt hurt) {
        try {
            NumenPlayer her = hurt.companion();
            if (her == null || hurt.source() == null) {
                return;
            }
            Player attacker = attackerOf(her, hurt.source());
            if (attacker == her) {
                return;
            }
            // Q1（2026-11-29）：同伴互打开启时，同伴的枪与玩家的枪同等对待——
            // B 被 A 打中后 0~1 tick 就能横移+还手。未开启/未同意/被抑制时和今天完全一致。
            if (attacker instanceof NumenPlayer other && !CompanionTargets.allowed(her, other)) {
                return;
            }
            ThreatSource.Info info = attacker == null
                    ? ThreatSource.classify(null, hurt.source())
                    : ThreatSource.classify(attacker, hurt.source());
            boolean gun = info.kind() == ThreatSource.Kind.GUN
                    || ThreatSource.isGunDamage(hurt.source());
            // P2（2026-11-29 第二轮）：**无论能不能解析攻击者**都记一条受击记忆，
            // 并当 tick 强制转向（攻击者眼位 → 弹道来向 → LKP）。
            // 以前 attacker == null 就直接 return，导致「背身中枪 → 找不到枪手 → 站 3 秒」。
            Impact.note(her, hurt.source(), attacker, info.kind().name(), gun);
            Impact.faceNow(her); // 攻击者未知时只按弹道来向转；连来向都没有就交给盲躲扫视
            if (!gun) {
                return;
            }
            long now = her.level().getGameTime();
            GunHurt before = GUN_HURT.get(her.getUUID());
            int attackerId = attacker == null ? -1 : attacker.getId();
            GUN_HURT.put(her.getUUID(), new GunHurt(attackerId, now + GUN_HURT_TICKS));
            LAST_HURT_TICK.put(her.getUUID(), now);
            // TACZ 一次连发会触发很多次 HURT；只在「新枪手/上一段记忆过期」时打一条，别刷屏。
            if (before == null || now > before.until || before.attackerId != attackerId) {
                NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 被{}用枪打中（tick={}），3 秒内准备横移/还击",
                        her.getName().getString(),
                        attacker == null ? "未知射手" : attacker.getName().getString(),
                        now);
            }
            // P0-Debug：有宏观指令时，挨枪的那一刻就把最新战况推给模型（内部节流）
            try {
                com.carlos.numen_tacz.command.PromptRelay.onGunHurt(her);
            } catch (RuntimeException | LinkageError ignored) {
                // 推送失败绝不能影响反射本身
            }
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 战斗反射处理受伤事件失败：{}", broken.toString());
        }
    }

    /** 枪弹的 shooter 可能是弹丸本身（TACZ 子弹/箭），逐层找回玩家。 */
    private static Player attackerOf(NumenPlayer her, DamageSource source) {
        Entity direct = source.getEntity();
        if (direct instanceof Player player) {
            return player;
        }
        Entity projectile = source.getDirectEntity();
        if (projectile instanceof Player player) {
            return player;
        }
        if (projectile instanceof Projectile shot && shot.getOwner() instanceof Player player) {
            return player;
        }
        return her.getLastHurtByMob() instanceof Player player ? player : null;
    }

    @Override
    public boolean canRun(NumenPlayer companion) {
        if (!TaczConfig.autoEngage() || !TaczConfig.combatReflex()) {
            return deny(companion, "总开关关闭（auto_engage / combat_reflex）");
        }
        if (TaczConfig.pvpEngage() == PvpPolicy.OFF) {
            return deny(companion, "PVP 策略为 off");
        }
        if (companion.reflexPaused(ID)) {
            return deny(companion, "被模型 pauseReflex 按住");
        }
        if (!companion.isAlive()) {
            return deny(companion, "她已经死亡");
        }

        boolean hurtNow = gunHurtFresh(companion);
        boolean lowHp = companion.getHealth() <= TaczConfig.pvpRetreatHp();

        // 已经在反射中：只有「模型正在横移」需要让位（避免双重按键）；
        // 其它模型任务（retreat/flee/走路）不再打断反射（用户 2026-11-22 要求）。
        if (this.active) {
            // P1/P2（2026-11-29 第二轮）：贴身雷达与盲躲期间**不让位**——
            // 用户明确要求「最高优先级肌肉反射」，模型的 strafe 会被正常 preempt 并释放按键。
            if (this.pointBlank || this.blindEvade) {
                return true;
            }
            String explicit = explicitTaskTool(companion);
            if ("tacz.move.strafe".equals(explicit) && !hurtNow) {
                return deny(companion, "模型正在执行 tacz.move.strafe（已经在横移闪避）");
            }
            return true;
        }

        // 0) 交还冷静期：只由 60 秒长反射交还时写入（20 tick）。枪伤仍然无条件放行。
        long cooling = cooldownLeft(companion);
        if (cooling > 0L && !hurtNow) {
            return deny(companion, "交还冷静期还剩 " + cooling + " tick");
        }

        // ------------------------------------------------------------------
        // 1) 受枪伤：最高优先级，同 tick 可触发。
        //    不受模型任务 / 残留加速标记 / 冷却 影响 —— 用户要求 100% 触发。
        // ------------------------------------------------------------------
        if (hurtNow) {
            if (lowHp && PvpSurvival.wouldRun(companion)) {
                return deny(companion, String.format(
                        "HP %.1f ≤ %.0f 且低血撤退本能可用，交给 PvpSurvival", companion.getHealth(),
                        TaczConfig.pvpRetreatHp()));
            }
            PendingThreat found = detectGunHurt(companion);
            if (found == null) {
                // P2（2026-11-29 第二轮）：找不到射手**不再干等 60 tick**。
                // 只要还有受击记忆（攻击者实体 / 弹道来向 / LKP 任一），就进盲躲：
                // 立刻横移 + 强制转向 + 最大半径索敌。同一次受击只处理一次。
                Optional<Impact.Entry> impact = Impact.latest(companion);
                if (TaczConfig.blindEvadeTicks() > 0 && impact.isPresent()
                        && BLIND_DONE.getOrDefault(companion.getUUID(), Long.MIN_VALUE)
                                < impact.get().atTick()) {
                    this.pending = PendingThreat.blindThreat();
                    BLOCKED.remove(companion.getUUID());
                    return true;
                }
                return deny(companion, "有枪伤记忆但找不到枪手（且无弹道来向/已处理过，无法盲躲）");
            }
            // 低血且撤退本能正在冷却 → 仍然动起来：只横移，不开火。
            // 但追击豁免期间不能降级成“只躲”，否则会出现「豁免了 Flee、却既不追也不打」的罚站窗口。
            this.pending = new PendingThreat(found.entity(), true,
                    lowHp && !PursueExemption.blocksFlee(companion));
            BLOCKED.remove(companion.getUUID());
            return true;
        }

        // ------------------------------------------------------------------
        // 1.5) P1（2026-11-29 第二轮）：10 格贴身雷达 —— 最高优先级的"看到就开火"。
        //      只在 always / anything 下工作；**不经过 AimProbe**；HP ≤ point_blank_min_hp 直接跳过。
        //      之所以放在 detect() 之前：贴身不需要对方先瞄准，也不需要先挨枪。
        // ------------------------------------------------------------------
        if (PointBlank.enabled()) {
            PointBlank.Hit radar = PointBlank.evaluate(companion);
            if (radar.trigger() && radar.target() != null) {
                this.pending = PendingThreat.radar(radar.target());
                BLOCKED.remove(companion.getUUID());
                return true;
            }
        }

        // ------------------------------------------------------------------
        // 1.6) P2：枪伤记忆没建立（伤害分类失败 / 弹丸没有 owner），但刚被"枪类"伤害打中
        //      → 同样给一次盲躲（同一次受击只处理一次，避免 5 秒内无限重启）。
        // ------------------------------------------------------------------
        if (TaczConfig.blindEvadeTicks() > 0) {
            Optional<Impact.Entry> impact = Impact.latest(companion);
            if (impact.isPresent() && impact.get().gun()
                    && BLIND_DONE.getOrDefault(companion.getUUID(), Long.MIN_VALUE)
                            < impact.get().atTick()) {
                this.pending = PendingThreat.blindThreat();
                BLOCKED.remove(companion.getUUID());
                return true;
            }
        }

        // ------------------------------------------------------------------
        // 2) 只被瞄准：能还击就同 tick 开火（任务②），否则只横移。
        //    detect() 里会把「被瞄」写成 PvpMemory 的通行证，供任务层一起放行。
        // ------------------------------------------------------------------
        PendingThreat found = detect(companion);
        if (found == null) {
            return deny(companion, "未检测到瞄准或枪伤");
        }
        boolean exempt = PursueExemption.blocksFlee(companion);
        boolean canShoot = mayReturnFireNow(companion, found.entity());
        if (lowHp && !exempt) {
            if (PvpSurvival.wouldRun(companion)) {
                return deny(companion, String.format(
                        "HP %.1f ≤ %.0f 且低血撤退本能可用，交给 PvpSurvival", companion.getHealth(),
                        TaczConfig.pvpRetreatHp()));
            }
            if (!canShoot) {
                // 撤退本能冷却中：不能站在原地，只横移不开火
                this.pending = new PendingThreat(found.entity(), false, true);
                BLOCKED.remove(companion.getUUID());
                return true;
            }
            NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 低血但仍可还击，保持火力（不降级为只躲）",
                    companion.getName().getString());
        }
        // 被瞄准：闪避优先，不让模型任务拦截（用户 2026-11-22 要求「同 Tick 触发、不被模型任务拦」）
        String modelTask = explicitTaskTool(companion);
        if ("tacz.move.strafe".equals(modelTask)) {
            return deny(companion, "模型正在执行 tacz.move.strafe（已经在横移闪避）");
        }
        if (modelTask != null) {
            NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 只被瞄准，抢先闪避（接管模型任务 {}）",
                    companion.getName().getString(), modelTask);
        }
        // 没枪 → 只能躲；有枪但没授权（权限/射程/视线不满足）→ 躲一段后交还。
        // 授权判定在 begin 里再做一次（同一 tick，状态更新鲜）。
        boolean hasGun = canShoot || TacticalGoal.usableGun(companion).isPresent();
        this.pending = new PendingThreat(found.entity(), false, !hasGun);
        BLOCKED.remove(companion.getUUID());
        return true;
    }

    /** 只查枪伤记忆（不扫瞄准），给「受枪伤 0 延迟」路径用。 */
    private static PendingThreat detectGunHurt(NumenPlayer companion) {
        long now = companion.level().getGameTime();
        GunHurt hurt = GUN_HURT.get(companion.getUUID());
        if (hurt == null) {
            return null;
        }
        if (now > hurt.until) {
            GUN_HURT.remove(companion.getUUID());
            return null;
        }
        Entity attacker = companion.level().getEntity(hurt.attackerId);
        if (attacker instanceof Player player && TacticalGoal.valid(companion, player)) {
            return new PendingThreat(player, true, false);
        }
        // 枪手实体读不到（跨维度/刚下线/弹丸没有 owner）：返回 null 由调用方进盲躲，不再干等。
        return null;
    }

    /**
     * 记录「canRun 为什么是 false」。
     *
     * <p>用户要求：反射被别的状态阻断时必须留日志。这里做节流：原因变化或每 40 tick
     * 打一条，既能看到是谁在抢方向盘，又不会每 tick 刷屏。
     */
    private static boolean deny(NumenPlayer companion, String reason) {
        UUID id = companion.getUUID();
        long now = companion.level().getGameTime();
        Blocked before = BLOCKED.get(id);
        if (before == null || !before.reason().equals(reason) || now - before.at() >= 40L) {
            BLOCKED.put(id, new Blocked(reason, now));
            String line = "[numen_tacz] 战斗反射未触发：" + companion.getName().getString()
                    + " 被阻止 —— " + reason + " ｜ " + diagnose(companion);
            if (gunHurtFresh(companion)) {
                // 挨了枪还不动：必须显眼，方便下一轮直接定位是哪道门拦的
                NumenTacz.LOG.warn(line);
            } else {
                NumenTacz.LOG.info(line);
            }
        }
        return false;
    }

    /** 一行完整诊断：为什么这次没触发（只在真正要打日志时才算，避免每 tick 扫射线）。 */
    private static String diagnose(NumenPlayer companion) {
        StringBuilder out = new StringBuilder(160);
        try {
            out.append("hp=").append(fmt(companion.getHealth()))
                    .append('/').append(fmt(companion.getMaxHealth()));
            GunHurt hurt = GUN_HURT.get(companion.getUUID());
            long now = companion.level().getGameTime();
            out.append(" 枪伤=").append(hurt == null || now > hurt.until ? "无"
                    : ("剩" + (hurt.until - now) + "t"));
            out.append(" 加速标记=").append(StrafeMotion.hasBoost(companion) ? "在" : "无");
            TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
            out.append(" 模型任务=").append(current == null ? "无"
                    : (current.getToolName() == null ? "?" : current.getToolName()));
            out.append(" 冷却=").append(cooldownLeft(companion)).append("t");
            for (Player player : companion.level().players()) {
                if (ignoreAsThreat(companion, player)) {
                    continue;
                }
                double distance = companion.distanceTo(player);
                if (distance > AIM_RANGE) {
                    continue;
                }
                out.append(" ｜ ").append(player.getName().getString())
                        .append(' ').append(fmt(distance)).append("格 ")
                        .append(aimingAt(companion, player) ? "瞄准中" : "未瞄准")
                        .append(" 授权=").append(authorizedByPolicy(companion, player) ? "是" : "否");
                break; // 只看最近的一个玩家，日志别太长
            }
        } catch (RuntimeException broken) {
            out.append(" 诊断失败=").append(broken.getClass().getSimpleName());
        }
        return out.toString();
    }

    private static String fmt(double value) {
        return String.format(java.util.Locale.ROOT, "%.1f", value);
    }

    @Override
    public TaskState tick(NumenPlayer companion) {
        if (!this.active) {
            if (this.pending == null || !begin(companion, this.pending)) {
                return TaskState.RUNNING;
            }
        }
        this.ticks++;
        this.totalTicks++;
        // P2：盲躲是"无目标"状态，必须排在 valid 检查之前（threat 为 null 会被误判成"威胁消失"）
        if (this.blindEvade) {
            return tickBlind(companion);
        }
        if (!TacticalGoal.valid(companion, this.threat)) {
            finish(companion, "威胁已消失");
            return TaskState.RUNNING;
        }
        // LKP：只要这一刻真的能看见，就刷新最后已知位置（躲进掩体后仍可追）
        try {
            if (companion.hasLineOfSight(this.threat)) {
                LastKnown.see(companion, this.threat, true);
            }
        } catch (RuntimeException ignored) {
            // 记忆失败不影响动作
        }
        if (this.totalTicks > REFLEX_MAX_TICKS) {
            finish(companion, "本轮反射 " + (REFLEX_MAX_TICKS / 20) + " 秒上限，交还方向盘",
                    HANDOVER_COOLDOWN_TICKS);
            return TaskState.RUNNING;
        }
        refreshAuthorization(companion);
        this.aimedNow = this.threat instanceof Player player && aimingAt(companion, player);

        // 1.5) P1：贴身雷达的释放判定（滞回 10→12 格 / 视线断 / HP 掉到门槛以下）。
        if (this.pointBlank) {
            Player target = this.threat instanceof Player player ? player : null;
            if (target == null || !PointBlank.stillEngaged(companion, target)) {
                finish(companion, "贴身雷达释放（"
                        + (target == null ? "目标不是玩家" : "离开 "
                                + String.format(java.util.Locale.ROOT, "%.1f",
                                        companion.distanceTo(target))
                                + " 格 / 视线断 / HP≤"
                                + String.format(java.util.Locale.ROOT, "%.0f",
                                        TaczConfig.pointBlankMinHp()))
                        + "）");
                return TaskState.RUNNING;
            }
        }

        // 1) 横移（DODGE 段）：和开火并行，不再互斥
        if (this.dodging) {
            StrafeMotion.tick(companion, this.strafeLeft, this.threat, true, this.ticks);
            // 射界被挡：换一侧找射界，别对着墙扣扳机
            if (this.shot != null && this.shot.blockedTicks() > 0 && this.ticks % 4 == 0) {
                flipStrafe(companion);
            }
        }
        // 2) 开火状态机：每 tick 推进（抬枪/等冷却/开火/换弹都在里面）
        if (this.shot != null) {
            tickShot(companion);
            if (!this.active) {
                return TaskState.RUNNING;
            }
        }
        // 2.5) 任务②：持续射击中仍被对方举镜瞄着，且距离在移动阈值外 → 插一段横移。
        //      开火状态机不中断（同一 tick 继续推进），这就是“边躲边打”。
        if (this.shot != null && this.sustain && !this.dodging && shouldScoot(companion)) {
            this.shot.mobileFire(); // 站定过的连发要切回移动射击，否则每发都会被 braceForShot 刹停
            startDodge(companion, "被持续瞄准，边打边移", true);
        }
        // 3) 横移段结束：决定「继续打 / 继续移 / 站定打 / 只躲」
        if (this.dodging && this.ticks >= this.dodgeLength) {
            this.dodging = false;
            if (this.shot == null) {
                if (this.dodgeOnly) {
                    // 低血保命：没有撤退本能可用时，只要威胁还在就继续换边横移，
                    // 不能出现「反射让位 + PvpSurvival 冷却」两边都不动的罚站窗口。
                    if (stillThreatened(companion, this.threat)) {
                        startDodge(companion, "低血只横移（撤退本能不可用）");
                        return TaskState.RUNNING;
                    }
                    finish(companion, "威胁脱离（低血只横移）");
                } else if (canReturnFire(companion)) {
                    openFire(companion);
                    tickShot(companion);
                    if (!this.active) {
                        return TaskState.RUNNING;
                    }
                    if (!this.dodging) {
                        // 再给一小段横移，把前 1~2 发打成「移动点射」
                        startDodge(companion, "边打边横移");
                    }
                } else {
                    releaseStrafe(companion);
                    if (!this.authorized && this.chunks + 1 < MAX_STRAFE_CHUNKS
                            && stillAimedAt(companion, this.threat)) {
                        startDodge(companion, "仍被瞄，反向继续横移");
                        return TaskState.RUNNING;
                    }
                    finish(companion, this.authorized ? "还击条件不满足（权限/枪械）" : "只横移（未授权开火）");
                }
            } else if (shouldScoot(companion)) {
                // 仍被瞄：不要站定，换边继续移动射击（不重置开火状态机）
                this.shot.mobileFire();
                startDodge(companion, "仍被瞄，换边继续移动射击", true);
            } else {
                // 不再被瞄或已进入近距离：站定连发（P0-2 的精度设计）
                this.shot.digIn();
                releaseStrafe(companion);
                logThrottled(companion, "不再被瞄/已进入 " + Math.round(TaczConfig.reflexScootRange())
                        + " 格内，站定连发");
            }
        }
        return TaskState.RUNNING;
    }

    /**
     * 任务②：现在该不该“边打边移”。
     *
     * <p>三个条件同时成立才移动：开了 {@code reflex_scoot}、本轮是持续射击、对方正在举镜瞄她，
     * 且距离 ≥ {@code reflex_scoot_range}。近距离站定连发精度更高，也没必要躲。
     */
    private boolean shouldScoot(NumenPlayer companion) {
        return TaczConfig.reflexScoot()
                && this.sustain
                && !this.dodgeOnly
                && this.aimedNow
                && TacticalGoal.valid(companion, this.threat)
                && companion.distanceTo(this.threat) >= TaczConfig.reflexScootRange();
    }

    /** 移动射击的日志节流（40 tick 一条），避免每段横移刷屏。 */
    private void logThrottled(NumenPlayer companion, String message) {
        long now = companion.level().getGameTime();
        if (now - this.scootLogAt < 40L) {
            return;
        }
        this.scootLogAt = now;
        NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} {}",
                companion.getName().getString(), message);
    }

    /** 低血只躲时：威胁还在就继续躲（枪伤记忆或仍在被瞄）。 */
    private static boolean stillThreatened(NumenPlayer companion, LivingEntity threat) {
        return TacticalGoal.valid(companion, threat)
                && (gunHurtFresh(companion) || stillAimedAt(companion, threat));
    }

    // ------------------------------------------------------------------ 开火

    /** 建一个开火段（P0-2：授权时 maxShots=0 = 打空/打死为止）。 */
    private void openFire(NumenPlayer companion) {
        boolean sustainWanted = this.authorized && TaczConfig.pvpSustainFire();
        int shortBurst = TaczConfig.reflexShortBurst();
        int shots = sustainWanted ? 0 : shortBurst;
        int maxTicks = sustainWanted
                ? Math.max(40, TaczConfig.pvpSustainMaxTicks())
                : Math.max(40, 20 + shortBurst * 20);
        this.sustain = sustainWanted;
        this.mobile = true;
        this.mobileShots = shortBurst;
        this.ticks = 0;
        GunShot volley = GunShot.volley(companion, this.threat, shots, maxTicks, false);
        if (sustainWanted) {
            volley.withSustain(SUSTAIN_MAX_RELOADS, (float) TaczConfig.pvpReloadBelow());
        }
        this.shot = volley;
        ACTIVE.put(companion.getUUID(), "开火中");
        NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 开始还击（{}，第 {} tick）—— 边横移边打{}",
                companion.getName().getString(),
                sustainWanted ? "持续射击：打空/打死/超时才停" : "短点射 " + shortBurst + " 发",
                this.totalTicks,
                this.mobile ? "，前 " + shortBurst + " 发移动点射" : "");
    }

    /** 推进开火状态机；移动点射打满（或横移段结束）就站定长连发。 */
    private void tickShot(NumenPlayer companion) {
        if (this.shot == null) {
            return;
        }
        boolean mobileDone = this.shot.shotsFired() >= this.mobileShots;
        if (this.mobile && (!this.dodging || mobileDone)) {
            this.mobile = false;
            if (shouldScoot(companion)) {
                // 任务②：对方还在举镜瞄着，且距离够远 → 不站定，保持移动射击。
                // 外层 tick() 会在这一段横移结束后继续补下一段。
                logThrottled(companion, "移动点射打满，但对方仍在瞄准，保持移动射击");
            } else {
                this.shot.digIn();
                if (this.dodging) {
                    this.dodging = false;
                    releaseStrafe(companion);
                }
                NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 已打出 {} 发移动点射，站定继续连发",
                        companion.getName().getString(), this.shot.shotsFired());
            }
        }
        GunShot.Result result = this.shot.tick();
        ACTIVE.put(companion.getUUID(), "交战中（已开火 " + this.shot.shotsFired() + " 发）");
        if (!result.finished()) {
            // 换弹 / 射界被挡时别站着挨打：继续小段横移（开火状态机不受影响）
            if (!this.dodging && (this.shot.reloading() || this.shot.blockedTicks() > 0)) {
                startDodge(companion, this.shot.reloading() ? "换弹中，横移躲枪线" : "射界被挡，横移找射界");
            }
            return;
        }
        String why = result.message();
        if (!continueAfterVolley(companion)) {
            // 保留 this.shot，finish 里会把「开火 N 发」一起写进日志
            finish(companion, why);
            return;
        }
        this.shot = null;
        startDodge(companion, "本轮打完（" + why + "）");
    }

    /** 一轮开火结束后：还在被瞄/还在挨枪、且有枪有权限，就再来一轮。 */
    private boolean continueAfterVolley(NumenPlayer companion) {
        // P1：贴身雷达期间，只要目标还在释放半径内且视线通，就继续打（对方不瞄也要打）
        if (this.pointBlank) {
            return this.threat instanceof Player target
                    && PointBlank.stillEngaged(companion, target);
        }
        if (!this.authorized || !TacticalGoal.valid(companion, this.threat)) {
            return false;
        }
        if (companion.distanceTo(this.threat) > TaczConfig.pvpRange()) {
            return false;
        }
        if (this.gunHurt && !gunHurtFresh(companion)) {
            this.gunHurt = false;
        }
        if (!this.gunHurt && !stillAimedAt(companion, this.threat)) {
            // P2：受击记忆还在（5 秒）且对方重新露头 → 继续下一轮，不再"打完一梭就站桩"
            if (!impactStillFresh(companion)) {
                return false;
            }
        }
        return canReturnFire(companion);
    }

    /** P2：最近 5 秒内被打过（不管射手能不能解析）。 */
    private static boolean impactStillFresh(NumenPlayer companion) {
        try {
            return Impact.latest(companion).isPresent();
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 横移

    /** 开一段横移（左右交替，2~4 tick；关掉交织时退回 10 tick 的旧节奏）。 */
    private void startDodge(NumenPlayer companion, String why) {
        startDodge(companion, why, false);
    }

    /**
     * 开一段横移。
     *
     * @param quiet true = 持续交战时每 2~4 tick 就会重开一段，日志按 40 tick 节流，
     *              避免「边打边移」把 latest.log 刷爆
     */
    private void startDodge(NumenPlayer companion, String why, boolean quiet) {
        this.dodging = true;
        this.ticks = 0;
        this.chunks++;
        this.strafeLeft = !this.strafeLeft;
        STRAFE_LEFT.put(companion.getUUID(), this.strafeLeft);
        this.dodgeLength = dodgeTicksFor(companion, false);
        try {
            StrafeMotion.begin(companion, this.strafeLeft, this.threat, true);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 战斗反射按键失败：{}", broken.toString());
            finish(companion, "按键失败");
            return;
        }
        ACTIVE.put(companion.getUUID(), "横移中");
        String line = "向" + (this.strafeLeft ? "左" : "右") + "横移 " + this.dodgeLength
                + " tick（" + why + "），开火状态机不中断";
        if (quiet) {
            logThrottled(companion, line);
        } else {
            NumenTacz.LOG.info("[numen_tacz] 战斗反射：{}（{}），向{}横移 {} tick",
                    companion.getName().getString(), why,
                    this.strafeLeft ? "左" : "右", this.dodgeLength);
        }
    }

    private void flipStrafe(NumenPlayer companion) {
        this.strafeLeft = !this.strafeLeft;
        STRAFE_LEFT.put(companion.getUUID(), this.strafeLeft);
        try {
            StrafeMotion.begin(companion, this.strafeLeft, this.threat, true);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.info("[numen_tacz] 战斗反射换边失败（继续原方向）：{}", broken.toString());
        }
    }

    // ------------------------------------------------------------------ 生命周期

    private boolean begin(NumenPlayer companion, PendingThreat found) {
        this.pending = null;
        this.active = true;
        BLOCKED.remove(companion.getUUID());
        this.pointBlank = found.pointBlank();
        this.blindEvade = found.blindState();
        // P2：盲躲是"无目标"状态，独立起步（不建开火状态机，先活下来再索敌）
        if (this.blindEvade) {
            return beginBlind(companion);
        }
        this.threat = found.entity();
        this.gunHurt = found.gunHurt();
        this.dodgeOnly = found.dodgeOnly();
        if (this.gunHurt) {
            // 这次受击已经由正常反射处理，别让 1.6 的盲躲兜底再吃一遍
            BLIND_DONE.put(companion.getUUID(),
                    Impact.latest(companion).map(Impact.Entry::atTick).orElse(now(companion)));
        }
        // 任务②：授权终检（授权来源 + 权限 + 有枪 + 射程 + 视线 + 弹道可达）。
        // P1：贴身雷达是第 4 个授权来源 —— 不经过 AimProbe，只要 10 格内 + 视线通 + 有枪 + 权限即可。
        this.authorized = !this.dodgeOnly
                && (this.pointBlank || mayReturnFireNow(companion, found.entity()));
        this.aimedNow = found.entity() instanceof Player player && aimingAt(companion, player);
        this.ticks = 0;
        this.totalTicks = 0;
        this.chunks = 0;
        this.scootLogAt = 0L;
        this.shot = null;
        this.sustain = false;
        this.mobile = true;
        this.dodging = true;
        this.strafeLeft = !STRAFE_LEFT.getOrDefault(companion.getUUID(), true);
        STRAFE_LEFT.put(companion.getUUID(), this.strafeLeft);
        this.dodgeLength = dodgeTicksFor(companion, true);
        try {
            // 加速 + 跳跃横移：StrafeMotion 会临时加 MOVEMENT_SPEED，结束/被抢占时移除
            StrafeMotion.begin(companion, this.strafeLeft, this.threat, true);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 战斗反射按键失败：{}", broken.toString());
            finish(companion, "按键失败");
            return false;
        }
        ACTIVE.put(companion.getUUID(), this.dodgeOnly ? "横移中（只躲）" : "横移中");
        String reason = this.gunHurt ? "受枪伤" : (this.pointBlank ? "贴身雷达" : "被举镜瞄准");
        NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} {} → {} {} 格，向{}跳跃横移 {} tick{}{}",
                companion.getName().getString(), reason, this.threat.getName().getString(),
                String.format(java.util.Locale.ROOT, "%.1f", companion.distanceTo(this.threat)),
                this.strafeLeft ? "左" : "右", this.dodgeLength,
                this.dodgeOnly ? "；低血且撤退本能不可用，只横移不开火"
                        : (this.authorized
                                ? "；已授权（" + (this.pointBlank ? "贴身雷达（≤"
                                        + String.format(java.util.Locale.ROOT, "%.0f",
                                                TaczConfig.pointBlankRange())
                                        + " 格，无需瞄准）" : authorizationReason(companion, this.threat))
                                        + "），同一 tick 起开火（第 2~3 tick 首发）"
                                : "；未授权，只躲"),
                latencyText(companion, this.gunHurt));
        // P0-1：授权了就不要等横移段结束 —— 开火状态机（抬枪）和横移同一 tick 起步。
        // 2026-11-22（任务②）：如果可用枪还在背包（她可能正在种地/拿锄头），必须现在切到主手，
        // 否则 GunShot 会白等 5 tick 的“等切枪宽限”，第一轮还击直接哑火。
        if (this.authorized && !this.dodgeOnly) {
            readyGun(companion);
            openFire(companion);
        }
        notifyModel(companion, reason);
        return true;
    }

    // ------------------------------------------------------------------ P2：盲躲

    /** 当前 gameTime（身体可能已经没了，读不到就 0）。 */
    private static long now(NumenPlayer companion) {
        try {
            return companion.level().getGameTime();
        } catch (RuntimeException broken) {
            return 0L;
        }
    }

    /**
     * 盲躲起步：**没有目标**也要立刻动起来。
     *
     * <p>触发条件见 {@link #canRun}：有枪伤记忆但射手解析不出来。
     * 与正常反射的区别只有三点：不建开火状态机、每 tick 强制转向/扫视、每 tick 索敌，
     * 一旦锁定就把自己转成正常反射（同一 tick 开火）。
     */
    private boolean beginBlind(NumenPlayer companion) {
        this.threat = null;
        this.gunHurt = true;
        this.authorized = false;
        this.dodgeOnly = false;
        this.aimedNow = false;
        this.ticks = 0;
        this.totalTicks = 0;
        this.chunks = 0;
        this.scootLogAt = 0L;
        this.shot = null;
        this.sustain = false;
        this.mobile = true;
        this.dodging = true;
        // 不知道子弹从哪来时，"往左还是往右"本来就是赌：随机起步，之后每段交替
        boolean randomLeft;
        try {
            randomLeft = companion.level().random.nextBoolean();
        } catch (RuntimeException broken) {
            randomLeft = !STRAFE_LEFT.getOrDefault(companion.getUUID(), true);
        }
        this.strafeLeft = randomLeft;
        STRAFE_LEFT.put(companion.getUUID(), this.strafeLeft);
        this.dodgeLength = dodgeTicksFor(companion, true);
        this.blindUntil = now(companion) + Math.max(1, TaczConfig.blindEvadeTicks());
        this.blindStep = 0;
        this.blindSweepAt = 0L;
        this.blindExtensions = 0;
        BLIND.put(companion.getUUID(), new BlindInfo(this.blindUntil, 0));
        BLIND_DONE.put(companion.getUUID(),
                Impact.latest(companion).map(Impact.Entry::atTick).orElse(now(companion)));
        try {
            // 没有 face 目标：先按当前朝向横移，转向由 tickBlind 负责
            StrafeMotion.begin(companion, this.strafeLeft, null, true);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 盲躲按键失败：{}", broken.toString());
            finish(companion, "盲躲按键失败");
            return false;
        }
        ACTIVE.put(companion.getUUID(), "盲躲中");
        NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 受击但射手未知 → 盲躲 {} tick，"
                        + "先转身+横移再索敌（{}）",
                companion.getName().getString(), TaczConfig.blindEvadeTicks(),
                Impact.describe(companion));
        return true;
    }

    /**
     * 盲躲每 tick：转向（弹道来向 → LKP → 扫视）→ 横移 → 最大半径索敌。
     *
     * @return 永远是 RUNNING：要么继续躲，要么原地转成正常反射（开火），要么 finish
     */
    private TaskState tickBlind(NumenPlayer companion) {
        long now = now(companion);
        if (now >= this.blindUntil) {
            // 还在挨枪（60t 枪伤记忆仍新鲜）→ 延长盲躲，别在弹雨里站住
            if (gunHurtFresh(companion) && this.blindExtensions < 2) {
                this.blindExtensions++;
                this.blindUntil = now + Math.max(1, TaczConfig.blindEvadeTicks());
                BLIND.put(companion.getUUID(), new BlindInfo(this.blindUntil, this.blindStep));
                NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 盲躲延长（第 {} 次，仍在校射中）",
                        companion.getName().getString(), this.blindExtensions);
            } else {
                finish(companion, "盲躲结束，未锁定射手（已横移 "
                        + this.totalTicks + "t，未还击）");
                return TaskState.RUNNING;
            }
        }
        if (this.totalTicks > REFLEX_MAX_TICKS) {
            finish(companion, "盲躲超时，交还方向盘", HANDOVER_COOLDOWN_TICKS);
            return TaskState.RUNNING;
        }
        // 1) 转向：有来向就死盯来向；没有就每 3 tick 扫一个 120° 扇区
        Impact.Entry entry = Impact.latest(companion).orElse(null);
        Vec3 point = Impact.facePoint(companion, entry);
        if (point != null) {
            try {
                InputDriver.face(companion, point);
            } catch (RuntimeException | LinkageError ignored) {
                // 转向失败不影响横移
            }
        } else if (now - this.blindSweepAt >= 3L) {
            this.blindSweepAt = now;
            this.blindStep++;
            BLIND.put(companion.getUUID(), new BlindInfo(this.blindUntil, this.blindStep));
            try {
                float yaw = companion.getYRot() + (float) Impact.sweepYaw(this.blindStep);
                companion.setYRot(yaw);
                companion.setYHeadRot(yaw);
                companion.setYBodyRot(yaw);
            } catch (RuntimeException | LinkageError ignored) {
                // 扫视失败就保持当前朝向
            }
        }
        // 2) 横移：每 2~4 tick 换一边（复用现有 StrafeMotion 的加速+跳跃）
        if (this.dodging) {
            StrafeMotion.tick(companion, this.strafeLeft, null, true, this.ticks);
            if (this.ticks >= this.dodgeLength) {
                this.dodging = false;
            }
        }
        if (!this.dodging) {
            startDodge(companion, "盲躲（受击方向未知）", true);
        }
        // 3) 索敌：retaliate 只认射手/弹道来向附近，always/anything 才用最大半径
        boolean restricted = !TaczConfig.pvpEngage().huntsAll();
        Player found = Impact.findAggressor(companion, entry, restricted);
        if (found == null) {
            return TaskState.RUNNING;
        }
        this.blindEvade = false;
        this.threat = found;
        this.gunHurt = true;
        this.aimedNow = false;
        this.ticks = 0;
        BLIND.remove(companion.getUUID());
        this.authorized = physicallyCanFire(companion, found);
        ACTIVE.put(companion.getUUID(), "交战中（盲躲转正）");
        NumenTacz.LOG.info("[numen_tacz] 盲躲锁定射手：{} → {}（{} 格，{}）{}",
                companion.getName().getString(), found.getName().getString(),
                String.format(java.util.Locale.ROOT, "%.1f", companion.distanceTo(found)),
                restricted ? "retaliate 受限模式" : "always/anything 全半径",
                this.authorized ? "，同一 tick 开火" : "，暂时不能开火（权限/枪/视线/弹道），继续横移");
        if (this.authorized) {
            readyGun(companion);
            openFire(companion);
        } else {
            startDodge(companion, "已锁定但暂不能开火，保持横移", false);
        }
        return TaskState.RUNNING;
    }

    /** 受枪伤 → 反射启动 的 tick 延迟（用户要求可验证是否 0 延迟）。 */
    private static String latencyText(NumenPlayer companion, boolean gunHurt) {        if (!gunHurt) {
            return "";
        }
        Long hurtAt = LAST_HURT_TICK.remove(companion.getUUID());
        if (hurtAt == null) {
            return "";
        }
        long now = companion.level().getGameTime();
        return "；受枪伤→启动 " + Math.max(0L, now - hurtAt) + " tick";
    }

    /** 横移/开火途中补授权：又吃到枪伤、越过枪械线，或对方开始举镜瞄她。 */
    private void refreshAuthorization(NumenPlayer companion) {
        if (this.dodgeOnly) {
            return; // 低血保命段永不补授权（除非追击豁免已经把它解除）
        }
        if (this.pointBlank) {
            // P1：贴身雷达的授权不依赖 AimProbe / 枪伤，begin 时已经给过；
            // 这里保持，避免每 tick 用 authorizedFor 再算一次把它算丢。
            this.authorized = true;
            return;
        }
        if (gunHurtFresh(companion)) {
            if (!this.gunHurt) {
                this.gunHurt = true;
                this.authorized = true;
                NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 途中又吃枪伤 → 立刻授权还击",
                        companion.getName().getString());
            }
        }
        if (!this.authorized && mayReturnFireNow(companion, this.threat)) {
            this.authorized = true;
            NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 授权还击（{}）",
                    companion.getName().getString(), authorizationReason(companion, this.threat));
        }
    }

    private static boolean authorizedByPolicy(NumenPlayer companion, LivingEntity threat) {
        if (!(threat instanceof Player player)) {
            return false;
        }
        try {
            return PvpMemory.forceGuns(companion, player) || CombatSession.isGunfight(companion, player);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * 「可以对他开火」的跨层判定（任务②）。
     *
     * <p>三条授权来源：受枪伤 / 愤怒或会话 / **被举镜瞄准**（{@link PvpMemory#aimedAtMe}，
     * 由 {@link #detect} 写入）。第三条是这次新增的，但**没有改愤怒值阈值**。
     */
    private static boolean authorizedFor(NumenPlayer companion, Player player) {
        if (gunHurtFresh(companion)) {
            return true;
        }
        if (authorizedByPolicy(companion, player)) {
            return true;
        }
        return TaczConfig.returnFireOnAim() && PvpMemory.aimedAtMe(companion, player);
    }

    /**
     * 现在能不能对他还击（任务②的唯一终检）。
     *
     * <p>六道门：授权 → 权限 → 有可用枪 → 距离 ≤ {@code pvp_range} → 视线无遮挡 →
     * 弹道物理可达。全部满足时 {@link #begin} 会在**横移的同一 tick** 启动开火状态机。
     */
    private static boolean mayReturnFireNow(NumenPlayer companion, LivingEntity threat) {
        if (!(threat instanceof Player player)) {
            return false;
        }
        if (!TacticalGoal.valid(companion, threat)) {
            return false;
        }
        if (!authorizedFor(companion, player)) {
            return false;
        }
        return physicallyCanFire(companion, threat);
    }

    /**
     * 「身体上打得到吗」：距离 / 视线 / 枪 / 弹道 / 权限。
     *
     * <p>授权来源由调用方决定：正常路径是 {@link #authorizedFor}（枪伤/愤怒/会话/被瞄），
     * P1/P2 的新路径是「贴身雷达」或「刚被打过」。两者共用这一段，避免各写一份射界判定。
     */
    private static boolean physicallyCanFire(NumenPlayer companion, LivingEntity threat) {
        if (!TacticalGoal.valid(companion, threat)) {
            return false;
        }
        if (companion.distanceTo(threat) > TaczConfig.pvpRange()) {
            return false;
        }
        try {
            if (!companion.hasLineOfSight(threat)) {
                return false;
            }
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
        Optional<GunHandle> gun = TacticalGoal.usableGun(companion);
        if (gun.isEmpty()) {
            return false;
        }
        try {
            if (!Ballistics.reachable(companion.getEyePosition(), GunAim.aimPoint(threat), gun.get().data())) {
                return false;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 弹道数据读不到时不要卡死还击：按“射程内”处理，由 GunShot 的射界检查兜底
        }
        if (!(threat instanceof Player player)) {
            return false;
        }
        try {
            return Permission.judge(companion, Action.attack(player)).allowed();
        } catch (RuntimeException broken) {
            return false;
        }
    }

    /** 一句人能读懂的授权理由（进日志）。 */
    private static String authorizationReason(NumenPlayer companion, LivingEntity threat) {
        if (!(threat instanceof Player player)) {
            return "目标不是玩家";
        }
        if (gunHurtFresh(companion)) {
            return "受枪伤";
        }
        if (CombatSession.isGunfight(companion, player)) {
            return "持续交战会话";
        }
        if (PvpMemory.forceGuns(companion, player)) {
            return "愤怒/枪械威胁";
        }
        if (PvpMemory.aimedAtMe(companion, player)) {
            return "被举镜瞄准且在射程内";
        }
        return "已授权";
    }

    private static boolean gunHurtFresh(NumenPlayer companion) {
        GunHurt hurt = GUN_HURT.get(companion.getUUID());
        return hurt != null && companion.level().getGameTime() <= hurt.until;
    }

    private void notifyModel(NumenPlayer companion, String reason) {
        // Q2（2026-11-29）：旁白默认关闭。它不是叫醒源（reflex 事件本身 urgent=false），
        // 但会占队列、把 ripeness 的「攒够 N 条」提前触发，等于间接多开一轮 LLM。
        if (!TaczConfig.reflexNarrate()) {
            return;
        }
        try {
            String hand = this.dodgeOnly
                    ? "血量太低、撤退本能又接不上，底层只横移保命，不开火"
                    : (this.authorized ? "授权持续火力，打到空/死为止" : "暂未授权，只躲");
            NumenEvents.reflex(companion, this,
                    "你" + reason + "，" + this.threat.getName().getString()
                            + " 在 " + Math.round(companion.distanceTo(this.threat))
                            + " 格；底层已经一边横移一边还击（" + hand + "）。"
                            + "你可以用 tacz.gun.fire_at / tacz.move.strafe / tacz.move.retreat 接手。");
        } catch (RuntimeException ignored) {
            // 事件发不出去不影响动作
        }
    }

    /** 还击前的终检：已授权 + 权限 + 有可用枪（切到主手）+ 射程/弹道可达。 */
    private boolean canReturnFire(NumenPlayer companion) {
        if (!(this.threat instanceof Player player)) {
            return false;
        }
        if (!TacticalGoal.valid(companion, this.threat)) {
            return false;
        }
        // 仅“被瞄准”也能还击（任务②）：授权来源见 authorizedFor；权限/射程在下面逐项验。
        if (!this.authorized) {
            this.authorized = mayReturnFireNow(companion, this.threat);
        }
        if (!this.authorized) {
            return false;
        }
        double distance = companion.distanceTo(this.threat);
        if (distance > TaczConfig.pvpRange()) {
            logThrottled(companion, "目标 " + String.format(java.util.Locale.ROOT, "%.1f", distance)
                    + " 格超出 pvp_range " + Math.round(TaczConfig.pvpRange()) + "，只躲不还手");
            return false;
        }
        try {
            if (!companion.hasLineOfSight(this.threat)) {
                logThrottled(companion, "视线被挡，只躲不还手");
                return false;
            }
        } catch (RuntimeException | LinkageError broken) {
            return false;
        }
        boolean allowed;
        try {
            allowed = Permission.judge(companion, Action.attack(player)).allowed();
        } catch (RuntimeException broken) {
            allowed = false;
        }
        if (!allowed) {
            NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 对 {} 没有攻击权限，只躲不还手",
                    companion.getName().getString(), player.getName().getString());
            return false;
        }
        Optional<GunHandle> gun = TacticalGoal.usableGun(companion);
        if (gun.isEmpty()) {
            NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 没有可用枪，只躲不还手",
                    companion.getName().getString());
            return false;
        }
        try {
            if (!Ballistics.reachable(companion.getEyePosition(), GunAim.aimPoint(this.threat), gun.get().data())) {
                logThrottled(companion, "弹道够不到 " + String.format(java.util.Locale.ROOT, "%.1f", distance)
                        + " 格（" + gun.get().data().gunId() + "），只躲不还手");
                return false;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 读不到弹道数据时按可达处理
        }
        return readyGun(companion);
    }

    /**
     * 把「当前该用的那把枪」切到主手（模型选过枪就切它）。
     *
     * @return true = 主手已经是可用枪，或者切枪包已发出（TACZ 下一 tick 生效）
     */
    private static boolean readyGun(NumenPlayer companion) {
        Optional<GunHandle> gun = TacticalGoal.usableGun(companion);
        if (gun.isEmpty()) {
            return false;
        }
        try {
            if (companion.getInventory().selected != gun.get().slot()) {
                Hotbar.hold(companion, gun.get().slot());
            }
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 战斗反射切枪失败：{}", broken.toString());
            return false;
        }
        return true;
    }

    private void finish(NumenPlayer companion, String why) {
        finish(companion, why, COOLDOWN_TICKS);
    }

    private void finish(NumenPlayer companion, String why, int cooldownTicks) {
        releaseStrafe(companion);
        String stats = "";
        if (this.shot != null) {
            stats = "，本轮 " + this.shot.summary();
            this.shot.abort();
            this.shot = null;
        }
        boolean wasActive = this.active;
        boolean wasPointBlank = this.pointBlank;
        boolean wasBlind = this.blindEvade;
        this.active = false;
        this.dodging = false;
        this.sustain = false;
        this.mobile = false;
        this.dodgeOnly = false;
        this.aimedNow = false;
        this.scootLogAt = 0L;
        this.pointBlank = false;
        this.blindEvade = false;
        this.blindStep = 0;
        this.blindSweepAt = 0L;
        BLIND.remove(companion.getUUID());
        ACTIVE.remove(companion.getUUID());
        this.threat = null;
        this.ticks = 0;
        this.totalTicks = 0;
        // P1：一轮贴身交战结束 → 进入重触发冷却，避免在边界上来回抢方向盘
        if (wasPointBlank) {
            PointBlank.noteEngagementOver(companion);
        }
        if (wasActive) {
            COOLDOWN_UNTIL.put(companion.getUUID(),
                    companion.level().getGameTime() + Math.max(0, cooldownTicks));
            NumenTacz.LOG.info("[numen_tacz] 战斗反射结束：{}（{}{}），方向盘交还，{} tick 内不再抢",
                    companion.getName().getString(),
                    (wasPointBlank ? "[贴身雷达] " : wasBlind ? "[盲躲] " : "") + why,
                    stats, Math.max(0, cooldownTicks));
        }
    }

    private void releaseStrafe(NumenPlayer companion) {
        StrafeMotion.stop(companion);
    }

    /**
     * 模型显式在做「躲/撤」时让位；其它前台任务不再阻止生存反射。
     *
     * <p>2026-11-21 修正：旧版只看 {@link StrafeMotion#isActive}，一旦加速标记残留，
     * 反射会被永久挡住（实测 /taczt reflex 里能看到“模型正在执行 tacz.move.strafe”）。
     * 现在必须**真的有一个 strafe 任务**才算模型横移；只看到残留标记就直接清掉。
     *
     * <p>22:50:57 实测：她一边被枪打，一边还在跑模型派发的 {@code numen.move.to}（去种麦子），
     * 如果任何前台任务都让位，反射永远不会触发。现在只让位给：
     * {@code tacz.move.strafe / tacz.move.retreat / numen.move.flee}。
     */
    private static String modelSuppressReason(NumenPlayer companion) {
        String tool = explicitTaskTool(companion);
        if (StrafeMotion.isActive(companion)) {
            // 有加速标记：只有「真的在 strafe 任务里」才算模型接管；否则清掉残留并继续
            if ("tacz.move.strafe".equals(tool)) {
                return "模型正在执行 tacz.move.strafe";
            }
            StrafeMotion.stop(companion);
            NumenTacz.LOG.info("[numen_tacz] 战斗反射：{} 身上有残留横移加速但无 strafe 任务，已清理",
                    companion.getName().getString());
        }
        return tool == null ? null : "模型显式任务 " + tool + " 接手";
    }

    /** 模型显式下达的“躲/撤”任务（不含普通 move/work）。 */
    private static String explicitTaskTool(NumenPlayer companion) {
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        if (current == null) {
            return null;
        }
        String tool = current.getToolName();
        if (tool == null) {
            return null;
        }
        return tool.equals("tacz.move.strafe")
                || tool.equals("tacz.move.retreat")
                || tool.equals("numen.move.flee") ? tool : null;
    }

    private static long cooldownLeft(NumenPlayer companion) {
        UUID id = companion.getUUID();
        Long until = COOLDOWN_UNTIL.get(id);
        if (until == null) {
            return 0L;
        }
        long left = until - companion.level().getGameTime();
        if (left <= 0L) {
            COOLDOWN_UNTIL.remove(id);
            return 0L;
        }
        return left;
    }

    /** 第一段固定 2 tick（保证第一枪 ≤3 tick）；之后在配置值附近 2~4 随机。 */
    private static int dodgeTicksFor(NumenPlayer companion, boolean first) {
        if (!TaczConfig.reflexInterleaveFire()) {
            return FALLBACK_STRAFE_TICKS;
        }
        if (first) {
            return 2;
        }
        int base = TaczConfig.reflexDodgeTicks();
        int spread = companion.level().random.nextInt(3) - 1; // -1 / 0 / +1
        return Math.max(2, Math.min(4, base + spread));
    }

    /** 先看枪伤记忆，再看 32 格内有没有玩家在瞄她。 */
    private static PendingThreat detect(NumenPlayer companion) {
        long now = companion.level().getGameTime();
        GunHurt hurt = GUN_HURT.get(companion.getUUID());
        if (hurt != null) {
            if (now > hurt.until) {
                GUN_HURT.remove(companion.getUUID());
            } else {
                Entity attacker = companion.level().getEntity(hurt.attackerId);
                if (attacker instanceof Player player && TacticalGoal.valid(companion, player)) {
                    return new PendingThreat(player, true, false);
                }
                GUN_HURT.remove(companion.getUUID());
            }
        }
        for (Player player : companion.level().players()) {
            if (ignoreAsThreat(companion, player)) {
                continue;
            }
            if (companion.distanceTo(player) > AIM_RANGE) {
                continue;
            }
            if (aimingAt(companion, player)) {
                // 正在瞄她的人，位置一定是已知的（LKP 的另一条写入路径）
                LastKnown.see(companion, player, true);
                // 任务②：写「被瞄通行证」。GunCombat 的愤怒降级与下一次反射授权都读它，
                // 保证「反射开火」与「任务层收枪」不会各写各的。
                PvpMemory.noteAimedAt(companion, player);
                return new PendingThreat(player, false, false);
            }
        }
        return null;
    }

    /** 同一个/新的玩家是否还在瞄她（决定要不要再来一轮横移/开火）。 */
    private static boolean stillAimedAt(NumenPlayer her, LivingEntity threat) {
        if (threat instanceof Player player && aimingAt(her, player)) {
            return true;
        }
        return detect(her) != null;
    }

    private static boolean aimingAt(NumenPlayer her, Player player) {
        return AimProbe.aimedAt(player, her);
    }

    /**
     * Q1（2026-11-29）：「这个玩家/同伴值不值得当威胁看」的唯一过滤点。
     *
     * <p>抽出来的原因：{@code detect()}、{@code diagnose()}、{@code debug()} 原来各写了一遍
     * {@code instanceof NumenPlayer → continue}。现在统一走这里，同伴互打是否生效只由
     * {@link CompanionTargets} 决定；默认关闭时三处行为与今天逐字节一致。
     */
    private static boolean ignoreAsThreat(NumenPlayer companion, Player player) {
        if (player == null || player == companion) {
            return true;
        }
        if (player.isCreative() || player.isSpectator() || player.isDeadOrDying()) {
            return true;
        }
        return player instanceof NumenPlayer other && !CompanionTargets.allowed(companion, other);
    }

    /** 反射是否在驱动这具身体（{@link CombatDirector} 据此让出方向盘）。 */
    public static boolean isActive(NumenPlayer companion) {
        return companion != null && ACTIVE.containsKey(companion.getUUID());
    }

    /**
     * {@code /taczt reflex} 的诊断：把「为什么没触发」摊开。
     *
     * <p>每行：玩家、距离、手持枪、TACZ 举镜、点积、LOS、最终判定。
     */
    public static String debug(NumenPlayer companion) {
        if (companion == null) {
            return "无";
        }
        long now = companion.level().getGameTime();
        TaskRecord current = CompanionTickDispatcher.currentTaskFor(companion.getUUID());
        GunHurt hurt = GUN_HURT.get(companion.getUUID());
        StringBuilder out = new StringBuilder(256);
        out.append("active=").append(ACTIVE.getOrDefault(companion.getUUID(), "否"))
                .append(" 冷却=").append(cooldownLeft(companion)).append("t")
                .append(" 枪伤记忆=")
                .append(hurt == null || now > hurt.until ? "无" : (hurt.until - now) + "t")
                .append(" 重伤=").append(Menace.outmatched(companion))
                .append(" 模型任务=")
                .append(current == null ? "无" : current.getToolName() + "（"
                        + (modelSuppressReason(companion) == null ? "不阻止反射"
                                : modelSuppressReason(companion)) + "）")
                .append("\n  火力调度=")
                .append(TaczConfig.reflexInterleaveFire() ? "交织（横移间隙开火）" : "串行（旧节奏）")
                .append(" dodge=").append(TaczConfig.reflexDodgeTicks()).append("t")
                .append(" 移动点射=").append(TaczConfig.reflexShortBurst()).append("发")
                .append(" 持续射击=").append(TaczConfig.pvpSustainFire()
                        ? TaczConfig.pvpSustainMaxTicks() + "t" : "关")
                .append(" 换弹阈值=").append(Math.round(TaczConfig.pvpReloadBelow() * 100.0D)).append("%")
                .append("\n  被瞄还击=").append(TaczConfig.returnFireOnAim() ? "开（同 tick 授权）" : "关")
                .append(" 边打边移=").append(TaczConfig.reflexScoot()
                        ? "被瞄且 ≥" + Math.round(TaczConfig.reflexScootRange()) + " 格时保持移动"
                        : "关")
                .append(" 当前=").append(ACTIVE.getOrDefault(companion.getUUID(), "待命"))
                .append("\n  持续交战=").append(CombatSession.describe(companion));
        Blocked blocked = BLOCKED.get(companion.getUUID());
        if (blocked != null) {
            out.append("\n  上次阻止=").append(blocked.reason())
                    .append("（").append(Math.max(0L, now - blocked.at())).append("t 前）");
        }
        // P1 / P2（2026-11-29 第二轮）：贴身雷达、受击记忆、盲躲状态
        out.append("\n  ").append(PointBlank.describe(companion))
                .append("\n  ").append(Impact.describe(companion));
        BlindInfo blind = BLIND.get(companion.getUUID());
        if (blind != null) {
            out.append("\n  盲躲中：剩 ").append(Math.max(0L, blind.until() - now))
                    .append("t，扫视步=").append(blind.step());
        }
        for (Player player : companion.level().players()) {
            if (ignoreAsThreat(companion, player)) {
                continue;
            }
            double distance = companion.distanceTo(player);
            if (distance > AIM_RANGE) {
                continue;
            }
            out.append("\n  · ").append(player.getName().getString())
                    .append(" dist=").append(String.format(java.util.Locale.ROOT, "%.1f", distance))
                    .append(" ").append(AimProbe.describe(player, companion))
                    .append(" → ").append(aimingAt(companion, player) ? "瞄准中" : "未瞄准")
                    .append(" 授权=").append(authorizedByPolicy(companion, player) ? "是" : "否")
                    .append(" 通行证=").append(PvpMemory.aimedAtMe(companion, player)
                            ? String.format(java.util.Locale.ROOT, "%.1fs",
                                    PvpMemory.aimedRemaining(companion, player) / 20.0D)
                            : "无")
                    .append(" 可还击=").append(mayReturnFireNow(companion, player) ? "是" : "否");
            if (PvpMemory.isTracked(companion, player)) {
                out.append(" 怒=").append(Math.round(PvpMemory.anger(companion, player)));
            }
        }
        return out.toString();
    }

    public static void forget(NumenPlayer companion) {
        if (companion == null) {
            return;
        }
        GUN_HURT.remove(companion.getUUID());
        LAST_HURT_TICK.remove(companion.getUUID());
        COOLDOWN_UNTIL.remove(companion.getUUID());
        ACTIVE.remove(companion.getUUID());
        STRAFE_LEFT.remove(companion.getUUID());
        BLOCKED.remove(companion.getUUID());
        BLIND.remove(companion.getUUID());
        // P1/P2：死亡/复活后清掉受击记忆与雷达冷却，新一条命不继承旧仇恨
        Impact.clear(companion);
        PointBlank.forget(companion);
    }

    /** 给 {@code /taczt pvp} 看的一行状态。 */
    public static String describeState(NumenPlayer companion) {
        if (companion == null) {
            return "无";
        }
        String active = ACTIVE.get(companion.getUUID());
        if (active != null) {
            return active;
        }
        long left = cooldownLeft(companion);
        if (left > 0L) {
            return "冷却 " + left + " tick";
        }
        GunHurt hurt = GUN_HURT.get(companion.getUUID());
        if (hurt != null && companion.level().getGameTime() <= hurt.until) {
            return "枪伤记忆 " + (hurt.until - companion.level().getGameTime()) + " tick";
        }
        return "待命（受枪伤/被瞄准才触发）";
    }

    // ---------------- Reflex 描述（会进提示词） ----------------

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String name() {
        return ID;
    }

    @Override
    public String describe() {
        return "底层战斗反射（tick 交织）：被玩家用枪/弓举镜瞄准且视线通、弹道可达时，"
                + "同一 tick 就加速+跳跃横移并开始还击（不再只躲不打）；"
                + "第一枪在第 2~3 tick 打出；被瞄着且距离 ≥12 格时保持移动射击，不被瞄才站定连发。"
                + "模型显式下 strafe/retreat/flee 时让位；重伤交给逃跑本能。";
    }

    @Override
    public void stop(NumenPlayer companion, StopReason why) {
        boolean wasActive = this.active;
        releaseStrafe(companion);
        if (this.shot != null) {
            this.shot.abort();
            this.shot = null;
        }
        this.active = false;
        this.dodging = false;
        this.sustain = false;
        this.mobile = false;
        this.dodgeOnly = false;
        this.aimedNow = false;
        this.scootLogAt = 0L;
        this.pointBlank = false;
        this.blindEvade = false;
        this.blindStep = 0;
        this.blindSweepAt = 0L;
        BLIND.remove(companion.getUUID());
        this.threat = null;
        this.pending = null;
        this.ticks = 0;
        this.totalTicks = 0;
        ACTIVE.remove(companion.getUUID());
        if (wasActive) {
            int cooldown = why == StopReason.PREEMPTED ? PREEMPT_COOLDOWN_TICKS : COOLDOWN_TICKS;
            COOLDOWN_UNTIL.put(companion.getUUID(),
                    companion.level().getGameTime() + Math.max(0, cooldown));
            NumenTacz.LOG.info("[numen_tacz] 战斗反射被打断（{}），方向盘交出去；{} tick 后可再躲",
                    why, Math.max(0, cooldown));
        }
    }

    private record GunHurt(int attackerId, long until) {
    }

    /** 盲躲的静态诊断快照（只读展示用）。 */
    private record BlindInfo(long until, int step) {
    }

    private record Blocked(String reason, long at) {
    }

    /**
     * 待启动的反射。
     *
     * @param entity     威胁实体（盲躲时为 null）
     * @param gunHurt    是否由枪伤触发
     * @param dodgeOnly  是否只躲不开火（低血）
     * @param pointBlank 是否由 10 格贴身雷达触发（P1）
     * @param blindState 是否盲躲（P2：射手未知）
     */
    private record PendingThreat(LivingEntity entity, boolean gunHurt, boolean dodgeOnly,
                                 boolean pointBlank, boolean blindState) {
        PendingThreat(LivingEntity entity, boolean gunHurt, boolean dodgeOnly) {
            this(entity, gunHurt, dodgeOnly, false, false);
        }

        static PendingThreat radar(LivingEntity entity) {
            return new PendingThreat(entity, false, false, true, false);
        }

        static PendingThreat blindThreat() {
            return new PendingThreat(null, true, false, false, true);
        }
    }
}
