package com.carlos.numen_tacz.tactical;

import com.dwinovo.numen.sdk.ServerCall;
import com.dwinovo.numen.task.TaskRecord;
import net.minecraft.core.BlockPos;

/**
 * 五个战术任务的 {@link TaskRecord}。
 *
 * <p>为什么每个都要单独一个类：numen 的 {@code TaskFactory} 用 {@code Class} 当 key，
 * {@code TaskDispatch.setTask} 收到一个后台 {@code Job} 时只会按 record 的运行时类去找 runner。
 * 用嵌套 record 是为了让「任务工厂注册」和「任务实现」两边引用同一个类型。
 *
 * <p>deadline 都带一点余量（+20~40 tick），让 {@link com.dwinovo.numen.task.TaskSlot}
 * 的 deadline 判定晚于任务自己的超时文案，模型看到的是可读原因而不是干巴巴的 TIMEOUT。
 */
public final class TacticalTaskRecords {
    private TacticalTaskRecords() {
    }

    private static long now(ServerCall call) {
        return call.her().level().getGameTime();
    }

    private static long ticks(double seconds) {
        return Math.max(1L, Math.round(seconds * 20.0D));
    }

    /** {@code tacz.gun.fire_at}。 */
    public static final class FireAt extends TaskRecord {
        public final int targetId;
        public final int shots;
        public final int maxTicks;

        public FireAt(ServerCall call, int targetId, int shots, int maxTicks) {
            super(call, now(call) + maxTicks + 40L);
            this.targetId = targetId;
            this.shots = shots;
            this.maxTicks = maxTicks;
        }

        @Override
        public String describe() {
            return this.shots <= 0
                    ? "持续射击（打到空/死/" + this.maxTicks + "t）→ 实体 " + this.targetId
                    : "点射 " + this.shots + " 发 → 实体 " + this.targetId;
        }
    }

    /** {@code tacz.gun.reload}。 */
    public static final class Reload extends TaskRecord {
        public Reload(ServerCall call) {
            super(call, now(call) + 200L);
        }

        @Override
        public String describe() {
            return "主动换弹";
        }
    }

    /** {@code tacz.move.strafe}。 */
    public static final class Strafe extends TaskRecord {
        public final String direction;
        public final int ticks;
        public final int targetId;
        public final boolean jump;

        public Strafe(ServerCall call, String direction, int ticks, int targetId, boolean jump) {
            super(call, now(call) + ticks + 40L);
            this.direction = direction;
            this.ticks = ticks;
            this.targetId = targetId;
            this.jump = jump;
        }

        @Override
        public String describe() {
            return "向" + ("left".equals(this.direction) ? "左" : "右") + "横移 " + this.ticks + " tick"
                    + (this.jump ? "（跳跃）" : "");
        }
    }

    /** {@code tacz.move.retreat}。 */
    public static final class Retreat extends TaskRecord {
        public final double distance;
        public final int fromId;
        public final int seconds;

        public Retreat(ServerCall call, double distance, int fromId, int seconds) {
            super(call, now(call) + ticks(seconds) + 40L);
            this.distance = distance;
            this.fromId = fromId;
            this.seconds = seconds;
        }

        @Override
        public String describe() {
            return "后撤 " + Math.round(this.distance) + " 格";
        }
    }

    /** {@code tacz.move.pursue}：实体 id 或最后已知位置坐标。 */
    public static final class Pursue extends TaskRecord {
        public final int targetId;
        /** 非 null = 追到这个点（LKP），此时 targetId = -1。 */
        public final BlockPos point;
        public final double range;
        public final int seconds;

        public Pursue(ServerCall call, int targetId, BlockPos point, double range, int seconds) {
            super(call, now(call) + ticks(seconds) + 20L);
            this.targetId = targetId;
            this.point = point == null ? null : point.immutable();
            this.range = range;
            this.seconds = seconds;
        }

        @Override
        public String describe() {
            if (this.point != null) {
                return "追击最后已知位置 " + this.point.getX() + "," + this.point.getY() + ","
                        + this.point.getZ() + "（" + Math.round(this.range) + " 格内）";
            }
            return "追击实体 " + this.targetId + " 到 " + Math.round(this.range) + " 格内";
        }
    }
}
