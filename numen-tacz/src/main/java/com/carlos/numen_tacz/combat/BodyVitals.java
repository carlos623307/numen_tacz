package com.carlos.numen_tacz.combat;

import com.carlos.numen_tacz.NumenTacz;
import com.dwinovo.numen.entity.NumenPlayer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * 每轮注入给大模型的「身体状态」片段：血量 / 饥饿 / 饱和度，以及该不该吃饭。
 *
 * <h2>为什么需要它</h2>
 * numen 的 {@code RuntimeState} 只把 <b>背包、效果、坐骑、插件片段</b> 拼进提示词，
 * <b>不包含血量和饥饿</b>（{@code BodySnapshot} 里明明有 foodLevel/saturation，但没有渲染）。
 * 结果就是：她 HP 只剩 8/20、饥饿 16/20 时，模型完全不知道 —— 只有等 numen 的
 * {@code pollGotHungry()} 在饥饿 ≤ 6 时发一次事件，或者主人亲口说「吃东西啊」。
 *
 * <p>这个片段让每一轮对话（无论是聊天、反射事件还是任务结束触发的轮次）都带上：
 * <pre>
 * &lt;vitals hp="8.0" max_hp="20.0" hunger="16/20" saturation="0.0" need_eat="true"/&gt;
 * &lt;eat_hint&gt;HP 8.0/20 and hunger 16/20: HP only regenerates at hunger 18/20 …
 *    Eat minecraft:cooked_beef now: numen.inv.eat("minecraft:cooked_beef").&lt;/eat_hint&gt;
 * </pre>
 *
 * <p>只在服务器主线程调用（{@code CompanionStateWatch} 里），不改任何游戏状态。
 */
public final class BodyVitals {
    /** 饥饿到这个值就别再拖了（原版 18 才回血；10 已经明显偏低）。 */
    private static final int HUNGRY_LEVEL = 10;
    /** 低于总血量的这个比例算「带伤」。 */
    private static final float WOUNDED_RATIO = 0.6F;

    /** 每具身体上一次的「该不该吃饭」，只在状态翻转时打一条日志（不刷屏）。 */
    private static final Map<UUID, Boolean> NEED_EAT = new HashMap<>();

    private BodyVitals() {
    }

    /** {@code contributeBodyState} 的回调。出错就返回空串，绝不阻塞状态同步。 */
    public static String describe(NumenPlayer her) {
        try {
            FoodData food = her.getFoodData();
            int hunger = food.getFoodLevel();
            float saturation = food.getSaturationLevel();
            float hp = her.getHealth();
            float maxHp = her.getMaxHealth();
            boolean wounded = hp <= maxHp * WOUNDED_RATIO;
            // 回血要么靠饥饿 ≥ 18，要么靠饱和度 > 0；所以「带伤 + 饥饿 < 18」一定要吃。
            boolean needEat = hunger <= HUNGRY_LEVEL || (wounded && hunger < 18);
            // 不需要吃饭时不必扫背包找「最该吃的」——这个片段每 10 tick 就会算一次。
            Item best = needEat ? bestFood(her) : null;
            noteTransition(her, needEat, hp, maxHp, hunger, best);

            StringBuilder out = new StringBuilder(220);
            out.append("<vitals hp=\"").append(fmt(hp))
                    .append("\" max_hp=\"").append(fmt(maxHp))
                    .append("\" hunger=\"").append(hunger).append("/20\"")
                    .append(" saturation=\"").append(fmt(saturation)).append('"');
            if (best != null) {
                out.append(" best_food=\"").append(itemId(best)).append('"');
            }
            if (needEat) {
                out.append(" need_eat=\"true\"");
            }
            out.append("/>");

            if (needEat) {
                out.append("<eat_hint>");
                if (wounded && hunger < 18) {
                    out.append("You are at ").append(fmt(hp)).append('/').append(fmt(maxHp))
                            .append(" HP with hunger ").append(hunger)
                            .append("/20: HP only regenerates at hunger 18/20 or more (or from saturation).");
                } else {
                    out.append("Hunger is ").append(hunger).append("/20 and still dropping.");
                }
                if (best != null) {
                    out.append(" Eat ").append(itemId(best)).append(" now: numen.inv.eat(\"")
                            .append(itemId(best)).append("\").");
                } else {
                    out.append(" You carry no safe food — get some before you fight or travel.");
                }
                out.append(" Do it before the next fight; do not wait to be asked.");
                out.append("</eat_hint>");
            }
            return out.toString();
        } catch (RuntimeException broken) {
            // 状态片段算不出来，不能影响 numen 的 prompt 组装
            return "";
        }
    }

