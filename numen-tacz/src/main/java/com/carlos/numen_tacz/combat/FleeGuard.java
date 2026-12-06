package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.gun.GunCombat;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.TaczGate;
import com.carlos.numen_tacz.tactical.PursueExemption;
import com.dwinovo.numen.core.combat.Menace;
import com.dwinovo.numen.entity.NumenPlayer;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 方案 E：让 numen 的「逃跑」判定把 TACZ 枪算成武器（HANDOFF §6.5.1）。
 *
 * <h2>问题</h2>
 * {@code FleeChain} 的触发条件是
 * {@code AttackPlan.breakOff(有效血量, armed, 被追)}：
 * <pre>
 * breakOff = outmatched(hp) || (!armed &amp;&amp; chased);
 * armed    = Loadout.hasMelee() || Loadout.hasRanged();
 * </pre>
 * 而 {@code Loadout} 只认原版的剑/斧与弓/弩，<b>不认识 TACZ 枪</b>。所以她满血、
 * 拿着一把满弹的 kar98/p90 时，numen 仍判她「空手」，僵尸一追就触发逃跑
 * （§6.5.1 的实测证据：`ranged=true` 是别人补的，`armed` 仍然是 false）。
 *
 * <h2>做法</h2>
 * {@code FleeChainMixin} 在 {@code mustBreakOff} 返回 true 时问这里：如果她其实有一把
 * 「现在能打或换弹就能打」的 TACZ 枪，就把结果改回 false（不逃，按枪打）。
 *
 * <p>三条安全边界，保证不会变成「为了打架不逃命」：
 * <ol>
 *   <li>{@link Menace#outmatched}（有效血量 ≤ 8）→ 一律照逃，那是真正的危险；</li>
 *   <li>偏好被显式设成 {@code melee} → 她这一场不想用枪，按原版走；</li>
 *   <li>枪没弹也没有备弹 → {@link GunCombat#wouldUse} 为空，空手该逃还是逃。</li>
 * </ol>
 *
 * <p>只在服务器主线程访问；日志按身体 5 秒一条，避免刷屏。
 */
public final class FleeGuard {
    /** 日志节流：同一具身体 5 秒内最多一条「不逃了」的日志。 */
    private static final int LOG_GAP_TICKS = 100;

    private static final Map<UUID, Long> LAST_LOG = new HashMap<>();

    private FleeGuard() {
    }

    /**
     * 她算不算「有枪能打」——等价于我们想告诉 numen 的 {@code armed}。
     *
     * <p>只看现在还打得响或换弹就能打的枪（{@link GunCombat#wouldUse}）：
     * 拿一把空枪不算武器，不能因为她背着枪就不逃。
     */
    public static boolean armed(NumenPlayer companion) {
        return usableGun(companion).isPresent();
    }

    /**
     * 覆写 {@code FleeChain.mustBreakOff} 的返回值。
     *
     * @return true 表示「这次逃跑判定应该改成不逃」
     */
    public static boolean suppress(NumenPlayer companion) {
        // 任务③（2026-11-22）：战术追击 LKP 期间的临时豁免。
        // 必须放在**最前面** —— 旧顺序先看 Menace.outmatched（有效血量 ≤8 直接放行），
        // 低血追击时根本轮不到这里的豁免，这正是“追一半被吓得掉头”的来源。
        if (PursueExemption.blocksFlee(companion)) {
            PursueExemption.noteSuppressed(companion);
            return true;
        }
        // 血少是真正的危险信号：这时无论有没有枪都交给 Flee
        if (Menace.outmatched(companion)) {
            return false;
        }
        Optional<GunHandle> gun = usableGun(companion);
        if (gun.isEmpty()) {
            return false;
        }
        note(companion, gun.get());
        return true;
    }

    /** 一行给人看的判定，给 {@code /taczt guard} 用。 */
    public static String describe(NumenPlayer companion) {
        if (PursueExemption.blocksFlee(companion)) {
            return "战术追击豁免中 → 不逃（正在追最后已知位置）";
        }
        if (Menace.outmatched(companion)) {
            return "血少（有效血量 ≤ 8）→ 照逃";
        }
        Optional<GunHandle> gun = usableGun(companion);
        if (gun.isEmpty()) {
            return "没有可用 TACZ 枪 → 照原版";
        }
        GunHandle handle = gun.get();
        return "有 " + handle.data().gunId() + "（弹匣 " + handle.data().magazine()
                + "）→ armed，不逃";
    }

    /** 真正能被拿来打的枪：偏好不是 melee、且「有弹或在背包里有同口径备弹」。 */
    private static Optional<GunHandle> usableGun(NumenPlayer companion) {
        // 先问门：TACZ 不在场时连 GunCombat 都不碰（它下面的类会引用 TACZ 类型）
        if (!TaczGate.present()) {
            return Optional.empty();
        }
        if (WeaponPolicy.preference(companion) == WeaponPreference.MELEE) {
            return Optional.empty();
        }
        return GunCombat.wouldUse(companion);
    }

    private static void note(NumenPlayer companion, GunHandle gun) {
        long now = companion.level().getGameTime();
        Long last = LAST_LOG.get(companion.getUUID());
        if (last != null && now - last < LOG_GAP_TICKS) {
            return;
        }
        LAST_LOG.put(companion.getUUID(), now);
        NumenTacz.LOG.info(
                "[numen_tacz] 逃跑判定改写：numen 以为她空手，但她有 {}（弹匣 {} / 备弹 {}）→ 不逃，按枪打",
                gun.data().gunId(), gun.data().magazine(), gun.data().reserve());
    }
}
