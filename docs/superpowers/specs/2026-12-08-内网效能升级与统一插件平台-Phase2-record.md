# 内网效能升级与统一插件平台 · Phase 2 记录（2026-12-08）

> **状态**：W11～W15 代码完成、离线单测通过；**W5（Win7 内网实机验收，Phase 0 遗留）仍未执行**。
> 本记录按开发说明第 8 节的模板写。所有数字都来自本机（Windows 11、Zulu 8u514）的离线回归与单测，
> 不能替代内网 Win7 实机与真实内网模型上的结果。Phase 0 / Phase 1 的部分见同目录的
> `2026-12-07-内网效能升级与统一插件平台-Phase0-record.md`、`…-Phase1-record.md`。

## 1. 来源与范围

- 开发说明：`docs/superpowers/plans/2026-12-06-内网效能升级与统一插件平台开发说明.md`。本记录做 Phase 2（W11～W15）。
- 基准：`release-v2.4` 的 `18cd548`。全部工作在分支 **`feat/intranet-plugin-platform`** 上：Phase 2 是 13 个代码提交
  （W11 一个、W12 一个、W13 六个、W14 四个、W15 一个），另加本记录所在的收口提交；**没有推送、没有合并回
  `release-v2.4`、没有改版本号**（`BuildInfo.VERSION` 仍是 2.4.25）。
- 测试环境：Windows 11（10.0.26100）、Zulu JDK 8u514、离线 Maven 仓库、本机安装的 Chrome（W11 的 7 项真实浏览器用例）。
  目标环境是 Win7 + Zulu 8u222 + Chrome 109，见第 6 节。

## 2. 已完成的工作包与提交

