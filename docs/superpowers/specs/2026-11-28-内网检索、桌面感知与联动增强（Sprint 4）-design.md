# 内网检索、桌面感知与联动增强（路线图 Sprint 4）设计

日期：2026-11-28（HEAD d5f59c64，Sprint 1–3 已提交，全量回归基线 **3332 项 0F/0E/40S/428 类**）
状态：按用户 2026-11-26 的裁决实施（“按修正全部开工”；T19 站点检索、T20 多屏一律默认关并保留既有前置条件）。路线图原文：`minion_roadmap_and_ui_plan.md`；本档覆盖 Sprint 4 的 T19、T20、T21、T17、T22。T19 沿用[第三批文档](2026-11-22-第三批架构模块化与内网能力增强-design.md) §5 B2，T20 沿用其 C1 / C3；本档只写核实后的差异与落地细节。

## 1. 现状核查（HEAD 实测，四路只读核查）

- **T19**：`KnowledgeIndex`（`core/tools/knowledge/KnowledgeIndex.java`）不是 SQLite FTS，而是自写的倒排索引 + BM25，Gson JSON 原子落盘到 `<工作区>/.session/kb-index.json`；只有 `load` / `sync(List<Path>)` / `rank(terms)` 三个入口，按文件路径 + mtime + 大小增量，**只能索引磁盘上的文件**。分词在 `KnowledgeTool.terms`（小写、按非字母数字下划线切分、CJK 二元组），词频统计是“每个词一次全串扫描”，页面太大会很慢。`pom.xml` 没有 jsoup，也没有编码探测库；HTML 转文本只有 `WebFetchTool.stripHtml`（正则，不抽链接）。内网白名单与策略是现成的：`tools.webfetch.intranet.enabled`（默认 false）、`tools.webfetch.intranet.allowlist`、`IntranetWebFetchPolicy.allows(url)`（域名后缀 / 精确 IP / CIDR）。`TrustGate` 管的是会启动外部进程的命令，不适用于网络目标。`ToolExecutionGuard` 执行期间持有进程级 `FILE_LOCK`，只有 `WebFetch` 等经 `networkOnly` 豁免。
- **T20**：桌面工具都在 `core/tools/computeruse/`（`Screen` / `Mouse` / `Keyboard` / `Clipboard` / `Window`），随 `computerUse` 插件门控，插件默认关（`tools.json` 的 `computerUse.enabled`）。`ScreenTool` 只有 `screenshot` / `windows` / `diff`，截图用 `new Robot()` + `Toolkit.getScreenSize()`，**只有主屏**；`MouseTool.toScreen` 的钳制也只到主屏；区域截图不把原点加回去。`WindowTool` 只有 `list`（无 bounds）/ `activate` / `minimize` / `close`。`LocalOcr`（`core/tools/data`，包私有）调用 `tesseract <png> stdout -l <lang> --psm <n> -c tessedit_create_tsv=1`，TSV 走 stdout，**仓库里没有任何 TSV 解析**。全库没有 DPI、多屏、`GraphicsDevice` 相关代码。
- **T21**：T07 的图表全在 `gui.artifact`（`ChartInsight` 纯逻辑 + `ChartInsightView` JavaFX 视图）；`exportPng()` 是视图的实例方法，带保存对话框，工具层用不了。`Excel` 已有 `chart` 动作（matplotlib，`dpi=150`，无中文字体设置）。`.docx` / `.pptx` 生成全部经 Python（`python-docx` / `python-pptx`，`office_workflow.py`），写路径上**没有插图能力**；右侧画布的 docx / pptx 阅读器已经能显示内嵌图片。工具结果到画布没有专门入口，靠 `outputPath` → `GeneratedArtifactCollector` → `ui.onArtifactCreated(path)` → 自动打开“最新成果”，这条链上有多处写死的工具名单。画布预览本身有降采样（单图最长边 2400、内嵌图 1000）。
- **T17**：`Message.pinned` 现在的语义是“技能正文”（只有 `Message.skill()` 设置它，`SkillResidency` / `ContextManager` / `Microcompact` / `HistoryArchive` 都按技能处理），**不能拿来表示“用户固定的文件”**。新增 `Message` 字段必须用包装类型（归档哈希是 `sha256(gson.toJson(message))`）。压缩后已有“重读最近 ≤5 个文件”的机制（`CompactionRestore.restoreRecentFiles`，`compact.restore.enabled` 默认开）。`ContextManager` 没有任何针对单条消息的固定 / 裁剪入口；`applyToolResultBudget`（默认关）只在投影里折叠旧工具结果。`ContextRing` 是 Canvas + 纯文字 Tooltip，不可交互；右侧文件列表是 `ArtifactPreviewPane` 的“成果”菜单，每行已有上下文菜单；`WorkspaceFilesPane` 在生产环境没有调用方。
- **T22**：`IdeBridge`（`core/bridge`）是 TCP 回环 + 换行分帧 JSON，目前**只支持 Minion → IDE 的拉取**：`getSelection` / `openFile` / `openDiff` / `getDiagnostics` / `canUseTool`；`readLoop` 只认 `response` 与 `ping`，没有连接状态监听，`ide.bridge.enabled=true` 时也不会自动启动（要 `/ide start`）。VS Code 插件源码在仓库里（`tools/vscode-minion-bridge/extension.js`，零依赖 CommonJS），**没有任何选区监听**；插件指纹是 `extension.js` 的 SHA-256，改了就要用户重新批准。新界面的顶栏是 `TitleBar.unified`（38px 单行），已有 `StatusDot`。对话区的代码卡是一个 `Label`（没有行号、没有逐行点击），裸文本 `File.java:123` 不会被链接化。输入舱的“胶囊”是 `InputChip`（COMMAND / SKILL / FILE / PASTE / IMAGE），`@文件` 是内联文本；`getSelection` 最多阻塞 5 秒，必须离开 FX 线程调用。

