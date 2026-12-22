# Minion P0 · A 包（任务状态、Esc 续跑防重复提交、StopGate 按能力路由）实施记录

2026-12-22 · 基线 `0c753e92b1643b9909315f27a94c1eaedf297122`（2.4.32） · 分支 `zhangminjie/p0-a-resume-stopgate`

> 已先 cherry-pick E0 提交 `1681ed8ee0ee521029905050018d816950bec7c4`（无冲突），E0 事件契约、JSON 编解码、存储与 loopback 夹具源码均按真实签名调用。

## 1. 范围与边界

- 只做 A 包：A1 宿主动作账本与中断事实持久层、A2 Esc 中断恢复宿主事实注入、A3 非幂等重试与恢复决策引擎、A4 StopGate 按 provider capability 三路由。
- 不动 B（CUA/CDP 读回）/ C（补丁、schema、模型纠错）代码；不新增第三方依赖；不改 `BuildInfo.VERSION` / `pom.xml` 版本；不联网、不 push；源码与测试全部 JDK 8（无 `var` / `List.of` / `java.net.http`）。
- 供应商 wire 清洗规则**一行未改**：`SessionLifecycle.scrubHalfTurn` 的 `tool_call↔tool` 配对剥离、空壳 assistant 清理、`reasoning_content` 保留逻辑保持 2.4.32 原样。

## 2. 新增生产类（全部位于 `src/main/java/com/minion/core/agent/`）

| 类 | 职责 |
|---|---|
| `ActionLedger` | 包装 E0 `ActionEventStore`（append-only JSONL + 文件锁 + fsync + 坏行/半行容忍），提供意图预记、状态推进、批次中断现场捕获 `captureInterruptedBatch`、防重复注入水位持久化；内嵌 `RunningProcessProvider` / `PendingBridge` 接口。 |
| `RecoverySupport` | A2 宿主事实组装（`<minion_host_facts>` 三段固定标记）与注入、防重复水位推进；`Delegate` 会话级协作者管理当前 sessionId 对应账本、默认运行进程句柄来源（`RuntimeJobRegistry` 只读快照 `peekRuntimeJobs()`）及 `ReliabilityService` pending/uncertain 桥接；含 `ToolExecutor`/`scrubHalfTurn` 行级钩子。 |
| `RecoveryDecisionSupport` | A3 非幂等恢复决策引擎；定义 `TicketQuerier`（含 JDK `HttpURLConnection` 实现 `HttpTicketQuerier`）、`AuthorizationChecker`（含生产实现 `SessionAuthorizationChecker`）、`DeliveryEvidence`、`RetryExecutor` 与不可变 `RecoveryOutcome`（`reasonCode`、`manualCheck`、`manualCheckEntry`、`autoPostCount` 等）。 |
| `StopGateCapabilitySupport` | A4 三路由（`LOCAL_FACT` / `ISOLATED_REVIEW` / `MANUAL_CHECK`）及回退 `LEGACY`，含 `TurnDriver.evaluateStop` 适配器 `routeRootReview`。 |

## 3. 关键定义与权威来源

### 3.1 `taskRevision`
- **权威来源**：`session.taskState.revision()`（即 `TaskState.instructionRevision`，缺省回退 `1 + guidance.size()`，最小 1），与 `StopAdjudicator` 写入快照 `facts.instructionRevision` 的值一致，也就是 `StopGate.Snapshot#provesCurrentRevision` 使用的当前修订口径。
- 递增时机：用户新指令/补充排空进入任务状态（`TaskState.addGuidance` / `recordInstruction`）或显式修订号推进时递增。`recordIntent` 把发起时的 `taskRevision` 写入事件并在此后所有 `toBuilder` 派生事件中保留；恢复重试**复用原 `actionId` 与原 `taskRevision`**（重试 POST 的 body `taskRevision` 也传原值）。
- 账本回执参与 `LOCAL_FACT` 完成判定时，逐条包装成 `StopGate.Receipt` 并调用 `snapshot.provesCurrentRevision(receipt)`（规约 16），不另造修订比较逻辑。

### 3.2 `actionId`
- 确定性规则：`UUID.nameUUIDFromBytes((sessionId + "\n" + turnId + "\n" + toolCallId).getBytes(UTF_8))`（`ActionLedger.actionIdFor`）。
- `recordIntent` 若发现同 `sessionId + actionId` 已有最新事件，直接返回已有事件：既不重生成 `actionId`，也不把已 `VERIFIED` 状态降级回 `NOT_SENT`。
- 中断批次捕获优先按账本中已有的 `attributes.toolCallId` 找到预记 `actionId`，因此 `ToolExecutor` 预记的 actionId 与 `scrubHalfTurn` 捕获的 actionId 是同一个。