| 工作包 | 提交 | 改动范围（文件数） | 做了什么 |
| --- | --- | --- | --- |
| W11 浏览器 | `19bd450`（26） | `BrowserSession`、`CdpClient`、新增 `BrowserTabHandle`、`BrowserTool` 与四个动作工具、`BrowserReliability`、`AccessibilitySnapshot`、`ChromeLauncher`、`BrowserManager`、`BrowserPlugin`、`BrowserConfig`、新增 `BrowserConfigDialog`、`DiagnosticsTool`；新增 `BrowserIframeAndCdpInputTest`、`BrowserFlattenSessionTest`、`BrowserConfigDialogTest`，5 个已有测试类 | 跨 iframe 的快照与动作（含跨进程 iframe）、CDP 原生点击 / 输入、每会话页签绑定、上传进 iframe、扁平化附着、附着到已在运行的 Chrome |
| W12 Computer Use | `a88bd56`（15） | 新增 `UiaBridge`、`UiaClient`、`DpiMapper`；`WindowTool`、新增的 `ui_tree` / `click_control` / `ui_invoke` / `ui_set_value`、`Win32Gui`、`ScreenTool`、`ComputerUseAuditor`、`OcrBoxes`、`ComputerUsePlugin`；新增 5 个测试类 | 原生 UIA 控件树、动手前四道核对、真实缩放的 DPI 换算与交叉校验、菜单栏直读补齐、`Screen` 只读 |
| W13 权限冒泡 | `09b4b50`（17） | `ConfirmGate`、`ConfirmUi`、`GuiConfirmUi`、`IdeConfirmUi`、`ConfirmSheet`、`SubAgentLoop`、`AgentLoop`、`SessionManager`、`Config` + 两个 properties、两个样式表；新增 `ConfirmGateBubbleTest`、`SubAgentPermissionBubbleTest`、`GuiConfirmUiBubbleFxTest` | 子 Agent 的权限确认冒泡到主界面那张卡；等用户不扣时限；询问串行化可被中断；`agent.child.permissionBubble` |
| W13 子 Agent 加载技能 | `17e053f`（6） | `SubAgentLoop`、`SkillTool`、`AgentToolPolicy`、`AgentLoop`；新增 `SubAgentSkillLoadTest` | 子 Agent 只读加载技能，正文回到它自己的上下文 |
| W13 并发窗口 | `4a6eb57`（6） | `ModelRequestAdmission`、`SubAgentLoop`、`AgentLoop`；`ModelRequestAdmissionTest`，新增 `SubAgentAdmissionWindowTest` | 同端点子 Agent 在途请求数的 AIMD 窗口 |
| W13 独立复核分块 | `74587dd`（6） | `IndependentReviewBatches`、`GitTool`、`AgentLoop`；`IndependentReviewBatchesTest`、`IndependentReviewPolicyTest` | 单文件过大时按 hunk / 行块切分；放不下时跳过生成物并在结果里点名 |
| W13 统一作业账本 | `3b64ab3`（12） | 新增 `BackgroundWorkLedger`；`AgentLoop`、`BrowserActionTool`、`BrowserSession`、`WorkspaceRuntimePane`、`SessionManager`；新增 `UnifiedJobLedgerTest`、`BrowserDownloadLedgerTest`、`BrowserDownloadLedgerWiringTest`、`WorkspaceRuntimePaneRowsTest`，`BackgroundChildAgentTest` | 子任务、自动化回合、浏览器下载登记进会话账本，面板里看得到、停得下 |
| W13 角色化团队 | `c159908`（9） | 新增 `TeamRole`、`TeamRoleTools`；`TeammateRunner`、`ConfirmGate`、`SessionManager`；新增 `TeammateRolesTest`、`TeamRoleToolsTest`，`ConfirmGateBubbleTest` | coder / office / reviewer 三种角色的工具口径、worktree 隔离、团队成员的权限冒泡 |
| W14 会话级权限隔离 | `677f667`（8） | `ConfirmGate`、`RuleStore`、`Session`、`SessionManager`；新增 `ConfirmGateSessionIsolationTest`、`RuleStoreSessionViewTest`，`SessionManagerCommandControlsTest` | 每个对话一扇确认门；`/auto` `/full` `/default` 只改当前对话 |
| W14 Bash 分析器 | `0e58763`（4） | `BashCommandAnalyzer`；新增 `BashCommandAnalyzerTest`，`WorktreeCommandPolicyTest` | 全局选项之后的只读 git 子命令放行；`awk` 专用验证器 |
| W14 自动化任务 | `e75cbb6`（20） | 新增 `CronExpr`、`AutomationGrants`；`LocalJobs`、`CronTool`、`AutomationCenter`、`ToolExecutionGuard`、`ConfirmGate`、`AgentLoop`、`Notifier`、`MainWindow`、`SessionManager`；新增 `CronExprTest`、`LocalJobsTest`、`AutomationGrantsTest`、`ScheduledGrantTest`、`AutomationCenterTest`、`SessionManagerNotificationFocusTest`，2 个已有测试类 | 标准 Cron、递归监听、任务级扩展授权、任务结束通知点击回到对话 |
| W14 Diff 审阅 | `a4b549f`（13） | 新增 `HunkRevert`；`LineDiff`、`UnifiedDiffView`、`WorkspaceChangesPane`、`BlockNodeFactory`、两个样式表；新增 `LineDiffHunksTest`、`HunkRevertTest`，3 个已有测试类 | 右侧栏彩色分块对照、文件筛选、复制差异、块级回滚；代码卡行号栏（默认不带） |
| W15 检索与 LSP | `223e981`（8） | `CodeIndexTool`、`RepoMap`、`LspTool`；新增 `LspToolProtocolTest` 与测试支撑类 `MockLspServer`，`CodeIndexToolTest`、`RepoMapTest` | 源文件按 UTF-8 / GBK / UTF-16 解码、目录校验继承、单文件符号缓存；`LspTool` 按 LSP 3.17 修报文（默认仍关） |
| Phase 2 收口 | 本记录所在的提交 | 本记录、README 顶部、待完善清单、`docs/ARCHITECTURE.md` | 文档同步 |

