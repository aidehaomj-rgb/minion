# 子 Agent 输出上限空转与主 Agent 死锁 — 热修设计（2.4.14 → 2.4.15）

> 状态：设计待实施（用户已同意按此方案修，由 Codex 实施）。本文所有行号基于已发布提交 **`2cbbbdd5`（2.4.14）**。
> 实施者先读 §0，再按 §3 逐项做；§5 是验收，§6 是分支与发版路线。

## 0. 给实施者的说明

- **基线**：`2cbbbdd5`。请从它单独拉分支、在**独立工作树**里做（例如 `hotfix/2.4.15-subagent`），不要在当前带着 V2.5 未提交改动的工作区里做。V2.5 里同样的位置需要再做一遍移植，见 §6.3。
- **本次允许改动的范围**（用户为这次热修明确放开的「不可动」范围，仅限子 Agent 路径）：`SubAgentLoop` 的输出上限续接、结束核验结果在子 Agent 侧的落点、`ChildTaskHost` 的状态输出与提示语、派发相关的提示词。**不放开**的仍然不动：`ConfirmGate` 裁决顺序、`AskUserQuestion` 链路、`ContextManager` 压缩核心、主循环对结束核验 `unknown` 的处理、`keybindings.json` 覆盖机制、classic 旧界面。
- **交付物**：分项提交（中文 conventional commit）、每项的定向测试、在干净工作树上的全量回归、2.4.15 小更新包、README 条目。
- JDK 8 / JavaFX 8 / Win7 约束照旧；不引入新依赖；新配置键要同时写进 `src/resource/config.properties` 与 `FeatureFlags`。
- 附录 A 里的那条修复**不在本次范围**，需用户另行确认。

## 1. 现象（办公室实测，2026-12-01）

Minion 2.4.14，模型 `deepseek-v4-flash`（思考模式）。主 Agent 把「从人工验证记录里批量抽取字段」拆成 5 个子 Agent（extract-0～4，每个处理 23 条记录，单条记录最长 1.8 万字符）并行派发。11:56 开始，到 12:25 用户退出时：

- 4 个子 Agent 一直停在 `running`，没有产出结果文件；
- 唯一跑完的 extract-2 写出并校验了 `result_2.json`，却被记成 `failed_or_interrupted`；
- 主 Agent 想接手：写入被拒 3 次，登记被拒 12 次，只能等待。

日志里的关键行：`llm-finish reason=length completionTokens=8192 thinkingChars=26240 contentChars=0 toolCalls=0`，以及 `subagent-response … finish=length tools=0` 反复出现。

## 2. 已核实的失败链（代码位置均在 `2cbbbdd5`）

| # | 环节 | 位置 | 现状 |
| --- | --- | --- | --- |
| 1 | 子 Agent 一次输出撞上限后被放大成长时间空转 | `SubAgentLoop.run()` 的 `finish=length` 分支（`SubAgentLoop.java:384-409`） | 允许连续续接 **12 次**，每次带全量上下文重发；第 2 次还强制压缩子 Agent 上下文（`compactChild(true)`），压缩后要重新读文件，上下文再次膨胀 |
| 2 | 子 Agent 没有「长度升档」 | 主循环 `StreamRecoveryPolicy.escalateMaxTokens()`（`StreamRecoveryPolicy.java:64-75`，由 `AgentLoop.java:2698-2700` 调用） | 主 Agent 首次被截断时会把 `max_tokens` 升到 `llm.escalatedMaxTokens`（默认 64000）再重发；`SubAgentLoop` 从不调用 `setMaxTokensOverride`，只能停在 8192 |
| 3 | 续接提示不对症 | 同分支的两句提示 | 只有思考、没有正文时提示「请紧接已有内容继续任务」——并没有内容可接；工具调用被截断时提示「请从头生成完整合法的工具调用」——一个超大的写入必然再次截断 |
| 4 | 结束核验超时被当成任务失败 | `StopGate.evaluate()`（`StopGate.java:334-354`）→ `SubAgentLoop.java:460-462` → `finally`（`SubAgentLoop.java:536`） | 核验是同步调用、30 秒超时（`DeepSeekClient.java:63`）、只试 2 次；两次都超时后得到 `unknown`，子 Agent 先存 `paused` 并返回「需主Agent处理」，`finally` 再按 `succeeded=false` 覆盖成 `failed_or_interrupted` |
| 5 | 协调队列里「失败」的子任务无法被复核 | `TaskState.reviewChild()`（`TaskState.java:509-517`） | 只接受 `returned_needs_review`；带 `coordinatedStep` 的子任务一旦是 `failed_or_interrupted` 就不能再复核释放 |
| 6 | 主 Agent 被写入闸门挡住后没有出路 | `AgentLoop.java:759-763`、`ChildTaskHost.control()`（`ChildTaskHost.java:149-175`） | 有子任务在执行时拒绝主 Agent 一切写入，提示只让它去 `child_status / child_review / child_wait`，**不提 `child_cancel`**（该动作存在）；`child_review` 又要求先读到该子任务的证据文件（`validateReview`，`ChildTaskHost.java:176-184`），空转的子任务没有证据 |
| 7 | 提示词没有教「卡住怎么办」和「怎么切分」 | `SystemPromptBuilder.java:38,41`、`TaskTool.description()`（`TaskTool.java:41-50`） | 只教派发 → `child_wait` → `child_review`；没有按体量切分分工的指引 |

