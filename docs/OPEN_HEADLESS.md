# OPEN：无头部署下的启动与配置

> 状态：**全部实施（S1 + S2 + S3），待真机验证**。D1/D2/D4 已于 12-07 按建议定案。
> 场景：用 HeadlessMC 之类无显示客户端跑 TurboMC 脚本。除画面外与正常客户端等价。

## 一、结论

1. 启动依据是**输入**（F6 翻转 `scriptEngineEnabled`）。无头下不需要新字段：`scriptEngineEnabled=true` + `disableEngineOnExit=false` 已经等价于「免按键启动 + 断线重连仍跑」。
2. 真正缺的是**故障自愈**：`halted` 与 `healthy=false` 只能由 `restart()` 清，而面板背后没有人，只能靠代码做熔断。
3. 配置面（ModMenu）需要画面；浏览器面板可用，但它依赖 `dev.enabled` 已开，而该开关本身是配置 → 由无头检测自动开启打断这个循环（S2）。
4. 控制面收敛为**唯一一处**：`control` 会话同时承担改配置与引擎启停（S3）。启停必须与 F6 共用同一入口，不能自行 `set + save`。
5. 不引入文件哨兵：运行态声明（跑/停、跑哪个包）已由 S3 的启停与 `unattended.pack` 覆盖。

## 二、现状约束（已核实）

| 机制 | 位置 | 无头下的后果 |
|---|---|---|
| 引擎启动 | `ScriptEngine.tick()` | 开关为真即自动 `start() + greenFlag()`；开关本身是持久值，可文件预置 |
| F6 处理路径 | `TurboMCClient.onClientTick()`：REMOTE 拒绝 → `halted` 走 `resumeFromHalt()` → 否则翻转开关 + `restart()` | 面板若自行 `set + save`，会丢掉第三段的 `restart()`，表现是「面板点了开始，脚本一动不动」（同 DEF-02） |
| 退出世界复位 | `ScriptEngine.onWorldExit()` + `disableEngineOnExit`（默认开） | 默认会写回 false；置为 false 后直接 return，断线重连仍跑 |
| 「停止全部」 | `halted`，仅 `resumeFromHalt()`（F6 路径）或 `restart()` 可解 | 脚本一旦调停，整局终止 |
| 载入失败 / 运行期异常 | `healthy=false`，仅 `restart()` 清 | 故障态不自愈 |
| 运行哪个包 | `packages/index.json` 的 `active` | 可文件预置；但依赖上一次 UI 选择，脏了会跑错包 |
| 远程桥握手（`drive`） | `hello` 通过即 `suspendForRemote()`；断开走 `endRemoteSession()` | 连上就停内 VM；断开还会把 `scriptEngineEnabled` **写 false 并落盘**——控制面不能复用这条路径 |
| 远程桥开关 | `TurboMCConfig.remoteEnabled()`，每 tick 与 `running` 对账（`TurboMCClient`） | 无头下无人能点开关，只能文件预置 |
| 脚本按键 | `ScriptKeys` + `KeyBindingMixin` 读端接管 | **不经过 GLFW，无头下移动/攻击/寻路仍有效** |

## 三、在册方案

| ID | 方案 | 解决什么 | 触发 | 生效方式 | 成本 | 风险 | 状态 |
|---|---|---|---|---|---|---|---|
| S1 | 无人值守自愈：熔断 + 显式指定包 | 故障态无人可救；多机分发跑错包 | 配置文件预置 | 进世界按开关跑；故障按配额重启 | 已实现 | 低 | **待验证** |
| S2 | 无头检测 → 自动开 `dev` | 首次部署不必手改 JSON，打断「面板要 dev，dev 是配置」的循环 | 首次 tick 检测一次，结果缓存 | 运行时覆盖，不写盘 | 已实现 | 中低：沿用 `dev.bindAddress`，配成 `0.0.0.0` 时会在无人确认下对外，靠令牌 + Origin 白名单 + 日志明示地址兜底 | **待验证** |
| S3 | 远程 `control` 会话：配置读写 + 引擎控制 | 无头下唯一的配置编辑面与控制面 | 浏览器面板连接 | `hello.mode="control"`，不让位内 VM | 已实现 | 中（字段分级、写盘节流、模式守卫） | **待验证** |

