# Minion V2.5 全量实施状态

基线：`2cbbbdd5` / `2.4.14`。目标环境保持 Windows 7 SP1 x64、JDK 8、JavaFX 8、离线内网。

## Sprint 6：长任务与多 Agent

- [x] 输入舱“长任务护航”开关，按会话保留选择并逐条请求 GOAL 模式。
- [x] 工具文件锁按执行根分桶；不同项目/worktree 不再争用同一进程写锁。
- [x] 未知 Shell/Python 同样按执行根写闸：同根串行、异根并行；保留“协作式隔离非 OS 沙箱”的安全边界说明。
- [x] Coordination 登记不再持全局写锁。
- [x] `child_wait(mode=any/all)`、`child_dismiss`。
- [x] SubAgent 独立轮数、执行时限、连续工具失败熔断、父级重试策略继承。
- [x] Team 非交互提问失败快返、每消息 ack、AgentLoop 释放、后台 FX 刷新。
- [x] 非交互 worktree 的敏感路径按已授权执行根放行，根外仍拦截。

## Sprint 7：缓存、压缩与记忆

- [x] 请求采用稳定前缀：system、项目规则、技能目录在前；任务状态、调度策略、召回、续接提示在历史尾部。
- [x] Cache break 检测使用实际发送 schema 与稳定 system 前缀。
- [x] Microcompact/pruneToolOutput 后失效 `ReadStateStore` 上下文账本并预约预期缓存打破。
- [x] SessionMemoryCompact 校验来源哈希、按完整消息范围落盘和复用。
- [x] `autocompact.formula` 不再被 150K 硬顶；失败工具输出折叠保留尾部错误。
- [x] Token 校准保持 `scale >= 1.0` 的向上立即、向下平滑策略，不设 2.0 上限；近期服务端实际输入参与压缩判定。
- [x] HeadlessRunner 装配 ContextManager 与默认分层指令加载。
- [x] `instructions.enabled` 默认关闭；显式启用后按最近触碰目录加载 `paths:` 规则。
- [x] MemoryScope 填充路径；数字召回改为加权；本轮召回固定在当前任务。
- [x] MemoryConsolidator 统一 `.minion/memory/MEMORY.md`。
- [x] 新增 `.minion/episodes.jsonl` 跨会话情景摘要与 Top-2 召回。

## Sprint 8：JavaFX 工作区

- [x] 右侧 WorkspaceDock：文件、预览、变更、运行四个工作页签。
- [x] 懒加载项目 TreeView + WatchService；不递归扫描、不跟随符号链接。
- [x] 源码不进成果列表，可由文件树/项目搜索手动打开；CodePreviewView 提供行号、高亮、复制、同文件 `#L` 定位。
- [x] HTML 的 WebView 延迟到首次使用，避免冷启动创建 WebKit。
- [x] 变更页聚合 Git status/diff，支持打开、刷新、单文件确认还原。
- [x] 运行页后台刷新子 Agent 与运行时作业，支持查看详情、复制、直接停止和打开完整任务面板；FX 线程不再读作业账本。
- [x] TimelineCard 对 Write/Edit/MultiEdit/ApplyPatch 内嵌 UnifiedDiffView。
- [x] RewindSelector 改为可视化列表 + 中文单选范围。
- [x] 对话区 Ctrl+F 查找定位。
- [x] 命令面板项目文件模糊快开（Ctrl+P）。
- [x] 项目源码 ripgrep 搜索入口，双击按行打开预览。

## Sprint 9：工程闭环

- [x] 编辑后轻量语法诊断与 LSP 被动诊断注入下一轮尾部证据。
- [x] `minion eval --run`：隔离复制 fixture、运行真实 Headless CLI、采 `trace.jsonl` 后评分。
- [x] MCP annotations 解析并映射只读/并发/破坏性；暴露 `tools/list_changed` 适配入口。

## 保留后续增强

