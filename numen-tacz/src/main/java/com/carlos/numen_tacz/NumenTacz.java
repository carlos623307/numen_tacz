package com.carlos.numen_tacz;

import com.carlos.numen_tacz.api.TaczApi;
import com.carlos.numen_tacz.combat.AutoEngage;
import com.carlos.numen_tacz.combat.BattleOrder;
import com.carlos.numen_tacz.combat.BodyVitals;
import com.carlos.numen_tacz.combat.CombatAwareness;
import com.carlos.numen_tacz.combat.CombatDirector;
import com.carlos.numen_tacz.combat.CombatReflex;
import com.carlos.numen_tacz.combat.CombatSession;
import com.carlos.numen_tacz.combat.CompanionTargets;
import com.carlos.numen_tacz.combat.PvpMemory;
import com.carlos.numen_tacz.combat.PvpSurvival;
import com.carlos.numen_tacz.command.PromptRelay;
import com.carlos.numen_tacz.command.TaczCommand;
import com.carlos.numen_tacz.config.TaczConfig;
import com.carlos.numen_tacz.gun.DebugFight;
import com.carlos.numen_tacz.gun.ShotQueue;
import com.carlos.numen_tacz.gun.TaczGate;
import com.carlos.numen_tacz.respawn.RespawnAnchor;
import com.carlos.numen_tacz.respawn.RespawnReload;
import com.carlos.numen_tacz.tactical.MoveApi;
import com.carlos.numen_tacz.tactical.TacticalTasks;
import com.dwinovo.numen.api.NumenPlugins;
import com.dwinovo.numen.sdk.ApiRegistry;
import com.dwinovo.numen.task.BrainChains;
import com.dwinovo.numen.task.reflex.ReflexRegistry;
import com.mojang.logging.LogUtils;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;

/**
 * Numen x TACZ 附属模组的入口。
 *
 * <p>本模组不改动 numen 本体，只是作为第三方插件挂上去：
 * 一半能力走 numen 公开的 {@code NumenPlugins} API，一半通过 Mixin 注入战斗任务。
 *
 * <p><b>构造器签名有讲究</b>：Forge 1.20.1 的 {@code FMLModContainer.constructMod()}
 * 只会尝试 `getDeclaredConstructor(FMLJavaModLoadingContext.class)`，找不到再退回无参构造器；
 * 传别的参数（比如 {@code IEventBus}）会直接抛
 * {@code NoSuchMethodException: <init>()} 把整个游戏启动搞崩。
 *
 * <p>注册分两步：
 * <ol>
 *   <li>构造期：配置 + 命令 + 两个调试 tick 监听；</li>
 *   <li>{@code FMLCommonSetupEvent}：{@code tacz.gun.*} 大模型 API 与主动索敌本能
 *       （要等所有 mod 都加载完，{@code NumenPlugins} 才不会撞车）。</li>
 * </ol>
 */
@Mod(NumenTacz.MOD_ID)
public final class NumenTacz {
    public static final String MOD_ID = "numen_tacz";
    public static final Logger LOG = LogUtils.getLogger();

    /** 主动索敌本能的内置顺序：numen 的 mob_defense 是 30，Unstuck 是 50，我们插在中间。 */
    private static final int REFLEX_ORDER = 35;