`docs/ARCHITECTURE.md`「内网效能升级 Phase 2」一节有逐项的行为说明。

## 3. 核对后与开发说明不一致、或说明里没有的地方

动手前逐条对着代码核对了说明里的“证据”，W11～W15 点名的证据都属实。下面是实现时按实际情况改做法或补充的。

| # | 工作包 | 说明的说法 | 核实结果与处理 |
| --- | --- | --- | --- |
| 1 | W11 | —— | 开发说明没有为它定义 `config.properties` 键：原生输入与扁平化附着**没有开关**，需要旧行为只能改代码。新增的只有 tools.json 里的 `browser.attach`（默认 false） |
| 2 | W11 | —— | 本机这版 Chrome 的 `DOMSnapshot.captureSnapshot` 即使补上必填参数也不返回布局数据（原代码的调用一直在被吞掉，没改）。所以 `in-viewport` 标记只对主框架节点有意义 |
| 3 | W11 | —— | minion 自己启动的 Chrome 没有挂进 Job Object（Win7 不支持嵌套 Job），`stop()` 仍只结束主进程；`setAutoAttach` 顺带挂上的 worker 一律忽略 |
| 4 | W12 | —— | 没有 `config.properties` 键；新动作不用就不会触发 |
| 5 | W12 | 按 `LOGPIXELSX` 取缩放 | minion 的 JVM 是 DPI 不感知的，`LOGPIXELSX` 恒为 96、任何缩放下都报 1.0。改用 `DESKTOPHORZRES / HORZRES`，并用同一个窗口的两份宽度做交叉校验，对不上就拒绝按坐标点击 |
| 6 | W12 | —— | 没有调 `SetProcessDPIAware`：它会改变整个 JavaFX 界面和截图的坐标系，而且必须在建任何窗口之前调 |
| 7 | W13 冒泡 | —— | A/B 时发现 `askInTurn` 里「线程已中断则不弹卡」的显式检查是冗余的（可中断的锁已经拦住），删掉了 |
| 8 | W13 并发窗口 / 复核 / 账本 / 团队 | —— | 都没有新的配置键：并发窗口的上限就是既有的 `agent.childConcurrency`，其余是代码里的固定口径 |
| 9 | W13 团队 | coder 可以用 Git | Git 是**只读**（沿用现有 worktree 口径：提交会让逐文件合并验收对不上）；「权限冒泡」对 coder 实际触发的是 Build / 高危工具和越界访问 |
| 10 | W13 账本 | 子任务「看得到、停得下」 | 子任务本来就能在该面板看到和停止（来自 TaskState）。这次补的是账本登记（可审计的历史与取消记录）、一致的停止入口，以及后台子任务这类原先不在账本里的工作 |
| 11 | W14 隔离 | —— | 行为变化：workspace.json 里的项目级权限选择仍然保存，含义变成「之后在本项目新建对话的起点」 |
| 12 | W14 分析器 | —— | `-c`（能注入配置）与 `--exec-path`（能改写程序查找路径）**不**跳过：后面跟着只读子命令也按写操作处理 |
| 13 | W14 自动化 | “输出到指定交付目录” | 限定为项目之内、且必须已经存在；启用后目录被删了任务暂停 |
| 14 | W14 自动化 | “只读数据库查询” | 不含 `export`（它往工作区落文件） |
| 15 | W14 自动化 | —— | 监听深度上限 10、各层文件数上限 2000 是开发说明没写的保护值 |
| 16 | W14 Diff | “块级回滚（`git apply -R` 思路）” | 没有起 `git apply`：按字节在内存里反向套用——不依赖索引状态、不产生 `.rej`、CRLF 文件不会混出一半 LF。换回的行跟随现文件的换行符 |
| 17 | W14 Diff | 代码卡“可选”行号栏 | 做成开关、默认不带；超过 2000 行的卡不排行号 |
| 18 | W14 Diff | —— | 对照上限 2 MB、行号上限 2000 行是开发说明没写的保护值 |
| 19 | W15 | “复用 `TextFiles` 编码自动探测（UTF-8 / GBK / UTF-16）” | `TextFiles` 实际只探测 UTF-8 / GBK。UTF-16（带 BOM）在 `CodeIndexTool` 里补的，没有改 `TextFiles`——它被 Read / Edit / Write 共用 |
| 20 | W15 | 缓存“基于 mtime+size” | 在 mtime + size 之外还比内容摘要。只看前两项，“同尺寸同 mtime 的改写”会拿到旧结果，而这是类注释和现有单测明确保证不会发生的 |
| 21 | W15 | 只点了 `CodeIndexTool.java:154` | 同一工具的 `map` 动作（`RepoMap`）另有一处写死的 UTF-8，一并改了 |
| 22 | W15 | —— | `TextFiles` 在既不是 UTF-8 也不是 GBK 的字节上会抛异常；`CodeIndexTool` 里加了兜底（按原办法硬解），否则一个 Latin-1 存的源码会让整次扫描失败 |
| 23 | W15 | 仅修四项 | 另外修了同一份代码里的：`initialize` 不带编号、`result:null` 被当成超时、服务端反向发的请求被当通知丢掉、握手失败后进程留在那儿、输出断了报成超时、相对路径按进程当前目录解析、启动命令不支持带引号的路径 |

