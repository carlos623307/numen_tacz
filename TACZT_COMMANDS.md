# `/taczt` 全量指令手册（numen × TACZ 附属）

> 适用产物：`numen-tacz/build/libs/numen_tacz-0.1.0.jar` —— **298,058 字节，2026-11-21 18:28 构建**
> 环境：Forge **1.20.1-47.4.20** / JDK17 / numen **0.1.4.1** / TACZ **1.20.1-1.1.8-hotfix**
> 本版新增：`/taczt prompt send [名字|实体id|UUID]`、`/taczt order`、**API 结果编码防崩网**（`/taczt mixin` 可见）。

---

## 0. 使用前提（先看这几条，能省一半排查时间）

| 前提 | 说明 |
|---|---|
| **必须由玩家执行** | 所有 `/taczt` 子命令都走 `source.getPlayerOrException()`；控制台/命令方块会失败 |
| **「最近的同伴」** | 除特别说明，命令作用于**你 64 格内最近的 `NumenPlayer`**（`COMPANION_RANGE=64`） |
| **需要 TACZ** | 枪械类命令（`status/equip/shoot/fight/status` 等）在没装 TACZ 时会报「没有检测到 TACZ」 |
| **客户端 vs 服务端** | `/taczt prompt` 在**客户端**有精确版（完整请求），其余子命令在**服务端**。客户端命令会遮蔽同名服务端命令，所以 `prompt` 的 5 个管理子命令由客户端自动转发 |
| **单机 / 专用服** | 单机（内置服务器）两者都在；专用服只需服务端装本 mod，客户端命令不存在时服务端树照常可用 |
| **不写整合包目录** | 构建产物需要你手动复制：`Copy-Item` 到 `...\mods\`（见 §8） |

---

## 1. 自检与状态（最先跑这三条）

### `/taczt ping`
- **含义**：模组是否加载，并打印 numen / TACZ 版本。
- **示例**：`/taczt ping`
- **返回**：`pong —— 模组已加载（numen=…，tacz=…）`
- **日志**：`/taczt ping 被执行`

### `/taczt mixin`
- **含义**：Mixin 注入自检（战斗任务注入 + FleeChain 注入）。
- **示例**：`/taczt mixin`
- **返回**：每行一个 Mixin 的 OK/FAIL；返回 0 表示没注入成功。
- **日志**：MixinProbe 摘要
- **备注**：没注入 → 战斗集成不可能生效，先查 `numen_tacz.mixins.json` 是否写进 `MANIFEST.MF` 的 `MixinConfigs`。

### `/taczt status`
- **含义**：看**你自己**主手那把枪的弹匣/备弹/RPM/弹速/抬枪时间；主手不是枪时列出你背包里的枪。
- **示例**：`/taczt status`
- **默认**：无（只读）
- **备注**：看的是**玩家自己**，不是同伴；想看同伴的枪用 `/taczt pvp`（含 `火力=`）或 `/taczt prompt status`。

---

## 2. 装备与武器偏好

### `/taczt equip`
- **含义**：把你**主手**的 TACZ 枪复制一把给最近的同伴，并附带 **2 组**同口径弹药；随后把同伴切到该枪。
- **示例**：先手持 `tacz:p90`，再 `/taczt equip`
- **返回**：`已把 tacz:p90 给 <名字>（槽位 N，附带 K 组弹药）`
- **失败**：你主手不是枪 / 64 格内没同伴 / 同伴背包满
- **默认**：2 组弹药（`GunStack.copyAmmoTo(..., 2)`）

### `/taczt pref`
- **含义**：查看最近同伴的**武器偏好**（auto / ranged / melee）。
- **示例**：`/taczt pref`
- **返回**：`<名字> 的武器偏好：…（默认 auto）`

### `/taczt pref <auto|ranged|melee>`
- **含义**：设置最近同伴的武器偏好（按假人 UUID 保存，运行期生效）。
- **示例**：`/taczt pref melee`（让她收枪拔剑）、`/taczt pref ranged`
- **默认**：`default_preference=auto`
- **备注**：`melee` 只影响武器裁决；PVP 里仍受 P1+ 愤怒值/权限约束。

---

## 3. 开枪调试（绕过模型，手把手验证枪）

### `/taczt shoot`
- **含义**：让最近同伴对**你准星指着的实体**开一枪；准星没指到实体时退回「同伴 32 格内最近的敌对生物」。
- **示例**：准星对准僵尸 → `/taczt shoot`
- **返回**：`<名字> 正在用 tacz:p90 瞄准 <目标>（准星，距离 N 格）…`，之后每条命中结果单独一行。
- **默认**：准星检测距离 `LOOK_RANGE=32`；射击队列上限 `8` 发
- **备注**：走 `ShotQueue`（单发、带伤害确认）；目标中途死亡会取消剩余射击（防鞭尸）。

### `/taczt shoot <target>`
- **含义**：指定实体（选择器）让最近同伴打一枪。
- **示例**：`/taczt shoot @e[type=zombie,limit=1]`
- **限制**：不能打你自己或同伴自己；主手没枪会提示先 `/taczt equip`。

### `/taczt fight`
- **含义**：调试战斗——直接给最近同伴造一个「攻击最近敌对生物」的战斗任务，**绕过模型与本能**，一轮打完（最多 10 轮 / 4 分钟）自动找下一个。
- **示例**：`/taczt fight`
- **前置**：Mixin 已注入（`/taczt mixin` 返回 1）；TACZ 在场
- **备注**：同一时间只允许一场（`DebugFight.busy()`）；这是验证「切枪/连发/击杀/近战退化」的标准手段。

---

## 4. 本能、PVP 与反射（战斗行为）

### `/taczt auto`
- **含义**：主动索敌总开关状态 + 当前本能判定 + 附近 24 格敌对生物数。
- **示例**：`/taczt auto`
- **返回**：`主动索敌：开 ｜ <本能状态> ｜ 附近 24 格敌对生物 N 个`

### `/taczt auto on` / `/taczt auto off`
- **含义**：全局开/关主动索敌（写回配置）。
- **示例**：`/taczt auto off`
- **默认**：`auto_engage=true`
- **备注**：`off` 只停「主动索敌」，不影响模型显式下令的战斗。

### `/taczt guard`
- **含义**：本能层总览：`AutoEngage.guardState` + 身体（HP/饥饿）+ 武器偏好 + 附近敌人 + **numen 眼里她拿的什么武器** + **Flee 判定**。
- **示例**：`/taczt guard`
- **用途**：排查「为什么她没开枪」时先看这条（numen 眼里是不是「近战=无 远程=无」）。

### `/taczt pvp`
- **含义**：PVP 全状态一行：策略、主动索敌、本能、目标记忆、候选数、低血撤退、**战斗反射**、**当前火力模式**、持续交战轮次、当前任务。
- **示例**：`/taczt pvp`
- **返回示例**：
  `PVP 策略=retaliate ｜ 主动索敌=开 ｜ … ｜ 战斗反射=交战中（已开火 12 发） ｜ 火力=持续到空/死（上限 160t） ｜ 持续交战=explicit → Steve，第 2 轮交战中`

### `/taczt pvp <off|retaliate|always|anything|stop>`
- **含义**：切换 PVP 策略（写回配置）。
  - `off`：不还手；并清空 PvpMemory、停止自动还手、结束持续交战会话（等同于 `stop`）
  - `retaliate`（默认）：只还手（被打/被瞄准/越过枪械线）
  - `always`：主动打 PVP 候选
  - **`anything`（2026-11-29 Q1）**：`always` + **同伴互打**（48 格内，含其他 Numen 假人）。
    等价于 always + `pvp_target_companions`；会顺手解除上一次的熔断。仍需过同意/击杀抑制/熔断。
  - `stop`：按 `off` 处理（语义化别名）
- **示例**：`/taczt pvp retaliate`、`/taczt pvp anything`
- **默认**：`pvp_engage=retaliate`、`pvp_target_companions=false`

### `/taczt pvp consent [on|off]`
- **含义**（Q1）：让**最近的同伴**同意/拒绝被其他同伴攻击（跨主人场景；同一主人的同伴默认就能互打）。
- **示例**：`/taczt pvp consent on`
- **默认**：`pvp_companion_consent=true`（只允许同主人 / 已同意）

### `/taczt chat`
- **含义**（Q2）：聊天栏硬闸口状态：开关、字数上限（普通/战斗）、冷却、短句豁免，
  以及本场 `放行 / 截断 / 静音` 计数与最近一次原因。
- **示例**：`/taczt chat`
- **相关**：`/taczt chat reset` 清空计数与冷却；`chat_guard=false` 完全关闭闸口。

### `/taczt reflex`
- **含义**：底层战斗反射诊断（P0 后的完整版）。
- **输出**：
  - `active=`、冷却、枪伤记忆、重伤判定、模型任务（是否阻止反射）、`上次阻止`原因
  - `火力调度=`（交织/串行）、`dodge=Nt`、`移动点射=N发`、`持续射击=Nt/关`、`换弹阈值=N%`
  - `持续交战=` 当前会话
  - 34 格内每个玩家：`dist`、`gun/synAim/progress/dot/los`（AimProbe）、`瞄准中/未瞄准`、`授权=是/否`、`怒=`
- **示例**：`/taczt reflex`
- **默认**：`combat_reflex=true`、`reflex_dodge_ticks=3`、`reflex_short_burst=2`、`pvp_sustain_fire=true`、`pvp_sustain_max_ticks=160`
- **用途**：调「为什么第一枪不够快 / 为什么没触发」时看这条。

### `/taczt respawn`
- **含义**：绑定点重生 + 复活自动换弹的当前策略与主手武器。
- **示例**：`/taczt respawn`
- **默认**：`respawn_at_bed=true`、`respawn_reload=true`

---

## 5. 提示词调试：导出完整请求（原有）

### `/taczt prompt`（客户端精确版）
- **含义**：把**下一次真正要发给大模型的请求**（system prompt + 历史 + tools + `<targets>`）写到
  `config/numen_tacz_prompt.txt`；聊天栏只报路径/字符数/是否有 `<targets>`。
- **示例**：`/taczt prompt`
- **备注**：单机里客户端命令优先；通过反射读 `EntityAgentLoop.runtime/convo/personaText`，
  numen 升级后字段名可能变，失败会提示改用服务端兜底。

### `/taczt prompt <名字>`
- **含义**：同上的指定同伴版本（多个假人时用）。
- **示例**：`/taczt prompt Steve`

### `/taczt prompt`（服务端兜底）
- **含义**：没有客户端命令时（专用服），把服务器可见的 `<runtime_state>`（current_task / inventory /
  effects / `<vitals>` / `<gun>` / `<targets>` / `<combat>`）写到 `config/numen_tacz_prompt_server.txt`，
  并在聊天栏打印 `<targets>` 预览。
- **示例**：`/taczt prompt`
- **备注**：不含 system prompt/历史（它们在客户端）。

---

## 6. 战况简报直推大模型（**本版新增**）

> 目的：战斗反射结束后，把**这一刻的战场**直接送进模型对话，让它据此决定下一步
> （继续 `fire_at`/`engage`、`reload`、`strafe` 还是 `retreat`），而不是等下一次例行轮次。
> 只读战斗状态，**不修改任何战斗逻辑**。

### `/taczt prompt send [目标]`
- **含义**：**立刻**把当前 `<vitals>` / `<targets>` / `<combat>` / `<battle_order>` / `<gun>` + 反射/会话状态推给大模型。
- **示例**：
  - `/taczt prompt send` —— 最近的同伴
  - `/taczt prompt send Steve` —— 按**名字**（不区分大小写）
  - `/taczt prompt send 222` —— 按**实体 id**
  - `/taczt prompt send 069a79f4-44e9-4726-a5be-fca90e38aaf5` —— 按 **UUID**
- **目标解析顺序**：纯数字 → 实体 id（全维度查找）→ UUID → 在线同伴名字；找不到会列出「可用：名字(实体id)」。
- **返回**：`战况简报已推送给大模型（Steve）｜ N 字符 ｜ <targets> 有/无`，并回显简报前 800 字符。
- **日志**：`[numen_tacz] 战况简报已推送：…（trigger=manual，N 字符，kind=tacz_state，urgent）`
  + numen 的 `[numen-event] … kind=tacz_state URGENT → 客户端`
- **限制**：手动发送不受开关/节流限制；需要目标同伴在线且存活。
- **备注**：这是「urgent」事件，会**立刻叫醒模型跑一轮**（有 token 成本）。

### `/taczt prompt toggle`
- **含义**：翻转「自动推送」开关（等同于在 `on`/`off` 之间切换）。
- **示例**：`/taczt prompt toggle`
- **默认**：`prompt_autosend=true`（**默认开**）

### `/taczt prompt on` / `/taczt prompt off`
- **含义**：显式开启/关闭自动推送（写回 `config/numen_tacz.properties`，重启保持）。
- **示例**：`/taczt prompt off`
- **默认**：开
- **备注**：`off` 后手动 `send` 仍可用；自动推送只在「战斗反射结束」时触发。

### `/taczt prompt status`
- **含义**：看自动推送的开关、间隔、**上次发送**（多久以前 / trigger / 字符数 / 有目标）、
  **最近一次跳过的原因**（节流 / 没目标 / PVP off / 已死亡），以及 `reflex=` / `session=`。
- **示例**：`/taczt prompt status`
- **输出示例**：
  `自动推送=开（触发=战斗反射结束，间隔 200t/10.0s）｜ 上次=34t 前 reflex_end，612 字符，有目标 ｜ reflex=待命… ｜ session=无`

#### 自动推送的触发与门槛（实现说明）

| 项 | 规则 |
|---|---|
| 触发点 | `CombatReflex.isActive()` 由 **true → false**（反射结束、方向盘交回模型） |
| 检查频率 | 每 5 tick 扫一次服务器玩家列表 |
| 门槛 1 | `prompt_autosend=true` |
| 门槛 2 | `pvp_engage != off` |
| 门槛 3 | 距离上次自动推送 ≥ `prompt_autosend_ticks`（默认 200 tick = 10 秒） |
| 门槛 4 | 简报里 `<targets count>` > 0（24 格内真有目标，避免对空气烧 token） |
| 门槛 5 | 她活着 |
| 事件形态 | `<event kind="tacz_state" trigger="reflex_end" pvp="…" reflex="…" session="…" who="…">` + body state 片段 + 一句决策提示 |
| 投递方式 | `NumenEvents.deliver`（**不转义**，`<targets>` 保持原样）；`urgent=true` 立即叫醒模型 |

> **为什么不用 `NumenEvents.emit`**：`emit` 会把正文 XML 转义成 `&lt;targets&gt;`，模型读不出标签。
> **为什么不推整个 prompt 文件**：`/taczt prompt` 的 dump 是完整请求（含历史/工具/全量背包），
> 塞进对话会爆上下文；模型缺的只是「这一刻的战场」。

---

## 6.5 宏观战斗指令：`<battle_order>` 与强制校验（**本版新增**）

> 目的：`/taczt pvp always`（或 `engage` 建立的持续交战）是**主人的宏观指令**。模型收到
> `tacz_state` 简报后的下一步必须继续交战，**不能**因为暂时丢失视野/反射刚结束就跑去干活。

### `/taczt order`
- **含义**：看当前「必须交战」状态：`必须交战=是/否 ｜ 来源=owner:pvp_always|session:active ｜ 目标=Steve(7) 9.4格 ｜ 强制纠正=开（间隔 60t） ｜ 上次叫停=…`
- **示例**：`/taczt order`

### `/taczt order on` / `off`
- **含义**：开/关「强制纠正」（写回配置）。开启时，只要宏观指令生效且模型正在跑**离场/杂务**任务，
  服务端会**叫停该任务**并立即推送一条 urgent 战况简报，强制它重新决策。
- **默认**：`order_enforce=true`，`order_enforce_ticks=60`（3 秒内不重复纠正）
- **被判定为「离场/杂务」的前缀**：`numen.work.*`、`numen.build.*`、`numen.use.*`、`numen.craft.*`、
  `numen.inv.drop/store/give/put`、`numen.move.to/goto/follow/stay/patrol/home`。
  战斗类（`tacz.*`、`numen.fight.*`）、边打边吃（`numen.inv.eat`）、查状态（`numen.task.*`）**不会**被叫停。
- **强制生效的日志**：`战斗指令强制生效：<名字> 正在执行 <工具>（离场/杂务），已叫停并推送战况简报（N 字符，已送达）`

### `<battle_order>` 片段（每轮注入给模型）
```xml
<battle_order must_engage="true" source="owner:pvp_always" enforce="true"
              target_id="7" target_name="Steve" target_dist="9.4"
              rule="宏观指令生效：下一步必须是战斗动作（fire_at/engage/pursue/strafe 或先 reload）；
                    目标暂时失去视野只能 pursue/走位，禁止转去干活/离开战场/stop_engage；…"/>