## 2. 总体设计

### 2.1 T19 内网站点与制度库离线检索（`SiteSearchTool`，默认 OFF）

沿用 B2：`core/tools/knowledge/SiteSearchTool.java`，动作 `refresh` / `search` / `status`；`knowledge.site.enabled` 默认 false、`knowledge.site.urls` 为种子 URL；前提 `tools.webfetch.intranet.enabled=true` 且白名单非空，每个跳转都过 `IntranetWebFetchPolicy`。护栏：每轮最多 200 页、深度 ≤3、每主机 1 请求/秒、单页 ≤2MB、总量 ≤50MB、遵守 `robots.txt` 的 `Disallow`。中断响应、URL 规范化、编码优先级（Content-Type charset → `<meta charset>` → UTF-8 严格 → GB18030）照 B2。与 B2 的差异（都是核实后的落地细节）：

- **索引是文件型的**：页面快照写成 `<工作区>/.session/site-cache/<url 哈希>.txt`（抽取后的正文）与 `.html`（原文，便于核对来源），元数据（url、标题、抓取时间、正文哈希、状态）记在 `.session/site-meta.json`。`refresh` 结束后用 `KnowledgeIndex.sync(快照文件列表)` 增量更新一份独立的站点索引 `.session/site-index.json`（不和 `kb-index.json` 混用）。正文每页截到 6 万字符再入索引——分词是“每个词一次全串扫描”，不设上限会拖垮整轮。
- **HTML 抽取**：不引入 jsoup（JDK 8、零新依赖）。`WebFetchTool.stripHtml` 机械抽成包内工具类并补一个“抽同站链接”的方法：去 script / style / 注释，块级标签换行，解常见实体，`<title>` 单独取出。
- **`search` 离线可用**：站点不可达时照常查旧快照；结果每条给标题、URL、得分、命中处前后各 60 字的片段。`status` 给文档数、种子、上次刷新时间。
- **门禁**：`search` / `status` 是只读动作；`refresh` 会访问内网服务器并写盘，`isHighRisk=true` 进确认。`ToolExecutionGuard` 的 `networkOnly` 豁免名单加上 `SiteSearch`——否则整轮抓取都攥着进程级文件锁，别的工具全被挡住。不接 Cron / AutomationCenter。
- 注册：`SessionManager.newRegistry` 里 `if (config.knowledgeSiteEnabled())` 才注册；`config.properties` 与 `FeatureFlags` 补两个键；`ToolSchemaRouter` 的提示词加“内网搜索 / 制度 / 站点检索”。