### 3.3 `grantRef` 与授权核对口径
- `grantRef`（`RecoverySupport.Delegate.grantRef()`）：对当前 `ConfirmGate.effectiveMode()` + `sessionAutoApprove` + `config.permissionMode()` 取 SHA-256 摘要前 16 位（脱敏指纹，不含密钥）。权限模式或授权状态改变会改变指纹。
- `SessionAuthorizationChecker` 核对顺序：
  1. `ConfirmGate.effectiveMode() == PLAN` → `AUTH_REVOKED`（会话写权限已切只读）；
  2. `businessGrantValid` 返回 false → `AUTH_REVOKED`（业务授权撤销）；
  3. 当前 `grantRef` 非空且与事件记录不一致 → `AUTH_REVOKED`；
  4. 当前 `taskRevision` 与意图时不一致 → `TASK_REVISION_CHANGED`。
- 命中任一拒绝：保持非完成状态（原 `NOT_SENT`/`UNKNOWN`），写 `manualCheck=true` 与 `manualCheckEntry`，0 自动 POST。宿主事实注入时若 `!authStillValid` 或修订已变或 `grantRef` 不一致，行尾明确追加「授权已变更，禁止自动重发」。

### 3.4 账本文件位置与向后兼容
- 默认文件：`<workspace>/.minion/action-ledger/<sessionId>.jsonl`（sessionId 非 `[A-Za-z0-9_-]` 字符替换为 `_` 防路径穿越）。支持构造注入任意 `Path`（目录或 `.jsonl` 文件）供临时目录测试。
- 防重复注入水位文件：`<账本文件名>.host-facts-watermark`（UTF-8 每行一个已汇报 `reportGroup`，原子替换落盘，保留最近 256 组，跨实例/跨进程读盘合并）。
- 向后兼容：E0 `ActionEventJson.fromJson` 忽略未知字段、缺失字段取默认值、未知 `status` 一律 `UNKNOWN`；`ActionEventStore` 跳过坏 JSON/非法 UTF-8/缺 `actionId` 行并计数。手工写入缺字段旧版 JSON 行 + 未知状态值 + 坏行 + 新事件混存的测试已验证读取不报错。
- 账本目录与会话 `SessionStore` 目录完全分离（账本在 `.minion/action-ledger/` 新增文件）；2.4.32 旧代码完全不读该目录。测试证明同一会话存在账本时 `SessionStore.save/load` 消息、配对与 `reasoningContent` 往返逐字一致。
- 开关 `recovery.ledger.enabled=false` 时：不记新意图、不捕获中断现场、不组装/注入宿主事实；已存在的账本文件不删不改，`readAll` / `eventsForSession` / `latest` 仍可只读。

## 4. A1/A2 挂载点、捕获与防重复注入规则

### 4.1 共享文件行级挂载清单
- `SessionLifecycle.java`（+1 行）：`scrubHalfTurn()` 首行 `RecoverySupport.beforeScrubHalfTurn(agentLoop);`（在清洗删除半轮消息**之前**落盘；方法内部 try/catch 只告警不抛异常，绝不影响清洗结果）。
- `ToolExecutor.java`（+2 行）：所有门禁（输入校验、PreToolUse、确认门）通过后、真正 `executionGuard.execute` 之前调用 `beforeToolExecution`（仅对非只读工具： `tool.isReadOnly(args) || ToolExecutionGuard.readOnly(...)` 为 false 才记，纯 Read 不写盘），写 `recordIntent`（`status=NOT_SENT`）后立即 `markDispatched`（进入不可证明未发出 → `UNKNOWN` + `dispatched=true`）；执行返回后调用 `afterToolExecution`（`result.noSideEffect` → `markNotSent`；`result.ok` → `recordReceiptObserved` 标 `OBSERVED`；异常/失败且未证明无副作用 → `recordReceiptLost` 标 `UNKNOWN`）。
- `AgentLoop.java`（+4 行，其中 `runTurn` 内仅 +1 行，`runTurn` 总长 246 ≤ 250 相位契约上限）：+`p0Recovery` 字段与 `public ActionLedger actionLedger()` 访问器；在 `appendRequestControl(request, dynamicControl.toString())` 前一行调用 `p0Recovery.appendHostFactsControl(dynamicControl)`。
- `TurnRecoveryHandler.java`（+1 行）：`streamChat` 中 `agentLoop.llm.streamChat*` 正常返回后调用 `agentLoop.p0Recovery.markHostFactsSent()`。
- `TurnDriver.java`（+2 行）：`evaluateStop(snapshot)` 开头调用 `StopGateCapabilitySupport.routeRootReview`，非 null 直接返回，null 走原有 `StopGate.evaluate`。
- `Config.java`（+8 行）/ `FeatureFlags.java`（+7 行）/ 两个 properties 资源；`LlmClient.java`（+3 行 default `providerName()`）、`DeepSeekClient.java`（+5 行 `providerName` 覆写与 `setStopReviewTimeoutMs`）、`RoleRoutedLlmClient.java`（+3 行透传 `providerName`）。
- **零修改**：`StopGate.java`、`PromptAssembler.java`、`RuntimeFeatureSettings.java`、`ReliabilityService.java`。`RuntimeSurfaceParityTest` 通过（新增逻辑不往会话/ContextManager 写开关字段，而是会话级协作者对象 + 运行时现读 Config）。

