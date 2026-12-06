package com.carlos.numen_tacz.tactical;

import com.dwinovo.numen.sdk.Doc;
import java.util.Locale;

/**
 * 战术 API 的返回类型。
 *
 * <p>单独一个文件是为了让 {@code tacz.gun.*} 与 {@code tacz.move.*} 共用同一套结果结构；
 * 任务是异步的（{@code Job}）还是阻塞的（{@code Pending}）不影响返回字段。
 */
public final class TacticalResults {
    private TacticalResults() {
    }

    /** 一轮点射的结果。 */
    @Doc("What a burst did: shots fired, hits confirmed, and the gun after it.")
    public record Fired(
            @Doc("Shots that actually left the barrel.") int shotsFired,
            @Doc("Shots whose damage was confirmed (4-tick health check).") int hits,
            @Doc("The gun used, e.g. tacz:p90; empty when none.") String gun,
            @Doc("Rounds left in the gun after the burst.") int magazine,
            @Doc("Loose ammo of the same caliber after the burst.") int reserve,
            @Doc("True when the target died during the burst.") boolean targetDead) {
        public String summary() {
            String percent = shotsFired <= 0 ? "0%" : Math.round(hits * 100.0F / shotsFired) + "%";
            return "射出 " + shotsFired + " 发 / 命中 " + hits + "（" + percent + "），"
                    + (gun == null || gun.isBlank() ? "没有枪" : gun)
                    + " 弹匣 " + magazine + " 备弹 " + reserve
                    + (targetDead ? "，目标已击杀" : "");
        }
    }

    /** 一次主动换弹的结果。 */
    @Doc("What a reload did: the gun and its magazine before/after.")
    public record Reloaded(
            @Doc("The gun reloaded.") String gun,
            @Doc("Rounds in the magazine before the reload.") int magazineBefore,
            @Doc("Rounds in the magazine after the reload.") int magazineAfter,
            @Doc("Loose ammo left after the reload.") int reserve) {
        public String summary() {
            return gun + " 换弹：" + magazineBefore + " → " + magazineAfter + "（备弹 " + reserve + "）";
        }
    }

    /** 一次移动（横移/后撤/追击）的结果。 */
    @Doc("What a tactical movement did.")
    public record Moved(
            @Doc("strafe, retreat or pursue.") String action,
            @Doc("Blocks covered (horizontal for strafe/retreat, distance to the target for pursue).") double distance,
            @Doc("Ticks the movement took.") int ticks,
            @Doc("A short human-readable note, empty when nothing needs saying.") String note) {
        public String message() {
            String tail = note == null || note.isBlank() ? "" : "（" + note + "）";
            return action + " 完成：" + String.format(Locale.ROOT, "%.1f", distance)
                    + " 格 / " + (ticks / 20.0D) + " 秒" + tail;
        }
    }
}
