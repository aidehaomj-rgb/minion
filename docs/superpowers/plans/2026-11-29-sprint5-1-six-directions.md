# Sprint 5.1 六方向实施计划

基线：Minion 2.4.12，Windows 7 SP1 x64，JDK 8，离线内网优先。

## 实施状态（2026-11-29）

- [x] `MultiEdit` 与 `ApplyPatch`
- [x] Bash/Process 实时输出核心通道、100ms/4KB 节流、时间轴尾窗
- [x] 零依赖代码高亮（Java/Python/SQL/JS/TS/JSON/YAML/Shell/Diff 等）
- [x] 基础 Mermaid flowchart 与 sequenceDiagram
- [x] 子 Agent `inherit/fast/strong/vision` 模型层级
- [x] 录制轨迹 Eval、确定性断言与 A/B Markdown/JSON 报告
- [x] P3：浏览器 AXTree + `@e1` ref、回合末候选记忆、跨项目会话搜索

首版边界：

- `ApplyPatch` 先支持 Codex 风格补丁，不承诺完整 Unified Diff。
- Mermaid 先支持两种最常用图，不支持 gantt/mindmap。
- 模型层级先通过 `config.properties` 配置，暂未增加设置页表单。
- Eval 首版评估录制 `trace.jsonl`；真实模型批量跑批在后续批量接入。

## 审计修复

- 文本编辑工具已统一接入完成证据、交付物收集、资源锁、子 Agent 策略和权限解释。
- `ApplyPatch` 的精确匹配、Add File 前缀、二进制 Delete、读状态失效和 Windows 路径去重已修复。
- 实时输出改为活动视图直通，不进入历史事件缓冲；后台 Process 不再复用 Start 调用的短命绑定。
- 代码高亮修复大小写、Python 布尔值和注释/引号边界，并增加主题 token 变量。
- Eval 已兼容 StreamJsonProtocol / TranscriptJsonl，并具备非零失败退出码。

## P2：Team 与 MCP

- Team：任务面板新增团队协作页；内置 `dev-review` / `doc-audit` 角色预设；文件邮箱支持只读快照；Teammate 轮询改为条件变量唤醒，发送消息会即时唤醒成员。
- MCP：增加 30 秒心跳、连续失败重连、连接后工具清单刷新、Roots 本地声明入口。

首版边界：MCP Sampling 的宿主模型回调仍待后续实现；Roots 当前只做本地声明，具体协议上报由服务器适配器接入。

## P3：浏览器、候选记忆与全局搜索

- 浏览器新增 `ax_snapshot`：读取 CDP Accessibility Tree，最多输出 400 个语义节点，过滤 ignored/hidden，分配 `e1..eN`；动作支持 `ref=@e3`，并同时校验 `expectedVersion`、AX 页面版本、可交互性和原有点击回执。
- 记忆新增确定性回合末提炼：仅识别用户明确纠正、工具失败后同工具成功、长任务最终交付三类；结果只写入 `candidate=true` 的待确认记录，不调用模型、不进入 verified 召回。记忆面板显示待确认数量并支持人工确认。
- 全局搜索使用 `Ctrl+Shift+F` 打开浮层，可切换当前项目/所有项目；流式扫描会话 JSON，只检索真实用户消息、助手正文、标题和交付物路径，跳过工具参数与推理内容。回车切换到目标项目/会话并定位可见消息，成果结果直接打开右侧预览。

首版边界：AXTree 使用当前 CDP 页面返回的节点，OOPIF 是否合并取决于 Chrome 版本；搜索为按需流式扫描，不建立常驻倒排索引。

## P3 静态审计修复

- 浏览器：`Runtime.callFunctionOn` 改为真正函数体并校验 `exceptionDetails`；仅 click/type/select 在命令发送前进入 uncertain，明确未执行会先解除闩锁；登录/验证码在动作前暂停；AX 成功回执写入 interactionReceipts；`contenteditable` 支持富文本输入。
- 搜索：长结果使用无省略号 anchor，定位支持 TextFlow 与 Text；单会话最多保留 4 条，项目间不再用共享结果数提前终止，后台请求支持取消；无命中隐藏结果列表，`Ctrl+Shift+F` 可再次按下关闭，`search-hit` 使用主题高亮。
- 记忆：候选提炼移到交付物采纳之后，只读取本轮证据与当前任务交付物；提示文案如实说明确认后会进入召回，详情展示触发原因、置信度和证据摘录；收紧一次性“改一下/需要调整”误报。
- 只读策略：BrowserAction 的 status/snapshot/ax_snapshot/scroll_into_view/wait 纳入只读白名单；恰好 400 个节点且无后续节点时不再标记截断。