## 4. A/B 对比验证记录

每一项都是“把改动关掉（或换回旧逻辑）→ 新用例失败；恢复 → 通过”，不是只写永远通过的断言。统计口径：
**开关** = 不同的切换点；**转红项** = 关掉之后失败的用例次数（同一用例在不同开关下各算一次）。

| 工作包 | 开关 | 转红 | 转红项 | 用例 |
| --- | --- | --- | --- | --- |
| W11 浏览器 | 10 | 10 | 24 | `BrowserIframeAndCdpInputTest`（本机真实 Chrome）、`BrowserFlattenSessionTest`、`CdpClientTest`、`AccessibilitySnapshotTest`、`ChromeLauncherTest`、`BrowserManagerTest`、`BrowserConfigDialogTest`：子 frame 收集 9、原生点击 4、原生输入 1、跨进程偏移 2、frame 版本 2、页签绑定 2、附着模式 1、上传会话 1、事件过滤 1、端点路径 1 |
| W12 Computer Use | 15 | 14 | 40 | `DpiMapperTest`、`UiaBridgeParseTest`、`WindowToolUiaTest`、`ComputerUseReadOnlyTest`、`ComputerUseUiaNativeTest`。不转红的 1 个：去掉环境变量的 `[string]` 转换——防御性代码，本机上两边读出来本来就是 `$null` |
| W13 权限冒泡 | 26 | 25 | 55 | `ConfirmGateBubbleTest`、`SubAgentPermissionBubbleTest`、`GuiConfirmUiBubbleFxTest`。不转红的 1 个：已中断线程的显式检查（冗余，已删） |
| W13 子 Agent 加载技能 | 12 | 12 | 33 | `SubAgentSkillLoadTest` |
| W13 并发窗口 | 9 | 9 | 20 | `ModelRequestAdmissionTest`、`SubAgentAdmissionWindowTest` |
| W13 独立复核分块 | 27 | 27 | 48 | `IndependentReviewBatchesTest`、`IndependentReviewPolicyTest` |
| W13 统一作业账本 | 29 | 29 | 53 | `UnifiedJobLedgerTest`、`BackgroundChildAgentTest`、`BrowserDownloadLedgerTest`、`BrowserDownloadLedgerWiringTest`、`WorkspaceRuntimePaneRowsTest` |
| W13 角色化团队 | 18 | 18 | 50 | `TeammateRolesTest`、`TeamRoleToolsTest`、`ConfirmGateBubbleTest` |
| W14 会话级权限隔离 | 17 | 17 | 41 | `ConfirmGateSessionIsolationTest`、`RuleStoreSessionViewTest`、`SessionManagerCommandControlsTest` |
| W14 Bash 分析器 | 19 | 19 | 38 | `BashCommandAnalyzerTest`、`WorktreeCommandPolicyTest` |
| W14 自动化任务 | 47 | 47 | 809 | `CronExprTest`、`LocalJobsTest`、`AutomationGrantsTest`、`ScheduledGrantTest`、`AutomationCenterTest`、`CronToolTest`、`NotifierTest`、`SessionManagerNotificationFocusTest` |
| W14 Diff 审阅 | 26 | 26 | 339 | `LineDiffHunksTest`、`HunkRevertTest`、`UnifiedDiffViewFxTest`、`WorkspaceChangesPaneTest`、`BlockNodeFactoryTest` |
| W15 检索与 LSP | 33 | 33 | 74 | `CodeIndexToolTest`、`RepoMapTest`、`LspToolProtocolTest` |

