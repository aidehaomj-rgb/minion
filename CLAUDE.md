# CLAUDE.md — minion 开发指引

minion：类 Claude Code 的代码开发助手（GUI），Java 实现，对接多供应商 LLM（deepseek/qwen，OpenAI 兼容协议）。
JDK 8 + Maven 单模块。GUI 为唯一界面（JavaFX 8，JDK 自带 jfxrt）。依赖：gson、okhttp 4.12、okhttp-sse 4.12、aj-mcp-client 1.5（MCP 标准客户端，含 jackson/slf4j-simple）、snakeyaml、flexmark 0.62.2，新增 mysql-connector-j 8.0.33（排除 protobuf-java）、postgresql 42.7.4、ojdbc8 21.9.0.0（fat jar 共约 20-22MB；shade ServicesResourceTransformer + 显式 Class.forName 双保险）；仅只读查询、每次新建连接不落池（测试：junit4、mockwebserver 4.12）。

## 常用命令

    mvn package   # 构建（产物 target/minion-0.1.0.jar，含依赖；必须 JDK8 含 JavaFX）
    mvn test      # 运行测试
    软件运行位置: 工作空间\minion-0.1.0.jar   # 启动 GUI（jar 自举：自动开控制台、自动探测/切换 JDK 8；双击 jar 亦可）
    代码位置: 工作空间

