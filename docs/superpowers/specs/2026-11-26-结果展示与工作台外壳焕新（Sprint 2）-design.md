# 结果展示与工作台外壳焕新（路线图 Sprint 2）设计

日期：2026-11-26（HEAD e4c20899，Sprint 1 代码 39835241，全量回归基线 **3131 项 0F/0E/40S/399 类**）
状态：**按用户 2026-11-26 的裁决实施**（“按修正全部开工”；cyber 主题只新增、默认不变；T13 合并布局但 10 个页签的功能全部保留；T08 单文件回滚走确认 + `CheckpointStore` 预检）。路线图原文：`minion_roadmap_and_ui_plan.md`；本档覆盖 Sprint 2 的 T07、T08、T12、T13。Sprint 1 的做法与教训见 [Sprint 1 设计文档](2026-11-26-科技感界面与对话流全链路焕新-design.md)。

## 1. 现状核查（HEAD 实测）

- **T07**：`DocumentPreviewLoader.TEXT_FORMATS` 把 `csv`/`tsv`/`json` 都当作纯文本预览，且 `DocumentPreviewLoaderTest` 断言 csv/tsv 按文本加载；只有 `.xlsx/.xls` 经 `XlsxPreview.load` 变成 `List<Sheet>`（≤200 行、≤30 列）交给 `WorkbookPreviewView`（每表一个只读 `TableView` + 复制 CSV）。SQLite 查询结果不出现在预览面板里。
- **T08**：`ConfirmSheet` 的 Write/Edit 对照是上下两个只读 `TextArea`（各限 6 行可见）。检查点是会话级的：`<workDir>/.minion/checkpoints/<sessionId>/`，`CheckpointStore.restore(id)` 直接把旧镜像拷回去、**没有预检也没有备份**；`restoreGroup(id)` 才做“预检 + 先备份 + 加锁恢复”，但作用范围是整个分组。子 Agent 产物合并的预览是一个 `Alert` 里的 `TextArea`（`OutputMerge.Plan.preview`）。仓库里没有任何 diff 组件。
- **T12**：主题是 `Theme.Variant` 枚举（7 个）+ `workbench.css` 里每个主题一个 `-wb-*` 令牌块；设置窗、`/theme`、命令面板都遍历枚举，新增主题只需加枚举值与令牌块。默认 `obsidian`。
- **T13**：`TaskDashboard` 是带系统标题栏的 `Stage`，一个 `TabPane` 10 个页签：主任务与断点、子 Agent、任务/后台看板、记忆解释、多Agent只读复核、Hooks、上下文预算、待执行队列、旁支提问、可靠执行工作台。其中子 Agent 页已是带状态徽章的表格，待执行队列是列表，其余以只读文本为主。`TaskState.Child` 没有时间戳字段，做不出真实耗时条。1 秒轮询刷新，`runningFirst`/`statusClass` 有测试。

## 2. 总体设计

### 2.1 T12 `cyber` 主题（只新增）

- `Theme.Variant` 末尾追加 `CYBER("cyber", "深空电光青")`；设置窗、`/theme`、命令面板自动出现，默认仍是深夜黑。
- `workbench.css` 新增 `.minion-workbench.theme-cyber { … }` 令牌块：深空蓝黑底 + 电光青强调 + 一套独立的功能色（危险/警告/成功/工具紫）。只定义令牌、不写任何 cyber 专属规则——所有组件已经只认 `-wb-*` 令牌，换令牌即换肤。它是深色主题，`ContextRing.isLightTheme()` 与各处浅色专用覆盖都不受影响。
- 路线图里的“同步校准亮色 mist/light 对比度”“统一全局圆角规范与图标尺寸”**不做**：那要改所有主题共用的规则，会让默认外观发生变化，与“默认不变”的裁决冲突。
- 测试：新增 `ThemeTokensTest`——解析 `workbench.css`，断言每个主题块定义的令牌名集合与基础块一致（现有 7 套一并受检）；`Theme.variant("cyber")` 能解析、未知值仍回落深夜黑、枚举首位仍是深夜黑。

### 2.2 T08 Diff 审阅与单文件回滚

**(a) 纯逻辑 `com.minion.core.diff.LineDiff`**（不依赖 JavaFX）：
- 行级 diff：先裁掉公共首尾行，再对中段做 LCS（单元格数超过上限时退化为“整段替换”，保证大文件也能出结果），输出 `EQUAL / DELETE / INSERT` 操作序列。
- 把相邻的删除/插入配成“替换”，对每一对再算行内差异（公共前缀/后缀之外的部分），供界面高亮。
- 统计：新增行数、删除行数。
- 文本判定：只对能按 UTF-8 解码且不含 NUL、不超过 2 MB 的内容做行 diff；其余报告为二进制。