补充事实：协调分工自带的超时是 `Assignment.timeoutMillis` 默认 30 分钟、从登记起算（`ChildTaskCoordinator.java:31`）；默认并行度 4（`agent.childConcurrency`）。这次从派发到用户退出是 29 分钟，正好卡在这个超时之前。

## 3. 修复设计

### 3.1 【必做】子 Agent 输出上限：升档 + 对症提示 + 快速失败

位置：`SubAgentLoop.run()`，`finish=length` 分支，以及紧随其后的「正常结束但既无正文也无工具调用」分支（`SubAgentLoop.java:410-428`）。

**第一步：一次性升档**（与主循环同口径）

- 条件：本次子 Agent 运行尚未升档过，且 `ownClient == true`，且满足 `StreamRecoveryPolicy.escalateMaxTokens()` 的同一套判断（子 Agent 所用模型配置的 `maxOutputTokens ≤ llmDefaultMaxTokensCap`，目标 `min(llm.escalatedMaxTokens, 65536)` 大于当前值）。
- 动作：`llm.setMaxTokensOverride(target)`，标记本次运行已升档，`ui.onWarning("子 agent 输出达到长度上限，已升档 max_tokens=" + target + " 后重发")`，然后按下面的分类给提示并重发。
- **`ownClient == false`（子 Agent 与主 Agent 共用同一个客户端，见 `AgentLoop.java:1200` 的裸路径）时不许升档**——那会连带改掉主 Agent 的 `max_tokens`。这种情况直接走第二步。
- 所需的配置值（`llmAutoContinue` / `llmEscalatedMaxTokens` / `llmDefaultMaxTokensCap`）由 `AgentLoop` 创建 `SubAgentLoop` 时注入，与 `retryPolicy` 同一处。

**第二步：按三种情况分别处理**（各自独立计数）

| 情况 | 判定 | 提示语 | 计数 |
| --- | --- | --- | --- |
| 只有思考，没有正文也没有工具调用 | `!partialTool && !hasVisibleText(content)` | `[系统续接] 上一次响应只有思考，没有正文也没有工具调用，已达到单次输出上限。本次不要展开推理，直接给出下一步的工具调用（或最终正文）。` 并 `nextRequestWithoutThinking = true` | `emptyRounds++` |
| 工具调用被截断 | `partialTool` | `[系统续接] 上一次工具调用在输出上限处被截断，工具没有执行，也没有写入历史。不要一次输出整份内容：把要写的内容拆成多批（每批不超过约 2000 字符），本次只生成第一批的工具调用，后续批次在收到结果后再逐批追加。` | `truncatedCalls++` |
| 只有正文被截断 | `hasVisibleText(content)` | 维持现状（追加 partial、`completedContent`、提示「请紧接已有内容继续任务」） | 沿用现有续接计数与上限 |

「正常结束但只有思考」分支（`:410-428`）并入第一种情况：共用 `emptyRounds` 计数和同一个上限，提示语可沿用现有的 `buildNoActionRecoveryHint`。

**计数规则**

