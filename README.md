<div align="center">
  <img src="icon.png" width="128" alt="Numen × TACZ">

  <h1>Numen × TACZ</h1>

  <p>
    让 <b>Numen</b> 的 AI 同伴真正会用 <b>TACZ（永恒枪械工坊：零）</b> 的枪：<br>
    看见敌人、掏枪、瞄准、预判弹道、边打边移、打完换弹 —— 而且仍然听你的话。
  </p>

  [![CurseForge](https://img.shields.io/badge/CurseForge-Download-orange?style=for-the-badge&logo=curseforge)](https://www.curseforge.com/minecraft/mc-mods/numen-tacz-companions)

  <p>
    <img alt="Minecraft" src="https://img.shields.io/badge/Minecraft-1.20.1-62B47A?style=flat-square">
    <img alt="Forge" src="https://img.shields.io/badge/Forge-47.4.20-DB8C3E?style=flat-square">
    <img alt="Numen" src="https://img.shields.io/badge/Numen-%E2%89%A50.1.4.1-6C7FD8?style=flat-square">
    <img alt="TACZ" src="https://img.shields.io/badge/TACZ-%E2%89%A51.1.8-9B5DE5?style=flat-square">
    <img alt="License" src="https://img.shields.io/badge/License-MIT-3DA639?style=flat-square">
    <img alt="Status" src="https://img.shields.io/badge/Status-Beta-yellow?style=flat-square">
  </p>

  <p><b>中文</b> | <a href="#english">English summary</a></p>
</div>

---

> [!WARNING]
> **请不要把包含你自己 API Key 的整合包 / `config/` 目录发给任何人。**
> Numen 会把大模型 API Key **明文**保存在 `config/numen/providers.json`，导包时很容易一起带出去。
> 详细说明见下方 [安全须知](#安全须知)。如果已经发出去过，请立刻去厂商控制台**吊销并换新 Key**。

---

## 目录

- [✨ 核心特性](#核心特性)
- [⚠️ 前置依赖](#前置依赖)
- [🚀 快速上手](#快速上手)
- [🔑 大模型 API Key 配置](#大模型-api-key-配置)
- [💬 核心指令速查](#核心指令速查)
- [🔧 配置文件](#配置文件)
- [🛠 从源码构建](#从源码构建)
- [❓ 常见问题](#常见问题)
- [🔒 安全须知](#安全须知)
- [🔗 相关链接](#相关链接)
- [📄 License](#license) · [English](#english)

## 核心特性

原版 Numen 的同伴会「用」枪，但很多细节是断的：不知道弹匣里还有几发、不会算提前量、
被瞄准了还站着、打一枪要等大模型想半天。**Numen × TACZ 把这些补成一条完整的战斗链**：

| 能力 | 说明 |
|---|---|
| 🔫 **真枪实弹** | 自动 `draw / ADS / fire / bolt / reload`；换弹从背包真实扣备弹，不凭空生成子弹 |
| 🎯 **物理弹道** | 按子弹实际速度做两阶提前量迭代，打移动目标不是「瞄着旧位置开枪」 |
| 👀 **战场感官** | 每轮给模型注入 `<targets>`（id / 距离 / 血量 / 武器 / 是否瞄她 / 视线）、`<combat>`、`<gun>`、`<arsenal>`、`<vitals>` |
| 🧠 **战术 API** | 模型可调 `tacz.gun.fire_at / reload / equip`、`tacz.move.strafe / retreat / pursue`，以及坐标追击 |
| ⚡ **底层反射** | 挨枪 0~1 tick 横移 + 还击；**10 格内看到就开火**（不需要对方先瞄准）；背身中枪且找不到射手时**盲躲 + 扫视 + 最大半径索敌** |
| 🩸 **会怕死** | 低血撤退 3 秒后交还方向盘；床 / 重生锚绑定点复活；复活自动补满弹匣 |
| 🤝 **PVP 有分寸** | 默认只还手；`always` 主动打人；`anything` 连别的假人也打（带同意机制与防互杀熔断） |
| 🤐 **不话唠** | 战况简报默认「静默注入」，60 秒最多 4 条；战斗聊天硬闸口超 12 字截断、5 秒内重复静音 |
| 🛠 **可诊断** | `/taczt guard`、`/taczt reflex`、`/taczt pvp`、`/taczt chat`、`/taczt prompt status` 把「为什么没打」摊开 |

它的分层是：

```text
大模型（感知 + 决策）  →  战术任务（fire_at / pursue / strafe …）
        ↓                        ↓
   本能层（索敌 / 低血撤退）  →  肌肉层（TACZ 操作、物理弹道、横移）
```

## 前置依赖

| 组件 | 版本要求 | 必需 | 备注 |
|---|---|---|---|
| **Minecraft** | `1.20.1` | ✅ | 其它版本不支持 |
| **Forge** | `47.4.20`（`≥ 47`） | ✅ | 开发环境即 47.4.20 |
| **Numen** | `≥ 0.1.4.1` | ✅ | 同时需要 `numen` 与 `numen_api` 两个 mod id 都在 |
| **TACZ**（永恒枪械工坊：零） | `≥ 1.1.8` | ✅ | 开发环境 `1.20.1-1.1.8-hotfix` |
| Java | 17 | 仅**从源码构建**时需要 | 玩游戏时用启动器自带的即可 |

> 本模组**不包含** Numen / TACZ 的任何代码或资源，需要你自行安装这两个模组。
> 枪械、弹药、配件都来自 TACZ 及其枪包 —— 记得给同伴**背包里放弹药**，不然她换不了弹。

## 快速上手

### 下载

两种方式任选其一：

| 方式 | 适合谁 | 怎么做 |
|---|---|---|
| **① CurseForge（推荐）** | 想一键安装、用启动器管理模组 | 点击**页面顶部**的 CurseForge 徽章，或打开 [CurseForge 页面](https://www.curseforge.com/minecraft/mc-mods/numen-tacz-companions)，在网页或启动器里直接下载 |
| **② GitHub Releases** | 想拿到原始 `.jar`、或指定版本 | 到 [Releases](https://github.com/carlos623307/numen_tacz/releases/latest) 下载最新的 `numen_tacz-0.1.0.jar` |

> CurseForge 的版本可能比 GitHub Releases 稍晚一点；两边内容一致，随便装一个就行。

### 安装步骤

1. 用 Forge `1.20.1-47.4.20`（或 `≥ 47` 的同版本线）启动一次游戏，确保 `mods/` 目录存在。
2. 把 **Numen**、**TACZ** 放进 `mods/`。
3. 把本模组 `numen_tacz-0.1.0.jar` 放进 `mods/`。
4. 进游戏执行下面的命令，看到模组版本与 TACZ 版本即安装成功：

```text
/taczt ping
```

> **单人游戏**：客户端装即可（内置服务端同 JVM）。
> **多人服务器**：**服务端必须装**；客户端也建议装（聊天闸口在客户端生效，不装只会少这一层保护）。

### 30 秒上手

```text
/numen player summon 小焰      ← 召唤一个同伴（Numen 自带指令）
/taczt equip                  ← 把你手上的枪 + 两组弹药复制给最近的同伴
/taczt guard                  ← 看她现在「近战 / 远程」有什么、身体状态如何
/taczt shoot                  ← 让她对你准星指着的东西开一枪（先验证枪能响）
/taczt pvp retaliate          ← 有人打她 / 瞄她，她会自己还手（默认就是这个）
```

## 大模型 API Key 配置

本模组**不含**任何 Key，也不会替你填。大模型是 Numen 在管，配一次就行。

### 方式 A：游戏内设置（推荐）

1. 按 **`G`** → **设置** → **模型配置（Model Configs / Providers）**。
2. 新建一条：
   - **名称**：随便起，比如 `DeepSeek`
   - **接口协议**：选你买 Key 的那家（DeepSeek / OpenAI / Moonshot / 通义 / 豆包…）
   - **模型**：填厂商文档里的名字，比如 `deepseek-chat`
   - **API Key**：粘贴你的密钥
   - **Base URL**：一般留空
3. 点 **「检测」**：显示「连接成功」即可。
4. 保存 → 回到 `G` → **召唤**，把她的「模型配置」选成这一条。

### 方式 B：改配置文件

编辑 `config/numen/providers.json`：

```json
{
  "entries": [
    {
      "id": "prov_deepseek",
      "name": "DeepSeek",
      "provider": "deepseek",
      "model": "deepseek-chat",
      "api_key": "<YOUR_API_KEY>"
    }
  ]
}
```

改完重启游戏，并在她的编辑页选中这条配置。

> 💡 Key 去厂商控制台 → **API Keys / 密钥管理** 创建，大多以 `sk-` 开头。
> 老教程里让你改 `config/numen_api-common.toml` 的 `[openai]` 段 —— 新版实际读的是
> `providers.json` / 设置界面，只改老文件她可能还是「未绑定」。

## 核心指令速查

所有 `/taczt` 指令都由**玩家本人**在聊天栏输入。

| 你想…… | 指令 |
|---|---|
| 自检（模组 / Mixin / 手上的枪） | `/taczt ping`、`/taczt mixin`、`/taczt status` |
| 把枪和弹药给同伴 | `/taczt equip` |
| 单发试枪 / 指定目标 | `/taczt shoot`、`/taczt shoot <目标>` |
| 自动清场（一片怪连续打） | `/taczt fight` |
| 主动索敌开 / 关 | `/taczt auto on` / `/taczt auto off` |
| 看她能不能打（近战 / 远程 / 身体） | `/taczt guard` |
| **PVP 只还手（默认，推荐）** | `/taczt pvp retaliate` |
| **PVP 见人就打（慎用）** | `/taczt pvp always` |
| **连别的假人也打（训练场互殴）** | `/taczt pvp anything` |
| **同意 / 拒绝别人家的假人打她** | `/taczt pvp consent on` / `off` |
| **全部停火** | `/taczt pvp off` |
| PVP 全状态（策略 / 候选 / 拒绝原因 / 雷达 / 受击） | `/taczt pvp` |
| 反射诊断：为什么没开火 | `/taczt reflex` |
| 聊天闸口计数 / 重置 | `/taczt chat`、`/taczt chat reset` |
| 绑定点复活 + 复活换弹 | `/taczt respawn` |
| 立刻把战况简报推给她 | `/taczt prompt send [名字\|实体 id]` |
| 自动推送状态 / 开关 | `/taczt prompt status`、`/taczt prompt on\|off` |
| 强制战斗纪律（不许跑去挖矿） | `/taczt order on` / `/taczt order off` |
| 武器偏好 | `/taczt pref auto` / `ranged` / `melee` |
| 追击最后已知位置 | `/taczt pursue` |

> `pvp anything` = `always` + **同伴互打**（48 格内，含其他 Numen 假人）。
> 默认只允许**同一个主人**的假人互打；跨主人需要对方 `/taczt pvp consent on` 且主人在线。
> 同一对假人 5 分钟内互杀 3 次会**自动熔断**（防止无限互杀卡服），再输一次 `anything` 可解封。
> **她不会主动打你**（`pvp_ffa_owner=false`），除非你先动手。

完整手册（含所有子命令、默认值、验收流程、排错表）：[`TACZT_COMMANDS.md`](TACZT_COMMANDS.md)

## 配置文件

配置文件：`config/numen_tacz.properties`（首次启动自动生成；**启动时读一次**，用指令改会立即回写）。

```properties
# 战斗策略
auto_engage=true
pvp_engage=retaliate
pvp_range=48
pvp_retreat_hp=6
pvp_target_companions=false
pvp_companion_consent=true
pvp_ffa_kill_trip=3

# 10 格贴身雷达 / 受击盲躲
point_blank_reflex=true
point_blank_range=10
point_blank_min_hp=4
blind_evade_ticks=12

# 聊天与提示词（降本）
chat_guard=true
prompt_state_urgent=false
prompt_autosend_ticks=600
reflex_narrate=false
```

| 键 | 默认 | 作用 |
|---|---|---|
| `auto_engage` | `true` | 主动索敌总开关（关掉后她只打你明确下令的目标） |
| `pvp_engage` | `retaliate` | `off` / `retaliate` / `always` / `anything` |
| `pvp_range` | `48`（48~64） | PVP 感知与追击半径 |
| `pvp_retreat_hp` | `6` | HP ≤ 此值交给低血撤退 |
| `pvp_target_companions` | `false` | 同伴互打总开关 |
| `pvp_companion_consent` | `true` | 只允许同主人 / 已同意的同伴互打 |
| `pvp_ffa_kill_trip` | `3` | 5 分钟内 N 次互杀自动熔断（`0` = 关） |
| `point_blank_reflex` | `true` | **10 格贴身雷达**（`always` / `anything` 下看到就开火） |
| `point_blank_range` | `10` | 雷达触发半径（4~16） |
| `point_blank_min_hp` | `4` | HP ≤ 此值不强制开火 |
| `blind_evade_ticks` | `12` | 找不到射手时的盲躲时长（`0` = 关） |
| `chat_guard` | `true` | 聊天硬闸口（超长截断 / 过频静音） |
| `prompt_state_urgent` | `false` | 战况快照是否叫醒模型（`false` = 静默注入，省 Token） |
| `prompt_autosend_ticks` | `600` | 自动推送最小间隔（30 秒） |
| `reflex_narrate` | `false` | 是否发「反射旁白」事件 |

调回「话多但信息多」：`prompt_state_urgent=true`、`prompt_autosend_ticks=200`。
彻底安静：`chat_guard=true` + `reflex_narrate=false` + `/taczt prompt off`。

## 从源码构建

```bash
# 需要 JDK 17 + Gradle 8.5（仓库已带 Gradle Wrapper，首次运行会自动下载 8.5）
cd numen-tacz

# 先把 3 个编译依赖放进 libs/（见 numen-tacz/libs/README.md）
./gradlew build --console=plain      # Windows：.\gradlew.bat build --console=plain

# 产物：numen-tacz/build/libs/numen_tacz-0.1.0.jar
```

`libs/` 里的 Numen / TACZ jar **不随仓库分发**，只用于编译（`compileOnly`），
不会被打进成品 jar。版本对应关系见 [`numen-tacz/libs/README.md`](numen-tacz/libs/README.md)。

## 常见问题

<details>
<summary><b>她说「没有检测到 TACZ」/ 模型看不到 tacz 接口</b></summary>

看启动日志里的自检行：

```text
[numen_tacz] tacz 接口自检：tacz.gun=10 个函数，tacz.move=3 个函数
```

如果是 `0`，说明 TACZ 没加载或版本低于 `1.1.8`。TACZ 缺席时本模组会退化为「只注册生存状态」，不会崩。
</details>

<details>
<summary><b>她站在那不开枪</b></summary>

按顺序看：

1. `/taczt guard` —— 「近战 / 远程」是不是都是「无」？主手是不是枪？背包有备弹吗？
2. `/taczt reflex` —— 有 `上次阻止=` 吗？被什么拦住了（模型任务 / 低血 / 冷却）？
3. `/taczt pvp` —— 策略是不是 `off`？候选是不是 0？有没有「拒绝原因」（距离 / 未同意 / 击杀抑制）？
4. 物理问题：视线被挡、弹道够不到、目标在 64 格外。
</details>

<details>
<summary><b>PVP 时话太多、Token 烧得太快</b></summary>

默认已经压到很低：战况快照「静默注入」（不单独开一轮）、60 秒最多 4 条、战斗聊天超 12 字截断。
还想更省：`prompt_quiet_budget=2`、`prompt_autosend_ticks=1200`，或者 `/taczt prompt off`
（关掉自动简报，只保留她的本能战斗）。`/taczt prompt status` 能看到本场推了几条、丢了几条。
</details>

<details>
<summary><b>她会打村民 / 我的狗吗？</b></summary>

默认权限规则是 `attack(!owned & !named & !villager)`：**有主人、有名字、村民都不打**（会先问你）。
你可以用 Numen 的权限规则进一步收紧；主人规则里显式 `DENY attack(...)` 时本模组**不会覆盖**。
</details>

<details>
<summary><b>会被服务器判定为作弊吗？</b></summary>

她是一个正常的服务端玩家实体，用正常的枪械伤害。但**自动化 PVP 在部分服务器是违规的** ——
上服前先问管理员，别拿本模组去公开服打人。
</details>

## 安全须知

1. **本模组不收集、不上传任何数据**，也不包含任何 API Key。
   所有大模型请求都由 Numen 直接发往**你自己配置的**服务商。
2. **API Key 是明文存放的**：`config/numen/providers.json` 里的 `api_key` 字段没有加密。
3. **导出整合包 / 发 Release / 传网盘前**，务必删除或排除：

   ```text
   config/            ← 尤其是 config/numen/providers.json
   logs/
   crash-reports/
   saves/
   options.txt
   ```

4. **不要把带 Key 的整合包发给朋友**。如果已经发过，请立刻去厂商控制台
   **吊销旧 Key → 生成新 Key**（旧 Key 视同泄露）。
5. 发截图 / 日志前也扫一眼：聊天栏、`latest.log`、`providers.json` 都可能带 Key 或隐私信息。
6. 本仓库已通过 `.gitignore` 排除 `config/`、`logs/`、`saves/`、`build/` 等目录；
   提交前建议再跑一次密钥扫描（如 `gitleaks` / `trufflehog`）。

## 相关链接

| 链接 | 说明 |
|---|---|
| [CurseForge](https://www.curseforge.com/minecraft/mc-mods/numen-tacz-companions) | 下载与自动更新（推荐普通玩家） |
| [GitHub Releases](https://github.com/carlos623307/numen_tacz/releases) | 原始 `.jar` 与版本历史 |
| [GitHub Issues](https://github.com/carlos623307/numen_tacz/issues) | 反馈 Bug / 提建议（附 `/taczt reflex` 输出会更快） |
| [`TACZT_COMMANDS.md`](TACZT_COMMANDS.md) | 完整指令手册（子命令、默认值、验收、排错） |
| [`PLAYER_GUIDE.md`](PLAYER_GUIDE.md) | 玩家图文教程：召唤、给枪、配 Key |
| [`PLAYER_COMMANDS.md`](PLAYER_COMMANDS.md) | 玩家常用指令速查 |

> 依赖的 **Numen** 与 **TACZ** 请在 CurseForge 搜索同名模组获取；本仓库不分发它们的代码与资源。

## 致谢与免责声明

- 感谢 **Numen** 作者提供的 AI 同伴框架与插件 API。
- 感谢 **TACZ（永恒枪械工坊：零）** 作者提供的枪械系统。
- 本模组是**非官方**扩展，与上述两个模组的作者无关，也未获得其背书。
- 枪械模型 / 音效 / 数据均来自 TACZ 及其枪包，本仓库**不再分发**这些资源。
- 当前为 **0.1.0 内测版**：接口与默认值仍可能调整，欢迎 Issue / PR。

## License

本模组以 **MIT** 协议开源，见 [`LICENSE`](LICENSE)。
Numen 与 TACZ 的代码 / 资源遵循它们各自的协议。

---

## English

**Numen × TACZ** is a Forge 1.20.1 add-on that teaches Numen's AI companions to actually fight
with TACZ (Timeless and Classics Zero) guns: real magazines and reserve ammo, physical bullet
ballistics with lead prediction, per-turn battlefield perception (`<targets>`, `<gun>`,
`<vitals>`, `<battle_order>`), tactical APIs (`tacz.gun.fire_at`, `tacz.move.strafe/retreat/pursue`),
and low-level reflexes — dodge-and-return-fire on the same tick you are shot, a **10-block
point-blank radar** that opens fire without waiting to be aimed at, and a **blind-evade** state that
snap-turns toward the bullet's origin when the shooter cannot be resolved.

Requires: Minecraft 1.20.1, Forge ≥ 47, Numen ≥ 0.1.4.1, TACZ ≥ 1.1.8 (client **and** server
recommended). Build with JDK 17 + Gradle 8.5 (wrapper included) after placing the three
compile-only jars in `numen-tacz/libs/`.

> ⚠️ Numen stores your LLM API key **in plaintext** at `config/numen/providers.json`.
> Never ship your `config/` folder or a modpack containing it. If leaked, rotate the key.

MIT licensed. Not affiliated with the Numen or TACZ authors.