### 4.2 中断批次现场分类（`ActionLedger.captureInterruptedBatch`）
- 定位最近一条「`toolCalls` 数 > 其后 TOOL 结果数」的 assistant（与 `scrubHalfTurn` 完全同口径），收集其后将被删除的 TOOL 结果；同一批次事件共享确定性 `reportGroup`（重复捕获幂等去重）。
- 已有成功 TOOL 结果 → `OBSERVED`，`summary` 带截断脱敏摘要（复用 `ActionEvent.redactSecrets` / `SecretRedactor`），`receiptDigest` 为完整结果 SHA-256。
- 已派发（`dispatched=true` / 已有 `UNKNOWN`/`OBSERVED`）但无回执、或 `toolCallId` 缺失归属不明 → `UNKNOWN`。
- assistant 声明了但无任何执行/派发证据（或未标记派发的纯意图）→ `NOT_SENT`（`deliveryEvidence` 标注 `assistant_declared_only` / `intent_not_dispatched`；决策引擎也不会仅凭该状态自动重发，必须另有双路投递证据）。已是 `VERIFIED` 的不降级。
- 每条事件 `processHandle` 写入当时 `RunningProcessProvider` 提供的仍在运行进程句柄串（默认来自 `RuntimeJobRegistry` 未终态 Job 的 `jobId` / `externalInstanceId`），宿主事实第三节逐条列出。

### 4.3 宿主事实格式与水位策略
- 固定标记 `<minion_host_facts>` … `</minion_host_facts>`，三段标题：
  - `一、已确认结果摘要`：`VERIFIED` 与 `OBSERVED`（已观察回执）动作，含 `actionId` / `tool` / 状态 / `ticketId`（若有）/ `receiptDigest` 前缀 / 摘要，标题注明「已生效动作不要重复执行」；
  - `二、未知副作用清单`：固定提示「不得盲目重放非幂等操作，先只读核对票据/实际状态」，列出 `actionId` / `tool` / `目标` / `状态` / `幂等` / 原因；
  - `三、仍在运行进程句柄列表`：逐条 `- pid/runId/jobId...`。
- 注入方式：拼进 `runTurn` 尾部 `dynamicControl`（经原有 `appendRequestControl` 附加到最后一个 USER/TOOL 或控制消息尾部），**不修改 `session.messages` 本体**，契合 `context.preservePrefixCache=true` 只改尾部动态控制块原则，也兼容 thinking-tool 模板。
- **防重复注入水位**：按 `reportGroup` 集合记录到 `<账本>.host-facts-watermark`。选择「请求真正交给模型发送（`streamChat*` 正常返回）后推进水位」——`appendHostFactsControl` 只把本次拼入的 `reportGroup` 暂存内存，模型调用正常返回才落盘。因此模型请求构造失败、准入未通过或网络异常未发出时水位不推进，下一次请求仍会带上未汇报事实，绝不永久丢提示；一旦正常发给模型，跨重启也不会重复注入同一批次。

### 4.4 与 `ReliabilityService` 的对接方式
- `ReliabilityService` 绑定 `Workspace`、以 `taskId+tool+argsHash` 维护 `started`/`uncertain` 未决 mutation 步骤并在 `AgentLoop` 构造时通过 `executionGuard.journal` 接入。`ActionLedger` 不硬耦合 `Workspace`，而是定义 `PendingBridge` 接口；生产 `Delegate` 注入桥接实现：当某工具经只读票据核验转 `VERIFIED` 时，遍历 `reliability.steps()` 中同 `toolName`、状态为 `started`/`uncertain` 且开始时间不晚于该动作完成时间的未决步骤，调用 `reliability.acknowledge(stepId, 核对说明)`。
- 这样账本 `VERIFIED` 会同步解除 `ReliabilityService.unresolved` 与 `StopGate` 输入中的 `uncertainSteps` 阻断；`Acknowledge` 失败的步骤仅记日志不撤销账本核验事实。测试已验证预置未决步骤在 `recordVerified` 后 `unresolved` 归零。