- 触发升档的那一次响应不计入空转次数；之后每一次空转都计入对应计数。
- 只有思考的情况，从第一次续接起就 `nextRequestWithoutThinking = true`（现有代码本来如此，保留）。
- 能升档时的最坏路径：默认档（触发升档）→ 升档后续接 1（`emptyRounds=1`）→ 升档后续接 2（`emptyRounds=2`，结束），共 3 次请求。
- 不能升档（与主 Agent 共用客户端，或用户已显式配了更大的输出档）时：首次（=1）→ 续接 1 次（=2，结束），共 2 次请求。

**第三步：快速失败**

- `emptyRounds` 或 `truncatedCalls` 达到上限时立即结束，返回：

  `子Agent未完成【output_limit】：连续 N 次达到单次输出上限且没有产生有效输出（已升档 max_tokens=… ／ 未能升档：与主Agent共用客户端）。请缩小该分工的输入或输出体量后重试，或由主Agent接手。`

- `succeeded` 保持 `false`，最终状态仍是 `failed_or_interrupted`——这是真失败，不改现有语义。`child_status` 的 `error` 字段里要能看到这段话。
- 前两种情况**不再**触发 `compactChild(true)`（压缩只会逼它重读、再次膨胀）。只有正文续接保留现有的第 2 次压缩。
- 任一成功的工具轮（现有 `lengthContinuationAttempts = 0` 那一行，`:496`）同时把 `emptyRounds`、`truncatedCalls` 清零。
- 上限做成配置 `agent.child.maxEmptyRounds`，默认 2，夹 1..6。

**效果**：最坏 3 次请求（默认档 → 升档后续接 → 再续接一次）就结束，而不是 12 次；失败原因带回主 Agent。

### 3.2 【必做】结束核验「不可用」不等于任务失败

**`StopGate`**

- `evaluate` 增加一个带 `attempts` 参数的重载；现有重载保持 2 次（主循环不变），子 Agent 用 3 次。两次之间可中断地退避 1 秒、2 秒（等待前检查 `cancelled`）。
- 重试用尽且最后一次失败是请求层面的错误（超时、网络、`retryable`、500/502）时，返回的 `Decision` 除 `status="unknown"` 外再置一个新字段 `reviewUnavailable = true`，含义是「核验器没有给出结论，不是对交付的否定」。`reason` 保持现有的「结束核验请求失败/超时: …」。
- `Decision.recoverableReviewFailure` 是给「核验器返回了但不合格式」用的，不要复用。

**`SubAgentLoop`**（在现有 `unknown || waiting_user` 分支之前插入）

```java
if("unknown".equals(stopDecision.status)&&stopDecision.reviewUnavailable){
    succeeded=true;   // 已返回但未经核验：按“已返回待复核”登记，不按失败
    return "子Agent已给出结果，但结束核验没有完成（"+stopDecision.reason+"）。产物与证据已保留；未经核验不等于完成，需主Agent实际读取证据后复核。";
}
```

- 这样 `finally` 写入的是 `returned_needs_review`，`TaskState.finishChild(..., true, ...)` 把子任务落在「已返回待复核」；协调分工走 `executeCoordinatedChild`（`AgentLoop.java:4397-4404`）时，记录随之成为「已返回」并带上证据路径，主 Agent 可以走正常的 `child_review`（仍必须读证据文件）。完成门禁只认已复核/已验证的子任务，**不会因此把没做完的事当成完成**。
- `taskState.childStop(childId, stopDecision)` 照旧记录，`stopDecision.reviewUnavailable=true` 与 `reason` 会留在记录里，方便事后排查。
- 主循环对 `unknown` 的处理一律不动；`waiting_user` 分支不动。
- 30 秒超时（`stopReviewTimeoutMs`）本次不改，靠多重试一次 + 失败后不判失败来兜。

### 3.3 【必做】给主 Agent 留出路

1. **写入被拒的提示语**（`AgentLoop.java:761`）在原文后追加：

   `若某子任务长时间没有新进展（见 child_status 的 idleSeconds / emptyRounds），用 child_cancel(stepId,attempt,note) 取消它，再缩小分工重派或由你接手。`

2. **`child_status` 每条记录增加三个字段**（`ChildTaskHost.status()`，`ChildTaskHost.java:94-112`）：
   - `runningSeconds`：`now - startedAt`（未开始的记录为 0）；
   - `idleSeconds`：距最近一次有效进展的秒数；
   - `emptyRounds`：连续空转轮数（即 3.1 的两个计数之和的当前值）。

   数据来源：`SubAgentLoop` 暴露 `volatile long lastProgressAt`（开始时置为当前时间；每当一个工具轮成功、或正文有新增时更新）和两个计数；协调器的 `Running` 持有对应的 `SubAgentLoop`（或一个很小的进度回调），`status()` 读取。只运行中的记录有这三个字段，其余省略。
