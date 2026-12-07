# 文档索引

整个项目只维护下表这些文档，每份都有明确的职责，不重复内容。新增文档前先问：能不能补进
`ARCHITECTURE.md` 的一节？

| 文档 | 职责 |
|---|---|
| [../README.md](../README.md) | 面向使用者：装什么、怎么用、有哪些积木 |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 面向维护者：**当前实现的唯一事实来源**——数据流、代码结构、必须知道的约束 |
| [BACKLOG.md](BACKLOG.md) | **未完成工作的索引**：待决策 / 待实施 / 待验证 / 待确认，一行一件事，不含细节 |
| [PATHFINDING.md](PATHFINDING.md) | 「走向」选型与实现细节：A\* 复用、分段重规划、按键节流、踩过的坑 |
| [CONTAINER.md](CONTAINER.md) | 容器交互：积木清单、槽位编号、为什么只能走 `clickSlot`、必须知道的时序 |
| [SCREEN.md](SCREEN.md) | 界面控件：与容器的分工、序号/坐标/滑块三处语义陷阱、结果码与点不动的界面 |
| [../turbowarp/README.md](../turbowarp/README.md) | TurboWarp 扩展的加载步骤与积木清单 |

**当前有 `OPEN_HEADLESS.md`**（无头部署：S1/S2/S3 已实施并验收，含 control 会话与无人值守自愈）。
此前最后一分《走向抢占》于 2026-11-30 结案归档：D1–D4 全部拍板
（无条件抢占为设计，D2/D3/D4 维持现状），结论已并入 `ARCHITECTURE.md` §13 的
「走向之间是无条件抢占」段与 `BACKLOG.md` 的 X-44～X-47。此前视角平滑、用户摩擦两份
已于 11-29 结案删除，结论见 `ARCHITECTURE.md` §13/§26 与 X-25～X-29。

积木与 opcode 的逐条对应表由代码生成，不在上表内：
[../turbowarp/mapping-report.md](../turbowarp/mapping-report.md)
（`node tools/build-mapping-report.js`，数据取自 `Sb3Mapping.java` 与 `turbowarp/src/blocks.data.js`）。

## 维护约定

1. **改代码就顺手改 ARCHITECTURE.md**。它是唯一事实来源，落后于实现的架构文档
   比没有更糟——后来人会照着它去理解不存在的结构。
2. **能在 ARCHITECTURE.md 里补一节，就不要另开一份文档**。
3. **阶段性的评估、审计、迁移记录不进仓库**。那些内容的价值在决策过程，
   而结论已经落进代码与 ARCHITECTURE.md；留在仓库里只会与实现逐渐背离。
   需要回溯时看 `git log`，提交信息里写清了每次变更的原因。
4. **`OPEN_*.md` 是第 3 条的唯一例外**：它记录的是「已知缺陷 + 待决策项 + 未实施的候选方案」，
   用途是避免同一问题被反复重新论证。一旦决策落地（改了代码或明确不修），
   必须把结论并入 ARCHITECTURE.md / PATHFINDING.md 并删除该文件——
   留着会变成一份描述「不存在的实现」的文档。
5. **`BACKLOG.md` 是第 2 条的唯一例外**：它是未完成工作的**索引**，一行一件事、只写状态与链接，
   不复制 `OPEN_*.md` 或 ARCHITECTURE 的内容。关闭即删行；决定不做的移进「已失效」并写一句原因。
6. **扩展的两份产物是生成物，不要在产物上改**：源是 `turbowarp/src/blocks.data.js` 与
   `items.data.js`，用 `node tools/build-extension.js` 生成编辑器副本与运行时副本；
   CI 的 `--check` 会拦下与数据源不一致的产物。映射表同理，用
   `node tools/build-mapping-report.js` 生成。