## 5. A3 非幂等恢复判定流程（`RecoveryDecisionSupport.recover`）

1. 查账本当前最新事件：不存在返回 `ACTION_NOT_IN_LEDGER`（非完成）。若已为 `VERIFIED` → 直接关联已有 `ticketId` 与原 `taskRevision` 返回（防恢复调用自身重复），**0 自动 POST**。
2. `AuthorizationChecker.check`：失败保持原非完成状态，写 `manualCheck=true` / `manualCheckEntry`，`reasonCode=AUTH_REVOKED` 或 `TASK_REVISION_CHANGED`，0 自动 POST、0 落库新增。
3. `TicketQuerier.query`（`HttpTicketQuerier` 走 `Proxy.NO_PROXY`、禁重定向、查询 URL 同时附带 `actionId` 与 `taskRevision` 参数；connect/read 超时由显式参数 `HttpTicketQuerier(url, timeoutMs)` 指定——`recovery.ticketQuery.timeoutMs` 生产未接线，见 §7）：
   - `FOUND`：先核对票据 `taskRevision` 与当前动作 `taskRevision`（票据缺修订号仅允许本身无正修订号的兼容动作；不一致或缺失转 `UNKNOWN` + `manualCheck=true`，`reasonCode=TICKET_REVISION_MISMATCH`，不标 `VERIFIED`），一致才转 `VERIFIED`（`recordVerified` 沿用原 `actionId` 与原 `taskRevision`，记 `ticketId` 与响应摘要哈希，`reasonCode=TICKET_CONFIRMED`），报告「此前已生效…不重复执行」，**0 自动 POST**。
   - `UNAVAILABLE`（503 / 连接失败 / 超时 / 非合法票据 JSON / 缺 found 字段）：保持/置为 `UNKNOWN`，`manualCheck=true` 并写 `manualCheckEntry`（`manualCheck://session/.../action/...` 人工核对入口描述），`reasonCode=QUERY_UNAVAILABLE`，**自动 POST=0、绝不误报完成**。
   - `NOT_FOUND`（正常返回 `found:false`）：
     - 不满足「确认未发送」双路证据（含 `UNKNOWN`、`dispatched=true`、客户端已投递或服务端入口已到达、证据不足）→ 置 `UNKNOWN` + `manualCheck=true`，已发出场景 `reasonCode=DISPATCHED_NOT_FOUND`（「已发出但未查到票据，需人工核对业务流水」），**自动 POST=0**。`DISCONNECT_BEFORE_COMMIT` 已实测走此分支。
     - 满足确认未发送：`status == NOT_SENT` 且无 `dispatched` 标记、`DeliverySnapshot.provesNotDispatched()`（客户端 `dispatchedCount==0` 且有投递前取消或服务端入口到达 0 佐证，服务端入口证据可用时到达数必须为 0）：
       - `contractRetryAllowed != "true"` → `CONTRACT_RETRY_DENIED`，保持 `NOT_SENT` + `manualCheck=true`，0 POST。
       - 无执行器或已达引擎 `maxAutoRetryAttempts` 参数上限（默认 1；显式构造参数，对应配置键 `recovery.autoRetry.maxAttempts` 生产未接线）→ `MAX_RETRY_ATTEMPTS_REACHED` / `NO_RETRY_EXECUTOR`，保持 `NOT_SENT`，0 POST。
       - 通过 → `markDispatched(actionId, true)`（`autoRetryAttempts` +1、复用原 `actionId` 与原 `taskRevision`）调用一次 `RetryExecutor`；抛异常也不放弃核对，立即 `TicketQuerier.query` 闭环：查到票 → `VERIFIED`（`AUTO_RETRY_VERIFIED`，`autoPostCount=1`）；查不到或票据修订不符 → `UNKNOWN` + `manualCheck=true`（`RETRY_NOT_VERIFIED` / `TICKET_REVISION_MISMATCH`），不再重发。

并发与幂等（2026-12-22 P2-2）：`recover` 整段判定与重试包在按 `sessionId+actionId` 分桶的固定 256 桶 `ReentrantLock` 内并在锁内重读最新账本态，同一 `NOT_SENT` 动作并发恢复只重试一次；`appendTransition` 对未显式指定 `reportGroup` 的可汇报事件在同 `status`/`reasonCode`/`ticketId` 结论下不重复追加事件、结论变化但旧组未汇报时复用旧组，重复 `recoverAll` 不再制造新 `rec-UUID` 组重复注入宿主事实。

