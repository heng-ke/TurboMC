# 文档索引

每份文档只负责一类内容，不重复其他文档的信息。新增文档前先问：能不能补进 `ARCHITECTURE.md` 的一节？

| 文档 | 职责 |
|---|---|
| [../README.md](../README.md) | 面向使用者：安装、快速开始、功能与配置入口 |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 面向维护者：**当前实现的唯一事实来源**——数据流、代码结构、必须遵守的约束 |
| [BACKLOG.md](BACKLOG.md) | **未完成事项索引**：待决策 / 待实施 / 待验证 / 待确认，一行一件，不含细节 |
| [PATHFINDING.md](PATHFINDING.md) | 「走向」子系统实现说明：状态机、A\* 复用、分段重规划、按键节流与实现坑 |
| [CONTAINER.md](CONTAINER.md) | 容器交互：积木清单、槽位编号、为什么只能走 `clickSlot`、必须知道的时序 |
| [SCREEN.md](SCREEN.md) | 界面控件：与容器的分工、序号/坐标/滑块语义、结果码与点不动的界面 |
| [../turbowarp/README.md](../turbowarp/README.md) | 面向脚本作者：扩展加载、积木语义、控制面板与快照字段 |

积木与 opcode 的逐条对应表由代码生成，不在上表内：
[../turbowarp/mapping-report.md](../turbowarp/mapping-report.md)
（`node tools/build-mapping-report.js`，数据取自 `Sb3Mapping.java` 与 `turbowarp/src/blocks.data.js`）。

## 维护约定

1. **改代码就顺手改 ARCHITECTURE.md**，它是当前实现的唯一事实来源；文档落后于实现比没有更糟。
2. **只写当前事实，不写过程**：架构与使用文档不记发布日期、版本变更、拍板过程、已废弃方案或临时状态；需要回溯看 `git log`。
3. **阶段性的评估、审计、迁移记录不进仓库**；结论并入代码与 `ARCHITECTURE.md`。
4. **临时设计文档（`OPEN_*.md`）**：仅用于记录尚未定案的缺陷与候选方案；决策落地后把结论并入 `ARCHITECTURE.md` / 对应子系统文档并删除文件，不留档。
5. **`BACKLOG.md` 只做未完成事项索引**：一行一件事、只写状态与链接，关闭即删行，不复制其他文档内容。
6. **跨文档引用用符号与章节标题，不写 `file:line`**。
7. **扩展的两份产物是生成物，不要在产物上改**：源是 `turbowarp/src/blocks.data.js` 与 `items.data.js`，用 `node tools/build-extension.js` 生成；CI 的 `--check` 会拦下不一致的产物。映射表同理，用 `node tools/build-mapping-report.js` 生成。