合计 288 个开关，286 个转红（1624 项）；不转红的 2 个都是查清了原因的（防御性代码、冗余代码）。

**收口时补掉的三个缺口**（整理本记录、对着旧汇总逐批核对时发现的；之前的提交说明里没有体现）：

- W11「附着模式」：当时的汇总文件里这一批是绿的，实际后来又跑了 5 轮把切换写对（`w11ab-attach-off6.log`：`attachModeOpensItsOwnTabAndLeavesExistingTabsAlone` 转红），只是结果没写回汇总。
- W12「菜单栏补齐」：当时的替换是多行写法，逐行处理的 perl 根本没命中源码（那一批不算数），也没有补跑。收口时重新做：关掉 `WindowTool` 里的补齐那一步（`menu.apply(w.hwnd)` 换成空表），`menuBarItemsAreAppendedOnlyWhenUaDoesNotShowTheMenu`、`menuItemsAreClickedAtTheirCentreAfterBeingReRead` 转红。
- W13「角色优先用派发时的定义名」：两轮的替换都让代码编译不过，等于没有验证过。收口时把赋值换成空操作（`role = role;`），`SubAgentPermissionBubbleTest.sourceUsesTheDefinitionNameAsRole` 转红。

**写测试时当场抓到的实现错误**（都已修）：启用任务落在触发分钟里会把“下一次”算到明天（`LocalJobs.firstFire`）；计划回合里反正会被只读限制拦下的调用先弹了确认卡（守卫排在确认门之后）；`saveJob` 校验的是默认工具表而不是表单里的（潜伏）；代码卡的「行号」按钮对超过 2000 行的卡没有置灰；`LspTool` 新写的握手没带编号、Mock 的答复被套了两层、Gson 打印时丢掉值为 null 的成员、`CodeIndexTool` 换用 `TextFiles` 后一个 Latin-1 文件会让整次扫描抛异常。

## 5. Maven 离线回归数据

命令（每个工作包末跑受影响的套件；阶段末跑全量）：

```
mvn -o -Dmaven.repo.local=<离线仓库> -DargLine="-Djava.io.tmpdir=<临时目录>" [-Dtest=<受影响的套件>] test
```

| 时点 | 范围 | 测试类 | tests | failures | errors | skipped |
| --- | --- | --- | --- | --- | --- | --- |
| Phase 1 末（`0d1a0a5`） | 全量 | 589 | 4243 | 0 | 0 | 37 |
| W14 自动化（`e75cbb6`） | 受影响的套件 | 46 | 398 | 0 | 0 | 1 |
| W14 Diff（`a4b549f`） | 受影响的套件 | 39 | 342 | 0 | 0 | 0 |
| W15（`223e981`） | 受影响的套件 | 7 | 70 | 0 | 0 | 1 |
| **Phase 2 末（`223e981`，10 分 01 秒）** | **全量** | **620** | **4576** | **0** | **0** | **38** |