    /** 一行给人看的状态，给 {@code /taczt guard} 用。 */
    public static String summary(NumenPlayer her) {
        try {
            int hunger = her.getFoodData().getFoodLevel();
            float hp = her.getHealth();
            float maxHp = her.getMaxHealth();
            boolean wounded = hp <= maxHp * WOUNDED_RATIO;
            boolean needEat = hunger <= HUNGRY_LEVEL || (wounded && hunger < 18);
            return String.format(Locale.ROOT, "hp %.1f/%.1f · 饥饿 %d/20%s",
                    hp, maxHp, hunger, needEat ? "（该吃饭）" : "");
        } catch (RuntimeException broken) {
            return "读不到";
        }
    }

    /** 状态翻转时打一条日志：这是「模型到底知不知道」的唯一直接证据。 */
    private static void noteTransition(NumenPlayer her, boolean needEat, float hp, float maxHp,
                                       int hunger, Item best) {
        Boolean before = NEED_EAT.put(her.getUUID(), needEat);
        if (needEat && !Boolean.TRUE.equals(before)) {
            NumenTacz.LOG.info("[numen_tacz] 身体状态提示：{} hp {}/{}、饥饿 {}/20 → 已提示模型先吃饭{}",
                    her.getName().getString(), fmt(hp), fmt(maxHp), hunger,
                    best == null ? "（背包里没有安全食物）" : "（推荐 " + itemId(best) + "）");
        } else if (!needEat && Boolean.TRUE.equals(before)) {
            NumenTacz.LOG.info("[numen_tacz] 身体状态恢复：{} hp {}/{}、饥饿 {}/20，不再提示吃饭",
                    her.getName().getString(), fmt(hp), fmt(maxHp), hunger);
        }
    }

    /**
     * 背包里最值得吃的那一个：营养最高、且没有负面效果（腐肉/生鸡肉/河豚不会被她推荐）。
     *
     * <p>只在真正需要吃饭时才会被调用一次（每 10 tick 最多一次），背包扫描可以接受。
     */
    private static Item bestFood(NumenPlayer her) {
        Item best = null;
        int bestScore = -1;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = her.getInventory().getItem(slot);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            FoodProperties food = stack.getItem().getFoodProperties();
            if (food == null || hasHarmfulEffect(food)) {
                continue;
            }
            int score = food.getNutrition() * 100 + Math.round(food.getSaturationModifier() * 10.0F);
            if (score > bestScore) {
                bestScore = score;
                best = stack.getItem();
            }
        }
        ItemStack offhand = her.getOffhandItem();
        FoodProperties food = offhand.getItem().getFoodProperties();
        if (food != null && !hasHarmfulEffect(food)) {
            int score = food.getNutrition() * 100 + Math.round(food.getSaturationModifier() * 10.0F);
            if (score > bestScore) {
                best = offhand.getItem();
            }
        }
        return best;
    }

    /** 腐肉/生鸡肉/河豚/蜘蛛眼之类带负面效果的食物不推荐。 */
    private static boolean hasHarmfulEffect(FoodProperties food) {
        return food.getEffects().stream()
                .anyMatch(pair -> !pair.getFirst().getEffect().isBeneficial());
    }

    private static String itemId(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).toString();
    }

    private static String fmt(float value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