- OS 级沙箱仍不启用；ToolExecutionGuard 是协作式资源隔离而非安全边界。
- MCP `tools/list_changed` 的具体传输订阅取决于底层 aj-mcp-client 是否暴露通知回调；当前已提供管理器接线入口和差分刷新。
- 外部门禁建议在真实模型/内网服务上再跑长任务、四路并行、100K+ 压缩和跨会话记忆四组基准。

## 本轮验收

- 最终全量 `mvn test`：3546 tests，0 failures，0 errors，42 skipped。
- JDK 8 `mvn -DskipTests package`：通过；`minion-0.1.0.jar` 主类 `com.minion.Boot`，字节码 major 52。
- 构建产物：`target/minion-0.1.0.jar`，28,610,931 bytes，SHA-256 `94B18E3972ECDB679FB257EBF0B577FB0B20BBC16CD9D7B56882F0065E1724F3`。
- 整组 GUI 测试在 Surefire fork 退出时仍可能打印一次无堆栈的 `IncompatibleClassChangeError`，但 surefire XML 无失败/错误；GUI 分包、定向测试及全量测试退出码均为 0。

## 取证审计修复

- MCP `readOnlyHint/destructiveHint` 仅作展示，不再免确认、绕过 PLAN/read-only 或授予并发安全；缺省 destructive 为 true。
- 非交互隔离执行根内部仍执行 SensitivePaths；相对路径按执行根解析，符号链接/目录联接逃逸拒绝。
- ToolExecutionGuard 使用 canonical 锁键；CheckpointStore 恢复统一为 `workspace lock → checkpoint monitor`，消除 AB-BA 死锁。
- 退役 ChildTaskHost 通过 coordinator 物理活跃 worker 继续阻挡主写入。
- 请求尾部动态控制只写入末条 USER 或 TOOL 的请求副本；ASSISTANT 结尾时追加新的 TASK_CONTROL USER，避免严格服务 400，并保持工具调用前缀可缓存。
- 压缩、Microcompact、prune、new/restore 后清空服务端 token 观测；项目通用记忆不被当前路径上下文误过滤。
- SessionMemoryCompact 使用完整 turn 尾窗、非零 cutoff、完整字段 SHA-256 和 session 隔离；MemoryConsolidator 只重建派生 MEMORY.md，不改来源条目。
- ProjectSearch、文件树 WatchKey/目录展开、代码主题令牌、WorkspaceDock 切预览、中文 Git 路径与后台还原、运行页懒账本均完成修复。
- Eval `--run` 使用实际 fixture、输出 tool_progress、分离 stderr、应用权限模式且非零退出继续评分；SyntaxDiagnostics 分语言处理 Python/Rust/YAML 与 GBK。
- 子 Agent 运行期间收到用户补充时先等当前子任务返回，再处理补充，不取消在途子任务；`child_wait(all)` 不再把依赖阻塞的 queued 记录当作可执行等待。
- CodePreviewView 成为真实分页节点，同文件 `#L` 跳转、切页清理和浅色主题选中态均已回归覆盖。
- `Ctrl+F` 纳入 keybindings 注册表；对话查找、命令面板、快速打开和完整工作区停靠栏只在 flow UI 启用。
- `acceptEdits` 仅自动放行已审计文件编辑工具；Bash、MCP、Python、Process、SSH 等即使携带工作区 `path` 仍进入正常确认。
- 非隔离子 Agent 不再回退主工作区根；无显式可信执行根时 fail-closed。classic 的聚焦按钮同时保留原动作并增加空动作防护。
- 文件树刷新重新注册自身 WatchKey；变更页拆分视图/还原代次，项目切换或并发还原不会误操作新仓库，还原结果不再被刷新覆盖。
- 会话记忆缓存命中同样建立压缩围栏；恢复压缩清空缓存 cutoff；记忆条目变更立即删除派生 `MEMORY.md`，避免旧索引继续注入。
- 编辑诊断改为下一轮请求尾部控制，不再伪造 USER；Eval 拒绝 `.`、`..` 和包含路径分隔符的 case id；项目搜索 guard 与 stderr 生命周期已收口。