3. `child_cancel` 的语义不变。本次**不做**自动取消：3.1 的快速失败已经让空转的子任务自己结束，自动取消误伤长工具的风险更大。

### 3.4 【必做】派发指引

`SystemPromptBuilder.java:38` 那一段和 `TaskTool.description()` 各加两句：

- `分工按输入体量切分：每个子任务需要读取的内容尽量控制在 3 万字符以内；超长文档先切块或用脚本预处理再分给子任务；大批量同质的抽取、转换优先写脚本逐条处理。`
- `子任务因 output_limit 或 no_progress 失败时不要原样重试：缩小该分工的体量后重派，或由你接手。`

只加文字，不改工具的参数结构。

协调分工自动拼给子 Agent 的任务说明（`AgentLoop.executeCoordinatedChild`，`AgentLoop.java:4361-4363`）也加一句：`要写的内容分批写入，每批不超过约 2000 字符；需要读取的内容很多时先切块、按块处理，不要一次读入全部。`

### 3.5 【建议做】子 Agent 运行时限

协调分工已有 30 分钟超时（`Assignment.timeoutMillis`），但后台 `explore` 子任务没有任何时限。加一个统一的运行时限，口径直接采用 V2.5 已有的做法，方便以后移植：

- `SubAgentLoop` 增加 `executionTimeoutMillis`，配置键 `agent.child.executionTimeoutMinutes`，默认 10 分钟，夹 1..240。
- 检查点与 V2.5 相同：每轮开始、瞬时错误重试循环内、工具批执行前。正在生成的响应不打断，在响应结束、工具批开始之前判定。
- 超时后以 `succeeded=false` 结束，返回 `子Agent未完成【timeout】：运行超过 N 分钟。请核对已有副作用后决定重派或接手。`。
- 正在被执行的长工具不打断，只在它返回后停止下一轮。

### 3.6 【可选】单个子任务的 token 上限

`agent.child.maxTokensPerRun`，默认 0（不限制）。`taskState.childStats` 累计的输入 + 输出 token 超过它时按 `budget` 失败结束。按 12 次 × 约 9 万 token 估算，这次每个空转的子 Agent 最多可消耗上百万 token；有这个上限能兜住其它类型的空转。

## 4. 明确不改的

- 主循环（`AgentLoop`）对结束核验 `unknown` 的处理、`StopGate` 的裁决顺序与输入预算。
- `ConfirmGate`、`AskUserQuestion`、`ContextManager` 压缩核心、`keybindings.json` 覆盖机制、classic 旧界面。
- `child_cancel` / `child_review` / `child_retry` 的语义与前置条件。
- 协调分工默认 30 分钟超时、默认并行度 4。
- 不顺手处理 2026-12-01 代码审查里的其它问题（那是另一条线）。

## 5. 测试与验收

**定向测试**（`SubAgentLoopTest` 为主，用脚本化的 `FakeLlmClient`；`FakeLlmClient` 需要能记录 `setMaxTokensOverride` 的调用）。每条新用例先在修复前跑一次确认会失败，再在修复后确认通过。