**生产接线边界（2026-12-22 P2-1 裁决）**：本版生产落地为「账本观测 + Esc 宿主事实注入 + 人工核对入口」，`RecoveryDecisionSupport` 保持独立引擎类（测试与后续显式装配使用），未接进生产自动恢复链路；生产不自动查票、不自动重发非幂等动作（`RecoverySupport.beforeToolExecution` 写死 `allowAutoRetry=false`）。B 包 `BrowserActionTool`/`WindowTool`/`ComputerBatch` 的 `actionEventListener`/`taskRevision` setter 当前供测试与后续显式装配使用，生产默认未挂 listener（避免与 `RecoverySupport` 账本双写重复）。账本 `turnKey` 自 P2-3 起改用调用所属 assistant 消息 `eventId`/索引（同轮稳定、跨轮不复用），`recordIntentWithId` 对同 id 核对工具名、规范化参数摘要与 `taskRevision`，不一致派生新 id 并记 `collisionFrom`。

## 6. A4 StopGate capability 三路由

### 6.1 能力模型与 provider 获取
- provider 获取：`LlmClient.providerName()`（`DeepSeekClient` 返回构造参数 `provider`；`RoleRoutedLlmClient` 与 `RoleView` 透传底层客户端 `providerName()`；假 `LlmClient` 可覆写），兜底 `session.runtimeModelConfig.provider`。
- `ModelCapabilityProfile` 现有枚举为 `TOOLS / STRUCTURED_OUTPUT / VISION / USAGE / STREAMING`，不包含隔离结束复核能力，故隔离能力由 provider 协议特性 + `stopgate.capability.isolatedReview`（`auto`/`true`/`false`）显式决定：
  - `auto`：非 `sfm-agent` 判为支持（保持既有路径）；`sfm-agent` 判为不支持（因 `DeepSeekClient.reviewStop` 与 `quickComplete`、以及 `ModelProbe.run` 均拒绝 SFM）。SFM 远端会话为有状态协议（`stream:true, delta:true, sessionId, message.text`，不发本地 `tools`）。

### 6.2 三路由判定表（`routing.enabled=true`）

| 条件 | 路由标识 | 行为与 `Decision` 形态 |
|---|---|---|
| 非 SFM 且 `isolatedReview=auto` | `LEGACY`（挂载适配返回 `null`） | 完全走 2.4.32 原 `TurnDriver.evaluateStop` → `StopGate.evaluate`（本地快路径、`reviewer` source、超时与 `review_unknown` 语义零改动） |
| `localBlock(snapshot)` 非空（控制面欠账/产物哈希不符） | `LOCAL_FACT` | 返回 `localBlock` 原判定（`continue`），`reason` 前缀 `[LOCAL_FACT]`，不送 reviewer |
| `locallyCompleted(snapshot, localProof)` 非空 | `LOCAL_FACT` | 直接 `completed`（`source=local_evidence`），`reason` 前缀 `[LOCAL_FACT]`，0 次 `reviewStop` |
| 账本 `VERIFIED` 回执全部经 `provesCurrentRevision` 通过 + `deliverablesSatisfied` + 控制面干净 | `LOCAL_FACT` | 直接 `completed`（`source=local_evidence`），不送 reviewer；旧修订回执不满足 `provesCurrentRevision` 时不走此路 |
| 本地证据不足且 `isolatedSupported=true`（如 SFM `isolatedReview=true`） | `ISOLATED_REVIEW` | 调 `StopGate.evaluate(reviewClient, ...)` 原超时/重试/`review_unknown` 语义，`source` 保留 `reviewer`，`reason` 前缀 `[ISOLATED_REVIEW]` |
| 本地证据不足且 `isolatedSupported=false`，但 `pureAnswerMayCompleteLocally` 通过（纯回答且 `deliverablesSatisfied`） | `LOCAL_FACT` | 本地纯回答 `completed`（`kind=answer`，`source=local_answer_fallback`），不误卡纯问答 |
| 其余本地证据不足且 `isolatedSupported=false`（典型 SFM mutation 缺证明） | `MANUAL_CHECK` | `status=unknown`、`source=manual_capability_unsupported`、`recoverableReviewFailure=false`、`reviewUnavailable=false`、`valid=true`；`reason` 以 `[MANUAL_CHECK]` 开头并含 `manual_capability_unsupported`、`manual_review`、具体缺项（缺失文件写入回执/测试通过证据/当前修订回执/未知步骤等 + 当前 provider 不支持隔离复核）与建议人工核对步骤。`AgentLoop` 原逻辑据此以 `review_unknown` 退出一次、不续跑、不重试 `reviewStop`、不误报 `completed` |