```
- `must_engage="true"`：模型下一步必须是战斗动作；**只有**主人叫停、权限 DENIED、目标死亡且脱战、
  HP ≤ `pvp_retreat_hp` 才能结束。
- `must_engage="false"`：没有宏观指令，按正常决策循环。
- 每一次自动/手动 `tacz_state` 简报也会带同样的强制收尾语（`战斗指令生效（must_engage=true）…`）。

---

## 7. 配置项全量默认值（`config/numen_tacz.properties`）

> 改文件后重启生效；`/taczt auto|pref|pvp|prompt` 会直接写回文件。老配置缺键时启动自动补写。

| 键 | 默认值 | 作用 | 相关命令 |
|---|---|---|---|
| `auto_engage` | `true` | 主动索敌总开关 | `/taczt auto` |
| `default_preference` | `auto` | 未显式指定时的武器偏好 | `/taczt pref` |
| `min_gun_range` | `3.0` | 比这更近考虑近战（格） | — |
| `max_gun_range` | `24.0` | 比这更远不主动开枪（格） | — |
| `respawn_at_bed` | `true` | 死亡后优先床/重生锚绑定点 | `/taczt respawn` |
| `respawn_reload` | `true` | 复活后自动补满弹匣（不生成备弹） | `/taczt respawn` |
| `pvp_engage` | `retaliate` | PVP 策略 off / retaliate / always | `/taczt pvp` |
| `pvp_range` | `48.0` | 会话追踪/重锁半径（格） | `/taczt pvp` |
| `pvp_retreat_hp` | `6.0` | HP ≤ 此值让位 PvpSurvival/Flee | `/taczt pvp` |
| `pvp_survival` | `true` | 低血撤退 reflex 开关 | `/taczt pvp` |
| `combat_reflex` | `true` | 底层战斗反射总开关 | `/taczt reflex` |
| `allow_mature_crop_break` | `true` | 成熟作物 ASK→ALLOW | — |
| `reflex_interleave_fire` | `true` | 横移间隙穿插开火（false=旧串行节奏） | `/taczt reflex` |
| `reflex_dodge_ticks` | `3`（2~4） | 每个横移小段 tick；第一段固定 2 | `/taczt reflex` |
| `reflex_short_burst` | `2`（1~2） | 移动点射发数 | `/taczt reflex` |
| `pvp_sustain_fire` | `true` | 授权时打空/打死为止 | `/taczt reflex`、`/taczt pvp` |
| `pvp_sustain_max_ticks` | `160`（60~600） | 持续射击硬上限（8 秒） | `/taczt reflex` |
| `pvp_reload_below` | `0.2`（0~1） | 弹匣低于该比例优先换弹 | `/taczt reflex` |
| **`prompt_autosend`** | **`true`** | **反射结束自动推送战况简报** | **`/taczt prompt`** |
| **`prompt_autosend_ticks`** | **`600`**（20~2400） | **两次自动推送最小间隔（tick，30 秒；Q2 从 200 降频）** | **`/taczt prompt`** |
| **`order_enforce`** | **`true`** | **宏观指令下强制纠正「跑去干别的」** | **`/taczt order`** |
| **`order_enforce_ticks`** | **`200`**（20~600） | **两次强制纠正最小间隔（tick；Q2 从 60 降频）** | **`/taczt order`** |
| `prompt_state_urgent` | `false` | 战况快照是否叫醒模型（false = 静默注入） | `/taczt prompt status` |
| `prompt_state_gap_ticks` | `300`（100~1200） | 两帧自动快照最小间隔（15 秒） | `/taczt prompt status` |
| `prompt_quiet_budget` | `4`（1~40） | 每 60 秒静默件上限 | `/taczt prompt status` |
| `prompt_urgent_budget` | `2`（0~20） | 每 60 秒急件上限（0 = 只允许手动） | `/taczt prompt status` |
| `reflex_narrate` | `false` | 是否发 reflex 旁白事件 | — |
| `chat_guard` | `true` | 聊天栏硬闸口（超长截断/过频静音） | `/taczt chat` |
| `chat_guard_max_chars` | `40`（10~200） | 普通单条聊天上限 | `/taczt chat` |
| `chat_guard_combat_chars` | `12`（4~60） | 战斗中单条上限 | `/taczt chat` |
| `chat_guard_cooldown_ms` | `5000`（500~30000） | 两条叙述型消息最小间隔 | `/taczt chat` |
| `chat_guard_min_pass_chars` | `10`（0~40） | 短句豁免字数 | `/taczt chat` |
| `pvp_target_companions` | `false` | 同伴互打总开关（`always` 下也生效） | `/taczt pvp` |
| `pvp_companion_consent` | `true` | true = 只允许同主人/已同意；false = 双方主人在线即可 | `/taczt pvp consent` |
| `pvp_ffa_range` | `48`（8~64） | 对同伴目标的索敌半径 | `/taczt pvp` |
| `pvp_ffa_owner` | `false` | `anything` 是否允许打自己主人 | `/taczt pvp` |
| `pvp_ffa_kill_trip` | `3`（0~100） | 同一对同伴 5 分钟内 N 次互杀就熔断 | `/taczt pvp` |
| `point_blank_reflex` | `true` | 10 格贴身雷达（只对 always/anything） | `/taczt reflex` |
| `point_blank_range` | `10`（4~16） | 贴身雷达触发半径 | `/taczt reflex` |
| `point_blank_release_range` | `12` | 释放半径（滞回） | `/taczt reflex` |
| `point_blank_min_hp` | `4` | HP ≤ 此值不触发雷达 | `/taczt reflex` |
| `point_blank_overrides_retreat` | `true` | 4<HP≤6 时压过 PvpSurvival | `/taczt reflex` |
| `point_blank_cooldown_ticks` | `10` | 一轮贴身交战后的重触发冷却 | `/taczt reflex` |
| `blind_evade_ticks` | `12`（0~60） | 找不到射手时的盲躲时长（0=关） | `/taczt reflex` |
| `blind_evade_scan_radius` | `0`（0=跟随 pvp_range） | 盲躲避敌半径 | `/taczt reflex` |
| `config_version` | `2` | 配置结构版本（老文件自动迁移降频默认值） | — |

其它与命令有关的硬编码默认值：

| 常量 | 值 | 出处 |
|---|---|---|
| 同伴搜索半径 | 64 格 | `TaczCommand.COMPANION_RANGE` |
| `/taczt shoot` 准星距离 | 32 格 | `TaczCommand.LOOK_RANGE` |
| 射击队列上限 | 8 | `ShotQueue.MAX_PENDING` |
| `<targets>` 感官半径 / 最多展开 | 24~48/64 格 / 3 个 | `CombatAwareness.RANGE/MAX_TARGETS` |
| AimProbe 瞄准检测半径 | 64 格 | `AimProbe.MAX_RANGE` |
| 简报片段上限 | 1500 字符 | `PromptRelay.MAX_FRAGMENTS_CHARS` |
| 自动推送扫描间隔 | 5 tick（状态采样 20t） | `PromptRelay.SCAN_EVERY_TICKS/SAMPLE_EVERY_TICKS` |
| 推送预算窗口 | 60 秒 | `PromptGate.BUDGET_WINDOW_TICKS` |
| 同伴击杀抑制 | 10s → 30s → 120s（上限） | `CompanionTargets` |
| 目标复活和平窗 | 15 秒 | `CompanionTargets.RESPAWN_PEACE_TICKS` |

---

## 8. 常用组合（PVP 验收流程）

```text
# 0) 装好 jar 后重启，确认加载
/taczt ping
/taczt mixin                     → 必须 1