### 2.2 T20 桌面 OCR 坐标接地与多屏管理（随 `computerUse` 插件，默认关）

沿用 C1 / C3。差异：

- **`ocr` 动作**（`ScreenTool`，只读，与 `screenshot` 同级）：全分辨率截图 / 裁剪（先于 1280 缩边）→ 会话临时目录里的临时 PNG → `LocalOcr` → 解析 TSV 的 level=5 词框 → 按 (block, par, line) 聚合成行。输出每行文字与中心点坐标，**同时给两份**：AWT 屏幕坐标（`Mouse` 用的那一套）与截图像素坐标（模型回传时乘 `scale`），另报 `dpiScale`。临时 PNG 在 `finally` 里立即删除，OCR 文本不落盘。
- **桥接**：`LocalOcr` 是 `data` 包的包私有类，在 `data` 包里加一个 public 的 `OcrBridge`（机械可见性），`DocumentTool` 的调用点不动。
- **TSV 解析是纯函数**（`OcrBoxes`）：行聚合、中心点、裁剪原点回加、坐标换算全部可单测。
- **DPI 的现实**：JVM 启动参数里没有 DPI 感知设置，AWT 很可能拿到的是系统虚拟化后的逻辑坐标——那样截图、点击、`Toolkit` 三者本来就在同一坐标系，换算系数是 1。**这一点只能在实机确认**，所以 `ocr` 只报坐标与 `dpiScale`，不做任何“修正”；125% / 150% 缩放 ×（截图坐标 → 点击坐标）往返误差 ≤2px 的实测矩阵仍是启用多屏的前置条件，记入验收文档。
- **`WindowTool`**：`list` 带 bounds；新增 `maximize` / `restore`（可逆、低危）、`move` / `resize`（`MoveWindow`，`isHighRisk=true`）、`alwaysOnTop`（`SetWindowPos` + `HWND_TOPMOST` / `HWND_NOTOPMOST`，`isHighRisk=true`）。`Win32Gui` 增声明 `MoveWindow` / `SetWindowPos` / `GetSystemMetrics`（虚拟屏幕 76–79）/ `GetDeviceCaps`。
- **多屏**：`ComputerUseConfig` 增 `multiMonitorEnabled`（默认 false，随 `tools.json` 的 `computerUse` 段落序列化）。开启后截图与 `Mouse` 的钳制改用虚拟屏幕 bounds；关闭时现有单屏路径逐字不变（特征化锁旧钳制）。
- `Screen` 的 `screenshot` / `windows` / `diff` / `ocr` 与 `Window` 的 `list` 目前都不在静态只读名单里（计划回合、意图守卫 GATE 会拦它们）。静态 `readOnly()` 被 `StopGate` 当作“变更证据”，本 Sprint 不动它，只在验收文档里记一笔。

### 2.3 T21 数据分析 → 图表渲染 → Word / PPT 报告内嵌

- **`Chart` 工具**（`core/tools/chart/`，Java2D，零新依赖，不用 JavaFX 也不用 Python）：
  - `render`：输入是 `data`（JSON 行对象数组，第一个键是分类列）或 `path`（CSV / TSV，UTF-8 / GBK 自动识别）；`type` 取 `bar` / `line` / `pie`，缺省按数据形状自动选（规则与 T07 的 `ChartInsight` 一致：单序列且 3–8 个分类 → 饼图，≥20 行 → 折线，其余柱状）；`series` 最多 4 个数值列；`title`；`outputPath`（必须是工作区内的 `.png`）；`scale` 1–4（默认 2）。输出高分辨率 PNG 与同名 SVG，原子写入、不覆盖已有文件，另写一份 `.chart-report.json`（行数、序列、被当作缺失的非数值单元格）。
  - `ChartRenderer`：抗锯齿、中文字体自动挑选（微软雅黑 → 黑体 → Dialog）、固定四色、数值标签、图例、空值断线。`help` 动作给出数据格式说明。