## 包结构（详见 docs/ARCHITECTURE.md）

    com.minion
    ├── Boot        自举入口（shade mainClass）：PRISM/控制台/JDK8 探测与自动切换；带 CLI 参数（-p/stream-json/eval/doctor）时零 JavaFX 直达 core/cli；自举重启转发启动脚本的 JVM 选项并补资源兜底默认值
    ├── Main         入口：装配配置/密钥存储/技能/可插拔工具/统一插件平台/MCP → SessionManager → MinionApp；退出钩子统一收口（manager/plugins/mcp shutdown）
    ├── gui/         JavaFX 界面
    │   ├── MainWindow        主窗口（无边框自绘标题栏 TitleBar、GridPane 25%/75% 不可拖拽、ResizeHelper 缩放、状态点呼吸动画 StatusDot）
    │   ├── MinionApp         Application 启动（静态注入 Config/WorkspaceManager/ModelManager/SessionManager）
    │   ├── BrowserDockPane    右侧工作区的「浏览器」页：当前会话页签的实时画面、画面内鼠标/键盘/中文输入、页签与导航、接管和截图；BrowserMirror 的独立 CDP 队列只传用户输入，模型动作仍走 BrowserSession/原工具与门禁；面板不启动 Chrome、看不见就断开
    │   ├── WorkspaceRuntimePane  右侧工作区「运行」页：子 Agent / 后台作业（含批量作业）的行与详情、「停止所选」；browser 子 Agent 那一行写明并带正在做的浏览器动作（内网浏览器方案 BR14 / BR17）
    │   ├── TaskStrip          对话框上方的任务条：todo / task / background 的单行摘要与进度，点开看明细；浏览器正在动作时摘要后面多一句（内网浏览器方案 BR14）
    │   ├── AutomationCenter   「自动化」窗口：计划任务的创建、扩展授权（含浏览器只读 / 操作）、运行记录（内网浏览器方案 BR18）
    │   ├── sidebar/          SessionListView、WorkspaceListView、ProjectSidebarView（项目树/新建对话清单）
    │   ├── chat/             ChatView（classic 消息区）、FlowChatView + TranscriptModel（工作台虚拟化列表）、ReplyCard、MarkdownRenderer + BlockNodeFactory（flexmark 渲染）
    │   ├── input/            InputView（0.618 黄金比例居中大框+竖分割线+@//补全弹层）、SuggestionPopup、CompletionParser
    │   ├── command/          CommandDispatcher（斜杠命令本地分发，结果入事件流不发 LLM；浏览器相关命令 /browser、/sites、/flow、/batch 也在这里——/browser 和 /batch 展开成指令经 pluginPromptSender 走正常发送路径，/sites、/flow 只读目录、结果不发给模型）、CommandPalette（Ctrl+K）
    │   ├── dialog/           SettingsDialog（基础设置 / 文档·OCR / 模型 / MCP / 插件与工具 / 关于 六页）、ConfirmSheet（高危确认底部卡片）、RewindSelector（回退选择器）
    │   ├── artifact/         右侧阅读列：ArtifactPreviewPane、ArtifactDocumentNodes、预览/缩略图/图表查看器
    │   ├── theme/            Theme（弹窗深色挂载）
    │   ├── icon/             IconFactory / AppIcons（SVG 图标）
    │   ├── layout/           ReadingWidth（新界面阅读列与输入舱共用的宽度规则）
    │   ├── search/           GlobalSearchOverlay（Ctrl+Shift+F 跨项目会话搜索）
    │   ├── confirm/          GuiConfirmUi（Platform.runLater 投递 ConfirmSheet，poll 等待）
    │   ├── plugin/           PluginManagerPane + ToolsPane + PluginPackagesPane（设置页「插件与工具」）、PluginConfigDialog/PluginConfigForm（插件的用户配置）、SshConnectionsDialog、DataSourceDialog、BrowserConfigDialog（浏览器配置：路径 / 版本探测、附着模式与「启动浏览器」、高级配置折叠块；校验和文案是不依赖 JavaFX 的静态方法）
    │   └── session/          SessionManager（多会话并行/工作空间 CRUD；W17 起拆到 SessionLoader/SessionDispatcher/SessionQueries/ToolAssembler/PluginCenter/WorkspaceRegistry/RuntimeConfigurer 等协作者）、SessionHandle、EventList
    └── core/
        ├── agent/   AgentLoop（主循环；W17 起拆到 TurnDriver/TurnRecoveryHandler/ChildOrchestrationFacade/PromptAssembler/ToolExecutor/SessionLifecycle/RuntimeLedger/ContextInspector 等协作者）、SubAgentLoop、Session、TodoList、StopGate、ModelProbe（能力探测/指纹）、AgentDefinitions（子代理定义 .minion/agents/*.md + 内置的 browser / computer）、ToolExecutionGuard（回合级执行守卫：检查点、工作区边界、浏览器锁、只读回合 / 计划任务的工具限制、待澄清闸、PreToolUse 钩子——它的安全边界不随意改）、LocalJobs / AutomationRun（计划任务账本与运行台账）、AutomationGrants（计划任务的扩展授权：db.readonly / intranet.search / deliver.docs / browser.read / browser.write）、CompletionContract（按指令判断这一轮要不要改东西）、RuntimeFeatureSettings（读配置 → 写会话的唯一入口）
        ├── llm/     DeepSeekClient（SSE 流式，close() 释放 okhttp）、LlmClient 接口、Message（reasoningContent 原样回传）
        ├── tools/   Tool 接口 + 80+ 个内置工具类 + ToolRegistry（带插件 gate）+ SchemaGenerator、ConfirmGate、PathsGuard；子目录：artwork/ chart/ bash/ browser/（内网浏览器，自研 CDP 客户端：ChromeLauncher 探测 / 启动 / 附着、CdpClient 调试连接与事件、BrowserSession 会话 / 页签 / 回执 / 下载、BrowserTabHandle 每个会话一份的页签绑定与步骤记录、BrowserReliability 暂停与不确定闩锁 / resume、BrowserLogin 登录页判定、AccessibilitySnapshot AX 快照与 ref、BrowserForm / BrowserKeys / BrowserWait 富表单 / 按键 / 等待里不碰浏览器的部分、PaginationEvidence 翻页证据与 CSV 合并、BrowserPolicy / BrowserDanger / BrowserAudit 站点清单 / 危险动作确认 / 审计、SiteLockManager 站点并发锁、BrowserMirror 面板画面与用户输入队列、BrowserInput 输入转换、BrowserUnattended 计划任务回合标记、BrowserSite / BrowserSiteStore / BrowserJsonStore 站点档案、BrowserFlow / BrowserFlowStore / BrowserFlowActions / BrowserFlowRunner / BrowserFlowTemplates / BrowserFlowStepGate 可复用流程、BrowserBatchInput / BrowserBatchRunner / BrowserBatchState / BrowserBatches / BrowserBatchScope 批量作业；工具是 BrowserTool / BrowserActionTool / BrowserEvalTool / BrowserScreenshotTool / BrowserDebugTool / BrowserBatchTool）computeruse/（UIA）data/（Office/PDF/OCR）dev/（Git/进程/校验）knowledge/（站点检索）mcp/（McpProxyTool）plugin/（可插拔工具：ToolPlugin / ToolPluginManager / ToolStore / ToolContext，以及 BrowserPlugin + BrowserManager + BrowserConfig、DbPlugin + DbConfig、ComputerUsePlugin）python/ search/ security/ ssh/ system/ db/（只读数据库）checkpoint/ context/ confirm/ skills/ example/
        ├── mcp/     MCP 客户端：McpManager（状态机/惰性连接/路由）、AjMcpClient（aj-mcp-client 包装，三传输）、McpCommands、McpJson、McpStore（mcp.json）、McpServer
        ├── skills/  SkillManager（scanTree 递归扫描 + 嵌套 .minion/skills）、SkillSet（内置+项目合并快照）、Skill（YAML frontmatter 解析）、SkillPathActivation（路径激活）、BuiltinSkills
        ├── plugins/ 统一插件平台：PluginLoader/Installer/Manifest/Signature/PackageVerifier/Permissions/Dependencies/Lock/Marketplace/Control、ScriptToolDeclaration/ScriptToolRunner（声明式脚本工具）、PluginUserConfig/PluginConfigStore（用户配置声明与存储：非敏感值进配置文件，敏感值只进 SecretStore、文件里留引用）、PluginDataStore（WP16 第 5 条：与版本缓存分开的插件数据目录 <jarDir>/.minion/plugins/data/<插件>；manifest 写 "pluginData": true 才发放，经环境变量 MINION_PLUGIN_DATA 交给脚本工具 / Hook / stdio MCP；拒收符号链接和 junction（JDK 8 上只有 isOther() 认得出 junction））、PluginApiContract（WP17：插件 API 契约——plugin.json 的 minionVersion / apiVersion、不认识的字段、没有执行接线的 lspServers / statusLine 按不支持拒绝；包校验里统一核对，错误码写在原因最前面）、PluginValidator（WP18：作者用的包体检——同一道包校验 + 打包脚本的规则 + 临时目录里的空跑，不安装、不执行脚本；命令行 minion plugin validate <目录|.zip>，通过 0 / 不通过 1；签名与发布手册在 docs/PLUGIN-AUTHORING-AND-SIGNING.md））
        ├── context/ 上下文压缩、token 统计、StructuredCheckpoint
        ├── storage/ 会话落盘（原子写）、RewindService
        ├── config/  Config（config.properties）、WorkspaceManager（workspace.json 原子写）、ModelManager（model.json）、WorkspacePaths（相对路径按项目路径解析）、FeatureFlags、SettingsChain
        ├── bridge/  IDE 桥接（IdeBridge、IdeConfirmUi）：VS Code 插件连接与 can_use_tool 往返
        ├── checkpoint/ 消息级检查点与回退：CheckpointStore、MessageCheckpointIndex、MessageRewindService、TurnChanges
        ├── cli/     无界面 CLI 与 SDK 双向协议：MinionCli、HeadlessRunner、StreamJsonProtocol、SdkFrameIo/SdkDuplex/SdkHostBridge/SdkControlHandlers
        ├── diagnostics/ DiagnosticLog、LocalMetrics、SecretRedactor
        ├── diff/    LineDiff、HunkRevert（行级差异与块级回滚）
        ├── eval/    EvalCli、EvalEngine、EvalCase、EvalTrace、EvalRepeat、SkillGoldenEval（离线评测/技能金样例）
        ├── hooks/   HookSystem（Claude 风格 Hook 事件与执行）
        ├── notify/  Notifier（系统通知）
        ├── security/ SecretStore、ProjectTrustStore、TrustGate、TrustedExecutable、ReadStateStore、凭据保护（DPAPI/GCM）、敏感路径
        ├── team/    团队成员：TeammateRunner、TeamDeliveryLedger、TeamMailbox、TeamRole/TeamRoleTools、TeamPresets、TeamTools
        └── ui/      与 JavaFX 无关的界面逻辑模型：vim/、keybindings/、statusline/、outputstyles/

## 扩展点

- 新增工具：实现 `Tool`（name/description/schema/execute/isHighRisk）→ `ToolAssembler`（GUI 路径）与 `HeadlessRunner.newRegistry`（无界面）注册；高危加 isHighRisk
- 新增可插拔工具：实现 `ToolPlugin` → ToolPluginManager 装配（tools.json 段名=pluginId 标签）→ 设置页「插件与工具」加一行 → 附单测
- 新增技能：`skills/<名>/SKILL.md` + YAML frontmatter（name/description/metadata），无需代码；技能目录可再放 `tools/<名>.json` + 脚本声明脚本工具（W7，需批准）
- 新增外部插件包：`<包>/.minion-plugin/plugin.json` + `skills/ commands/ agents/ tools/ hooks/`；单包 zip 走 `/plugin install <包.zip>`，也可登记本地目录 / 内网 git 市场
- 插件要用户填的值（令牌、内网地址……）：`plugin.json` 写 `userConfig` 声明（`PluginUserConfig`），不要写进包里。敏感项的值只能经设置页「插件与工具」的「配置…」或 `minion plugin config set <插件> <配置项> < 文件` 进 SecretStore；`/plugin config set`、对话、日志、指纹、trace 里都不许出现它。脚本工具用 `tools/<名>.json` 的 `userConfig`、MCP 用 `env` / `headers` 里的 `${userConfig.<键>}` 按声明读取（见 `docs/ARCHITECTURE.md`「插件的用户配置」）
- 新增 GUI 界面：gui/ 内新组件；跨线程回调一律 Platform.runLater 包装

## 核心规约（详见 docs/CONVENTIONS.md）

1. JDK 8 兼容；新依赖必须 JDK8 兼容且在设计文档写明理由（flexmark 用 0.62.2，0.64.x 为 Java 11 字节码）
2. 新代码落位：工具→core/tools、界面→gui、模型→core/llm；core 内经接口+构造注入，不新增循环依赖
3. 错误处理：LLM 错误抛 LlmException；工具错误返回失败 ToolResult 给模型自调
4. API 契约（防回归）：reasoning_content 原样回传；tool_call↔tool 消息完整配对，否则 400
5. 新增配置项同步 src/resource/config.properties 默认值与外部生成逻辑；经 Config 读取的键同时登记 FeatureFlags；Boot 阶段直接读的 `boot.*` 例外；可插拔工具启停/数据源配置属 tools.json（ToolStore/ToolPluginManager 管理），不进 config.properties。同一口径的默认值有三处（Java 回退、模板、离线预设），必须一致（`ConfigFactTableTest` 会查）；没有读取点的开关登记在 `FeatureFlags.UNWIRED`，不要只加取值器
6. 设计先行：功能先写 docs/superpowers/specs/<日期>-<主题>-design.md，用户确认后再实施
7. 完成前自查：mvn compile + 相关测试通过；改动同步更新 README 与设计文档
8. 新增可插拔工具必须四件套齐备（接口实现 / ToolPluginManager 装配 / 「插件与工具」页一行 / 单测）；设置页工具开关=描述注入开关，不启用绝不注入
9. 运行时设置（写到会话 / 上下文管理器的开关）只经 `RuntimeFeatureSettings` 写入，GUI 与无界面共用一份；不要在装配方里直接给会话字段赋值（`RuntimeSurfaceParityTest` 会查）。两个运行面有意的差异登记在它的测试和能力矩阵里
10. 凭据只以 `secret:` 引用落盘：带凭据的配置文件读写都过 `CredentialProtector`，内存对象里始终是明文（`secret:` 引用字符串任何时候都不能进内存当密钥用）；本地子进程的信任指纹按落盘声明算（`McpStore.declared`），密钥值不入指纹，批准弹窗和信任记录里也只能有引用。无界面模式取模型只经 `HeadlessModelConfig.resolve`：发不了请求的配置（密钥解不开、`model.json` 读不了、没配置模型）必须在创建模型客户端之前报配置错误（退出码 2），不得退回 `config.properties` 的出厂公网地址
11. 企业策略能锁定的键登记在 `LockedKeys.LOCKABLE`，同时写明「列了却没给值」的安全默认（收紧的那一头）；猜不出安全默认的键值写 null（不锁、点名要企业写明）；没有读取点的开关不能列进去。企业策略文件在却读不了时进入受限模式，不当成「没有锁定」放开
12. 另起真实 CLI 进程的测试一律经 `CliProcessFixture`：子进程的 HTTP / HTTPS 代理和 SOCKS 指到本机绊线，出不了本机；夹具里的 JSON 用 Gson 拼并当场自检。测试不连真实模型、不用真实密钥、不连公网（无界面在配置不全时会去连出厂公网地址，必须靠绊线挡住并断言连过 0 次）
13. 要拉起本机 Chrome 的真实浏览器用例：一律无头（`--headless=new`）、空闲端口、临时 `user-data-dir`、关闭后台联网的参数，用完销毁进程并删临时目录；不附着用户正在运行的 Chrome、不用用户的 profile；页面只来自本机回环上的测试服务器（`BrowserFixtureServer` + `src/test/resources/browser-fixtures/`；页面把发生的事 POST 回 `/__report/<名字>` 给测试断言），不引用外网资源；没装 Chrome 的机器上整类跳过。起 Chrome 用测试辅助类 `RealChrome`（每个用例类一个，用完 `close()`）。要指向别的 Chrome（比如 109 便携版）用系统属性 `-Dminion.browser.chrome=<chrome.exe 的完整路径>`（`ChromeLauncher.detect()` 的第一顺位）。探测 Chrome 路径 / 版本用 `ChromeLauncher.detect()`，要问注册表（`reg.exe`），不要在界面线程上调。夹具页的评测回归集是 `BrowserFixtureRegressionTest`（八个夹具页各一条、一个无头实例；内网实机上指到 109 跑它：`-Dtest=BrowserFixtureRegressionTest -Dminion.browser.chrome=<chrome.exe>`）；夹具里的上传回执由 `BrowserFixtureServer` 的 `POST /__upload` 给，多层 iframe 的表单夹具是 `oa-form.html` → `oa-form-frame.html` → `oa-form-deep.html`
14. 改浏览器相关代码（`core/tools/browser`、`BrowserPlugin`、`BrowserDockPane`）不许绕过三样：`ToolExecutionGuard` 的安全边界、`ConfirmGate` 确认链（危险点击、`site_save`、`flow_save`、批量作业的总确认都走它）、人工接管的闩锁（`BrowserReliability` 的 pause / resumeToken / 不确定闩锁）。流程、批量作业、计划任务里的每一步都调原来的工具并过门禁（`BrowserFlowStepGate`、`ConfirmGate.nonInteractive`），不另开一条直接动页面的路径；页面上的新能力做成 `BrowserAction` 的动作（另开工具名就要动 `ToolExecutionGuard` 里写死的那几个工具名）。不自动下载 / 升级 Chrome，不自动识别验证码、不模拟 UKey、不自动登录 SSO，不上传 / 导出用户的 profile；`BrowserPlugin` 出厂默认启用，空路径首次调用在工具后台线程自动探测；已有配置里用户明确保存的 `enabled=false` 不覆盖
15. 测试一律用临时工作区，不往仓库目录里写（能力补齐 WP10）：工作空间表读进来之后把当前空间的项目路径指到临时目录（`gui.session` 的测试用 `TempWorkspaces.load(jar)`；别的包自己 `ws.update(ws.currentName(), <临时目录>, null, null)`），直接起 `HeadlessRunner` 的给 `args.sessionDir`。缺省的项目路径是 "."，也就是进程当前目录——跑测试时是仓库根，不指走的话会话的运行期状态会写进仓库根的 `.minion/`，工具写的文件落在仓库里。`.gitignore` 不再为测试产物兜底：`git status` 里冒出 `sample.txt`、`result.txt` 这类文件，就是哪个测试又把工作目录落在了仓库根。同一条里的另外三点：不写靠计时的断言（`sleep` 之后再比个数；等就按条件等，要和界面线程赛跑的断言先把 FX 线程按住）；读文本素材的用例把 `\r\n` 归一成 `\n`（autocrlf 的检出里素材是 CRLF，按 LF 写的长度、结尾不能因此不成立）；辅助方法在「没被拒绝 / 没报错」时直接 `assertNotNull(…)`，不要返回 null 让后面的 `.contains` 抛 NullPointerException——A/B 的红必须是断言失败

16. 完成门禁里「这张回执能不能算到当前修订头上」只有一处判定：`StopGate.Snapshot#provesCurrentRevision`。`qualifyingReceipt`、`hasSuccessfulMutation`、普通回答的快路径（`AgentLoop` 完成门禁里的 `actionAlreadyEvidenced`）都必须走它，不许再各看各的——2026-12-17 审计的 P1-1 就是三处都不看修订号：用户中途把目标从 A 改成 B，核验器拿旧写入 A 的回执答 completed，程序照收。历史证据带文件版本（`Receipt.file`），带文件的旧回执靠「当前哈希没变」重新算数。同一条里的另外三点：空闲续接的提交方（`ParentResumeRequester`）要如实返回接没接下——核心接下了才记代际，没接下的等界面 / SDK 收尾转空闲时补问，不许先记后问——界面和 SDK 都是用户回合、续接回合**两种回合**的收尾各补问一次（`SdkDuplex.recheckAfterTurn()`；2026-12-17 复核：SDK 起初只接在用户回合上，续接轮收尾没有，第二批之后的通知就留在台账里），续接仍排在同一个串行队列上、受核心的续接次数上限约束；安全检测读不出结果时按「不合格」算（`PluginDataStore.redirects` 读不了属性当作重定向、`RuleStore` 读不了企业策略进入受限模式），不按「没发现问题」放行；`StopGate` 改判「继续」时原因要分清是「旧回执用不上」还是「本来就没有」，两者的下一步不一样（前者是只读复核、不重跑有副作用的旧操作）。
17. 启动参数里「哪里是凭据」只有一处认法：`ArgSecrets`（名单里的选项——等号、冒号、下一个参数三种写法；凭据类的头；`--auth` 后面不是认证方式的值；带凭据的地址和 `键=值` 连接串）。`McpStore` 找敏感格、`/doctor` 数「启动参数里的密钥」、旧 `trust.json` 的 preview 清理都走它，不许各写各的名单。要扩名单先想清楚信任身份：凭据格按引用入指纹，值变了不用重新批准，所以认证方式、开关这类「值有意义」的参数不能当凭据收；只认写明白的（选项名、头的名字、键名），不按内容猜，分不清的时候宁可不收。落盘的展示摘要（`TrustRecord.preview`）里不许出现凭据；诊断、提醒里只出现文件名和条数，不出现密钥值（2026-12-17 审计修复第二批）
18. 完成合同的交付物清单（`DeliverableContract`：点名要的文件、明确要的测试、分几部分的回答）只在不经核验的三条快路径上卡：`StopGate.Snapshot#deliverablesSatisfied` 是唯一判定，本轮有成功变更证据直接交付（`AgentLoop` 完成门禁）、本地强证据复用（`locallyCompleted`）、核验器故障时纯回答按本地回答完成（`pureAnswerMayCompleteLocally`）都走它。没过就往下照常送核验器——不加本地的「继续」，也不在 `StopGate.parse` 里按字面改判核验器：目标里的文件名常是随口说的（既有用例里有交付成另一个名字的），多部分回答由核验器结合已交付的段落判断；核验器的输入里有逐项的 `completionContract.deliverables`，提示词要求只核对这几项、不扩大范围。清单只列用户明确要求的，认不准的宁可少卡：带否定 / 取消意思的句子里点名的文件取消、用户换了范围就重算、问做法的目标（`CompletionContract#asksQuestion`）不认文件、数量只列不硬卡。要加程序级的硬拦截，先拿 `StopGateTest`、`UnifiedStopLoopTest`、`CompletionHeuristicBoundaryTest` 里点名文件和多部分回答的用例过一遍（2026-12-17 审计修复第三批）
19. 计划任务账本（`LocalJobs`）可能有几个写的人：界面、一次性命令行里的 `Cron` 工具、手改 `jobs.json`。改账本只走 `LocalJobs` 的改动入口，不许在别处拼整份文件写盘；每个入口先 `requireOwner()` 再 `syncWithDisk()`（盘上的和本实例最后一次读到 / 写下的不一样就原样采用），`save()` 写之前再核对一次，核对不过抛 `LocalJobs.CONFLICT`、不后写覆盖。**所有写入入口（连同构造时的读盘对账、`reload()`）都经 `exclusive(...)`：先拿账本锁，再进实例的监视器**——锁是 `LedgerLock`，锁文件是账本旁边的 `jobs.json.lock`（同进程内可重入锁、进程间文件锁；同一线程重入，`tick` 里再调 `finish` / `claimDue` 靠它）。顺序不能反（等锁的时候不许占着监视器：读账本的 `snapshot()` / `activeJob()` / `refresh()` 照常不卡），也不许在 `exclusive` 之外拼整份文件写盘。等不到锁（上限 `LedgerLock.waitMillis`，5 秒）抛 `LedgerLock.BUSY`、这次修改不保存；不复用 `scheduler.lock`（那是调度器整个生命周期握着的身份锁，界面编辑任务、一次性进程用 `Cron` 工具都不经过调度器）。新加改动入口照这个办法（2026-12-17 审计修复第五批）。归属检查的顺序不能反：不是自己的账本（`owned()` 为假）内存也不动。采用盘上的内容只走 `adopt()`（任务表换成盘上的、内存里的排程按盘上的重建；本实例正在跑的那一项以本实例内存里的为准——别的实例启动时按「上一个进程已经退出」对账，会把它记成「状态未知」并写盘，那是在它确实还活着的时候写错的），不在这里对账。**文件不在不算被改过**：内存里的照旧、下一次落盘按内存里的写回来（被杀毒软件隔离、同步工具一时挪走不至于丢任务），不许把「读不到文件」当成「账本空了」。脚本工具（`ScriptToolRunner`）起子进程的工作目录一定在批准的工作区里：`workingDirectory(workspace)`——会话的当前目录在工作区内就用它，否则退回工作区根目录；新加起子进程的地方照这个办法，不把进程放到批准范围之外起（没有 OS 沙箱，执行器这一层能强制的只有工作目录，别的要如实写明）（2026-12-17 审计修复第四批）
20. 浏览器快照的引用是给增量输出用的：同一个页面上没变的节点要跨快照拿同一个 `eN`（`AccessibilitySnapshot.from(…, previous)` 按「frame + 后端节点号」对上一份的标签，没有后端节点号的按角色 + 名字 + 值 + 序号）；第一份、页面跳转 / 重新加载过、frame 结构变了才从头编号并说「给的是全量」。快照行末尾的标志只能往后加（`value=… disabled checked in-viewport focused scrollable …`），加了要同步改 `BrowserFlowTemplates.REF_LINE`（流程模板靠它从行里取引用，`BrowserFlowRefLineTest` 守着）。桌面这边三条：`Win32Gui.activate` 只在窗口最小化时 `SW_RESTORE`，别的情形不碰窗口状态、直接置前；`Win32UnicodeWriter` 把换行 / 制表符发成真实的回车 / Tab，所以「这次输入会不会按回车」的授权判断要用没 trim 的原文（`ComputerUseSession.pressesEnter`，`text()` 的 trim 会吃掉结尾的换行）；按键事件按 W3C 的 `key` / `code` 发（方向键 `ArrowUp`、字母 `KeyA`、数字 `Digit5`，表在 `BrowserInput.NAMED_KEY` / `NAMED_CODE`）。起真记事本的原生用例别按「窗口刚出来时的标题」去找窗口（加载完文件标题会变，按句柄取现在的），也别假设测试进程的 DPI 感知状态（图形环境没初始化时窗口矩形是逻辑像素、截图是物理像素）。桌面 `ui_tree` 另四条（2026-12-20 M0 余项首批方案 A）：默认保留完整树（`prune=false`），`prune=true` 时 `interesting()` 必须保留 `Win32Gui.isEditLike` 的编辑框类控件（不能把老 Win32 / WinForms 无名编辑区剪掉）；同窗口连续 `ui_tree` / `ui_find` 统一沿用未变控件的 `@cN`（先对未剪枝完整集合 + 菜单项分配 ref 再按 `prune` 过滤），按归一化 `runtimeId`（`UiaBridge.normalizeRuntimeId`，空 / 非法为空串）+ `sameControlKind` 复核 typeId / className / automationId 复用，无有效 `runtimeId` 用复合兜底键、菜单项按 index + 文字，首次 / 切窗口 / 编号接近上限（`previous.maxRef + 本轮全量节点与菜单项数 > 9999`）时重置 ref（切 `prune` 模式不重置 ref，同一控件编号保持一致）；`ui_find` 是局部展示（`partialView`），下一次 `ui_tree(diff=true)` 会回退完整树；`diff=true` 用 `+` / `~` / `-` + 统计行 + `@no_change`，`rect` 属于变化签名，不可用（首次 / 切窗口 / 前一次为 `ui_find` 局部查找 / 切 `prune` 模式 / ref 重置）回退完整树并说明原因；空或非法 `runtimeId` 在调桥前直接拒绝（`click_control` / `ui_invoke` / Pattern / `ValuePattern`），`ui_set_value` 的 `WM_SETTEXT` 兜底路径保留。`ToolArguments.bool(JsonObject, String, boolean)` 是带默认值的统一布尔解析口径（缺失 / null / 对象 / 数组回退 fallback）。M0 余项第二批（2026-12-20）另三条不变量：① schema 路由（`ToolSchemaRouter`）的重型分组必须与真实工具名一致（`BROWSER` 6 个含 `browserbatch`、`COMPUTER_USE` 8 个，非重型工具和 `DiscoverTools` 始终常驻）；触发规则用预编译 `Pattern` + 英文短词词边界（防 `load` / `download` / `webhook` 误命中 `oa` / `web`），`tools.schemaRouter.enabled` 保持默认 `false`，缓存命中不重复序列化估算，`enabled=null` / 畸形 schema / 空 `remember` / 220 字符截断不拆代理对；② `Win32Gui.activate` 的结构化状态（`ActivateStatus`：`OK` / `ALREADY_FOREGROUND` / `HUNG` / `INVALID_WINDOW` / `UNAVAILABLE` / `FOREGROUND_LOCKED`）里，`IsHungAppWindow(target)` 必须在「已在前台」早退、`AttachThreadInput`、`ShowWindow` 之前；前台窗口自身假死跳过绑定；`AttachThreadInput` 全在 `try` 内、跳过同线程自绑定、`finally` 两条解绑互不阻断；`BringWindowToTop` 非致命且不冒充 `SetForegroundWindow` 成功；调用方（`WindowTool` / `ScreenTool`）对 `HUNG` / `INVALID_WINDOW` 明确报错，`WindowTool` 用 `errorWithoutSideEffects` 且不签发 `inputTargetId`，`ScreenTool` 的 `activate` 走 `ToolArguments.bool` 且失败不截图；③ 浏览器回车确认是两阶段纵深防御：`BrowserKeys.isEnterKey` 是回车别名（`Enter` / `Return` / `NumpadEnter` / `kp_enter` / `cr` / `lf` / 含 `\r` `\n`）的唯一权威口径，`upload`、`type(submit=true)` 始终高危（D1），`searchbox` 不放宽（D2）；`press_key` 回车只放行「无修饰或仅 shift + 未跨页导航的有效快照（`snapshot.url` 与页签地址一致）+（匹配 `ref`+`expectedVersion` 或 `!focusStale` 下唯一 `focusedNode()`）+ `role=textbox` 且 `multiline=true` + 非 disabled / readonly + 名称不命中 `dangerPolicy` / 内置提交危险词」并签发一次性 `ThreadLocal` 令牌（D3）；阶段二在 `dispatchKey` 之前用 `BrowserForm` `active` 探针复核实时焦点（`TEXTAREA` 或 `contentEditable && multiline`、非 `INPUT` / `BUTTON` / `A` / `SELECT`、未禁用未只读、非危险名），不满足抛 `EnterReviewFailure` 返回 `noSideEffect` 且不发键（`ThreadLocal` 必清）；`isHighRisk` 只能走 `BrowserManager.existingSession()`（纯内存，绝不可触发 `ChromeLauncher.detect` / `reg.exe`）；快照后导航、可能移焦动作（click / xy_click / type / press_key / select_option / evaluate / 弹窗处理等）必须置 `navigatedSinceSnapshot` / `focusStale`；`AccessibilitySnapshot.Ref` 的 `multiline` / `readonly` 只作内部判定、不改文本行格式；`BrowserActionTool.riskDetail` 为 upload / type(submit=true) / press_key(Enter) 给中文文案（D5）；桌面侧 `KeyboardTool` / `ComputerUseSession.pressesEnter` 本批不放宽。
## 文档与约定

- 架构/类路径：docs/ARCHITECTURE.md；开发规约：docs/CONVENTIONS.md；使用说明：README.md
- 资源目录是 src/resource（非 src/main/resources，pom 已配置）
- 文档、注释、commit 均用中文（commit 用 conventional 格式）
- 设计文档在 docs/superpowers/specs/，实施计划在 docs/superpowers/plans/