    public NumenTacz(FMLJavaModLoadingContext context) {
        LOG.info("[numen_tacz] 载入：numen={} numen_api={} tacz={}",
                versionOf("numen"), versionOf("numen_api"), versionOf("tacz"));

        try {
            TaczConfig.load();
        } catch (Throwable broken) {
            // 配置读不出来也要能进游戏
            LOG.error("[numen_tacz] 读取配置失败，本次用默认值", broken);
        }

        MinecraftForge.EVENT_BUS.addListener(NumenTacz::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(ShotQueue::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(DebugFight::onServerTick);
        // PVP 目标记忆：玩家打过她 / 模型正在打玩家，与 TACZ 无关
        MinecraftForge.EVENT_BUS.addListener(PvpMemory::onServerTick);
        // 自动换弹依赖 TACZ；没有 TACZ 时不加载这个类（避免 NoClassDefFoundError）
        boolean taczForReload = TaczGate.present();
        if (taczForReload) {
            MinecraftForge.EVENT_BUS.addListener(RespawnReload::onServerTick);
            // P0-Debug：反射结束时把 <targets>/<gun> 战况简报推给大模型（只读反射状态，不碰战斗逻辑）
            PromptRelay.install();
            // P0-Debug：宏观指令（pvp always / 持续交战）下纠正「跑去干别的」的模型任务
            BattleOrder.install();
        }
        LOG.info("[numen_tacz] 战况简报推送（/taczt prompt send|toggle）：{}",
                taczForReload ? "已注册（TACZ 在场）" : "跳过（没有 TACZ）");
        LOG.info("[numen_tacz] 战斗指令校验（/taczt order）：{}",
                taczForReload ? "已注册（pvp always / 持续交战时强制继续交战）" : "跳过（没有 TACZ）");
        LOG.info("[numen_tacz] 复活自动换弹：{}", taczForReload ? "已注册（TACZ 在场）" : "跳过（没有 TACZ）");

        context.getModEventBus().addListener(NumenTacz::onCommonSetup);

        // P3 调试：/taczt prompt 的“精确版”必须在客户端注册（大模型循环在 client）。
        // 专用服不加载这个类，服务端仍保留同名子命令作为兜底。
        if (FMLEnvironment.dist == Dist.CLIENT) {
            try {
                Class.forName("com.carlos.numen_tacz.client.PromptCommand")
                        .getMethod("install")
                        .invoke(null);
            } catch (Throwable broken) {
                LOG.error("[numen_tacz] 注册客户端 /taczt prompt 失败（服务端兜底仍可用）", broken);
            }
        }
    }

    private static void onCommonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(NumenTacz::installCompanionApi);
    }

    /**
     * 注册 {@code tacz.gun.*} 与主动索敌本能。
     *
     * <p>这里**绝不能**让异常逃出去：FMLCommonSetupEvent 的 enqueueWork 里抛出任何东西，
     * FML 都会把它变成 ModLoadingException 直接崩游戏。所以两件事各自兜底到 Throwable，
     * 失败只记日志 —— 即使 numen_api 的版本对不上，枪本身仍然能用。
     */
    private static void installCompanionApi() {
        boolean detected;
        try {
            detected = TaczGate.present();
        } catch (Throwable broken) {
            LOG.error("[numen_tacz] 检测 TACZ 失败，只注册生存状态片段", broken);
            detected = false;
        }
        final boolean withGuns = detected;

        try {
            NumenPlugins.register("tacz", numen -> {
                // P0（2026-11-22）：每个 install 单独兜底。以前 TaczApi.install 抛异常会把
                // 后面的 MoveApi/反射/会话全部跳过（tacz 命名空间整体消失），模型连 fire_at 都没有。
                safeInstall("身体状态 <vitals>", () -> numen.contributeBodyState(BodyVitals::describe));
                // P3：目标摘要（名字/距离/血量/武器/是否瞄她），与 TACZ 无关也注册；
                // 没有 TACZ 时 weapon 退化为普通物品 id。
                safeInstall("战场感知 <targets>", () -> numen.contributeBodyState(CombatAwareness::describe));
                // P0-Debug：宏观战斗指令（pvp always / 持续交战）——模型每轮都能看到「必须交战」
                safeInstall("战斗指令 <battle_order>", () -> numen.contributeBodyState(BattleOrder::describe));
                // 与 TACZ 无关：死亡后优先在床/重生锚复活（P2）。
                safeInstall("绑定点重生", () -> RespawnAnchor.install(numen));
                // 与 TACZ 无关：记录玩家 PVP 威胁（P1）
                safeInstall("PVP 记忆", () -> PvpMemory.install(numen));
                // Q1（2026-11-29）：同伴互打的同意/击杀抑制/熔断 + 死亡归因。
                // 必须在 PvpMemory 之后注册：PvpMemory 死亡时会清 lastHurtByMob，
                // 我们的归因走自己的 HURT 缓存，不依赖那个字段的残留。
                safeInstall("同伴互打判定", () -> CompanionTargets.install(numen));
                if (withGuns) {
                    safeInstall("tacz.gun API", () -> TaczApi.install(numen));
                    safeInstall("tacz.move API", () -> MoveApi.install(numen));
                    safeInstall("战斗反射", () -> CombatReflex.install(numen));
                    safeInstall("持续交战会话", () -> CombatSession.install(numen));
                }
            });
            LOG.info("[numen_tacz] 已注册生存/战场状态片段（hp / hunger / saturation / <targets>）+ 绑定点重生{}",
                    withGuns
                            ? "，以及 tacz.gun.* / tacz.move.*（fire_at / reload / strafe / retreat / pursue）"
                                    + "、战斗反射与复活自动换弹"
                            : "；没有 TACZ，跳过枪械 API、战术移动与战斗反射");
        } catch (Throwable broken) {
            LOG.error("[numen_tacz] 注册 tacz 插件失败（枪械接口 / 生存状态片段不可用）", broken);
        }

        if (!withGuns) {
            return;
        }

        try {
            BrainChains.register(REFLEX_ORDER, AutoEngage::new);
            ReflexRegistry.register(new AutoEngage());
            LOG.info("[numen_tacz] 已注册主动索敌本能（id={}，顺序 {}）", AutoEngage.ID, REFLEX_ORDER);

            // P1：低血 PVP 撤退，顺序 26（Flee 25 之后、MobDefense 30 之前）。
            // 只撤 3 秒，之后交还方向盘，避免底层长期抢占。
            BrainChains.register(26, PvpSurvival::new);
            ReflexRegistry.register(new PvpSurvival());
            LOG.info("[numen_tacz] 已注册 PVP 低血撤退本能（id={}，顺序 26）", PvpSurvival.ID);

            // P3：战斗反射，顺序 24。正常血量时先抢 0.5 秒做加速+跳跃横移；
            // 有效血量 ≤8 时 CombatReflex 自己让位，Flee(25)/PvpSurvival(26) 仍优先。
            BrainChains.register(24, CombatReflex::new);
            ReflexRegistry.register(new CombatReflex());
            LOG.info("[numen_tacz] 已注册底层战斗反射（id={}，顺序 24，重伤让位给 Flee）", CombatReflex.ID);

            // P3 多轮：持续交战会话，顺序 28（Flee 25 / PvpSurvival 26 / CombatReflex 24 仍优先）。
            // 目标死亡后进入 10 秒警戒，复活/新敌人自动重锁；模型 engage 未取消时一直持续。
            BrainChains.register(28, CombatDirector::new);
            ReflexRegistry.register(new CombatDirector());
            LOG.info("[numen_tacz] 已注册持续交战驱动器（id={}，顺序 28）", CombatDirector.ID);
        } catch (Throwable broken) {
            LOG.error("[numen_tacz] 注册战斗本能失败（枪仍可用）", broken);
        }

        try {
            TacticalTasks.register();
            LOG.info("[numen_tacz] 已注册战术任务工厂（fire_at / reload / strafe / retreat / pursue）");
        } catch (Throwable broken) {
            LOG.error("[numen_tacz] 注册战术任务工厂失败（tacz.gun.fire_at / tacz.move.* 会不可用）", broken);
        }

        logTaczApiStatus();
    }

    /** 每个插件步骤单独兜底：一步失败不能连坐其它接口。 */
    private static void safeInstall(String what, Runnable step) {
        try {
            step.run();
        } catch (Throwable broken) {
            LOG.error("[numen_tacz] {} 安装失败（已跳过这一步，其它接口继续）", what, broken);
        }
    }

    /**
     * 注册后自检：把 tacz 命名空间里真正注册成功的函数数量打进日志。
     *
     * <p>2026-11-22 的 P0 就是「某个返回类型没有 codec → 整个 gun 组回滚」；
     * 当时只有一条异常栈，没有一眼可见的「模型现在能看到几个 tacz 函数」。
     */
    private static void logTaczApiStatus() {
        try {
            long gun = ApiRegistry.functions().stream()
                    .filter(fn -> "tacz.gun".equals(fn.groupName())).count();
            long move = ApiRegistry.functions().stream()
                    .filter(fn -> "tacz.move".equals(fn.groupName())).count();
            LOG.info("[numen_tacz] tacz 接口自检：tacz.gun={} 个函数，tacz.move={} 个函数", gun, move);
            if (gun == 0 || move == 0) {
                LOG.error("[numen_tacz] tacz 命名空间不完整（gun={}，move={}）：模型将无法调用缺失的那一组",
                        gun, move);
            }
        } catch (Throwable broken) {
            LOG.warn("[numen_tacz] 读取 API 注册表失败（不影响游戏）：{}", broken.toString());
        }
    }

    private static void onRegisterCommands(RegisterCommandsEvent event) {
        TaczCommand.register(event.getDispatcher());
    }

    public static String versionOf(String modId) {
        return ModList.get().getModContainerById(modId)
                .map(container -> container.getModInfo().getVersion().toString())
                .orElse("未安装");
    }
}