**(b) `gui/artifact/UnifiedDiffView`**：`ListView` 逐行渲染「旧行号 | 新行号 | 标记 | 文本」，删除/新增行用成功色/危险色的不透明底色，行内变化用更亮的文字色；连续 8 行以上未改动折叠成一行“… N 行未改动 …”（点击展开）；最多渲染 3000 行并注明。只读。

**(c) 接入三处既有界面（都是把“上下两块文本”换成统一 diff，数据来源与判定逻辑不动）**：
- `ConfirmSheet` 的 Write/Edit 对照：新旧文本都有时显示 `UnifiedDiffView`；只有一侧（新建文件 / 删除）时保留现有单块展示。
- 右侧画布：产物菜单增加“查看与上一版本差异”（历史版本菜单里已有同一文件的内部快照时可用），弹窗里用 `UnifiedDiffView`。
- 子 Agent 产物合并预览：源文件与目标文件都是文本时，弹窗显示 `UnifiedDiffView`，原有的哈希与说明文字放在标题区；否则维持原来的文本预览。

**(d) 对话里的“本轮变更”折叠条与单文件回滚（仅新对话界面）**：
- 数据 `TurnChanges.load(workDir, sessionId, sinceMillis)`：按会话检查点目录列出本轮（`since` = 本轮用户消息到达时间）创建的检查点，按目标文件归并——本轮内该文件**最早**的检查点是“修改前”，磁盘上的当前文件是“修改后”；逐文件算增删行数，得到 `List<FileChange>`（相对路径、检查点 id、+N/−N 或“二进制/新文件/已删除”）。
- 界面：最终回复定稿后，在回复卡下方挂一条折叠条 `本轮变更 3 个文件（+142 / −28）`，展开是文件列表；点文件弹出 diff 弹窗（`UnifiedDiffView` + “还原到修改前”按钮）。本轮没有文件写入就不出现。计算在后台线程，结果回来时校验会话与轮次仍一致。
- 回滚 `CheckpointStore.restoreSingle(id)`（内核附加，additive）：拿工作区排他锁与路径锁后依次做**预检**（当前文件哈希必须等于检查点登记的修改后哈希，旧镜像哈希必须完好）→ **先备份**（为当前版本建一个 `restore-backup` 检查点）→ 恢复。任何一步不满足就整体不动并给出原因。与 `restoreGroup` 同一套锁与顺序。
- 回滚必须经过用户确认：点“还原”先重算一次 diff 并弹确认卡（`ConfirmSheet`），同意后才调用 `restoreSingle`，结果以系统行回到对话。不经过 ConfirmGate 的规则裁决——这是用户亲手发起的操作，永远问一次。
- classic 界面不出现折叠条；`AgentUi`、`EventList`、`StopGate`、子 Agent 语义均不动。

### 2.3 T07 表格的图表洞察

- **纯逻辑 `gui/artifact.ChartInsight`**：表头识别（首行多数为非数值文字则视为表头，否则用列字母）；列类型（非空单元 ≥80% 能解析为数值即为数值列，支持千分位、百分号、货币符号、括号负数）；自动选一个分类列（文本列、去重后 ≤60）与数值列（最多 6 列）；建议图型（单数值列且分类 ≤8 → 饼图；行数 ≥20 → 折线图；否则柱状图）；KPI（行数，每个数值列的合计/均值/最小/最大）。没有任何数值列时返回“无可用数据”。
- **`ChartInsightView`**：顶部图型切换（柱状图 / 折线图 / 饼图 / 堆积面积图）与分类列、数值列选择；中部 KPI 指标卡；下部 JavaFX 原生图表，颜色全部取 `-wb-*` 令牌，关闭动画（软件渲染下不给每帧开销）；“导出 PNG”把当前图表截图存盘。数值轴刻度与图例文字用主题墨色。
- **接入**：
  - XLSX：`WorkbookPreviewView` 每个工作表的工具条增加「表格 | 图表洞察 | 统计摘要」切换，表格视图仍是默认。
  - CSV/TSV：默认预览**保持纯文本不变**（有测试锁定），工具条多一个“图表洞察”按钮，点击后把已加载的文本解析成表格再进入 `ChartInsightView`。
  - SQLite/JSON 不在本项范围：它们不经过预览面板的表格视图，路线图的描述与实际不符，记录在此。

### 2.4 T13 任务面板四面板