### S1 的范围

「免按键启动」与「断线存活」不需要新代码，只需配置组合；S1 的新增代码全部服务于自愈与包选择。

| 项 | 处理 | 新增代码 |
|---|---|---|
| 免按键启动 | `masterEnabled=true` + `scriptEngineEnabled=true` | 否 |
| 断线重连存活 | `disableEngineOnExit=false`（`onWorldExit()` 直接 return） | 否 |
| 显式指定包 | `unattended.pack`，缺省回落 `activePack()` | 是 |
| 脚本调「停止全部」 | 不自动重启，或按配额重启（D1） | 是 |
| 载入失败 / 运行期异常 | 载入失败等文件变更；运行期异常计入熔断配额 | 是 |

熔断配额建议 `maxRestarts=3`、`backoffMs=5000`，超限停止并打日志，避免「启动即崩」的忙等。

### S3 的字段分级

| 级别 | 代表字段 | 处理 |
|---|---|---|
| live | `scratchVmBudgetMs`、`reloadIntervalMs`、`monitorListItems`、HUD 偏移、`autoReload`、`dev.port`、`dev.bindAddress`、`dev.enabled` | 下一 tick 生效；端口/绑定地址由 `RemoteBridge.tick` 就地重绑 |
| engine | `scriptEngineEnabled`、`unattended.pack` | 回执后按 F6 入口应用（必要时 `restart()`） |
| process | （当前无字段） | 保留给真正需要重启进程的配置；不要再把「下一 tick 就生效」的字段标到这里 |
| 只写不读 | `ai.apiKey` | 可设置，永不回显；面板用 `aiApiKeySet` 表示「已设置 / 未设置」 |

> `unattended.pack` 只有在引擎**正在运行**时才自动重启；关闭/自停（`HALTED`）/远程让位时只落盘，
> 下次启动生效。无条件 `restart()` 会把脚本自己「停止全部」的闩锁静默解除。

### S3 的引擎控制语义（四条硬约束）

| 约束 | 内容 | 起因 |
|---|---|---|
| 共用入口 | `engine.start/stop` 复用 F6 那条路径：REMOTE 拒绝 → `halted` 走 `resumeFromHalt()` → 否则翻转 + `restart()` | 自行 `set + save` 会丢掉 `restart()`，面板开了但脚本不动（同 DEF-02） |
| 消息独立 | `{"t":"engine","op":"start\|stop\|reload\|status"}`，回 `{"t":"engine_state",...}` | 现有 `T_STOP` 是「停止全部」——清远程线程、收按键与寻路、回 `stopped`，与停启引擎不是同一件事 |
| 模式守卫 | `engine.*` 只在 `control` 模式受理；`drive` 下回 `code:"mode"` | `drive` 时内 VM 已让位，浏览器侧是主 VM，启动会两份 VM 抢同一份工程 |
| 断开不写配置 | `control` 断开只解除观察，不走 `endRemoteSession()` | 后者会把 `scriptEngineEnabled` 写 false 并落盘（为 `drive` 设计），看一眼配置就断线等于把无人值守开关永久关死 |
| 执行管线照常 | `control` 模式仍执行 `executor.tick` 与取帧，快照按 5 Hz 推 | 只跳过快照序列化会把动作执行/取帧一起停掉：所有 reporter 恒空、命令积木 60 s 超时、`framePending` 永久锁死 |

启停语义即 F6：开关是持久值，进程重启后保持上次状态。若需要「每次进程启动强制恢复运行」，另加 `unattended.forceRunOnBoot`，默认不做。