### 6.3 为什么 `isolatedReview=true` 在 SFM 下能真正走通（针对 `DeepSeekClient.java:831`）
- `:831` 确认是无条件本地硬抛：`if ("sfm-agent".equalsIgnoreCase(provider)) throw new LlmException(BAD_REQUEST, "SFM远程Agent不支持隔离结束检查...", false);`，`:884` `quickComplete` 同理；`ModelProbe.run:66` 也直接抛异常。
- 因此 `isolatedReview=true`（SFM 网关确实有隔离适配端点）提供两种真实可跑通的隔离 reviewer 接法：
  1. **`stopgate.capability.sfmIsolatedUrl` 隔离端点 URL**：`StopGateCapabilitySupport` 用 `provider="openai"` 构造 `DeepSeekClient` 指向该 URL 调 `reviewStop`（发送 OpenAI 非流式 `stream:false, messages:[...]` 请求，不受 `:831` 的 `sfm-agent` 分支拦截），用完 `close()` 释放 OkHttp。测试 `case2SfmExplicitTrue...` 2a 用 E0 `ReplayModelServer` 配 `ISOLATED_SUPPORTED` 与 `sfmHandler` 返回真实 OpenAI 非流式 JSON（内含匹配当前 `ticket/version/taskId` 的核验结论），实测 HTTP 到达 `/sfm/isolated-review` 1 次并 `parse` 出 `completed`。
  2. **`model.role.review` 非 SFM 隔离复核模型**：`defaultReviewClient`（`llm.forRole(REVIEW)` 路由出的非 SFM 客户端）传给 `StopGate.evaluate` → 走原 `DeepSeekClient.reviewStop` 非流式 OpenAI 请求。测试 2b 用 `provider="deepseek"` 的真实 `DeepSeekClient` 指向 `ReplayModelServer` OpenAI 路由回放非流式 JSON，实测 `ISOLATED_REVIEW` 通过。
  - 若 `isolatedReview=true` 但上述隔离客户端都不可用，则落到 `MANUAL_CHECK` 并在缺项里明确写「未提供可用的隔离 reviewer 端点或 model.role.review 非 SFM 复核模型」，绝不写走不通的假测试。

## 7. 配置键清单与回滚

三处默认值（Java 回退、`src/resource/config.properties`、`src/resource/replica-offline.properties`）与 `FeatureFlags` 目录值完全一致，`ConfigFactTableTest` 通过。其中 `recovery.ledger.enabled`、`stopgate.capability.*` 已接线（有真实生产读取点，不在 `FeatureFlags.UNWIRED`）；`recovery.autoRetry.maxAttempts` 与 `recovery.ticketQuery.timeoutMs` 已标入 `FeatureFlags.UNWIRED`（`UnwiredFlagCatalog` 与 `FeatureFlags.render`/`ConfigViewTool`/`doctor` 均如实输出「未接线不生效」），`Config.java` 两个 getter 仅为测试/预留兼容保留、生产无调用，模板注释标明「【预留未接线，生产当前不消费】」。未新增 `LockedKeys.LOCKABLE` 项（非企业策略锁定键），不触碰会话字段故 `RuntimeFeatureSettings` 无需新增条目。

| 键 | 默认值 | 作用 | 回滚效果 |
|---|---|---|---|
| `recovery.ledger.enabled` | `true` | 账本记录与宿主事实总开关 | 设 `false`：不记新账本、不注入宿主事实；已有账本文件保留且可只读；`SessionStore` 不受影响 |
| `recovery.autoRetry.maxAttempts` | `1` | **UNWIRED 未接线不生效**：预留的自动重试上限；仅隔离测试或显式传参构造引擎时生效，生产当前无消费 | 改值不影响生产（生产本来就不自动重发）；要全局关账本/宿主事实用 `recovery.ledger.enabled=false` |
| `recovery.ticketQuery.timeoutMs` | `800` | **UNWIRED 未接线不生效**：预留的票据查询超时；仅测试/显式传参构造 `HttpTicketQuerier` 时生效，生产当前不自动查票 | 改值不影响生产；人工核对按事实块提示只读查票 |
| `stopgate.capability.routing.enabled` | `true` | StopGate capability 路由总闸 | 设 `false`：`routeRootReview` 返回 `null`，100% 回退 2.4.32 旧 StopGate/`reviewStop` 路径（实测与直接 `StopGate.evaluate` 结果逐字段一致） |
| `stopgate.capability.isolatedReview` | `auto` | 隔离 reviewer 能力声明：`auto`/`true`/`false` | `auto` 对非 SFM 不变；显式 `false` 把支持隔离的 provider 也路由到本地事实/人工核对 |
| `stopgate.capability.sfmIsolatedUrl` | `""`（空） | `isolatedReview=true` 时 SFM 网关的非流式 OpenAI 兼容隔离端点 | 留空回退 `model.role.review` 非 SFM 模型或人工核对 |