- 比 Phase 1 末多 333 项（4243 → 4576）、31 个测试类（589 → 620），没有删测试。
- 38 项跳过 = Phase 1 的 37 项 + `LocalJobsTest` 里一条符号链接用例（W14 新增；本机没有建符号链接的权限，有权限的机器上会跑）。
- 全量回归会用到桌面：`ComputerUseUiaNativeTest` 按套件的设计会真的启动记事本（只定位、不移动鼠标）；`BrowserIframeAndCdpInputTest` 用本机安装的 Chrome（无头）。跑的时候不要在这台机器上同时操作，否则这两个类可能误报。
- `ToolExecutionGuardResourceTest.unknownShells…` 的并发交叠用例在机器忙时偶发超时一次（Phase 1 已知的时序问题，等待已放宽到 15 秒），单跑通过；阶段末这一轮全量里没有出现。
- 测试只打本地的 Mock 进程与 MockWebServer，不往外网发请求。

## 6. 明确未做 / 待内网 Win7 实机验收

**只在单测、Mock 或本机（Windows 11 + 8u514 + 本机 Chrome）上验证过，需要在目标环境实测：**

| 项 | 本机验证到哪 | 实机上要看什么 |
| --- | --- | --- |
| W11 浏览器 | 本机这版 Chrome 上 7 项（跨 iframe 快照、原生点击 / 输入、上传进 iframe、附着模式）；协议细节用模拟调试端点 | **Chrome 109**：跨进程 iframe 的快照与动作、原生输入是否被老系统的页面接受、SSO 附着到已登录的 Chrome、内网 OA 系统里的表单 |
| W12 Computer Use | 假桥单测（不碰桌面）+ 原生测试在本机定位记事本的编辑区与菜单；缩放 200% | **Win7 + PowerShell 2.0 + 125% / 150%**：脚本能不能跑、换算对不对；`InvokePattern` / `ValuePattern` 的正向路径在本机找不到可用的控件，只有假桥单测 |
| W13 权限冒泡 | 确认门、子 Agent、真实 JavaFX 控件三层分开测 | 确认卡在主界面上的观感与操作、Win7 上的线程行为 |
| W13 角色化团队 | 真实 git 仓库里跑完整角色口径 | 真实模型按提示使用 worktree 的情况；确认卡 |
| W13 账本 | 账本读写、停止分发、面板的行 | 右侧「运行」面板的观感 |
| W14 权限隔离 | 并发、落盘、端到端走真实回合 | 主界面权限下拉在不同对话间切换时的显示 |
| W14 Bash 分析器 | 14 项 + worktree 口径 | 真实使用中弹确认的次数是否少了、有没有误放行 |
| W14 自动化 | Cron、监听、授权、端到端的授权日报 | 「自动化」窗口编辑框与确认卡收起 / 回来的过程、真实托盘上的点击、真实模型按授权写日报 |
| W14 Diff | 像素级断言 + 真实 git 仓库上的块回滚 | 右侧栏的实际观感、块链接在真实主题下的样子、确认框的流程 |
| W15 LSP | 本地 Mock stdio server 上核对全部报文 | **`jdtls` / `pyright` 在内网 Win7 上的真实往返**（本机没有装语言服务器） |

**W5 仍然没有执行**（Phase 0 的实机验收项），材料与模板见 Phase 0 记录第 9 节。

**没有做、也不在本阶段范围：**

- LSP 默认关着，开启后的真实验收完全没做；`LspTool.shutdown()` 没有接线到会话关闭或程序退出（原有状况）。
- minion 自己启动的 Chrome 没有挂进 Job Object；混合 DPI 的多显示器下 W12 的换算不保证；`ui_tree` 不含下拉出来的弹出菜单。
- 权限冒泡在无界面、命令行、测试替身下一律退回「后台问 = 拒」。
- 没有打包、没有改版本号。