面板控制区按「引擎 / 寻路 / 聊天 / 显示 / 自愈 / 远程 / AI」七页切换，白名单 54 个可写字段全部有入口
（`ai.apiKey` 与 `dev.token` 只写不回显）；引擎状态与启停按钮固定在各页上方，切页不影响连接，
也不发送请求。

状态回推复用现有 `T_EVENT` 通道，字段与 HUD 同源（`status` / `activeName` / `scriptCount` / `detail`），面板不轮询、不另写一套文案。

## 四、场景矩阵

| 场景 | 必须 | 关键约束 |
|---|---|---|
| A 夜间挂机（连服务器常驻） | S2 + 配置组合 | 首次需要一次配置：部署模板写文件，或经 S3 面板设置 |
| B 服务器重启 / 掉线重连 | 配置组合 | `disableEngineOnExit=false`，否则重连后永久停摆 |
| C 脚本自身报错或调「停止全部」 | S1 | 必须有熔断，否则重启风暴 |
| D 脚本作者在另一台机器改配置 | S2 + S3 | 令牌从日志取；面板只能改白名单字段；跨机要求 `dev.bindAddress` 不是回环（D5） |
| E CI 批量回归 | S1 + 配置组合 | `unattended.pack` 写死目标包，不需要协议与令牌；成功判定看日志 |
| F 多机分发、各跑不同脚本 | S1 | `unattended.pack` 必须显式，不能依赖 `active` |
| G 首次部署 | S2 | 检测到无头即自动开桥，无需手改文件；判不出来时把 `dev.headlessDetect` 置 `always` |

## 五、决策

### 已定

| ID | 结论 | 日期 |
|---|---|---|
| D3 | 控制面唯一：S3 的 `control` 会话；S4 客户端命令删除 | 12-07 |
| D5 | 自动开启沿用 `dev.bindAddress` 配置，不强制回环。跨机场景正依赖这一点；代价是配成 `0.0.0.0` 时会对外监听 | 12-07 |
| D7 | **撤销**。面板启停＝翻转 `scriptEngineEnabled`（同 F6），没有第二套状态，不需要抑制位 | 12-07 |
| D1 | `halted` 默认 `stop`；`onHalt=restart` 时才按配额重启 | 12-07 |
| D2 | 无头判定＝GL 上下文 + 类路径，另加 `dev.headlessDetect: auto/always/never` 强制覆盖 | 12-07 |
| D4 | 自动开 `dev` 只在本进程生效，不写盘 | 12-07 |

### 待定

无。批 2（S2）实施前不再需要新的决策。

## 六、已放弃

| ID | 方案 | 理由 |
|---|---|---|
| S4 | 客户端命令 `/turbomc` | 12-07：并入 S3，控制面只留一处 |
| S5 | 文件哨兵 `run.json` | 12-07 收敛：运行态声明已由 S3 的启停与配置面板的 `unattended.pack` 覆盖；热重载只负责包文件更新 |
| S6 | 聊天关键词触发 | 12-07：任何能发言的玩家都能启动脚本，权限不可控 |
| S7 | 浏览器 `drive` 主 VM 作为无头方案 | 12-07：需要人坐在浏览器前，与无人值守目标相反 |
| — | 新开 HTTP 端口做控制面 | 跨机巡检是另一议题；与 `RemoteBridge` 并存会增加一套认证与状态机 |
| — | 无头能力探针 | 除画面外与正常客户端等价，探针没有可证伪的假设 |

## 七、实施顺序

| 批次 | 内容 | 理由 |
|---|---|---|
| 批 1 | S1 + S3 | 两者共用同一个开关与同一条 F6 入口：S1 负责故障后重开，S3 负责在外部翻它。拆开上线会出现两套启停语义 |
| 批 2 | S2 | 独立、不依赖任何方案；先有它，S3 在无头下才够得着（已实现） |

```
S1 ──┬──> S3（同批，共用 `scriptEngineEnabled` 与 F6 入口）
S2（独立，可并行，最先可用）
```