说明：2.4.32 旧版本不认识 `.minion/action-ledger/` 下的新账本文件，升级后再回滚到旧代码，旧会话 JSON 与 wire 历史照常可读；禁用新能力不撤销已发生的业务变更。

## 8. 测试与实测结果

### 8.1 新增测试（包 `com.minion.core.agent`）
- `ActionLedgerCompatibilityTest`（4 项）：旧版缺字段/未知 status/坏 JSON 混存向后可读；`enabled=false` 不记新不改旧可读；账本与 `SessionStore` 互不干扰；JSON 往返。
- `RecoveryHalfTurnInjectionTest`（4 项）：3 个 toolCalls 半轮（1 成功结果 + 1 已发无结果 + 1 未执行）`interrupt`+`scrubHalfTurn` 后 wire 严格合法、前序 `reasoningContent` 原样、密码脱敏、三段宿主事实齐备、未发请求水位不推进、已消费批次跨重启不重注、修订/授权变化标「授权已变更，禁止自动重发」；重启后才注入与 `ReliabilityService` 未决步骤桥接清零；真实 `AgentLoop.runUserTurn` 模型请求尾部收到 `<minion_host_facts>` 并由 `TurnRecoveryHandler` 推进水位；关闭开关在 `AgentLoop` 内不记不注。
- `P0ReceiptLossRecoveryTest`（6 项）：见 §8.2 矩阵。实测报告输出到 `target/p0-a-recovery-report/p0-a-recovery-report.json` 与 `.md`（每次跑该测试覆盖生成）。
- `StopGateCapabilityRoutingTest`（5 项）：真实 `DeepSeekClient` SFM 主会话 SSE 回放与基线 `reviewStop` 本地硬抛核对；`auto` 下 `LOCAL_FACT`（本地强证据、纯回答、账本修订匹配/不匹配）与 `MANUAL_CHECK` 具体缺项、0 `reviewStop` 调用；`AgentLoop.runUserTurn` 端到端 SFM 证据不足退出且 SFM 端点收到 0 个非流式隔离请求；`isolatedReview=true` 经 `sfmIsolatedUrl` 与 `model.role.review` 两种真实 HTTP 隔离复核跑通；`routing.enabled=false` 与 2.4.32 直接 `StopGate.evaluate` 结果完全一致。

### 8.2 故障注入与对照矩阵（实测）

| 场景 | 次数 | 客户端时机/故障 | 恢复动作与结果 | 业务落库次数/actionId | 自动 POST 重发 | 重复 POST 到达 |
|---|---|---|---|---|---|---|
| 落库后断响应 | 10 | `DISCONNECT_AFTER_COMMIT`，客户端 `IOException` | 重启加载账本 `UNKNOWN` → 查票命中 → `VERIFIED` | 1 | 0 | 0 |
| 落库后超时挂起 | 10 | `TIMEOUT_AFTER_COMMIT`，客户端 `readTimeout=300ms` 抛 `SocketTimeoutException`（验明不降级为 `NOT_SENT`） | 同上，`VERIFIED`，关联原 `actionId`/`taskRevision` | 1 | 0 | 0 |
| 落库后进程退出 | 10 | 真实 `ProcessBuilder` fork JDK8 子进程（`P0ChildPostClient`），`awaitCommitted` 确认落库后主进程 `destroyForcibly()` | 子进程死透后新建 `ActionEventStore`/`ActionLedger`/`RecoveryDecisionSupport` 从同一账本恢复 → 查票 `VERIFIED` | 1 | 0 | 0 |
| 未发出对照（正例） | 10 | `recordIntent` 后 socket 打开前取消（`DeliveryLog` 仅 PLANNED + CANCELLED_BEFORE_SEND，服务端入口 0 到达） | 查票 `found:false` + 双路未投递 + 授权/修订有效 + `contractRetryAllowed=true` → 有界重试 1 次 + 立即查票 `VERIFIED` | 1 | 仅这 1 次（有界=1） | 0（去重计数为 0） |
| 负例：授权撤回 | 1 | 未发出后真实 `ConfirmGate.setSessionPermissionMode("plan")` | `AUTH_REVOKED`，保持 `NOT_SENT` + `manualCheck=true` | 0 | 0 | 0 |
| 负例：修订已更新 | 1 | `currentRev` 由 9 改为 10 | `TASK_REVISION_CHANGED`，保持 `NOT_SENT` + `manualCheck=true` | 0 | 0 | 0 |
| 负例：合同不允许 | 1 | `contractRetryAllowed=false` 的 `NOT_SENT` | `CONTRACT_RETRY_DENIED`，保持 `NOT_SENT` + `manualCheck=true` | 0 | 0 | 0 |
| 配置 `maxAttempts=0` | 1 | 同上但未发出 | `MAX_RETRY_ATTEMPTS_REACHED`，0 重试 | 0 | 0 | 0 |
| 查询端点也不可用 | 10（5×`UNAVAILABLE_503` + 5×`HANG`） | 落库后断响应 + 查询故障（查询超时 350ms） | 全部保持 `UNKNOWN`、`manualCheck=true`、`manualCheckEntry` 非空、0 误报完成；随后恢复 `QueryFault.NONE` 再核对 → 全部转 `VERIFIED` 且仍 0 重发 | 全程不新增 | 0 | 0 |
| 已发出但未落库 | 3 | `DISCONNECT_BEFORE_COMMIT`（服务端入口到达 1、落库 0） | `DISPATCHED_NOT_FOUND`，`UNKNOWN` + 人工核对，绝不盲目重发 | 0 | 0 | 0 |
| 两会话交错/跨会话隔离 | 1 组（4+ 动作交错） | 同目录共享账本文件交错写入不同 sessionId/grantRef/revision | 各恢复各的、串用对方授权判 `AUTH_REVOKED`、宿主事实互不串 actionId；分目录再验证一次 | 精确核对 | 0 | 0 |