## 7. 默认值变化与升级影响

新增的配置键只有一个：

| 配置键 | 以前 | 现在 | 回退 | 影响 |
| --- | --- | --- | --- | --- |
| `agent.child.permissionBubble` | 无此键 | `true` | 写 `false` | 子 Agent 命中需要用户确认的操作时，确认卡冒泡到主界面；关掉恢复「后台问 = 拒」 |

另有一个 tools.json 里的 `browser.attach`（默认 `false`）。

**没有回退键、但行为变了的地方**（升级前要知道）：

- **浏览器（W11）**：动作优先走 CDP 原生输入，退回脚本路径的情形见架构文档；启动模式也走扁平化连接；同一会话的 5 个浏览器工具绑定在第一次调用时的页签上，别的会话切页签不会把它带走。没有开关。
- **Computer Use（W12）**：`Screen` 截图现在是只读操作（以前守卫把它当成写操作，计划回合会被拦、还会去拿主目录的写锁）；OCR 输出里的 `dpiScale` 现在是真实缩放；`list` 每行多了 `hwnd=`。
- **子 Agent（W13）**：可以只读加载技能；同端点的子 Agent 在途请求数受限流窗口约束；独立复核对过大文件按份切、放不下时跳过生成物；权限确认会冒泡到主界面。
- **对话权限（W14）**：`/auto` `/full` `/default` 只改当前对话并随会话保存；workspace.json 里的项目级选择变成之后新建对话的起点。
- **Bash 分析器（W14）**：`git -C <目录> status` 这类带全局选项的只读命令不再弹确认；`awk -f` 家族、程序里执行命令或带输出重定向的 awk 现在按写操作处理（以前只要首词是 awk 就算只读）。
- **自动化任务（W14）**：启用任务或程序启动那一刻落在触发分钟里时，当天这一次会跑（以前算到明天）；带扩展授权的任务在计划回合里只多放行授权范围内的那几类调用，其余照旧只读；任务结束的通知点一下回到那个对话。
- **右侧栏「变更」页（W14）**：换成彩色分块对照，多了筛选、复制差异和块级回滚；对照的两侧改成「工作区文件」对「最近一次提交里的那一份」（以前是 `git diff` 的输出，看不到已暂存的改动）。
- **代码索引（W15）**：GBK / UTF-16 文件能认了，输出里的 `notice` 文案跟着变了；`map` 的缓存键不变。
- **`LspTool`（W15，默认关）**：输出统一包成 `{"result": …}`；`result:null` 不再报超时；服务端回错误只让这一次请求失败，不再把 server 在本会话里禁用；输出断了报「关闭了输出」且本会话不重启；相对路径按工作区解析；启动命令支持带引号的路径——带引号的配置以前根本起不来，现在能用了，信任指纹按拆开后的程序和参数算。

## 8. 顺带修掉的既有缺陷

都是写测试或核对时发现、不在开发说明的任务清单里：

- `ScreenTool` 没有声明只读，截图被守卫当成写操作（W12）。
- `Win32Gui.dpiScale()` 对 DPI 不感知的进程恒为 1.0，OCR 输出里的 `dpiScale` 一直是错的（W12）。
- `WorktreeCommandPolicyTest` 里一条断言自 W13 起就过时了（`Skill` 对隔离子任务可见，当时没有同步更新测试，回归也没过滤到），已更正（W14）。
- 启用任务或程序启动落在触发分钟里，当天这一次不跑（W14）。
- 计划回合里反正会被拦下的调用先弹确认卡，无人值守时整个回合挂在卡上（W14）。
- `LocalJobs.saveJob` 校验的是默认工具表而不是表单里的（潜伏，W14）。