- **窗口**：改为与主窗一致的无边框窗口——`StageStyle.UNDECORATED` + `TitleBar.unified(...)`（徽标 | 面板标题 | 窗口三键），可拖动、双击最大化、手动最大化不遮任务栏；挂 `ResizeHelper` 可缩放；仍是非模态窗口，仍可开多个。
- **布局**：左侧四项导航 + 右侧内容区；每个面板 = 顶部状态区（可视化）+ 内层页签（原 10 个页签的原 pane 构造方法**原样搬入**，功能一项不少）：
  1. **任务与验收**：[主任务与断点 | 任务/后台看板 | 待执行队列]。状态区：执行状态、已用时长、自动续接次数、断点文件数、证据（成功/总数）五枚指标卡，下面一排证据徽章（工具名 + 成功/失败，取自 `TaskState.evidence`）。
  2. **多 Agent 协同**：[子 Agent | 多Agent只读复核]。状态区：运行中/总数指标卡 + 每个子 Agent 一枚状态徽章（运行=警告色、完成=成功色、失败=危险色）。
  3. **上下文与记忆**：[上下文预算 | 记忆解释 | 旁支提问]。状态区：占用比例指标卡 + 上下文构成条（复用 `ContextBreakdown` 的四类）。
  4. **门禁审计与自动化**：[Hooks | 可靠执行工作台]。
- 不做的：并发泳道与耗时条——`TaskState.Child` 没有时间戳，补字段属于内核改动，不在本项范围；用状态徽章与已有的 Token/上下文列代替。
- 刷新仍是 1 秒轮询；状态区只在所属面板可见时重绘。
- 测试：新增 `TaskDashboardLayoutTest`——10 个原页签在 4 个面板里各出现且只出现一次；指标卡与徽章的取数是纯函数并单测；`TaskDashboardStatusStyleTest` 未经修改全绿。

## 3. 测试与验收

- **纯逻辑单测**：`LineDiff`（增删改、行内差异、折叠、统计、大文件退化、二进制判定）、`TurnChanges`（按轮筛选、同文件多次编辑取最早镜像、增删行数）、`CheckpointStore.restoreSingle`（成功、当前版本冲突不动、旧镜像损坏不动、恢复前有备份）、`ChartInsight`（表头、数值解析、列选择、图型建议、KPI、无数据）、CSV 解析、四面板映射与指标卡取数、主题令牌齐备。
- **FX 冒烟**：`UnifiedDiffView` 行渲染与折叠；`ChartInsightView` 切换图型；`WorkbookPreviewView` 模式切换；任务面板窗口装配。
- **受影响旧套件未经修改必须全绿**：`CheckpointStoreTest`、`OutputMergeFTest`、`CoordinatedChildHostTest`、`DocumentPreviewLoaderTest`、`ArtifactPreviewPaneTest`、`PagedPreviewUpgradeTest`、`TaskDashboardStatusStyleTest`、`ConfirmGate*`、`WriteTool/EditTool` 相关测试。
- **全量回归**：每个提交在独立工作树里对提交后的代码跑 `mvn -o clean test`，门禁 ≥3131 项、0F/0E、跳过数不新增。回归运行期间主工作树不跑任何测试、`taskkill`、`sleep`（Sprint 1 实证：后台等待循环派生的 `sleep.exe` 会让 `BashToolTest` 误报）。
- **人工验收（用户）**：cyber 主题观感；Write/Edit 确认卡里的 diff；本轮变更折叠条与单文件回滚；XLSX/CSV 的图表与 PNG 导出；任务面板四面板在无边框窗口下的拖动、最大化与缩放。

## 4. 实施顺序

每项独立提交（中文 conventional commit）：T12 cyber 主题 → T08(a)(b)(c) Diff 组件与三处接入 → T08(d) 本轮变更与单文件回滚 → T07 图表洞察 → T13 任务面板 → README 与本档同步。

## 5. do-not-touch

`StopGate`/统一结束状态机、控制循环指纹、子 agent 派发/后台等待/复核证据语义、ConfirmGate 13 步裁决与 H2 权限优先级、`AskUserQuestion` 的挂起与回答链路、`EventList` 的分页/裁剪/引导回执索引、`MessageTextArea` 的自适应高度与焦点治理、`MessageTextPane` 分页、`CheckpointStore.restore/restoreGroup` 的既有语义、`DocumentPreviewLoader` 对 csv/tsv 的文本预览、classic 模式下的 `ChatView`/`TitleBar`/`tabsBar`/输入框宽度规则、既有 7 套主题的令牌取值、`keybindings.json` 覆盖机制。

## 6. 实施记录

（实施完成后补：提交与回归、与本档的差异、待实机验收、已知边界。）
