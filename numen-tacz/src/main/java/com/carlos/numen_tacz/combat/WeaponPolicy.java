package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.GunHand;
import com.carlos.numen_tacz.gun.GunLoadout;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.carlos.numen_tacz.gun.TaczGate;
import com.dwinovo.numen.core.combat.Loadout;
import com.dwinovo.numen.entity.NumenPlayer;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;

/**
 * 武器策略：把「偏好 + 距离 + 弹药 + 模型的选择」裁决成「这一 tick 用枪还是用剑」。
 *
 * <p>这是整个战斗决策层的**唯一裁决点**：
 * <ul>
 *   <li>配置（{@link TaczConfig}）给默认值与距离阈值；</li>
 *   <li>大模型可以按假人覆盖偏好（{@link #set}）；</li>
 *   <li>{@code GunCombat.begin} 只问 {@link #decide}，自己不写任何 if(hasGun) 的判断。</li>
 * </ul>
 *
 * <h2>2026-11-22（任务①）：武器选择权交给模型</h2>
 * 规则本体搬进纯函数 {@link WeaponArbitration}。本类只负责：
 * <ol>
 *   <li>把「模型有没有显式选枪」（{@link GunLoadout}）与「主手是不是可用枪」
 *       （{@link GunHand#mainHand}）翻译成布尔值；</li>
 *   <li>只在真的要改近战时才扫一次背包（{@link #hasMeleeWeapon}）；</li>
 *   <li>提供 {@link #modelChoseGun} 给 {@code GunCombat} 做 PVP 愤怒降级的豁免。</li>
 * </ol>
 *
 * <p>偏好存在内存里（按 UUID），服务器重启后回到 {@link TaczConfig#defaultPreference()}；
 * 这是有意的 —— 「这场架用近战」是临时指令，不该永久改掉她的习惯。
 * 把偏好设回 {@code auto} 时同时释放 {@link GunLoadout} 的选枪锁，否则 auto 看起来“没生效”。
 */
public final class WeaponPolicy {
    /** UUID → 该假人当前的偏好覆盖。只在服务器主线程写，读也主要在那边。 */
    private static final Map<UUID, WeaponPreference> OVERRIDES = new ConcurrentHashMap<>();

    private WeaponPolicy() {
    }

    /** 一次裁决的结果。{@code reason} 会进日志，方便排查「她为什么忽然拔剑」。 */
    public record Decision(boolean ranged, String reason) {
    }

    /** 这个假人现在的偏好（没有覆盖就用配置里的默认值）。 */
    public static WeaponPreference preference(ServerPlayer companion) {
        return OVERRIDES.getOrDefault(companion.getUUID(), TaczConfig.defaultPreference());
    }