| 用例 | 脚本 | 断言 |
| --- | --- | --- |
| 升档后成功 | 第 1 次 `length` + 只有思考；第 2 次正常工具调用 | 客户端收到 `setMaxTokensOverride(64000)`；任务成功；总请求 2 次 |
| 只思考 → 快速失败 | 连续 `length` + 只有思考 | 请求次数恰为 3（第 1 次触发升档、不计入空转；之后 2 次空转）；返回文案含 `output_limit`；最终状态 `failed_or_interrupted`；**没有**发生强制压缩 |
| 共用客户端不升档 | 同上，`ownClient=false` | 从未调用 `setMaxTokensOverride`；请求 2 次后失败 |
| 工具调用被截断 | 连续 `length` + 半截工具调用 | 第 2 次请求里带「拆成多批」的提示；请求次数按计数规则（能升档 3 次、不能升档 2 次）；以 `output_limit` 失败 |
| 正文续接不受影响 | 现有 `subAgent_finishLength_autoContinuesAndCombinesText` | 原样通过 |
| 只有思考的正常结束 | 现有 `subAgent_thinkingOnlyStop_autoContinues` | 仍自动续接一次；连续 2 次后按 `output_limit` 结束 |
| 核验不可用 ≠ 失败 | 子 Agent 给出最终正文；核验连续 3 次抛超时 | 请求 3 次；子任务状态 `returned_needs_review`；`stopDecision.reviewUnavailable=true`；返回文案含「结束核验没有完成」；主 Agent 随后 `child_review` 成功 |
| 核验给出否定结论仍是失败 | 核验返回 `continue` 直至无进展预算用尽 | 行为与修复前一致 |
| 写入被拒提示 | 构造 `mutationsPending()` 为真后调用写入工具 | 错误文案含 `child_cancel` |
| 状态新字段 | 一个运行中的协调子任务 | `child_status` 含 `runningSeconds`、`idleSeconds`、`emptyRounds`，已结束的记录没有这三个字段 |
| 运行时限（若做 3.5） | 模型响应期间越过时限 | 该响应结束后不再发起下一轮，返回含 `timeout` |

**全量回归**：在干净工作树上 `mvn test`，0 失败 0 错误；2.4.14 的基线是 3499 项、42 跳过，新增用例数要对得上。

**真实模型冒烟**（打包前，在开发机上做一次）：用 2 个子 Agent、每个 15 条左右的长记录复现同类任务，在 `minion.log` 里确认：

1. 出现 `子 agent 输出达到长度上限，已升档 max_tokens=64000 后重发`，之后要么成功、要么在 3 次请求内出现 `output_limit`；
2. 主 Agent 收到失败后能 `child_cancel` 或缩小分工重派，写入不再被无限拒绝；
3. 人为让核验超时（例如把 `stopReviewTimeoutMs` 临时调到 1 毫秒）时，子任务落在 `returned_needs_review`，`result_*.json` 仍可被复核。

## 6. 实施路线与交付

### 6.1 分支

```
git worktree add -b hotfix/2.4.15-subagent ..\minion-hotfix-2.4.15 2cbbbdd5
```

在这个工作树里改、测、提交。当前带 V2.5 的工作区不动。

### 6.2 提交划分

1. `fix(agent)`: 子 Agent 输出上限——升档、对症提示、快速失败（3.1）
2. `fix(agent)`: 结束核验不可用不判失败（3.2）
3. `fix(agent)`: 写入被拒提示与 `child_status` 进度字段（3.3）
4. `fix(prompt)`: 派发指引（3.4）
5. `fix(agent)`: 运行时限（3.5，做的话单独一个提交）
6. `chore`: 版本号 2.4.15、README 条目、更新包脚本

每个提交：定向测试 → 独立工作树全量回归 → 中文 conventional commit。是否推送由用户决定。

### 6.3 发版与移植

- 更新包：照 `tools/win7-updater/package-v2.4.14-from-v2.4.13.ps1` 的做法做 `package-v2.4.15-from-v2.4.14.ps1`；同步 `BuildInfo`、`docs/update-package-version.txt`、版本规则文档。
- 移植到 V2.5 工作区：V2.5 的 `SubAgentLoop` 已有 `roundLimit`、`executionTimeoutMillis`、`deadlineAtMillis`（3.5 在那边已经具备，只需确认默认值与配置键一致）；`ChildTaskHost.control` 已有 `child_wait(mode)` 与 `child_dismiss`；写入闸门的提示语位置变了但文案相同。3.1～3.4 逐项搬过去，测试一并带过去。
- 移植时注意：V2.5 里 `TeammateRunner.executeOneTurn` 的 `finally` 会清空 `lastLoop`（另一个已知回归），与本设计无关，不要在这次移植里顺手改。

## 附录 A：可选的另一条修复（**需用户另行确认后才做**）

> 2026-12-03 更新：这条已经做了——`ConfirmGate.pathOf()` 现在把 `ApplyPatch` 的全部目标路径（`ApplyPatchTool.targetPaths`）纳入敏感路径与 13 步裁决（2026-12-01 审查修复轮，见 `ConfirmGate.java` `evaluateTargets` 注释）。下文保留作为当时的分析记录。