- **嵌入报告**（`office_workflow.py` + `DocumentTool`）：`docx_report` 的章节增加 `images: [{path, caption, widthCm}]`（`python-docx` 的 `add_picture`，居中 + 图注）；新增 `pptx_report`（标题页 + 每节一页：标题、要点、表格；图片单独成页并按页幅缩放）。只接受工作区内的图片，单张 ≤5MB。
- **画布**：`Chart` 写出的 PNG 与报告都经 `outputPath` 登记（把 `Chart` 加进 `GeneratedArtifactCollector`、`StopGate.mutationEvidence`、`ToolResourceScope`、`AgentToolPolicy`、`ToolSchemaRouter` 的名单与提示词“柱状图 / 折线图 / 饼图 / 图表”）。报告是最新成果，自动打开；画布里的 PNG 以最长边 2400 显示，2 倍渲染的 1600×900 刚好是原生分辨率。

### 2.4 T17 上下文固定与裁剪（Context Pin & Prune）

- **固定的是文件，不是消息**：`Session` 增 `pinnedFiles`（工作区相对路径，最多 8 个，随会话落盘；旧会话没有该字段时为空）。不复用 `Message.pinned`。
- **压缩后重注入**：`CompactionRestore.restoreRecentFiles` 先处理固定的文件（仍按“每个 ≤5000 token、总计 ≤50k、最多 5 个”的既有预算），剩下的额度再给最近读过的文件；正文仍在上下文里的（`ContextReadLedger.present`）不重复注入。
- **裁剪**：`AgentLoop.pruneToolOutput(callId)`——只在回合结束后可用（运行中返回“任务运行中不能折叠”）。把该条工具结果的原文落到 `<工作区>/.minion/tool-results/<会话>/pruned-<callId>.txt`（原文已经因超长落盘的沿用原文件），再把消息内容换成 `[已折叠：原输出 N 字符；全文见 <路径>]`，角色与 `toolCallId` 不变（工具调用与结果仍然配对），在 `artifactFence` 内改，然后 `persistSession()` 并重推上下文统计。模型需要时可以 `Read` 那个文件，所以是可逆的。
- **界面**：`ContextRing` 的纯文字 Tooltip 换成可交互的浮层（`ContextPopover`）：构成明细 + “固定到上下文”的文件（每行可取消）+ 最近读过的文件（每行可固定）+ 最大的几条工具输出（每行可折叠）。右侧“成果”列表的文件行上下文菜单加“固定到上下文 / 取消固定”；时间轴的工具行加“折叠这条输出（释放上下文）”，折叠后该行显示“已折叠”。`/context` 的文本输出补上固定文件与最大输出；新增 `/pin <路径>`、`/unpin <路径>`。
- **不做**：不自动固定、不自动折叠；不改 `ContextManager` 本体与 150K 目标；不动 `Message.pinned` 的技能语义。

### 2.5 T22 VS Code 联动（`ide.bridge.enabled`，默认关）

