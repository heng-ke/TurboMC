# TurboMC

[![构建状态](https://img.shields.io/github/actions/workflow/status/heng-ke/TurboMC/build.yml?branch=main&style=flat-square&label=build)](https://github.com/heng-ke/TurboMC/actions/workflows/build.yml)
[![版本](https://img.shields.io/badge/dynamic/regex?url=https%3A%2F%2Fraw.githubusercontent.com%2Fheng-ke%2FTurboMC%2Fmain%2Fgradle.properties&search=%5Eversion%3D%28%5B%5E%5Cn%5D%2B%29&flags=m&replace=%241&label=version&style=flat-square&color=blue)](https://github.com/heng-ke/TurboMC/releases)
[![Minecraft](https://img.shields.io/badge/dynamic/regex?url=https%3A%2F%2Fraw.githubusercontent.com%2Fheng-ke%2FTurboMC%2Fmain%2Fgradle.properties&search=%5Eminecraft_version%3D%28%5B%5E%5Cn%5D%2B%29&flags=m&replace=%241&label=Minecraft&style=flat-square&color=62B47A)](https://www.minecraft.net/)
[![Fabric](https://img.shields.io/badge/dynamic/regex?url=https%3A%2F%2Fraw.githubusercontent.com%2Fheng-ke%2FTurboMC%2Fmain%2Fgradle.properties&search=%5Eloader_version%3D%28%5B%5E%5Cn%5D%2B%29&flags=m&replace=%241&label=Fabric&style=flat-square&color=DBA718)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-21-ED8B00?style=flat-square)](https://adoptium.net/)
[![许可证](https://img.shields.io/github/license/heng-ke/TurboMC?style=flat-square)](LICENSE)

用 Scratch 积木控制 Minecraft 的 Fabric **客户端**模组（1.21.11）。

脚本在 [TurboWarp](https://turbowarp.org/) 里写、导出成 `.sb3`；游戏内只负责加载与运行。
**编辑在浏览器，执行在游戏**。

```
TurboWarp 写脚本 ──导出 .sb3──▶ imports/ 目录 ──F7 导入──▶ 游戏内执行 ──F6 开关──▶ 世界
```

## 目录

- [环境要求](#环境要求)
- [快速开始](#快速开始)
- [按键与界面](#按键与界面)
- [能做什么](#能做什么)
- [远程调试](#远程调试)
- [代理](#代理)
- [构建与测试](#构建与测试)
- [文档](#文档)
- [许可](#许可)

## 环境要求

| 依赖 | 版本 | 必装 |
|---|---|---|
| Minecraft | 1.21.11 | — |
| Fabric Loader | 0.20.1 | 是 |
| [Fabric API](https://modrinth.com/mod/fabric-api) | 对应 1.21.11 | **是** |
| Cloth Config + Mod Menu | — | 否，只有要改配置时才需要 |
| Java | 21 | 运行时 |

只装客户端，服务端不需要装本模组。

## 快速开始

1. **装模组**：模组本体 + Fabric API；要改配置再装 Cloth Config 与 Mod Menu。
2. **启动一次游戏**，让扩展自动释放到
   `.minecraft/config/turbomc/turbomc-extension.js`（模组更新后会覆盖成新版本）。
3. **在 TurboWarp 里加载这个 js**。不加载的话，扩展积木会显示成未知块。
4. **写脚本并导出 `.sb3`**，放进 `.minecraft/config/turbomc/imports/`。
   懒得找路径就进游戏按 **F7** → 点「文件夹」，会直接打开这个目录。
5. **导入并启用**：**F7** → 点「导入/更新」→ 点左侧圆点启用该包。
6. **开启引擎**：按 **F6**，HUD 出现 `● 运行中：包名` 就表示在跑了。

> **F6 是持久开关**：开着退出游戏，下次启动仍会记住。但它默认在**退出存档或断开服务器时自动关闭**，
> 所以通常每局都要按一次。想保留上一局的开关状态：模组设置 → 脚本引擎 → 关掉「退出世界时关闭脚本引擎」。
> VM 在标题界面就已经预热，进世界按 F6 只花载入工程的几十毫秒，不会卡一秒。

> **迭代时不用删包**：新导出的 sb3 直接覆盖 `imports/` 里的旧文件，再按 **F7** 点「导入/更新」即可。
> 导入对「新文件」与「同名但内容不同」一视同仁。包名后的 `↑` 表示 imports 里有内容不同的新版本；
> 启用中的包被覆盖后会立刻重启生效。

> **开发环境是另一份配置**：`run/`（`./gradlew runClient`）与正式实例的 `config/turbomc.json`
> 互相独立，改了其中一份不会影响另一份。

## 按键与界面

| 键 | 作用 |
|---|---|
| **F6** | 开关脚本引擎 |
| **F7** | 打开脚本包界面（导入 / 启停 / 查看脚本树 / 运行状态） |

### 脚本包列表（F7）

滚轮滚动；行数超过一屏时右侧出现细滚动条。底部「文件夹」直接打开 `config/turbomc/imports/`，
不用自己去 `.minecraft` 里翻路径。

列表上方那行是引擎状态：

| 显示 | 含义 |
|---|---|
| `● 运行中：包名` | 正常跑着 |
| `○ 引擎已关闭` / `○ 没有启用的脚本包` | 没按 F6，或没选包 |
| `○ 退出世界后自动关闭` | 按配置在退世界时自动关掉，下次进世界需按 F6 |
| `○ 已停止全部（按 F6 重新开启）` | 脚本里执行了「停止全部」 |
| `✕ 工程载入失败：原因` | sb3 读不出来，附带具体原因 |
| `✕ 运行出错已停止：原因` | 脚本抛异常、VM 已停；按 F6 或在面板里点「重新载入」复位 |
| `● 远程调试中：实例 · 127.0.0.1:35671` | 浏览器正在控制，游戏内引擎已让位（见[远程调试](#远程调试)） |
| `○ 远程调试监听 · 127.0.0.1:35671（未连接）` | 开了远程桥，HUD 上就能读到接入地址。局域网绑定时这里显示本机内网 IP |
| `✕ 远程桥未启动：原因` | 端口被占等；5 秒后自动重试 |

导入失败时列表底部会直接给出失败的文件与原因；
包解析不出来时，行内显示的就是具体错误，悬停可看全文。

### 运行状态面板

内容可滚动，变量全部列出。「重新载入」用于工程载入失败或脚本跑崩后复位引擎，不必重启客户端。

### 铁砧惩罚提示

按 **F3+H** 打开高级物品浮窗后，悬停在被铁砧加工过的物品上会多一行
`铁砧惩罚 X → 下次 Y`：X 是当前 prior work 惩罚，Y 是再加工一次后的值（≥40 即「Too Expensive」）。
合成前可以据此判断还能合几次。只在高级浮窗显示，不影响普通浮窗。

## 能做什么

积木覆盖**移动、挖掘、放置、聊天与命令、容器操作、界面控件**，以及一批**世界查询**（方块、实体、时间、
坐标、服务器侧边记分板等）。
完整清单见 [`turbowarp/mapping-report.md`](turbowarp/mapping-report.md)。

积木面板按 **19 个分组标题**排列（JSON 占 5 个）：事件 / 移动与视角 / 输入 / 挖掘 / 容器 / 界面控件 /
玩家状态 / 背包与手持 / 世界查询 / 记分板 / 屏幕 HUD / 实体查询 / 显示与日志 / 聊天与 AI /
JSON（校验与新建 / 对象与路径 / 数组读写 / 数组变换 / 与列表互通）。分组内按「读 → 写」「常用 → 少用」
「同族相邻」排序。

### 画框

`画框 x1 y1 z1 → x2 y2 z2 颜色 … 粗细 …` 把脚本算出的长方体画成世界里的线框。

- 同屏默认最多 **128 个**，模组设置 → **显示** → **画框数量上限** 可调 **16–512**；超出挤掉最早的。
- **粗细**按屏幕像素算（**1–10**，默认 **2**）：远处和近处一样粗，不会因为距离变细。
  留空或填 0 用默认值；默认值可在模组设置 → **显示** → **画框线宽** 里改。
- `清除所有画框` 一次收掉；停止引擎、切换工程、退出世界也会自动清空。
- 坐标完全由脚本拼——配合 `准星方块 X/Y/Z`（准星指向的那一格；没瞄到方块时给视线尽头那格，
  不会退化成 `0,0,0`）就能做到「瞄哪里框哪里」。

### 容器操作

可以完成自动熔炼、分类存储这类任务：打开箱子或熔炉、读某个槽位装的是什么、按物品名定位槽位、
点击与 Shift 快速移动、关闭界面。

> 点击是异步的：发包后要等一 tick 再读状态。

### 界面控件

界面里那些**不是槽位的东西**——按钮、输入框、滑块、滚动列表、模组面板——用「界面控件」那组：
读 `控件 JSON` 拿到控件树，按名称或序号点击，需要时填文字、设滑块、滚列表、按回车。

- **序号只在当帧有效**：界面重排或滚动后同一个序号会指向别的控件，跨帧请用「点击名为 … 的控件」。
- **坐标是 GUI scaled**：照 `控件 JSON` 里的 `x/y` 抄，不要按截图分辨率换算。
- **滑块参数是 0~1**，不是显示值（视距 16 → `(16-2)/30 ≈ 0.467`）。
- 每次点击后读 `上次控件操作结果`：`ok` 只代表客户端已派发，不代表服务端接受。
- 有槽位的界面仍用「点击槽位」，**不要**用界面坐标点物品格。

细节见 [`docs/SCREEN.md`](docs/SCREEN.md)。

### 走向

`走向 x y z` 结束后，用 `上次走向 [进行中/到达/放弃/超时/中止]？` 判断这次到底走没走到，
再决定要不要继续下一步（例如没走到就别挖——不然会挖错位置）。

多个脚本同时走向时，**后来者会抢占前者**，被抢占的脚本读到的是抢占者的结果；
给不同走向安排不同的触发条件即可避免。「进行中」这一档能在别人正走路时主动让路。

### 攻击

没有专用攻击积木，用「点击左键」：走原版射线，客户端自己判定目标与距离，
不会出现「攻击无效实体」被服务端断开的情况。

**持续挖掘**用「按键 鼠标左键 按下」：按住期间切出窗口、最小化也会在后台继续挖——
宿主直接驱动挖掘，不依赖光标锁定与窗口焦点。打开背包等界面时按原版行为暂停，关闭后自动接上。

> 单人游戏默认已在模组设置里勾选 **失焦时不暂停**，否则切窗口会把整个世界冻住
> （多人服务器不受此限）。若手动关掉过，需要在模组设置里重新勾选。
> 后台挖掘的发包节奏与原版一致（每 tick 一次）；是否允许这类自动化由你所在的服务器决定。

### 说话与气泡

脚本的「说 / 思考」会显示在 HUD 上——这两个是 scratch-vm 的原生积木，游戏内没有渲染出口，
HUD 是它们唯一的表达通道。

| 设置项 | 默认 | 范围 | 位置 |
|---|---|---|---|
| 气泡停留 | 5 秒 | 1–15 秒 | 模组设置 → 显示 → 气泡停留 |
| 同时显示条数 | 3 | 1–6 | 模组设置 → 显示 → 同时显示气泡数 |

超出的不逐个画，而是补一行「…还有 N 条」，免得多个角色同时说话时看不出还有谁开过口。

### AI 对话

`聊天 最近` 取到玩家说的话，`让会话 [SESSION] 回应 [TEXT]` 发给大模型并等回复
（等待期间脚本挂起，不卡游戏）。接口走 **OpenAI 兼容协议**。

配置三项：`baseUrl`、`apiKey`、`model`，在 `config/turbomc.json` 的 `ai` 段或模组设置 → **AI 对话**。
没配时积木不报错，只是永远返回空串。

- **密钥不入 sb3**：导出给别人玩的工程里不会带出密钥。
- **设置界面不回显已保存的密钥**（显示为 `••••••••••`）：输入新值替换，输入 `-` 清除。

**运行状态是可见的**：HUD 会显示每个会话当前在做什么（`等待 1.2s` / `✓ 8.3s 回复前 24 字` / `✕ 超时`），
失败给出短原因（超时、HTTP 401、连接失败、空回复）。按 **F7** → 「运行状态」，还能看到每个会话的
耗时、历史轮数与最近一次回复的完整前 80 字。

> 接口返回 2xx 但内容为空算失败（日志里带 `finish_reason`），因为脚本拿到的同样是空串。
> HUD 的停留时长、最多行数与预览字数在模组设置 → **显示** 里可调。

聊天还有两处容易踩的细节：

- **代理服会把玩家聊天包成服务端消息下发**。此时只有打开「接收服务端消息作为聊天」，
  `当聊天包含` 才会触发。该通道默认只放行关键词能确定的帽子，避免插件广告把脚本刷起来。
- **`聊天 最近` 在聊天触发的脚本里返回「触发我的那条」**（已绑定到线程，不会被后到的消息覆盖）；
  其它脚本返回全局最新一条。要显式拿到触发消息用 `触发我的聊天`，非聊天脚本得到空串。

## 远程调试

> 开发功能，普通玩家可以跳过这一节。

写脚本时不必「导出 → 放进 imports → 按 F6」来回折腾：打开「远程开发桥」后，浏览器里的 TurboWarp
可以直接遥控游戏——积木读状态实时、动作真的执行、事件帽子真的触发，改完点绿旗就生效。
sb3 发布流程不变，两条路互不影响。

**打开方式**：ModMenu → TurboMC → **开发者** → 打开「远程开发桥」，HUD 会显示 `地址:端口`；
然后在 TurboWarp 里**以「不使用沙箱」方式加载扩展**，点面板上的「远程调试」填地址、端口和密钥连接。

**密钥（令牌）在哪看**：按 **F7** 打开运行面板，「远程调试」一节里就是当前令牌；也可以在
ModMenu 的同一页里查看并直接复制。浏览器面板的「密钥」填这一行，**不带令牌一律连不上**。

**想让局域网另一台机器连**：把「监听地址」改成 `0.0.0.0`（或本机内网 IP）。此时令牌是
唯一的准入控制——**它只为挡住扫描器、误连和顺手尝试，不防同网段抓包**；跨公网请自行套
隧道（frp / SSH / VPN），模组不提供 TLS。

完整步骤、画面捕获与已知限制见 [`turbowarp/README.md`](turbowarp/README.md) 第六节。

**按坐标查方块**：远程快照只能带固定字段，所以「坐标处方块 / 方块快照 / 区域扫描 / 最近方块」
四块在远程模式读不到值。需要它们时改用「查询 … → 变量」四块积木：结果写入**已存在**的同名变量
（不自动创建，名字写错会静默跳过），随后用变量或 JSON 积木读取即可。

## 无头部署（HeadlessMC 等）

没有画面就没有 F6 和 ModMenu，所以这两件事要改成配置驱动。`config/turbomc.json`：

```json
{
  "masterEnabled": true,
  "scriptEngineEnabled": true,
  "disableEngineOnExit": false,
  "unattended": { "enabled": true, "pack": "farm.sb3", "onHalt": "stop",
                  "maxRestarts": 3, "backoffMs": 5000 }
}
```

- `scriptEngineEnabled` + `disableEngineOnExit` 这两项就够「进世界自动跑、掉线重连仍跑」；
- `unattended` 只管出事之后：`onHalt=stop` 表示脚本自己调「停止全部」就停住（默认），
  填 `restart` 才按 `maxRestarts` / `backoffMs` 重启；载入失败只等文件变更后重载；
- `pack` 显式指定要跑的包，多机分发时不必依赖「上次在界面里选中了哪个」。

**改配置不用打开游戏界面**：浏览器面板的「模式」选「控制（不停 VM）」，连接后可直接启停引擎、
改白名单内的配置。控制会话**不会让内 VM 让位**，所以改配置期间脚本继续跑；断开也不会把引擎关掉。

**注意**：面板的「开始 / 停止」等价于按 F6——写的是持久开关，进程重启后保持上次状态。
无头环境会被自动识别并开启远程桥（只在本进程生效，**不写配置**），地址与令牌看日志里的
`[dev] 检测到无头环境…` 与 `[remote] 监听 …` 两行；判定不准时把 `dev.headlessDetect` 置
`always`（正常客户端被误判则置 `never`）。

常见场景：
- 夜间挂机 / 连服务器常驻：配置组合 + 无头检测自动开桥；
- 掉线重连仍跑：`disableEngineOnExit=false`；
- 脚本报错或调用「停止全部」：`unattended` 熔断（`onHalt` / `maxRestarts` / `backoffMs`）；
- 另一台机器改配置：`control` 会话 + 非回环 `dev.bindAddress`（令牌为准入控制）；
- CI 批量回归：显式写死 `unattended.pack`，成功与否看日志；
- 多机各跑不同脚本：每台显式配置 `unattended.pack`；
- 首次部署：无头检测自动开桥；判不准时把 `dev.headlessDetect` 置 `always`。

## 代理

每个游戏客户端可按**登录会话账号名**走各自的 SOCKS5 出口（支持用户名密码认证），
用于同机多开时让服务器看到不同 IP。

**覆盖范围**：进服与游戏内全部流量（Netty 游戏连接）、多人列表的服务器 ping、
authlib 认证与会话请求、服务器资源包下载、皮肤下载。本机回环（远程调试桥）始终直连；
DNS 仍在本地解析；不处理 UDP。

**配置**：Mod Menu → TurboMC 设置 → **代理**，或直接改 `config/turbomc.json` 的 `proxy` 段：

```json
"proxy": {
  "enabled": true,
  "default": "direct",
  "byAccount": {
    "Steve": "socks5://user:pass@203.0.113.10:1080",
    "Alex": "direct"
  }
}
```

- `byAccount`：账号名 → 规则。账号名与启动时的会话用户名一致（区分大小写；开发实例为 `uzsdh`）。
- `default`：未命中账号的规则，`direct` 或 `socks5://...`。
- 规则格式：`direct` 或 `socks5://[用户名:密码@]主机:端口`；密码里的 `@ : # % /` 等字符需百分号编码
  （如 `@` 写 `%40`）。
- 配置界面的「账号规则」每行一条：`账号名=规则`。

**行为与注意**

- **失败即断开**：代理不可达或认证失败时本次连接直接失败，不回退直连（避免真实 IP 泄露）；
  规则写错按同样方式拒绝连接。
- **生效时机**：界面保存后，游戏连接与服务器列表 ping 在下一次连接即按新规则选路；
  认证会话与资源包走原版启动时读取的 `netProxy`，**改动需重启客户端**。手改 `turbomc.json`
  不会被运行中的客户端热加载，需要重启。
- `byAccount` 未命中且 `default=direct` 时，日志会提示一次账号名拼写问题（区分大小写）。
- 凭据以明文存放在 `turbomc.json` 中，日志不输出密码；多开共用同一游戏目录时各实例保存会
  整份覆盖该文件（与其它配置项一致），需要独立配置请使用版本隔离目录。
- 出口 IP 质量（机房段易触发风控）、延迟与服务器条款/封号风险由使用者自行评估。

## 构建与测试

### 构建

```bash
# Loom 1.19 要求 JDK 25；系统默认的 JDK 21 会在配置阶段失败
JAVA_HOME=~/.jdks/ms-25.0.5.0.2 ./gradlew build
```

产物位于 `build/libs/turbomc-<mod_version>.jar`。

> 发布 jar **不含**冒烟类（`*SmokeTest*`、`ChatHatTest` 在 `jar` 任务里排除），
> 它们只在 `./gradlew vm*` 时用 `classes` 目录运行。

### 冒烟测试

都不需要启动客户端：

```bash
./gradlew vmSmoke                  # 顺序执行
./gradlew vmSmoke -PvmMode=hat     # 事件触发
./gradlew vmSmoke -PvmMode=block   # 阻塞动作
./gradlew vmSmoke -PvmProject=json-project.json -PvmMode=json  # JSON 全本地求值（桥调用必须 0）
./gradlew vmImport                 # sb3 解析 + 执行
./gradlew vmChat                   # 聊天帽子：一次事件只触发一次、关键词过滤
./gradlew vmKeyHat                 # 按键帽子：对得上起 1 个线程、对不上起 0 个
./gradlew vmScreenHat              # 界面帽子：按 SCREEN 字段匹配触发
./gradlew vmAi                     # AI 对话：正常 / 非 2xx / 坏 JSON / 超时 / 并发 / 端到端
./gradlew vmList                   # HUD 读列表 + 算术积木参数名映射
./gradlew vmDepth                  # 超长积木链的深度保护
./gradlew vmNumberFormat           # 数值字符串化是 ECMAScript 格式
./gradlew vmPreload -Pmode=preload # 预热前后首次载入工程的耗时对比
./gradlew exportSmoke              # 扩展释放：创建 / 内容一致不动 / 旧版覆盖
```

除 `vmPreload`（测量型）外，上面每一条都已在 CI 里逐步执行；新增冒烟任务时记得同时加进
`.github/workflows/build.yml`，否则只算本地脚本。

### 改扩展

扩展的源在 `turbowarp/src/`：`blocks.data.js`（积木与菜单）、`items.data.js`（物品表）、
`blockids.data.js`（方块表）——**方块与物品是两张表，不可互换**。

两份产物由 `node tools/build-extension.js` 生成。改扩展请改数据源，再重新生成并构建——
`config/turbomc/` 下的副本每次启动都会按 jar 内版本覆盖。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 架构、数据流、必须知道的约束 |
| [docs/CONTAINER.md](docs/CONTAINER.md) | 容器槽位操作与它的边界 |
| [docs/SCREEN.md](docs/SCREEN.md) | 界面控件操作与它的边界 |
| [docs/README.md](docs/README.md) | 文档索引 |
| [turbowarp/README.md](turbowarp/README.md) | 扩展加载步骤与积木清单 |
| [turbowarp/mapping-report.md](turbowarp/mapping-report.md) | 积木与 opcode 对应表（由代码生成） |

## 许可

MIT，见 [LICENSE](LICENSE)。