# 1) 给枪、看状态
/taczt equip                     （你手持枪时）
/taczt pvp                       → 看到 火力=持续到空/死
/taczt prompt status              → 自动推送=开（间隔 200t/10.0s）
/taczt order                     → 必须交战=否 / 来源=policy:retaliate

# 2) 手动验证「简报直推」
/taczt prompt send               → 最近的同伴
/taczt prompt send Steve         → 按名字（也可以填实体 id，如 send 222）
/taczt prompt                  → 打开 config/numen_tacz_prompt.txt，MESSAGES 里应有
                                 <event kind="tacz_state" trigger="manual" …>

# 3) 验证自动推送
（保持 /taczt prompt on）让玩家 ADS 压枪打她 → 反射结束
/taczt prompt status             → 上次=…t 前 reflex_end，N 字符，有目标
/taczt prompt off                → 再打一轮，status 显示「最近跳过=…」或上次不更新
/taczt prompt toggle             → 来回切换，确认写回 config/numen_tacz.properties

# 4) 验证「宏观指令绝对服从」
/taczt pvp always                → 任何附近合法玩家都是候选
/taczt order                     → 必须交战=是 / 来源=owner:pvp_always / 目标=Steve(7)
（让模型在交战中转去挖矿/走远）    → 日志 `战斗指令强制生效：… 已叫停并推送战况简报`
/taczt order off                 → 再复现一次，应不会叫停（只靠 prompt 约束）
/taczt pvp retaliate             → 恢复默认