- **状态灯**：`TitleBar.unified` 中段（`Ctrl+K` 触发器之前）放一个 `StatusDot`：已连接常亮、未连接灰、最近出错红；悬停给出 IDE 名称与工作区；点击未连接时执行 `/ide start`，已连接时 `/ide status`。`IdeBridge` 增一个连接状态监听（握手成功 / 断开时回调）。`ide.bridge.enabled=true` 时打开工作区即自动启动桥接（现在要手动 `/ide start`，状态灯永远是灰的就没有意义）；默认关，零行为变化。
- **选区胶囊**：插件侧监听 `onDidChangeTextEditorSelection`（400ms 去抖），连接期间推送 `{type:"selection", file, startLine, …, text}`（正文截到 6000 字符）；`IdeBridge.readLoop` 认这个帧并转发给监听者。输入舱上方出现一行被动的提示“IDE 当前选区：App.java 10–24 行 · 插入”，点“插入”才进输入舱——选区是用户随时在变的，不能每次都自动附上。另给输入舱一个“插入 IDE 选区”按钮（离开 FX 线程调 `getSelection`）。`InputChip` 增 `SELECTION` 类型，发送时展开为带 `路径:起止行` 的代码块。改了 `extension.js` 指纹会变，用户需要重新批准一次插件（写进验收说明）。
- **点击行号在 VS Code 打开**：对话区里 `路径:行号` 形式的裸文本（如 `AgentLoop.java:120`）链接化；代码卡的 info string 带文件路径时（```` ```java src/A.java ````）渲染行号栏，点行号 → `IdeBridge.openFile(path, line, 1)`。IDE 未连接时链接退回“用系统默认程序打开”，行号栏不可点。

## 3. 测试与验收

- **T19**：`SiteSearchToolTest`（`com.sun.net.httpserver` 回环夹具）：白名单拒绝与逐跳检查、robots、深度 / 页数 / 速率上限、GBK 与 GB18030 页面解码、中断即停、fragment 与重复 URL 去重、站点不可达时仍可检索旧快照、刷新失败不毁旧索引、默认关时零行为变化（未注册）。受影响旧套件未经修改必须全绿：`KnowledgeIndexTest`、`WebFetchToolTest`、`IntranetWebFetchTest`、`ToolSchemaContractTest`、`ToolReadOnlyPolicyTest`。
- **T20**：TSV 解析与坐标换算的纯单元测；临时 PNG 在正常与异常路径都被删除；`multiMonitorEnabled=false` 时旧钳制逐字不变（特征化）；窗口动作的高危分类断言；真实桌面与 tesseract 的用例沿用环境守卫（没有就跳过）。
- **T21**：`ChartRendererTest`（PNG 尺寸、非空白、SVG 含序列名与中文标题、空值断线）、`ChartToolTest`（数据校验、自动选型、CSV 解码、拒绝工作区外、原子写入、不覆盖）；插图与 `pptx_report` 放进需要 Python 的集成测试（没有 Python 就跳过），脚本至少做语法检查。受影响旧套件：`GeneratedArtifactCollectorTest`、`ArtworkToolTest`、`DocumentPreviewLoaderTest`。
- **T17**：固定的文件在压缩后被重注入、最近文件只用剩余额度；裁剪后工具调用与结果仍配对、运行中拒绝、原文落盘可读；浮层的增删与命令的纯函数部分。受影响旧套件：`CompactionRestore` / `AutocompactAndRestore` / `Microcompact` 相关、`ContextRingTest`、`InputViewDraftFxTest`、`TimelineSummaryTest`。
- **T22**：`IdeBridgeTest` 增“推送选区帧被转发、未知帧仍被丢弃、连接状态监听”；插件的 `extension.js` 只做语法检查（`node --check`，没有 node 就跳过）；`MarkdownRenderer` 的 `路径:行号` 链接化；代码卡行号栏的点击；顶栏状态灯的三态。受影响旧套件：`IdeConfirmWiringTest`、`BlockNodeFactoryTest`、`MarkdownRendererTest`、`InputChipTest`。
- **全量回归**：每个提交在独立工作树里跑 `mvn -o clean test`，门禁为项数不少于上一个提交、0F/0E、跳过数不新增。
- **人工验收（用户）**：T19 在办公室真实内网站点（含 GBK 老系统）抓一轮；T20 的 Win7 100% / 125% / 150% DPI 矩阵与多屏；T21 在装了 Python 的机器上看插图与 `pptx_report`；T17 / T22 的界面观感。

## 4. 实施顺序

每项独立提交（中文 conventional commit）：设计 → T19 → T20 → T21 → T17 → T22 → README 与本档同步。T19 / T20 的实机前置条件不满足时不启用对应开关，但不影响代码提交。

## 5. do-not-touch

`StopGate` / 统一结束状态机、静态 `ToolExecutionGuard.readOnly()`、`ConfirmGate` 裁决、`AskUserQuestion` 链路、`Message.pinned` 的技能语义、`ContextManager` 本体与 150K 目标、`computerUse` 插件在 `multiMonitorEnabled=false` 时的单屏路径、`WebFetch` 的 SSRF 基线与白名单语义、classic 模式下的 `ChatView` / `TitleBar` / `tabsBar`、`keybindings.json` 覆盖机制。参考源码只读，不复制、不打包。

## 6. 实施记录（2026-11-28 补）

### 6.1 提交与全量回归

每个提交都在独立工作树里对该提交跑 `mvn -o clean test`（起点 3332 项 / 428 类）。

| 切片 | 提交 | 全量回归（项 / 跳过 / 类） |
|---|---|---|
| 设计文档 | `51175bcb` | — |
| T19 `SiteSearchTool` | `f8e0cb69` | 3342 / 40 / 429 |
| T20 屏幕 OCR、窗口、多屏 | `c73c0ee2` | 3349 / 40 / 430 |
| T21 `Chart` + 报告插图 | `b75a6716` | 3360 / 43 / 432 |
| T17 上下文固定与裁剪 | `f84628cb` | 3366 / 43 / 434 |
| T22 VS Code 联动 | `b1eed07c` | 3372 / 43 / 436（1 失败：见下） |
| 建议条位置断言修正 | `e00133af` | 3372 / 43 / 436 |
| 启动即监听 | `170379b8` | 3372 / 43 / 436 |

T22 那次全量回归的唯一失败是 `PlanSuggestBarTest`：它用整行源码文本锁死了输入舱的布局语句，而 T22 往那一行里加了一个参数（IDE 选区提示行）。T22 的定向测试漏掉了这个套件，是流程上的疏漏；修正后的断言只要求建议条排在最前，以后再插行不用改。自查时还发现自动监听只挂在“切换工作区”上、启动时并不触发，补在主窗口初始化处（新旧界面一样）。

全部 0 失败 0 错误。T21 起跳过数从 40 变成 43：新增的 `ReportImagesIntegrationTest` 3 项需要显式给出带 python-docx / python-pptx 的解释器（`-Dminion.test.python=…`），默认运行跳过；本机带解释器单独实跑 3/3 通过（Chart 的 PNG 真的嵌进了 docx 与 pptx）。

### 6.2 与前文设计的差异

**T19**
- 快照与索引都在 `<工作区>/.session/`：`site-cache/<url 哈希>.txt`、`site-meta.json`、`site-index.json`（独立的站点索引，不和 `kb-index.json` 混用）。HTML 用零依赖的正则抽取（去 script / style / 注释 / title，块级标签换行，解常见与数字实体，抽链接）。
- `IntranetWebFetchPolicy` 新增严格模式 `includes(url)`：主机必须命中白名单，公网地址也不放行——站点检索只抓用户列出的内网主机。种子、重定向的每一跳、页内发现的链接都过它。
- `refresh` 进确认（`isHighRisk`），`search` / `status` 是只读动作；`SiteSearch` 加进 `ToolExecutionGuard` 的 `networkOnly` 豁免（否则整轮抓取都攥着进程级文件锁），`StopGate.mutationEvidence` 对它恒为 false（抓网页不是对用户文件的变更）。
- 集成测试抓到一个真问题：robots.txt 解析最初没有按“组”重置适用状态，服务端先写 `User-agent: *` 再写别的组时，后面的 `Disallow: /` 被算到自己头上、整站被禁。现在一组以 User-agent 行开始、连续的 User-agent 行属于同一组。
- 中断即停的落地细节：线程带着中断标志做 NIO 读写会直接失败，所以落盘前先清掉标志、写完再恢复；中断恰好落在某一页的落盘上时（`ClosedByInterruptException`）同样停止并保留已抓到的页面。同一实例内 `execute` 串行。

**T20**
- `ToolContext` 带上应用 `Config`，`ComputerUsePlugin` 用它把设置里的 `ocr.path` / `ocr.language` 交给 `ScreenTool`，临时 PNG 放会话临时目录。`LocalOcr` 增 `tsv` 入口（输出上限 200 万字符），经 `data` 包的 public `OcrBridge` 开放。
- `psm` 在截图之前校验；`Window` 的未知动作名先于找窗口报错（原来要先找到一个窗口才会走到那句）。
- DPI 只报告 `dpiScale`（`GetDeviceCaps`），不做任何修正：JVM 启动参数里没有 DPI 感知设置，AWT 很可能拿到的是系统虚拟化后的逻辑坐标，那样截图、点击、`Toolkit` 本来就在同一坐标系；这一点只能在实机确认。

**T21**
- 数值列的判定：一列里只要没有一个解析不了的非空值就是数值列（空单元格算缺失，不让整列掉出数值列）；数值列超过 4 个时不自动截断，而是报错让模型用 `series` 指定。
- 同一套绘图指令的两种落点（`ChartCanvas`：位图与 SVG），几何完全一致。实测时抓到一个静态初始化顺序的错误：`FONT = pickFont()` 写在 `CANDIDATES` 之前，取字体时数组还是 null，静默退到了 Dialog。
- `pptx_report` 输出到新文件不弹确认（与 `docx_report` 一致：落盘前先做检查点），只有会覆盖已有文件时才要确认。
- 画布没有新增“高清预览”通路：PNG 与报告都经 `outputPath` 登记为成果，沿用“自动打开最新成果”；画布对单图按最长边 2400 显示，2 倍渲染的 1600×900 刚好是原生分辨率。

**T17**
- 固定的是文件：`Session.pinnedFiles`（旧快照为 null，读取不改写会话）。关掉“压缩后重读最近文件”也照样重读固定过的文件——那是用户的明确选择。
- 上下文浮层这一轮做成了两行提示（固定了哪些文件、最大的几条可折叠输出），操作入口在右键菜单（成果列表的文件行、时间轴的工具行），没有做成可交互的面板。
- `AgentLoop.pruneToolOutput` 本身不判断是否在运行（它只原子地替换一条消息），运行中拒绝折叠放在 `SessionManager` 那一层。

**T22**
- 代码卡的行号栏没有做：在代码卡里关联文件路径才能逐行点行号，这一轮只做了裸文本“路径:行号”的链接化（报错行、代码位置引用都是这种形式）。
- 改了 `extension.js`，插件指纹变了：要重新打包 VSIX，并在 Minion 里重新批准一次插件（插件 README 已写明）。
- 自动启动挂在主窗口初始化与 `notifyWorkspaceChanged()` 上；选区提示行只在桥接连上之后才显示，默认关着时顶栏不多出任何控件。

### 6.3 待人工验收（办公室 Win7 实机）

- T19：在办公室真实内网站点（含 GBK 老系统）上抓一轮，看 `search` 的命中与片段是否有用；默认关，开启需 `knowledge.site.enabled=true` + `tools.webfetch.intranet.enabled=true` + 非空白名单。
- T20：Win7 100% / 125% / 150% 缩放下“截图坐标 → 点击坐标”往返误差 ≤2px 的矩阵；多屏（`computerUse.multiMonitorEnabled`）；装了 Tesseract 的机器上看 `Screen ocr` 给出的坐标能否点中老客户端的按钮。
- T21：装了 Python（python-docx / python-pptx）的机器上看 docx / pptx 里的配图；画布里的图表观感。
- T17：成果列表右键“固定到上下文”、时间轴右键“折叠这条输出”、上下文浮层的两行、`/pin` `/unpin` `/context`。
- T22：VS Code 1.70.2 上重新打包并批准插件后，看顶栏状态灯、选区提示与“插入”、点“路径:行号”跳转。

### 6.4 已知边界与后续

- 站点索引的分词是“每个词一次全串扫描”，所以正文每页截到 6 万字符再入索引；大站点（上千页）需要分多轮 `refresh`。
- `Screen` / `Window` / `Mouse` / `Keyboard` 仍不在静态只读名单里：计划回合与意图守卫 GATE 会拦它们（静态 `readOnly()` 被 `StopGate` 当作“变更证据”，本 Sprint 没动）。
- 图表是词法级的 Java2D 渲染：没有对数轴、堆叠、双轴；缺失值断开或留空，不插值。
- 折叠工具输出改的是历史消息的正文，归档索引里会把它当成“旧的那条已移除、多了一条新的”；原文在 `.minion/tool-results/` 里，可再用 `Read` 读取。
- T08 的回滚确认方式仍待用户表态（见 Sprint 2 设计文档）。
