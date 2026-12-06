package com.carlos.numen_tacz.gun;

import com.carlos.numen_tacz.NumenTacz;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.world.entity.Entity;

/**
 * 给「走不到目标」这个判定加一个宽限期。
 *
 * <p><b>背景</b>：numen 原版 {@code AttackCompanionTask.judgeNoPath} 只要寻路失败<b>一次</b>，
 * 且她没有任何远程手段（{@code Loadout.hasRanged() == false}），就会调用
 * {@code record.unreachable(id)}。而 {@code AttackTaskRecord.terminal(id)} 把 unreachable 也算作
 * 「终态」，于是目标立刻从 {@code Battlefield.foes} 里消失 → {@code AttackPlan} 返回 DONE →
 * {@code finish()} 报 {@code none of the requested entity ids could be attacked}。
 *
 * <p>实测（HANDOFF §6.1）：僵尸在 5.6 格外、她在 3 个 tick 内寻路失败一次，整场战斗就结束了，
 * 而当时 {@code AttackPlan} 明明已经选了 SKIRMISH（近战）。这跟枪械层毫无关系 —— 枪械层反而
 * 正确让位了 —— 纯粹是「一次瞬时寻路失败 = 永久放弃目标」。
 *
 * <p>本类只做一件事：同一个目标在 {@link #GRACE_TICKS} 内反复寻路失败时，前 3 秒先不让 numen
 * 判死，给它重试的机会；超过宽限期仍失败才放行原版逻辑。目标换了、或者距上次失败已经很久
 * （说明中间她走通过）都算新的一轮，重新计时。
 *
 * <p>只在服务器主线程访问，不做同步。
 */
public final class MeleePathGrace {
    /** 宽限期：20 tick = 1 秒，这里给 3 秒，足够绕过一次被怪顶住/方块更新之类的瞬时失败。 */
    private static final int GRACE_TICKS = 60;

    private static final Map<Object, Episode> EPISODES = new WeakHashMap<>();

    private MeleePathGrace() {
    }

    /**
     * 这次寻路失败要不要先压着不报（即取消 numen 的 {@code judgeNoPath}）。
     *
     * @param task 战斗任务实例（弱键，任务回收后自动清理）
     * @param foe  走不到的那个目标
     * @return true = 还在宽限期内，先别判「走不到」；false = 宽限期已过，交给原版逻辑
     */
    public static boolean shouldDefer(Object task, Entity foe) {
        if (task == null || foe == null) {
            return false;
        }
        long now = foe.level().getGameTime();
        int foeId = foe.getId();

        Episode episode = EPISODES.get(task);
        boolean fresh = episode == null
                || episode.foeId != foeId
                || now - episode.lastFailureTick > GRACE_TICKS;
        if (fresh) {
            episode = new Episode(foeId, now);
            EPISODES.put(task, episode);
        } else {
            episode.lastFailureTick = now;
        }

        if (now - episode.firstFailureTick <= GRACE_TICKS) {
            if (!episode.announced) {
                episode.announced = true;
                NumenTacz.LOG.info(
                        "[numen_tacz] 寻路失败一次：目标 {} 暂时先不判「走不到」，{} 秒内继续尝试",
                        foeId, GRACE_TICKS / 20);
            }
            return true;
        }

        // 宽限期用完了：放行原版，让它如常记录 unreachable，并结束这一轮计时。
        EPISODES.remove(task);
        return false;
    }

    /** 战斗结束时清掉，避免弱键表里残留大对象引用（通常不需要，弱键会自己回收）。 */
    public static void forget(Object task) {
        EPISODES.remove(task);
    }

    private static final class Episode {
        private final int foeId;
        private final long firstFailureTick;
        private long lastFailureTick;
        private boolean announced;

        private Episode(int foeId, long firstFailureTick) {
            this.foeId = foeId;
            this.firstFailureTick = firstFailureTick;
            this.lastFailureTick = firstFailureTick;
        }
    }
}