# 5) 回归（战斗逻辑本轮零改动）
/taczt reflex
/taczt pvp
/taczt respawn
/taczt guard
/taczt auto
/taczt pref
/taczt shoot
/taczt fight

# 6) Q2 降噪验收（2026-11-29）
/taczt prompt status              → 快照=静默注入 / 下限 300t / 预算 急2 静4
（60 秒 pvp always 打一场）
/taczt prompt status              → 本场 急≤2 静≤4 丢若干；聊天栏战术分析 ≤2 条
/taczt chat                       → 放行/截断/静音计数；战斗中超 12 字会被截断
/taczt prompt send                → 手动推送仍是急件（不受预算限制）

# 7) Q1 假人互殴验收（2026-11-29）
/taczt pvp anything               → 策略=anything（含同伴，48 格，已解除熔断）
/taczt pvp                        → companion 候选 N 个 / 拒绝原因
（A 在 10 格内锁 B）               → 日志 `同伴目标` / `武器决策：同伴目标 → 允许用枪`
（A 打中 B）                       → B 日志 `受枪伤→启动 ≤1 tick`，0~1 tick 横移+还击
（A 连杀 B 3 次）                  → 日志 `同伴互打已熔断`，聊天栏警告
/taczt pvp always                 → 回到只有玩家目标（同伴互打关闭）
/taczt pvp off                    → 全部停手