已发布版本里 `ApplyPatch` 没有接入敏感路径检查：`ConfirmGate.pathOf()`（`ConfirmGate.java:358-364`）只读工具参数里的 `path`，而 `ApplyPatch` 只有 `patch` 参数，所以改 `.git`、`.minion`、`.mcp.json`、`.bashrc` 这类文件时不会像 `Edit`/`Write` 那样强制询问。改法：在 `checkV2` 与 `evaluatePolicy` 计算敏感标记时，把 `ApplyPatchTool.targetPaths(patch)`（`ApplyPatchTool.java:67`）的每个路径（词法 + 真实路径）一并纳入；补一条「完全授权模式下 `ApplyPatch` 改 `.minion/` 下文件仍会询问」的测试。这条动的是确认门，**用户点头前不做**。

## 附录 B：办公室日志里可以顺手确认的两点（不阻塞实施）

1. 第一次截断之后的重试是否仍然是「只有思考、正文为 0」——如果是，说明办公室的模型接口不响应「关闭思考」，3.1 的升档就是主要出路；如果不是（重试时是工具调用被截断），说明 3.1 的「拆成多批」提示是主要出路。两种情况本设计都覆盖。
2. extract-2 的核验请求耗时——确认是超过 30 秒被取消，而不是被网关拒绝。

## 7. 实施记录（2026-12-01）

- **基线与分支**：V2.5 当时仍未提交，所以以它的工作区快照提交 `68ab007b`（父提交 `2cbbbdd5`）为基线，在分支 `fix/subagent-output-limit`（独立工作树 `minion-subagent-fix`）上开发。V2.5 正式提交之后，把下面 4 个代码提交 cherry-pick 到它上面即可——快照与 V2.5 的树内容相同，不会冲突。
- **提交**：
  1. `00d80b2d` §3.1 子 Agent 输出上限：升档、对症续接、快速失败
  2. `3bd1984e` §3.2 结束核验超时不判失败
  3. `15d20f3f` §3.3 写入被拒的出路与 `child_status` 进度字段
  4. `8fd21c19` §3.4 派发指引
  5. 文档提交（本节、README 条目与「子 Agent 的输出上限与空转保护」一节）
- **与设计的差异**：
  - 升档不限于空转：纯正文被截断同样触发一次性升档（与主循环完全同口径）；空转的计数规则不变。
  - 核验重试之间的退避只作用于子 Agent 路径（请求次数多于 2 次时），主循环的重试次数与时序逐字不变。
  - 核验不可用时的回执保留子 Agent 的结果原文并附注意事项（原先「paused」路径的回执只有一句「需主Agent处理」，结果原文丢失）。
  - §3.5 运行时限：V2.5 已有 `executionTimeoutMillis`（默认 10 分钟）与注入点，未再新增配置键。
  - §3.6 单个子任务的 token 上限未做。
- **A/B（修复前代码 = 快照 `68ab007b`）**：只有思考的子 Agent 发 13 次请求后返回空串、`succeeded=false`；写出结果但核验超时的子 Agent 发 2 次核验请求后被判失败，回执里没有结果原文。修复后：3 次请求（可升档）或 2 次（不可升档）后以 `output_limit` 结束并带回原因；核验 3 次后登记为已返回待复核，结果原文保留。
- **测试**：`SubAgentLoopTest` +9（升档后成功、只思考快速失败、共用客户端不升档、显式大档不升档、工具调用被截断、只思考的正常结束、工具轮后计数清零、核验不可用、核验给出 waiting_user）；`StopGateTest` +3；`ChildStatusProgressTest`（新，2 项）；`CoordinatedChildHostTest` +1 断言；`ConfigTest` +1；`SystemPromptBuilderTest` +1。新增用例合计 16 项。
- **未做的验收**：§5 的真实模型冒烟（需要在开发机上用真实接口跑一次同类任务）尚未进行；办公室日志的两点（附录 B）也还没有核对。
- **后续（同日）**：子 Agent 修复经只读审查后补了三处跟进（`a943ff2d`：心跳、计数、核验不可用分支）。之后按用户要求对 V2.5 工作区整体做了一轮审查修复，记录见 [V2.5 工作区全量审查修复轮 记录](2026-12-01-V2.5工作区全量审查修复轮-record.md)；那些提交与本设计无关，但同在这个分支上，cherry-pick 时一并带过去（`c545ad2e` 之后到分支末尾）。