## 目标

本批只交付能独立验收、可直接改善日常任务的六个闭环，不把 Sprint 5-8
设计稿中的全部高级能力一次性展开。

1. `MultiEdit`：单文件多处替换，全部成功后才落盘。
2. `ApplyPatch`：Codex 风格跨文件多 hunk 补丁，预校验后原子提交。
3. Bash/Process 实时输出：核心回调通道、节流与前端时间轴尾窗。
4. 离线代码高亮：无第三方依赖的 Java 词法扫描，接入 Markdown 代码卡。
5. 基础 Mermaid：flowchart 与 sequenceDiagram 解析和 JavaFX 卡片渲染。
6. 子 Agent 模型层级：`inherit/fast/strong/vision` 路由及父模型回退。
7. 最小 Eval：YAML 用例、轨迹统计、确定性断言、A/B Markdown 报告。

## 实施顺序

### 阶段 A：编辑引擎

- 抽出共用的文本/行尾恢复辅助，避免 `Edit`、`MultiEdit`、`ApplyPatch` 三份漂移。
- `MultiEdit` 在内存快照上顺序应用 edits，全部成功才建立检查点并原子写回。
- `ApplyPatch` 先解析全部文件与 hunk，再校验路径、读状态、锁顺序和目标基线。
- 写盘失败时用检查点组恢复已写文件；任何 hunk 冲突时所有文件零改动。

验收：

- 第 N 个 hunk 冲突时，目标文件与检查点均无变化。
- UTF-8/GBK 与 LF/CRLF 写回保持原格式。

### 阶段 B：实时工具输出

- `AgentUi` 增加默认 `onToolOutput`，旧宿主无需修改。
- 增加线程级工具输出发布器，由 AgentLoop 在工具执行线程绑定 callId/name。
- Bash 与后台 Process 按 100ms 或 4KB 节流发布 stdout/stderr。
- SessionController 转成 `TOOL_OUTPUT` 事件；Flow 时间轴在运行中显示最后 6 行。

验收：

- 持续输出 10 秒的命令执行期间，界面持续收到输出。
- 工具结束后不再发送增量，完整结果仍以原 `ToolResult` 为准。

### 阶段 C：代码高亮与 Mermaid

- 新增纯 Java `CodeHighlighter`，覆盖 Java/Python/SQL/JSON/YAML/Shell/Diff。
- 代码卡改用 `TextFlow` token 着色；超长代码回退单色，避免 JavaFX 节点爆炸。
- 新增 `MermaidModel` 解析器与 `MermaidCard` 渲染器，首批支持 flowchart 与
  sequenceDiagram；语法错误时保留源码并展示错误行。

验收：

- 常见语言 token 分类准确，未知语言不影响复制。
- 两种 Mermaid 图可渲染、可切回源码，畸形输入不崩溃。

### 阶段 D：子 Agent 模型路由

- ModelManager 增加逻辑层级到已配置模型的映射，留空即继承父模型。
- Task 工具接受 `modelTier`，禁止任意 URL/模型名。
- AgentLoop 向 ChildTaskHost 注入客户端工厂；子任务记录实际模型名。
- 目标模型认证/网络失败时，记录诊断并仅回退父模型一次。

验收：

- `inherit` 与未配置层级行为完全不变。
- `fast/strong/vision` 解析到用户已配置模型，未知层级在登记前拒绝。

### 阶段 E：最小 Eval

- 新增 `core/eval`：加载 `case.yaml`、读取 `trace.jsonl`、执行确定性断言。
- 首批断言：文件存在、文件哈希、最大工具轮次/耗时、无过早结束、禁止工具。
- CLI 支持 `eval --suite ... --trace-a ... --trace-b ... --out ...`，输出 summary.md。

验收：

- 同一轨迹 A/B 比较可稳定复现。
- 断言失败显示具体用例、规则和实际值。

## 全局门禁

- 定向单测通过后再跑六方向相关测试集，不因单个 UI 改动触发全量回归。
- 新工具均继承现有 `Tool` 元数据、权限、路径守卫和检查点语义。
- 老会话、老配置与旧 `Task` 调用保持兼容。