# 8) P1 贴身雷达验收（2026-11-29 第二轮）
/taczt pvp anything               （或 always）
（敌人走进 10 格，不瞄准不开枪）    → 日志 `战斗反射：贴身雷达 → …（≤10 格，无需瞄准）`
                                    且 2~3 tick 内 `开火成功`
/taczt reflex                     → `贴身雷达=开（…）｜最近=贴身 9.4 格（HP 18.0，视线通）`
（敌人退到 12 格外）               → `战斗反射结束：[贴身雷达] 贴身雷达释放（离开 13.1 格…）`
（HP≤4 时贴脸）                    → 不触发；`最近=HP 3.5 ≤ 4.0（交给撤退本能）`
/taczt pvp retaliate              → 雷达完全不生效（行为与升级前一致）

# 9) P2 受击盲躲验收（2026-11-29 第二轮）
（背身中枪，射手可解析）           → `受枪伤 → <名字> → 9.4 格` + `受枪伤→启动 ≤1 tick`
（射手解析失败：打死射手后补枪）    → `受击但射手未知 → 盲躲 12 tick，先转身+横移再索敌`
/taczt reflex                     → `受击=GUN（实体未知） 来向=x,y,z 解析=失败`
（盲躲中对方露头）                 → `盲躲锁定射手：… → …，同一 tick 开火`
（盲躲 12t 没人）                  → `[盲躲] 盲躲结束，未锁定射手（已横移 12t，未还击）`（不再站 3 秒）
```

---

## 9. 故障排查速查

| 现象 | 先看什么 |
|---|---|
| `/taczt prompt send 222` 报「错误的命令参数」 | 旧版没有参数；本版支持 `send <名字|实体id|UUID>`。若仍报错，说明 jar 没替换（确认启动日志有 `战况简报推送…已注册`） |
| **`/taczt prompt` 完全没有回显** | 先看 `logs/latest.log`：有 `客户端准备转发 /taczt prompt …` 但**没有** `服务端收到 …` → 命令没到服务端（客户端/连接）；两边都有 → 看下一行异常。服务端已崩过的话，命令根本不会执行 |
| **丢物品/让模型干活时服务端崩** | 本版已加防崩网：`/taczt mixin` 应显示 `API 结果防崩=已注入`；若仍出现编码问题，日志会有 `API 返回值编码失败，已降级为空结果（防止服务端崩溃）：函数=… 返回值类型=…`，把该行发回来即可定位 |
| `send <名字>` 报「没找到同伴」 | 错误提示会列出「可用：名字(实体id)」；名字必须与假人名字完全一致（不区分大小写） |
| 命令提示「64 格内没有 numen 同伴」 | 同伴是否召唤/存活；`/numen player summon` |
| 「没有检测到 TACZ」 | `mods\` 里 TACZ 是否加载；`/taczt ping` 的 tacz 版本 |
| `/taczt prompt send` 失败 | 日志搜 `战况简报推送失败`；确认服务端与客户端都装本 mod（单机自动） |
| 自动推送一直不发 | `/taczt prompt status` 的「最近跳过=」：节流 / 24 格没目标 / PVP off / 已死亡 |
| 模型没反应 | `config/numen_tacz_prompt.txt` 的 MESSAGES 里有没有 `<event kind="tacz_state"`；模型是否在跑长任务（urgent 会排队进下一轮） |
| `/taczt prompt <名字>` 被当成子命令 | `send/toggle/on/off/status` 是保留字；同伴叫这些名字会被遮蔽（改名即可） |
| 反射不触发 | `/taczt reflex` 的 `上次阻止=`；`combat_reflex` 是否 true；HP 是否 ≤6 |
| 第一枪不够快 | `/taczt reflex` 的 `火力调度/dodge`；她在触发瞬间是否刚切枪（抬枪动画） |

---

## 10. 本版变更（2026-11-29 第二轮：P1 贴身雷达 + P2 受击盲躲）

| 项 | 变化 |
|---|---|
| **P1 贴身雷达** | 新增 `combat/PointBlank`：`always`/`anything` 下 **10 格内看到就开火**（不等挨枪、不经过 AimProbe）；HP≤4 不触发；12 格滞回释放；10t 重触发冷却；4<HP≤6 压过 PvpSurvival |
| **P2 受击盲躲** | 新增 `combat/Impact`：受击**永远**记录（实体 / 弹道来向 / gunLike），受击当 tick 强制转身；射手解析失败不再 dry 等 3 秒，而是「盲躲 0.6s + 扫视 + 最大半径索敌」；仍在校射中可延长 2 次；`continueAfterVolley` 增加受击记忆续战 |
| **诊断** | `/taczt reflex` 增加 `贴身雷达=…｜最近=…`、`受击=…（实体未知）来向=…`、`盲躲中：剩 Nt`；`/taczt pvp` 同步显示 |
| **配置** | 新增 8 个键（`point_blank_*` / `blind_evade_*`），全部可单独回滚 |
| **回归** | `_selftest/BriefSelfTest` **81 passed / 0 failed**（+15：雷达判定 10、盲躲方向 5）；`GunShot/Ballistics/GunAim/WeaponArbitration/StrafeMotion` 等 mtime 未变 |
| **产物** | `numen_tacz-0.1.0.jar` **404,710 B**，SHA-256 `5B143DCC90582D32240F64005ED69D2AE9588EDEAD25806A7165BC5497323B25` |

## 11. 上一版变更（2026-11-29 第二十一次交接：Q2 止血 + Q1 假人互殴）

| 项 | 变化 |
|---|---|
| **Q2 降噪** | `PromptRelay` 删除「每 3 秒固定快照」，改成**状态变化驱动 + 分级 + 预算**：`prompt_state_urgent=false`（静默注入）、`prompt_state_gap_ticks=300`、`prompt_quiet_budget=4`、`prompt_urgent_budget=2`、`prompt_autosend_ticks 200→600`、`order_enforce_ticks 60→200`、`reflex_narrate=false` |
| **Q2 提示词** | `PVP_SYSTEM_PROMPT.md` 新增 `<speech_law>`：战斗中默认零发言，非说不可 ≤10 字报点，同一事实只报一次；两段收尾语同步加「不要用文字复述战况」 |
| **Q2 聊天闸口** | 新增 `chat/ChatGuard` + `chat/ChatArming` + 客户端 `mixin/client/ChatLinesMixin`（独立 `numen_tacz.client.mixins.json`，`require=0` fail-open）：超 40 字（战斗中 12 字）截断，5 秒内第二条叙述静音，≤10 字短句豁免；`/taczt chat` 看计数 |
| **Q1 策略** | `PvpPolicy.ANYTHING` + `/taczt pvp anything`（always + 同伴互打，48 格）；`/taczt pvp consent [on\|off]` |
| **Q1 闸门** | `PvpMemory.allowed` / `BattleOrder.usable` / `CombatAwareness.scan` / `CombatReflex.onHurt,detect`（含诊断）全部改为引用唯一裁决点 `combat/CompanionTargets`；`GunCombat` 增加「同伴目标允许用枪」；`GateMixin` 追加同伴 ASK→ALLOW（DENY 不覆盖） |
| **Q1 防 Grief** | 击杀抑制 10s→30s→120s；复活和平窗 15s；同一对同伴 5 分钟 3 杀**自动熔断**（`pvp_ffa_kill_trip=3`）；`pvp_ffa_owner=false` 保护主人；`CompanionTargets.reject()` 给 `/taczt pvp` 拒绝原因 |
| **配置迁移** | 新增 `config_version=2`：老配置文件自动把 `prompt_autosend_ticks` 抬到 ≥600、`order_enforce_ticks` 抬到 ≥200（否则 Q2 白改） |
| **回归** | `_selftest/BriefSelfTest` **66 passed / 0 failed**（新增 26 条：推送闸口 20 + 聊天闸口 8）；弹道/武器仲裁/战术移动/重生文件 mtime 未变（零改动） |
| **产物** | `numen_tacz-0.1.0.jar` **382,302 B**，SHA-256 `22167E9BED80BEB3CCBBEEEEA2CBD6E3FEEFC3F71A53F50CC49F90B6AE7786FD` |

## 12. 上一版变更（2026-11-21 第四轮）

| 项 | 变化 |
|---|---|
| 新增 | `mixin/DispatcherSafetyMixin`：API 返回值编码失败时降级为空结果，**不再崩服**；`/taczt mixin` 显示 `API 结果防崩=` |
| 加固 | `GunHand` / `GunStack` / `PromptDump` / `BodyVitals` / `TaczCommand` 所有背包/主手读取判空 + tick 兜底 |
| 诊断 | 客户端转发与服务端 `prompt*`/`order` 全链路日志；`/taczt prompt` 静默失败可按日志两行定位 |
| 未改动 | 战斗行为文件（CombatReflex/GunShot/GunCombat/ShotQueue/FireAtTask/CombatDirector/CombatSession/StrafeMotion/MoveApi/AimProbe/Pvp*/Respawn*）—— 哈希未变 |

## 13. 上一版变更（2026-11-21 第三轮）

| 项 | 变化 |
|---|---|
| 修复 | `/taczt prompt send <名字|实体id|UUID>` 现在能解析目标；不再报「错误的命令参数」（此前 `send` 无参数） |
| 新增 | `combat/BattleOrder`：`<battle_order must_engage="…">` 每轮注入 + 宏观指令下的强制校验 |
| 新增 | `/taczt order`（状态）+ `on`/`off`（强制纠正开关） |
| 新增 | 配置 `order_enforce`（默认 true）、`order_enforce_ticks`（默认 60） |
| 变更 | `tacz_state` 简报在宏观指令生效时追加「战斗指令生效（must_engage=true）」强制收尾 |
| 未改动 | `CombatReflex`、`GunShot`、`GunCombat`、`ShotQueue`、`FireAtTask`、`CombatDirector`、`CombatSession`、`StrafeMotion`、`MoveApi`、`AimProbe`、`Pvp*`、`Respawn*` —— 构建前后 SHA-256 逐字节一致 |
