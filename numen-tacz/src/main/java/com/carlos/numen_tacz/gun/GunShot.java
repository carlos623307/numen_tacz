package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.entity.InputDriver;
import com.tacz.guns.api.entity.ShootResult;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 一套跨 tick 的开火状态机，两种用法：
 *
 * <ul>
 *   <li><b>单发</b>（{@code /taczt shoot}）：抬枪 → 等冷却 → 打一发 → 确认伤害 → 结束；</li>
 *   <li><b>连发</b>（{@link #burst}）：抬枪一次，之后按 TACZ 自己的射速冷却循环开火，
 *       直到目标消失 / 没弹药 / 出错为止。Step 3 的战斗任务用这一种。</li>
 * </ul>
 *
 * <p>射速不是自己写死的：TACZ 的 {@code getSynShootCoolDown()} 会按枪的 RPM 返回剩余毫秒，
 * 状态机看到 {@code COOL_DOWN} 就等，看到 0 才扣扳机，所以连发节奏天然与枪械一致。
 */
public final class GunShot {
    private static final int ONE_SHOT_MAX_TICKS = 140;
    private static final int BURST_MAX_TICKS = 120;
    private static final int MAX_RELOADS = 1;
    private static final int MAX_BOLTS = 2;
    private static final int MAX_DRAW_ATTEMPTS = 3;
    /** 举镜最多等这么久（20 tick = 1 秒）；等不到也照打，不能因为瞄具卡死就不开枪。 */
    private static final int AIM_WAIT_MAX = 15;
    /** 瞄准进度到多少就算「举好了」。 */
    private static final float AIM_READY = 0.9F;
    /** 开火后盯几 tick 的血量来判断这一发有没有中。 */
    private static final int HIT_CHECK_TICKS = 4;
    /** 连发时视线被挡超过这么久，超时提示就点名「射界」而不是「没打出去」。 */
    private static final int BLOCKED_LIMIT_TICKS = 20;
    /** 视线被挡超过这么久就直接收枪（别站桩 6 秒），交给走位/近战。 */
    private static final int BLOCKED_GIVE_UP_TICKS = 30;

    private final ServerPlayer shooter;
    private final Entity target;
    private final int maxTicks;
    private final boolean burst;
    private final boolean confirmHits;
    /** >0 时打满这么多发就收手（{@code tacz.gun.fire_at}）；0 表示一直连发到没弹/目标没了。 */
    private final int maxShots;
    /**
     * 整轮硬上限（0 = 不限）。点射/持续射击用它兜底（{@code clock} 不随单发重置）；
     * {@link #burst} 的战斗连发保持 0，仍然「打到空/死」。
     */
    private final int hardMaxTicks;

    /**
     * 开火前是否刹住水平速度（P0-1）。
     *
     * <p>{@code true} = 站定射击：{@link #braceForShot()} 把水平速度清零，散布最小；
     * {@code false} = 移动点射：保留横移速度，接受 TACZ 的移动散布。
     */
    private boolean brace = true;
    /** 举镜最多等几 tick；移动点射为 0（先打出去，比等 ADS 更重要）。 */
    private int aimWaitMax = AIM_WAIT_MAX;
    /** 每轮最多自动换弹几次；PVP 持续射击会放宽（打到备弹空）。 */
    private int maxReloads = MAX_RELOADS;
    /** 弹匣低于该比例时主动换弹（0 = 不主动换）；仅持续射击使用。 */
    private float reloadBelow;
    /** 已经为「弹匣偏低」叫过一次换弹，避免每 tick 重复调 reload()。 */
    private boolean reloadAsked;
    /** 主手一直不是枪时等了几 tick（切枪有 1 tick 的假客户端延迟）。 */
    private int noGunTicks;

    private int ticks;
    private boolean drew;
    private boolean loggedTarget;
    private boolean fired;
    private float healthBefore;
    private int magazineAfter;
    private int postFireTicks;
    private int reloadAttempts;
    private int boltAttempts;
    private int drawAttempts;
    private int blockedTicks;
    private int clock;
    private boolean aimRequested;
    private int aimWaitTicks;
    private int shotsFired;
    private int shotsHit;
    private boolean volleyDone;
    private float healthAtShot = -1.0F;
    private int shotClock = -1;
    private boolean hitChecked = true;
    private String gunId;
    private int magazineBefore;

    /** 调试用的单发：会确认伤害。 */
    public GunShot(ServerPlayer shooter, Entity target) {
        this(shooter, target, ONE_SHOT_MAX_TICKS, false, true, 0, 0);
    }

    /** 战斗用的连发：抬枪一次，按 RPM 循环开火。 */
    public static GunShot burst(ServerPlayer shooter, Entity target) {
        return new GunShot(shooter, target, BURST_MAX_TICKS, true, false, 0, 0);
    }

    /**
     * 点射：抬枪一次，按 RPM 打满 {@code maxShots} 发就结束（站定射击）。
     *
     * <p>{@code maxShots = 0} 表示不设发数上限：一直打到没弹/目标死亡/{@code maxTicks} 硬上限。
     * 给 {@code tacz.gun.fire_at} 用。
     */
    public static GunShot volley(ServerPlayer shooter, Entity target, int maxShots, int maxTicks) {
        return volley(shooter, target, maxShots, maxTicks, true);
    }

    /**
     * 点射 / 持续射击，可指定「是否站定」。
     *
     * <p>{@code brace = false} 时是<b>移动点射</b>（P0-1）：不刹速度、不等 ADS，
     * 只求横移间隙把子弹打出去；{@code brace = true} 是站定连发（P0-2）。
     *
     * @param maxShots 0 = 打到空/死/{@code maxTicks}；>0 = 精确发数
     * @param maxTicks 整轮硬上限（同时作为「迟迟打不出一发」的超时）
     */
    public static GunShot volley(ServerPlayer shooter, Entity target, int maxShots, int maxTicks,
                                 boolean brace) {
        int budget = Math.max(20, maxTicks);
        int shots = Math.max(0, maxShots);
        // 只有「不设发数上限」的持续射击需要整轮硬预算；精确点射仍由发数/单发超时收尾。
        int hard = shots == 0 ? budget : 0;
        GunShot unit = new GunShot(shooter, target, budget, true, false, shots, hard);
        unit.brace = brace;
        unit.aimWaitMax = brace ? AIM_WAIT_MAX : 0;
        return unit;
    }

    private GunShot(ServerPlayer shooter, Entity target, int maxTicks, boolean burst, boolean confirmHits,
                    int maxShots, int hardMaxTicks) {
        this.shooter = shooter;
        this.target = target;
        this.maxTicks = maxTicks;
        this.burst = burst;
        this.confirmHits = confirmHits;
        this.maxShots = maxShots;
        this.hardMaxTicks = hardMaxTicks;
    }

    /**
     * 从「移动点射」切成「站定长连发」（P0-2）。
     *
     * <p>前 1~2 发在横移中打出去；之后站定，把剩下的弹匣打成连发（散布最小）。
     */
    public GunShot digIn() {
        this.brace = true;
        this.aimWaitMax = AIM_WAIT_MAX;
        return this;
    }

    /**
     * 从「站定连发」切回「移动射击」（任务②，2026-11-22）。
     *
     * <p>与 {@link #digIn()} 互逆：不刹速度、不等 ADS。反射在「被对方举镜瞄着」时
     * 用它保持横移，同时开火状态机继续推进，避免 40+ 格对枪时站成固定靶。
     */
    public GunShot mobileFire() {
        this.brace = false;
        this.aimWaitMax = 0;
        return this;
    }

    /** 现在是不是站定射击（诊断用）。 */
    public boolean bracing() {
        return this.brace;
    }

    /** 持续射击的弹药纪律：最多换弹几次 + 弹匣低于多少比例主动换弹。 */
    public GunShot withSustain(int maxReloads, float reloadBelow) {
        this.maxReloads = Math.max(1, maxReloads);
        this.reloadBelow = Math.max(0.0F, Math.min(1.0F, reloadBelow));
        return this;
    }

    /** 射界被挡的累计 tick（反射据此换一侧横移找射界）。 */
    public int blockedTicks() {
        return this.blockedTicks;
    }

    /** 现在是否在换弹（含刚叫过 reload、TACZ 还没进入状态的那几 tick）。 */
    public boolean reloading() {
        try {
            return this.reloadAsked || GunOperator.reloading(this.shooter);
        } catch (RuntimeException ignored) {
            return this.reloadAsked;
        }
    }

    /** 每 tick 调一次；返回 {@code finished=true} 时调用方应停止驱动它。 */
    public Result tick() {
        this.clock++;
        this.checkHit();
        if (this.fired) {
            return this.confirmHit();
        }
        // 点射打满后不要立刻结束：最后一发的命中统计要等 HIT_CHECK_TICKS 才能确认。
        if (this.volleyDone) {
            return this.hitChecked ? Result.fired(this.summary()) : Result.waiting("等命中确认");
        }
        // P0-2：整轮硬上限（clock 不随单发重置）。持续射击靠它兜底，避免无限按住扳机。
        if (this.hardMaxTicks > 0 && this.clock > this.hardMaxTicks) {
            if (this.shotsFired > 0) {
                return Result.finished("打满 " + this.hardMaxTicks + " tick 上限，本轮 " + this.summary());
            }
            return Result.finished("超时：" + this.hardMaxTicks + " tick 里没有打出子弹");
        }
        if (++this.ticks > this.maxTicks) {
            if (this.blockedTicks > BLOCKED_LIMIT_TICKS) {
                return Result.blocked("超时：" + (this.maxTicks / 20) + " 秒里射界一直被挡（栅栏/墙），这一轮一发没打");
            }
            if (this.shotsFired > 0) {
                return Result.finished("本轮已打 " + this.shotsFired + " 发，之后 " + this.maxTicks
                        + " tick 没能再打出一发（等冷却/换弹/举镜）");
            }
            return Result.finished("超时：在 " + this.maxTicks + " tick 内没有打出子弹");
        }
        if (!this.target.isAlive() || this.target.isRemoved()) {
            return Result.finished("目标已经不在了");
        }

        Optional<GunHandle> found = GunHand.mainHand(this.shooter);
        if (found.isEmpty()) {
            // 反射刚叫 Hotbar.hold 时，假人客户端要下一 tick 才真正换手：给几 tick 宽限，
            // 别把「正在切枪」误判成「没有枪」（P0-1 第一枪 ≤3 tick 依赖这一点）。
            if (this.noGunTicks++ < 5) {
                return Result.waiting("等切枪到主手（" + this.noGunTicks + "/5）");
            }
            return Result.finished("主手不是 TACZ 枪");
        }
        GunHandle gun = found.get();
        if (this.gunId == null) {
            this.gunId = gun.data().gunId();
            this.magazineBefore = gun.data().magazine();
        }
        if (!this.loggedTarget) {
            this.loggedTarget = true;
            this.logTarget(gun.data());
        }

        if (!this.drew) {
            GunOperator.draw(this.shooter, gun.stack());
            this.drew = true;
            long drawRemaining = GunOperator.drawRemaining(this.shooter);
            if (drawRemaining > 0L) {
                return Result.waiting("抬枪中 " + drawRemaining + "ms");
            }
            // 已经抬好（或 TACZ 说 0ms）：不要白等一 tick，同一 tick 继续走开火流程（P0-1）
        }

        long drawRemaining = GunOperator.drawRemaining(this.shooter);
        if (drawRemaining > 0L) {
            return Result.waiting("抬枪中 " + drawRemaining + "ms");
        }
        if (GunOperator.reloading(this.shooter)) {
            return Result.waiting("换弹中");
        }
        if (GunOperator.bolting(this.shooter)) {
            return Result.waiting("拉栓中");
        }
        // P0-2 弹药纪律：弹匣低于配置比例就先换弹（只在持续射击里启用，默认 0 = 关闭）。
        if (this.reloadBelow > 0.0F && this.reloadAsked) {
            GunSnapshot now = gun.data();
            if (now.magazineSize() <= 0 || now.magazine() > now.magazineSize() * this.reloadBelow) {
                this.reloadAsked = false;
            }
        }
        if (this.reloadBelow > 0.0F && !this.reloadAsked && this.shotsFired > 0) {
            GunSnapshot now = gun.data();
            if (now.magazineSize() > 0 && now.magazine() > 0
                    && now.magazine() <= now.magazineSize() * this.reloadBelow
                    && now.reserve() > 0) {
                this.reloadAsked = true;
                GunOperator.reload(this.shooter);
                return Result.waiting("弹匣只剩 " + now.magazine() + "/" + now.magazineSize() + "，先换弹");
            }
        }

        // 举镜（Step 4 命中率）：TACZ 用「腰射散布」，不举镜时狙击枪在远距离会偏得很离谱。
        // 服务端调 aim(true) 等价于真人按住右键；攒够进度再打，最多等 1 秒。
        // P0-1：移动点射 aimWaitMax=0 —— 先打出去，不等 ADS（横移中也不可能举稳）。
        if (!this.aimRequested) {
            GunOperator.aim(this.shooter, true);
            this.aimRequested = true;
        }
        float aimProgress = GunOperator.aimProgress(this.shooter);
        if (aimProgress < AIM_READY && this.aimWaitTicks++ < this.aimWaitMax) {
            return Result.waiting("举镜 " + Math.round(aimProgress * 100.0F) + "%");
        }

        GunOperator.stopSprinting(this.shooter);

        // Step 4：打目标「子弹到达时」的位置，而不是现在的位置。
        GunAim.Aim aim = GunAim.lead(this.shooter, this.target, gun.data());

        // Step 4：视线被方块/栅栏挡住就别扣扳机，让她继续走位找射界（不浪费弹药）。
        if (this.burst && this.blocked(aim.point())) {
            if (this.blockedTicks++ == 0) {
                NumenTacz.LOG.info("[numen_tacz] 视线被挡，先不开火（等走位找射界）：{}", this.target.getName().getString());
            }
            if (this.blockedTicks > BLOCKED_GIVE_UP_TICKS) {
                return Result.blocked("射界被挡 " + (BLOCKED_GIVE_UP_TICKS / 20.0F) + " 秒，收枪换位置");
            }
            return Result.waiting("视线被挡");
        }
        this.blockedTicks = 0;

        InputDriver.lookAt(this.shooter, GunAim.aimPoint(this.target));
        if (this.brace) {
            braceForShot();
        }
        // 最后一刻再校验一次：瞄准/预判/举镜可能花掉几十 tick，目标可能已经死了。
        // 绝不要在尸体/已移除实体上扣扳机。
        if (!this.target.isAlive() || this.target.isRemoved()) {
            releaseAim();
            return Result.finished("目标已经死亡/移除，取消开火（不打空气）");
        }
        ShootResult result = GunOperator.shoot(this.shooter, aim.angles().pitch(), aim.angles().yaw());

        return switch (result) {
            case SUCCESS -> this.onSuccess(aim, gun.data());
            case NOT_DRAW -> {
                if (this.drawAttempts++ >= MAX_DRAW_ATTEMPTS) {
                    yield Result.finished("TACZ 一直认为没有抬枪成功（主手可能不是它认的那把枪）");
                }
                this.drew = false;
                yield Result.waiting("补抬枪");
            }
            case IS_DRAWING, COOL_DOWN, IS_RELOADING, IS_BOLTING, OVERHEATED ->
                    Result.waiting("等 " + result.name());
            case IS_SPRINTING -> {
                this.shooter.setSprinting(false);
                yield Result.waiting("停疾跑");
            }
            case NEED_BOLT -> this.onNeedBolt();
            case NO_AMMO -> this.onNoAmmo();
            case NOT_GUN, ID_NOT_EXIST, IS_MELEE, NETWORK_FAIL, FORGE_EVENT_CANCEL, UNKNOWN_FAIL ->
                    Result.finished("TACZ 拒绝开火：" + result.name());
        };
    }

    /** 主动中止（任务结束/目标切换时调用）。 */
    public void abort() {
        this.fired = false;
        releaseAim();
    }

    /** 目标是否还活着且没被移除；{@code ShotQueue} 在推进队列前用它拦截“鞭尸”。 */
    public boolean targetAlive() {
        return this.target != null && this.target.isAlive() && !this.target.isRemoved();
    }

    /** 这一轮已经打出的发数（给 {@code GunCombat} 的走位看门狗判断“多久没开火”）。 */
    public int shotsFired() {
        return this.shotsFired;
    }

    /** 这一轮确认命中的发数（4 tick 血量比对；最后一个点射的命中会在下一 tick 结算）。 */
    public int shotsHit() {
        return this.shotsHit;
    }

    /**
     * 本场命中情况的一句话总结，给 {@code GunCombat} 拼日志用。
     *
     * <p>连发时看不到单发命中提示，靠「开火时血量 vs 4 tick 后血量」统计 ——
     * 这是验证提前量到底有没有用的唯一可靠指标。
     */
    public String summary() {
        if (this.shotsFired <= 0) {
            return "没有开火";
        }
        int percent = Math.round(this.shotsHit * 100.0F / this.shotsFired);
        return "开火 " + this.shotsFired + " 发 / 命中 " + this.shotsHit + "（" + percent + "%）";
    }

    /** 开火后盯 {@link #HIT_CHECK_TICKS} tick 的血量，判断这一发中没中。 */
    private void checkHit() {
        if (this.hitChecked || this.shotClock < 0 || !this.burst) {
            return;
        }
        if (!this.target.isAlive() || this.target.isRemoved()) {
            this.shotsHit++;
            this.hitChecked = true;
            NumenTacz.LOG.info("[numen_tacz] 命中：{} 已被击杀", this.target.getName().getString());
            return;
        }
        if (!(this.target instanceof LivingEntity living)) {
            this.hitChecked = true;
            return;
        }
        float health = living.getHealth();
        if (health < this.healthAtShot - 0.01F) {
            this.shotsHit++;
            this.hitChecked = true;
            NumenTacz.LOG.info("[numen_tacz] 命中：{} 血量 {} -> {}",
                    this.target.getName().getString(),
                    String.format(Locale.ROOT, "%.1f", this.healthAtShot),
                    String.format(Locale.ROOT, "%.1f", health));
            return;
        }
        if (this.clock - this.shotClock >= HIT_CHECK_TICKS) {
            this.hitChecked = true;
            NumenTacz.LOG.info("[numen_tacz] 未命中：{} 还是 {} 血（这一发打空了）",
                    this.target.getName().getString(),
                    String.format(Locale.ROOT, "%.1f", health));
        }
    }

    /** 收枪时取消举镜，避免她一直举着镜到处跑。 */
    private void releaseAim() {
        if (!this.aimRequested) {
            return;
        }
        this.aimRequested = false;
        try {
            GunOperator.aim(this.shooter, false);
        } catch (RuntimeException ignored) {
            // TACZ 不在/枪没了，忽略
        }
    }

    private void logTarget(GunSnapshot gun) {
        Vec3 from = this.shooter.getEyePosition();
        Vec3 to = GunAim.aimPoint(this.target);
        double distance = Math.sqrt(from.distanceToSqr(to));
        HitResult blocked = this.shooter.level().clip(new ClipContext(
                from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, this.shooter));
        NumenTacz.LOG.info("[numen_tacz] 射击目标 {} @{} 距离 {} 格，视线 {}（枪 {}，弹匣 {}）",
                this.target.getName().getString(),
                this.target.blockPosition(),
                String.format(Locale.ROOT, "%.1f", distance),
                blocked.getType() == HitResult.Type.MISS ? "通畅" : "被挡:" + blocked.getType(),
                gun.gunId(),
                gun.magazine());
        NumenTacz.LOG.info("[numen_tacz] 弹道：{} 数据弹速 {}（{} 格/刻）重力 {} 摩擦 {}",
                gun.gunId(),
                String.format(Locale.ROOT, "%.0f", gun.bulletSpeed()),
                String.format(Locale.ROOT, "%.2f", BulletProbe.speedPerTick(gun)),
                String.format(Locale.ROOT, "%.2f", gun.bulletGravity()),
                String.format(Locale.ROOT, "%.3f", gun.bulletFriction()));
    }

    /**
     * 开火瞬间刹住水平速度。
     *
     * <p>两个原因：TACZ 生成子弹时会把<b>射手自身速度</b>加到子弹上
     * （{@code EntityKineticBullet.shootFromRotation} 里的 {@code add(shooter.getDeltaMovement())}），
     * 边跑边打弹道会歪；同时枪械散布通常也随移动速度变大。垂直速度保留，免得影响下落。
     */
    private void braceForShot() {
        Vec3 delta = this.shooter.getDeltaMovement();
        if (delta.x != 0.0D || delta.z != 0.0D) {
            this.shooter.setDeltaMovement(0.0D, delta.y, 0.0D);
        }
    }

    /** 眼睛到瞄准点之间有没有方块挡着（栅栏、墙、玻璃都算）。 */
    private boolean blocked(Vec3 point) {
        HitResult hit = this.shooter.level().clip(new ClipContext(
                this.shooter.getEyePosition(),
                point,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                this.shooter));
        return hit.getType() != HitResult.Type.MISS;
    }

    /** 预判点相对目标当前位置在水平方向上挪了多少格（纯日志用）。 */
    private double leadOffset(GunAim.Aim aim) {
        Vec3 now = GunAim.aimPoint(this.target);
        double dx = aim.point().x - now.x;
        double dz = aim.point().z - now.z;
        return Math.sqrt(dx * dx + dz * dz);
    }

    private Result onSuccess(GunAim.Aim aim, GunSnapshot gun) {
        int before = this.magazineBefore;
        int after = GunStack.read(this.shooter.getMainHandItem(), this.shooter)
                .map(GunSnapshot::magazine)
                .orElse(-1);
        this.magazineAfter = after;
        // 刚生成的子弹就在射手眼睛附近：顺手把真实弹速量下来，供下一发预判用。
        BulletProbe.observe(this.shooter, gun);

        // 命中统计：记下这一发开火时目标的血量，过几 tick 比对（连发用）
        if (this.burst) {
            this.shotsFired++;
            if (this.target instanceof LivingEntity living) {
                this.healthAtShot = living.getHealth();
                this.shotClock = this.clock;
                this.hitChecked = false;
            } else {
                // 非生物目标（船/矿车）没有血量可比对，直接记成已结算
                this.hitChecked = true;
            }
        }

        NumenTacz.LOG.info("[numen_tacz] 开火成功：{} 弹匣 {} -> {}（{}，飞行 {} 刻 提前 {} 格，目标 {} 速度 {} 格/刻）",
                this.gunId, before, after, aim.angles(),
                String.format(Locale.ROOT, "%.2f", aim.lead().flightTicks()),
                String.format(Locale.ROOT, "%.2f", leadOffset(aim)),
                this.target.getName().getString(),
                String.format(Locale.ROOT, "%.2f", aim.lead().speed()));

        this.ticks = 0;
        this.reloadAttempts = 0;
        this.boltAttempts = 0;

        if (this.burst) {
            // 连发：下一发以当前弹匣为基准继续
            this.magazineBefore = after;
            if (this.maxShots > 0 && this.shotsFired >= this.maxShots) {
                this.volleyDone = true;
                return Result.waiting("已打满 " + this.maxShots + " 发，等命中确认");
            }
            return Result.waiting("连发中");
        }
        if (this.confirmHits && this.target instanceof LivingEntity living) {
            this.fired = true;
            this.healthBefore = living.getHealth();
            return Result.waiting("子弹已出膛，等伤害结算");
        }
        return Result.fired(String.format(Locale.ROOT, "打出子弹：%s 弹匣 %d -> %d（%s，目标 %s）",
                this.gunId, before, after, aim.angles(), this.target.getName().getString()));
    }

    /** 开火后 2 秒内盯一眼目标血量，确认到底打中没有（仅单发调试用）。 */
    private Result confirmHit() {
        String name = this.target.getName().getString();
        float now = this.healthBefore;

        if (!this.target.isAlive() || this.target.isRemoved()) {
            return Result.fired(String.format(Locale.ROOT, "命中：%s 已被击杀（%s 弹匣 %d -> %d）",
                    name, this.gunId, this.magazineBefore, this.magazineAfter));
        }
        if (this.target instanceof LivingEntity living) {
            now = living.getHealth();
        }

        if (now < this.healthBefore - 0.01F) {
            return Result.fired(String.format(Locale.ROOT, "命中：%s 血量 %.1f -> %.1f（%s 弹匣 %d -> %d）",
                    name, this.healthBefore, now, this.gunId, this.magazineBefore, this.magazineAfter));
        }
        if (++this.postFireTicks >= 40) {
            return Result.fired(String.format(Locale.ROOT,
                    "已开火但没打中：%s 血量仍是 %.1f（弹匣 %d -> %d）—— 多半被栅栏/方块挡住，或子弹飞偏",
                    name, this.healthBefore, this.magazineBefore, this.magazineAfter));
        }
        return Result.waiting("等伤害结算");
    }

    private Result onNeedBolt() {
        if (this.boltAttempts++ >= MAX_BOLTS) {
            return Result.finished("连续拉栓失败，这把枪可能卡住了");
        }
        GunOperator.bolt(this.shooter);
        return Result.waiting("拉栓中");
    }

    private Result onNoAmmo() {
        if (this.reloadAttempts++ >= this.maxReloads) {
            return Result.finished("没有弹药了（已经换过 " + this.maxReloads + " 次弹匣，备弹也打空）");
        }
        this.reloadAsked = false;
        GunOperator.reload(this.shooter);
        return Result.waiting("换弹中");
    }

    /** 一次射击的进展。 */
    public record Result(boolean finished, boolean fired, boolean blockedOut, String message) {
        public static Result waiting(String why) {
            return new Result(false, false, false, why);
        }

        public static Result fired(String message) {
            return new Result(true, true, false, message);
        }

        public static Result finished(String message) {
            return new Result(true, false, false, message);
        }

        /** 因为射界被挡而结束 —— 调用方据此收枪一会儿，让走位/近战接管。 */
        public static Result blocked(String message) {
            return new Result(true, false, true, message);
        }
    }
}
