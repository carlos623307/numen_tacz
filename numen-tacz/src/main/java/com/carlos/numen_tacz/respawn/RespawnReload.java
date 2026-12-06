package com.carlos.numen_tacz.respawn;

import com.carlos.numen_tacz.NumenTacz;
import com.carlos.numen_tacz.gun.GunHand;
import com.carlos.numen_tacz.gun.GunHandle;
import com.carlos.numen_tacz.gun.GunOperator;
import com.carlos.numen_tacz.gun.GunSnapshot;
import com.dwinovo.numen.entity.NumenPlayer;
import com.dwinovo.numen.pathing.body.Hotbar;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * 复活后自动换弹（P2 附带项）。
 *
 * <p>问题：假人死时 playerdata 保存的是当时的枪械 NBT，弹匣可能只剩 3 发；复活后
 * {@code Companions.respawnDead} 只把她放回世界，不会换弹，于是模型每次复活都只有几发。
 *
 * <p>做法：复活后等 10 tick，在主线程推进一个小队列：
 *
 * <pre>
 * DRAW   → 找主手/背包里可用的枪，切到主手，抬枪
 * RELOAD → 调 GunOperator.reload（TACZ 自己从备弹补弹匣）
 * VERIFY → 60 tick 后核对弹匣是否变多；没变就再试一次，最后记录原因
 * </pre>
 *
 * <p>边界：
 * <ul>
 *   <li>只在 TACZ 在场时加载（{@code NumenTacz} 构造期用 {@link TaczGate#present()} 守卫）；</li>
 *   <li>不凭空生成备弹：{@code reserve == 0} 只记录「没有备弹，需要拾取弹药」；</li>
 *   <li>弹匣已满/没有可用枪 → 不动作；</li>
 *   <li>假人在此期间再次死亡/被移除 → 放弃本次队列；</li>
 *   <li>所有状态只在服务器主线程访问，不需要同步。</li>
 * </ul>
 */
public final class RespawnReload {
    /** 复活后多久开始（10 tick = 0.5 秒，等 entity/背包数据稳定）。 */
    private static final long START_DELAY_TICKS = 10L;
    /** 抬枪后等多久再调 reload（20 tick = 1 秒，覆盖大多数枪的抬枪时间）。 */
    private static final long DRAW_WAIT_TICKS = 20L;
    /** 换弹后等多久核对（60 tick = 3 秒）。 */
    private static final long VERIFY_DELAY_TICKS = 60L;
    /** 最多重试几次（换弹可能因为刚抬枪/被打断而没开始）。 */
    private static final int MAX_RELOAD_ATTEMPTS = 2;
    private static final int MAX_VERIFY_ATTEMPTS = 2;
    private static final int MAX_WAIT_TICKS = 100;
    private static final long MAX_LIFETIME_TICKS = 240L;
    private static final int MAX_JOBS = 16;

    private static final List<Job> JOBS = new ArrayList<>();

    private RespawnReload() {
    }

    /** 由 {@link RespawnAnchor} 在死亡复活成功后调用。 */
    public static void schedule(NumenPlayer body) {
        if (body == null) {
            return;
        }
        MinecraftServer server = body.getServer();
        if (server == null) {
            return;
        }
        // 同一具身体只保留最新的一次排程（重启恢复/连续 spawn 不叠加）
        JOBS.removeIf(job -> job.uuid.equals(body.getUUID()));
        if (JOBS.size() >= MAX_JOBS) {
            return;
        }
        long now = server.overworld().getGameTime();
        JOBS.add(new Job(body.getUUID(), now, now + START_DELAY_TICKS));
    }

    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || JOBS.isEmpty()) {
            return;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) {
            JOBS.clear();
            return;
        }
        long now = server.overworld().getGameTime();
        Iterator<Job> iterator = JOBS.iterator();
        while (iterator.hasNext()) {
            Job job = iterator.next();
            if (now < job.due) {
                continue;
            }
            NumenPlayer body = NumenPlayer.findByUuid(server, job.uuid);
            if (body == null || !body.isAlive() || body.isRemoved()) {
                iterator.remove();
                continue;
            }
            if (now - job.startedAt > MAX_LIFETIME_TICKS) {
                iterator.remove();
                NumenTacz.LOG.warn("[numen_tacz] 自动换弹超时放弃：{} 的队列跑了 {} tick 仍未完成",
                        body.getName().getString(), now - job.startedAt);
                continue;
            }
            try {
                if (advance(server, body, job, now)) {
                    iterator.remove();
                }
            } catch (RuntimeException broken) {
                iterator.remove();
                NumenTacz.LOG.error("[numen_tacz] 自动换弹出错，已放弃本次", broken);
            }
        }
    }

    /** @return true 表示这个 job 结束了。 */
    private static boolean advance(MinecraftServer server, NumenPlayer body, Job job, long now) {
        switch (job.stage) {
            case DRAW:
                return draw(server, body, job, now);
            case RELOAD:
                return reload(body, job, now);
            case VERIFY:
                return verify(body, job, now);
            default:
                return true;
        }
    }

    private static boolean draw(MinecraftServer server, NumenPlayer body, Job job, long now) {
        GunHandle target = findGunToReload(body);
        if (target == null) {
            NumenTacz.LOG.info("[numen_tacz] 自动换弹：{} 复活后没有需要换弹的枪（或弹匣已满/没有备弹），跳过",
                    body.getName().getString());
            return true;
        }

        GunSnapshot data = target.data();
        if (data.reserve() <= 0) {
            NumenTacz.LOG.info("[numen_tacz] 自动换弹：{} 的 {} 弹匣 {}{}，但备弹 0，无法补满；需要拾取弹药",
                    body.getName().getString(), data.gunId(), data.magazine(), capacity(data));
            return true;
        }

        // 主手不是这把枪就切过去；切枪后重新读一次，确保 TACZ 看到的是主手新栈。
        Optional<GunHandle> main = GunHand.mainHand(body);
        if (main.isEmpty() || !main.get().data().gunId().equals(target.data().gunId())) {
            Hotbar.hold(body, target.slot());
            main = GunHand.mainHand(body);
        }
        if (main.isEmpty() || !main.get().data().gunId().equals(target.data().gunId())) {
            NumenTacz.LOG.warn("[numen_tacz] 自动换弹：{} 切枪后主手不是目标枪（{}），放弃",
                    body.getName().getString(), target.data().gunId());
            return true;
        }

        GunHandle held = main.get();
        job.beforeMagazine = held.data().magazine();
        job.gunId = held.data().gunId();
        job.reserve = held.data().reserve();
        job.stage = Stage.RELOAD;
        job.due = now + DRAW_WAIT_TICKS;
        job.attempts = 0;

        try {
            GunOperator.draw(body, held.stack());
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 自动换弹：{} 抬枪失败（{}），仍会尝试 reload",
                    body.getName().getString(), broken.toString());
        }
        NumenTacz.LOG.info("[numen_tacz] 自动换弹：{} 主手 {} 弹匣 {}/{}{}，准备换弹",
                body.getName().getString(), job.gunId, job.beforeMagazine,
                held.data().magazineSize(), job.reserve > 0 ? "，备弹 " + job.reserve : "");
        return false;
    }

    private static boolean reload(NumenPlayer body, Job job, long now) {
        if (GunOperator.reloading(body)) {
            if (++job.waitTicks > MAX_WAIT_TICKS) {
                NumenTacz.LOG.warn("[numen_tacz] 自动换弹：{} 一直处于换弹中，等待超时，放弃", body.getName().getString());
                return true;
            }
            job.due = now + 10L;
            return false;
        }
        job.waitTicks = 0;
        try {
            GunOperator.reload(body);
        } catch (RuntimeException broken) {
            NumenTacz.LOG.warn("[numen_tacz] 自动换弹：{} reload 调用失败：{}",
                    body.getName().getString(), broken.toString());
            return true;
        }
        job.stage = Stage.VERIFY;
        job.due = now + VERIFY_DELAY_TICKS;
        job.attempts = 0;
        return false;
    }

    private static boolean verify(NumenPlayer body, Job job, long now) {
        Optional<GunHandle> main = GunHand.mainHand(body);
        if (main.isEmpty()) {
            NumenTacz.LOG.warn("[numen_tacz] 自动换弹：{} 核对时主手已经不是枪，放弃", body.getName().getString());
            return true;
        }
        GunSnapshot data = main.get().data();
        if (!data.gunId().equals(job.gunId)) {
            NumenTacz.LOG.warn("[numen_tacz] 自动换弹：{} 主手换成了 {}，放弃这次核对",
                    body.getName().getString(), data.gunId());
            return true;
        }
        if (data.magazine() > job.beforeMagazine) {
            NumenTacz.LOG.info("[numen_tacz] 自动换弹完成：{} {} 弹匣 {} → {}{}（备弹剩 {}）",
                    body.getName().getString(), data.gunId(), job.beforeMagazine, data.magazine(),
                    capacity(data), data.reserve());
            return true;
        }

        if (GunOperator.reloading(body) && job.attempts < MAX_VERIFY_ATTEMPTS) {
            job.attempts++;
            job.due = now + 40L;
            return false;
        }

        if (job.reloadAttempts < MAX_RELOAD_ATTEMPTS) {
            job.reloadAttempts++;
            job.stage = Stage.RELOAD;
            job.due = now + 10L;
            return false;
        }

        NumenTacz.LOG.warn("[numen_tacz] 自动换弹未完成：{} {} 弹匣仍是 {}{}，备弹 {}；"
                        + "可能刚复活 TACZ 还没接管，或备弹不足",
                body.getName().getString(), data.gunId(), data.magazine(), capacity(data), data.reserve());
        return true;
    }

    /**
     * 选一把「值得换弹」的枪：先看主手；主手不是枪/不需要换，就从背包里找一把可用的。
     * 没有可换的（弹匣满、备弹 0、没有枪）返回 null。
     */
    private static GunHandle findGunToReload(NumenPlayer body) {
        Optional<GunHandle> main = GunHand.mainHand(body);
        if (main.isPresent()) {
            // 主手已经是枪：只补它；弹匣满了/没备弹就跳过，不为了换弹把主手换成背包里的另一把枪。
            return needsReload(main.get().data()) ? main.get() : null;
        }
        for (GunHandle handle : GunHand.scan(body)) {
            if (needsReload(handle.data())) {
                return handle;
            }
        }
        return null;
    }

    /** 弹匣没满、且有备弹。dummy ammo 的枪不在这里处理。 */
    private static boolean needsReload(GunSnapshot data) {
        if (data == null || data.usesDummyAmmo() || data.reserve() <= 0) {
            return false;
        }
        if (data.magazineSize() > 0) {
            return data.magazine() < data.magazineSize();
        }
        return data.magazine() <= 0;
    }

    private static String capacity(GunSnapshot data) {
        return data.magazineSize() > 0 ? "/" + data.magazineSize() : "";
    }

    private enum Stage {
        DRAW,
        RELOAD,
        VERIFY
    }

    private static final class Job {
        final UUID uuid;
        final long startedAt;
        long due;
        Stage stage = Stage.DRAW;
        int beforeMagazine;
        int reserve;
        int attempts;
        int reloadAttempts;
        int waitTicks;
        String gunId = "";

        Job(UUID uuid, long startedAt, long due) {
            this.uuid = uuid;
            this.startedAt = startedAt;
            this.due = due;
        }
    }
}