    /**
     * 改偏好；传 {@link WeaponPreference#AUTO} 等价于「清掉覆盖，回到默认」，
     * 并且**释放模型用 {@code tacz.gun.equip} 选的枪**（这才是真正的“交还给底层”）。
     */
    public static void set(ServerPlayer companion, WeaponPreference wanted) {
        if (companion == null) {
            return;
        }
        if (wanted == null || wanted == TaczConfig.defaultPreference()) {
            OVERRIDES.remove(companion.getUUID());
        } else {
            OVERRIDES.put(companion.getUUID(), wanted);
        }
        if (wanted == null || wanted == WeaponPreference.AUTO) {
            try {
                if (TaczGate.present()) {
                    GunLoadout.clear(companion);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // 没有 TACZ / 背包瞬时变化都不影响偏好本身
            }
        }
    }

    public static void forget(ServerPlayer companion) {
        OVERRIDES.remove(companion.getUUID());
    }

    /**
     * 模型是不是用 {@code tacz.gun.equip} 显式选了一把**现在还能打**的枪。
     *
     * <p>这是任务①的“硬锁”来源：命中时底层任何按距离的换枪都必须让路。
     * 选中的枪彻底打干（弹匣 0、备弹 0）时返回 false，允许回退 —— 否则等于空手。
     */
    public static boolean modelChoseGun(ServerPlayer companion) {
        if (companion == null) {
            return false;
        }
        try {
            if (!TaczGate.present()) {
                return false;
            }
            return GunLoadout.chosen(companion)
                    .filter(handle -> handle.data().loaded() || handle.data().canReload())
                    .isPresent();
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    /** 主手这把枪现在能不能打（有弹或换弹就能打）。枪在背包里不算。 */
    private static boolean holdsUsableGun(ServerPlayer companion) {
        if (companion == null) {
            return false;
        }
        try {
            if (!TaczGate.present()) {
                return false;
            }
            return GunHand.mainHand(companion)
                    .filter(handle -> handle.data().loaded() || handle.data().canReload())
                    .isPresent();
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    /**
     * 裁决这一 tick 用不用枪。
     *
     * @param gun       手里/背包里「可用」的枪（有弹或能换弹），没有就是 null
     * @param distance  到当前目标的距离；{@code < 0} 表示还没锁定目标
     * @param wasRanged 上一 tick 是不是在用枪 —— 用来做迟滞，避免在阈值附近来回切武器
     */
    public static Decision decide(ServerPlayer companion, GunSnapshot gun, double distance, boolean wasRanged) {
        WeaponPreference preference = preference(companion);
        boolean gunUsable = gun != null && (gun.loaded() || gun.canReload());
        boolean respect = TaczConfig.respectModelWeapon();
        boolean modelChose = respect && modelChoseGun(companion);
        boolean holds = respect && holdsUsableGun(companion);
        double minRange = TaczConfig.minGunRange();

        // 只有「AUTO + 贴脸 + 枪不在主手 + 模型没选枪」才需要扫背包确认有没有近战武器；
        // 其余分支不看 hasMelee，避免每 tick 多做一次 Loadout 扫描。
        double threshold = minRange + (wasRanged ? -0.5D : 1.0D);
        boolean meleeBranch = gunUsable && !modelChose && !holds
                && preference == WeaponPreference.AUTO
                && distance >= 0.0D && distance < threshold;
        boolean hasMelee = meleeBranch && hasMeleeWeapon(companion);

        WeaponArbitration.Decision resolved = WeaponArbitration.resolve(new WeaponArbitration.Inputs(
                preference, respect, modelChose, holds, gunUsable,
                gun == null ? null : gun.gunId(),
                gun != null && gun.loaded(),
                gun != null && gun.canReload(),
                hasMelee, distance, minRange, wasRanged));
        return new Decision(resolved.ranged(), resolved.reason());
    }

    /**
     * 她背包里有没有 numen 认的近战武器（原版剑/斧一类）。
     *
     * <p>只在「已经贴脸、本来要改近战」的时候调用，所以多一次背包扫描可以接受；
     * 以后 Step 5 做背包缓存时再优化。
     */
    private static boolean hasMeleeWeapon(ServerPlayer companion) {
        if (companion instanceof NumenPlayer numen) {
            return Loadout.forTarget(numen, numen).hasMelee();
        }
        // 理论上 GunCombat 只会被同伴调用；不是同伴时按「没有近战」处理，宁可继续用枪
        return false;
    }

    /** 一行给人看的状态。 */
    public static String describe(ServerPlayer companion) {
        String locked = modelChoseGun(companion) ? "，已锁模型选枪" : "";
        return preference(companion).id() + locked;
    }

    /** 给日志/诊断用：把偏好与锁拼成一句。 */
    public static String describeVerbose(ServerPlayer companion) {
        return String.format(Locale.ROOT, "%s（%s%s）",
                preference(companion).id(),
                holdsUsableGun(companion) ? "主手有可用枪" : "主手没有可用枪",
                modelChoseGun(companion) ? "，模型已选枪" : "");
    }
}