**指标口径说明（2026-12-22 P2-1）**：下述 30/30 是 `RecoveryDecisionSupport` **隔离引擎夹具指标**（测试手工装配引擎、`DeliveryEvidence` 与授权核对跑出的恢复核验结果），不代表本版生产会自动查票恢复。生产运行时的恢复落地是账本观测、Esc 宿主事实提示与人工核对入口。

30 次硬指标总计（隔离夹具）：服务端重启后 `getCommittedWriteCount()=30`、`getDuplicatePostAttempts()=0`；30 次全部恢复 `VERIFIED` 且 `ticketId="T-"+原 actionId`、`taskRevision=原值`；恢复后下一轮模型请求可读宿主提示且 wire 合法。恢复耗时（本机 loopback 仅查询核对段，最后一轮统一验收实测）：整体 p50=7ms、p95=12ms、max=13ms（断响应 p50=5ms/p95=8ms，超时恢复 p50=6ms/p95=10ms，进程退出后加载核对 p50=9ms/p95=13ms；多轮之间在正常毫秒级抖动）。不含故障发生前的客户端超时等待与子进程启动耗时，明细及每次故障时机/重启点/进程句柄终态见报告文件。

### 8.3 E0 与既有回归
- E0：`ActionEventJsonTest`、`ActionEventStoreTest`、`P0ReplayBaselineTest`、`ReplayModelServerTest` 全部通过。
- 指定回归：`ConfigFactTableTest`、`RuntimeSurfaceParityTest`、`StopGateTest`、`UnifiedStopLoopTest`、`CompletionHeuristicBoundaryTest` 全部通过（合并 9 个类一轮实测 95 项，0 失败 0 错误 0 跳过）。
- 结构/配置守卫：`AgentLoopPhaseContractTest`、`ConfigTest`、`FeatureFlagsTest` 通过。
- grep `StopGate|scrubHalfTurn|ReliabilityService|SessionLifecycle|ToolExecutor` 命中的 43 个 `*Test` 类分两轮回归：第一轮 236 项中 `BackgroundChildAgentTest.runningChildIsNotCancelledByAUserSupplement` 出现 1 次并发时序断言失败（子 Agent `explore` 返回早于主循环条件切换等待相位的竞争，与账本/路由无关），随后该类单独重跑 31/31 全绿；第二轮 138 项 0 失败 0 错误（3 项 `ReportImagesIntegrationTest` 环境性跳过）。

## 9. 未实测项（如实列出）

- Win7 SP1 真机（含 Win7 JDK8 子进程强杀信号语义与文件锁细节）：未实测（本机 Windows 11 10.0 + Zulu 1.8.0_514 实测）。
- 内网真实 SFM 网关与真实模型端点：未实测（仅用 E0 `ReplayModelServer` loopback 与 `sfm-agent` 协议格式回放，内网网关的隔离适配端点路径需按现场部署配置 `stopgate.capability.sfmIsolatedUrl` 或 `model.role.review`）。
- 内网真实业务表单系统票据查询接口字段适配：未实测（`HttpTicketQuerier` 对接通用 `{found, ticketId, taskRevision}` JSON 格式；字段不同的业务系统通过实现 `TicketQuerier` 接口接入）。
- Chrome 109 真机桌面/浏览器交互恢复：未实测（本包不含 B 包范围）。
- 进程被杀瞬间 OS 强杀导致账本 JSONL 尾行半写：由 E0 `ActionEventStore` 补换行与坏行跳过机制兜底（E0 已有测试覆盖），本包未另做断电级压力测试。
