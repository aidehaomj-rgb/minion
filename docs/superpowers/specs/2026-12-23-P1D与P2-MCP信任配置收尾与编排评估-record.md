# P1-D MCP 只读信任目录与九项配置收尾 + P2 声明式批次扩展与原生/code-mode 评估记录

日期：2026-12-23
分支：`zhangminjie/p1d-p2-mcp-config-native`（基线 `adaa191c69ff02821a96f936aeb5c29fd251785d`）
版本与红线：`BuildInfo.VERSION=2.4.32`、`DEVELOPER_CREDIT`、`pom.xml` 版本与依赖均未改；零新增 Maven 依赖；仅用 JDK 8 API；未 push、未合并其它分支；未触碰其它工作树与真实安装目录。

---

## 1. P1-D 部署侧 MCP 只读/并行信任目录

### 1.1 文件位置与配置

- 默认路径：外部 `config.properties` 同目录下的 `mcp-readonly-trust.json`（GUI 通常即 jar 目录）。
- 配置键 `mcp.readonly.trustFile`：可写绝对路径或相对配置目录的路径；留空走默认路径。系统属性 `-Dminion.mcp.trustFile=<path>` 供无配置对象的临时工具/测试覆盖默认路径。
- 关联开关 `mcp.trustedConcurrencyServers`（逗号分隔 server 名）：**作为 `parallelSafe` 的额外候选白名单收窄项**——非空时 server 必须在名单内才给 `isConcurrencySafe=true`，为空时不额外收窄；无论是否设置该白名单，都**必须**先命中信任目录的 `parallelSafe=true` 且连接身份/版本/schema 指纹匹配。`readOnly` 不受该白名单影响。
- **文件不存在（出厂/默认状态）→ 100% 维持 2.4.32 行为**：`McpProxyTool.isReadOnly=false`、`isConcurrencySafe=false`、`isHighRisk=confirmRequired` 不变；服务端 `readOnlyHint` / `destructiveHint` 仍只是展示提示，绝不自证能力（原有 `McpReadOnlyClassificationTest` 原样保留通过）。

### 1.2 JSON 格式与示例

```json
{
  "version": 1,
  "entries": [
    {
      "server": "intranet-kb",
      "url": "https://kb.intranet.local/mcp",
      "connectionHash": "（可选，64 位十六进制 SHA-256，见 1.3 公式）",
      "profile": "（可选，非敏感连接 profile 标签，须与 mcp.json 中该 server 的 profile 字段一致）",
      "tool": "kb_search",
      "toolVersion": "（可选；写了就强校验 tools/list 的 version，不写则不依赖版本）",
      "schemaSha256": "（必填，64 位十六进制 inputSchema 规范化 SHA-256）",
      "readOnly": true,
      "parallelSafe": true,
      "expiresAt": "（可选，ISO-8601 Instant 或 epoch 毫秒；到期即失效）"
    },
    {
      "server": "intranet-kb",
      "toolPrefix": "kb_read_",
      "schemaSha256": "（前缀条目的工具指纹，仅适用于未单独精确登记 tool 的工具）",
      "readOnly": true,
      "parallelSafe": false
    }
  ]
}
```

字段与安全规则：

| 维度 | 规则 |
|---|---|
| 连接身份 | `server` 与 `url` 至少填一个，都填则都核对。`url` 规范化（scheme/host 小写、去 80/443 默认端口、去末尾 `/`、**剔除 query 与 fragment**，避免 `?token=...` 落盘或误配）；`connectionHash` = `SHA-256(transport + "\n" + (规范化url 或 stdio command) + "\n" + (profile或空))`，**不含 `args`、`env`、`headers`**，轮换 token 不影响连接哈希也不泄露 token。条目 `profile` 非空时须等于 `McpServer.profile`（`mcp.json` 非敏感标签，可写可不写）。 |
| 凭据防呆 | 条目对象里只要出现键名含 `token` / `secret` / `password`（不分大小写）或 `authorization` / `headers` / `env`，**整条作废跳过**，不让凭据进入匹配或缓存。 |
| 工具匹配 | `tool` 精确名与 `toolPrefix` 前缀二选一（`tool` 非空即精确）。**同一身份下只要有精确 `tool` 条目命中该工具名，就只看精确条目池**：精确条目 schema 指纹漂移或版本不符时直接拒绝，**绝不降级回前缀条目放宽授予**；无前缀池内按 `toolPrefix` 长度降序（更长更具体优先），同长按文件顺序。 |
| 工具版本 | `McpToolInfo.version` 由 `AjMcpClient.listTools` 从 `tools/list` 工具条目的 `version`（或 `toolVersion`）字符串字段读取（MCP 标准本身多数服务器不提供版本）。条目写了 `toolVersion`：服务端必须给出且完全相等，服务端未给版本也拒绝；条目没写 `toolVersion`：不依赖版本。 |
| schema 指纹 | `McpSchemaFingerprint` 递归对**对象 key 字典序排序**、字符串标准 JSON 转义、**去除全部格式空白**后 UTF-8 编码算 SHA-256（hex 小写）。key 顺序或缩进空白变化指纹不变；字段增删、类型/嵌套结构/数组顺序变化指纹即变。 |
| 热加载 | `McpTrustCatalogSource` 每次查询核对 `mtime + size`，变化即同步重读；文件被删除返回空目录；**损坏 JSON / 非对象根 / 缺 entries 数组 / version 非 1 / 超过 2MiB / 超过 5000 条 → 整个快照回退空目录（绝不回退到上一份旧授权）**，并可在 `loadError()` 读到原因。单条字段非法只作废该条（计数 `skippedEntries`）。 |
| 缓存键 | 目录内裁决缓存键包含：`server`、`规范化URL`、`connectionHash`、`profile`、`toolName`、`toolVersion`、`schemaSha256`、`trustedServersRaw`；命中条目的 `expiresAt` 还限制缓存有效期，到点立即重裁。因此原地改 schema（缓存已预热）也立刻失效。 |
| 独立裁决 | `readOnly` 与 `parallelSafe` 分别来自条目两个独立布尔位：`parallelSafe=true, readOnly=false` 不给只读不进 Plan；`readOnly=true, parallelSafe=false` 可 Plan 只读但仍串行。任何异常/未命中/版本过期/schema 不符 → 两者皆 false。 |

### 1.3 与权限/Plan/审批链路的边界（登记只读绝不免审）

- `McpProxyTool.isHighRisk(args)` **完全未改**，仍返回 `confirmRequired`（默认 true；`mcp.confirm.skip` 应急语义不变）。
- `ConfirmGate.adjudicate` 与 `evaluatePolicy` 的非 Plan 模式 toolCheck 映射完全不变：`isHighRisk=true` → `PASSTHROUGH` → `PermissionEngine` 第 8/13 步给 `ASK`，由原有 ConfirmUi / 规则决定；免审只可能来自用户已有的 allow 白名单（含 `mcp:<server>` 规则）。`McpReadOnlyTrustCatalogTest` 用拒绝型 `FakeConfirmUi` 实测：readOnly=true 在非 Plan 模式 `evaluatePolicy` 返回 `ASK` 且 `check` 弹确认被拒绝返回 false。
- **Plan 模式放行只加两处极小钩子**：
  - `ConfirmGate.toolCheckFor`（`ConfirmGate.java:522-525`，两处调用点 `397` / `595`）：仅当 `effectiveMode()==PLAN && tool.isReadOnly(args)` 时 toolCheck 视为 `ALLOW`（命中 `PermissionEngine` 第 10 步 allow），非 Plan 模式行为逐字不变；legacy `permission.mode=read-only` 分支（`ConfirmGate.java:797`）同样只放行 `tool.isReadOnly(args)` 的高危声明工具。
  - `ToolExecutionGuard.readOnly(Tool, JsonObject)`（`ToolExecutionGuard.java:174-177`）：去掉原先写死的 `if (tool instanceof McpProxyTool) return false;` 特判，改为统一走 `tool.isReadOnly(args)`（MCP 工具该方法现查信任目录），使计划/审查只读回合守卫 `readOnlyTurn` 与文件读锁判定和权限引擎一致。只读非并行 MCP 工具不会进入并行波次（`isConcurrencySafe` 仍 false），也不拿写锁。

### 1.4 管理员操作与指纹 CLI

1. 先准备某 MCP 工具的 `inputSchema` JSON 文件（从服务器 `tools/list` 原样取出 `inputSchema` 存成 UTF-8 `.json`）。
2. 用自带 main 辅助打印规范化 SHA-256 与示例条目（纯本地，不连 MCP 服务器）：

```bash
java -cp "<完整依赖 fat jar 或 target/classes+依赖>" \
  com.minion.core.tools.mcp.trust.McpTrustFingerprintCli schema.json intranet-kb https://kb.intranet.local/mcp kb_search
```

输出第一行 `schemaSha256=<64hex>`，第二行可直接粘贴进 `entries` 的 JSON 示例（含规范化 url、非敏感 connectionHash）。也可在 Java 代码里直接调 `McpTrustFingerprintCli.fingerprintOfFile(Path)` / `McpSchemaFingerprint.of(JsonObject)` / `McpTrustCatalog.connectionIdentityHash(McpServer)`。
3. 把条目写进 `mcp-readonly-trust.json`，按需设置 `mcp.trustedConcurrencyServers`；目录按 mtime/size 自动热加载，无需重启。
4. **回滚**：删除或重命名 `mcp-readonly-trust.json`（或把条目中 `readOnly`/`parallelSafe` 改 false）→ 下一次查询 mtime 变化立即恢复全 false 保守行为。旧 2.4.32 包完全不读该文件，直接回滚 jar 也 100% 兼容。

---

## 2. 九项原未接线配置逐项证据与最终状态

### 2.1 基线核实（`git show adaa191c` / `git grep` 证据）

| 配置键 | 基线读取点核实（类:行号） | 基线实际效果 |
|---|---|---|
| `hooks.enabled` | `Config.java:308` 定义 `hooksEnabled()` 但全库主代码 0 调用；`FeatureFlags.java:197` 列入 UNWIRED；`HookSystem.enabled()`（`HookSystem.java:313`）只看 `disabledBySwitch()` 与项目批准/插件 hook | 写 false 关不掉任何 hook，写 true 也不代替快照批准 |
| `hooks.timeoutBehavior` | `Config.java:314` 定义 `hooksTimeoutBehavior()` 但 0 调用；`HookSystem.java:437-440` `waitFor` 超时写死 `ask=true` | 超时固定 fail-ask（headless 由调用方转 deny），设 deny 无效 |
| `tools.maxConcurrency` | `FeatureFlags.java:52` 目录默认 `legacy`（离线预设 2），`FeatureFlags.java:198` UNWIRED；全库无运行时消费者 | 并发由 `AgentLoop` 固定线程池与 `ToolSchedulingPolicy` 元数据决定，本键无效 |
| `bash.autoBackground` | `FeatureFlags.java:55` 目录默认 false，`FeatureFlags.java:198` UNWIRED；全库无运行时消费者 | 命令超时不自动转后台，须显式 `run_in_background=true` |
| `bash.sessionEnv.enabled` | `FeatureFlags.java:56` 目录默认 false（离线预设 true），`FeatureFlags.java:198` UNWIRED | export 不跨 Bash 调用保留，本键无效 |
| `mcp.trustedConcurrencyServers` | `FeatureFlags.java:59` 目录默认空串，`FeatureFlags.java:198` UNWIRED；`McpProxyTool.isConcurrencySafe`（`McpProxyTool.java:81`）恒 false | MCP 工具恒串行 |
| `skills.shellInjection` | `FeatureFlags.java:77` 目录默认 true，`FeatureFlags.java:199` UNWIRED；`Skill.java:116` `shellInjectionAllowed()` 只看来源；`SkillTool.java:228` 只看 `skill.shellInjectionAllowed()` 与 runner/`skillsExtended` | 内联 shell 由技能来源 + 三道检查决定，本键不生效 |
| `session.cleanupPeriodDays` | `FeatureFlags.java:82` 默认 0，`FeatureFlags.java:199` UNWIRED；全库无消费者（`AgentLoop.java:608` 只固定 3 天清 `ToolOutputStore`） | 会话记录不按天数清理 |
| `glob.ccSemantics` | `FeatureFlags.java:87` 默认 false，`FeatureFlags.java:199` UNWIRED；`GlobTool` 无任何读取 | 固定走 `GlobTool` 现有匹配与路径守卫 |

### 2.2 最终状态表（P1-D 交付态）

| 键 | 最终 Status 枚举 | UI 标签 / 当前版本是否可编辑 | 真实接线与生效条件 | 迁移与回滚 |
|---|---|---|---|---|
| `hooks.enabled` | `WIRED`（作用域限定） | `已接线生效`；本状态页只读展示，在 config.properties 改 | 只控制**用户自定义 `.minion/cc-hooks.json` 项目 hook**（`HookSystem.activeHooks()` 过滤、`Config.hooksProjectEnabled()` `Config.java:311`）。**显式写 `false` 才暂停项目 hook；键不存在（默认）保持 2.4.32 已批准项目 hook 行为**。插件 hook 与安全审批策略 hook **永远不受它关闭**，仍按批准与信任执行；`hooks.disableAll=true` 仍是全部 hook 唯一紧急总闸。 | 删除该键行即恢复旧行为。说明与测试中明确禁止把它写成「可关闭所有 Hook」文案。 |
| `hooks.timeoutBehavior` | `WIRED` | `已接线生效`；config 改 `ask`/`deny` | `HookSystem.bindRuntimeConfig`（`HookSystem.java:175`）绑定 `Config.hooksTimeoutBehavior()`（`Config.java:314`，只认 `ask`/`deny`，非法回落 ask）。超时杀进程树后 `ask`（默认 fail-ask 原行为）或 `deny`（`blocked=true, ask=false`，`HookSystem.java:459`）。仅作用超时；畸形 stdout/执行失败仍 fail-ask。 | 改回 `ask` 或删键恢复 2.4.32。 |
| `mcp.trustedConcurrencyServers` | `WIRED` | `已接线生效` | 接入 `McpProxyTool` 并行裁决（`McpProxyTool.java:115-131`），语义见 §1.1：仅作 `parallelSafe` 白名单收窄；未登记信任目录或 schema 指纹变化时即使 server 在名单里也恒 false。 | 清空名单只取消白名单收窄（仍受信任目录约束）；彻底恢复串行删信任文件 `parallelSafe` 或删文件。 |
| `skills.shellInjection` | `WIRED` | `已接线生效`；安全默认 false | `SkillTool.expandBody` 内联 shell 执行前新增 `skillsShellInjectionEnabled()` 闸门（`SkillTool.java:218-235`），目录默认值由 true 收紧为 **false**（`FeatureFlags.java:79`、`config.properties`、`Config.java:323` 三处一致）。开启 `true` 后仍仅非插件来源技能可展开，并继续过 `ShellRunner` 的 Shell 分析器、ConfirmGate 权限与 §10.9 信任复核。 | 设 false 即恢复禁注入（相比 2.4.32 默认更保守的安全默认变更，见安全说明）。 |
| `session.cleanupPeriodDays` | `WIRED` | `已接线生效`；默认 0 | `Config.sessionCleanupPeriodDays()`（0..3650，默认 0 关）接入工作空间会话存储初始化（`WorkspaceRegistry.java:155-157` → `SessionCleanup.cleanupAsync`）。`SessionCleanup` 只认 `<id>.json`（id 严格 `[A-Za-z0-9_-]{1,100}`），最后活动时间取**快照 mtime 与 `.events/<id>/*.json` 最新 mtime 的较大者**，只清理早于 `now - N天` 且不在保护名单中的会话的 `.json`、`.queue.json`、`.events/<id>`、`.history/<id>` 并同步 `.session-index`；不跟随符号链接/junction，不动 `.session-index` 与未知文件。 | 改回 0 停止后续清理（已删文件不可恢复，文档提示先备份）。 |
| `tools.maxConcurrency` | `EXTERNAL_WIRED_PENDING_MERGE` | `由并行开发包提供运行逻辑，合并后自动生效`（含 `当前版本不生效`）；**UI 控件 `setDisable(true)` 禁止编辑** | 本分支不写执行器逻辑。当前仍是 UNWIRED，运行逻辑由 P1-C 分支提供。 | 保留旧键值不丢；合并后按 §2.3 翻转。 |
| `bash.autoBackground` | `EXTERNAL_WIRED_PENDING_MERGE` | 同上，UI 禁用编辑 | 本分支不写 `ProcessTool` 逻辑；合并前超时不会自动转后台，用显式 `run_in_background=true`。 | 保留旧键值；用 `run_in_background=true` + `TaskOutput` 替代。 |
| `bash.sessionEnv.enabled` | `EXTERNAL_WIRED_PENDING_MERGE` | 同上，UI 禁用编辑 | 本分支不写 `ProcessTool` 逻辑；合并前 export 不跨命令保留，可用 `bash.snapshot.enabled=true` 或单条命令 `export A=1 && ...`。 | 保留旧键值；合并后按 §2.3 翻转。 |
| `glob.ccSemantics` | `DEPRECATED_IGNORED` | `已弃用忽略（当前版本不生效）`；**UI 禁用编辑** | 明确弃用延期（不做半截 CC glob 语义）：`GlobTool` 固定走现有匹配与路径守卫，本键仍留 `FeatureFlags.UNWIRED` 如实表示无运行时读取点。 | 从配置/离线预设删除或保持 false；2.4.32 同样忽略此键，回滚直接兼容。 |

状态枚举完整定义于 `FeatureWiringStatusCatalog.Status`：`WIRED`、`PARTIAL`、`EXTERNAL_WIRED_PENDING_MERGE`、`DEFERRED_UNWIRED`、`DEPRECATED_IGNORED`（其中 `PARTIAL`/`DEFERRED_UNWIRED` 为通用枚举位，本批 9 项未占用的状态也有明确文案）。UI 展示位置：

- 设置窗新增左导航「**配置状态**」页（`SettingsDialog.java:89`、`:119-140`）：逐项展示 `key = 当前值`（未生效项 `TextField.setDisable(true)` 禁止编辑；已接线项也只读 `setEditable(false)`，修改走 `config.properties`/`/config`）+ 状态标签 + 生效条件 + 迁移与回滚说明 + 整页底部回滚指引。
- `/config` 与 `Config` 工具：`FeatureFlags.render`（`FeatureFlags.java:303` 起）对九项统一附 `renderSuffix` 与 `FeatureWiringStatusCatalog.describe` 行。
- `/doctor`：保留原「未接线配置项」行（6 个仍 UNWIRED 键），新增「九项配置生效状态」行（`PluginCenter.java:759`，调 `FeatureWiringStatusCatalog.doctorLine`）。

### 2.3 合并后一键翻转 3 个外部项的位置（供集成负责人）

状态映射集中在 `src/main/java/com/minion/core/config/FeatureWiringStatusCatalog.java`：

- 第 **28** 行：`public static volatile boolean MERGED_TOOLS_MAX_CONCURRENCY = false;` → 合并 P1-C 后改为 `true` 即 `statusOf("tools.maxConcurrency")` 变为 `WIRED`（UI 同步放开）。
- 第 **29** 行：`public static volatile boolean MERGED_BASH_AUTO_BACKGROUND = false;` → 合并 P1-A 后改为 `true`。
- 第 **30** 行：`public static volatile boolean MERGED_BASH_SESSION_ENV = false;` → 合并 P1-A 后改为 `true`。

同时按代码事实表门禁惯例把这 3 个键从 `FeatureFlags.UNWIRED` 移除，并从 `ConfigFactTableTest.PRESET_NO_OP` 移除（并确认 P1-C/P1-A 的代码读取点能被 `ConfigFactScanner` 扫到）。这三行布尔值上方有注释指引；L0 测试验证了布尔值翻为 true 时 `statusOf` 与 `uiEditable` 同步变 `WIRED`/可编辑。

### 2.4 旧 `config.properties` 导入/导出与回滚

- `Config.load` 与 `Config.set` 原生保留文件中未知行和注释；新增 `com.minion.core.config.ConfigMigration`（`ConfigMigration.java`）：
  - `parse` / `mergePreservingUnknown`：合并导入时磁盘上未出现在 patch 中的旧键、弃用键、注释全部保留；
  - `importInto(configDir, text)`：合并后 `AtomicFiles.writeText` 原子写回；
  - `exportAll(configDir)`：导出完整文件（含注释与全部键），同时补齐缺失的九项键便于归档；
  - `rollbackInstructions()`：与设置页、record 文档一致的回滚步骤。
- L0 测试覆盖：九项全部以非默认旧值写入 `config.properties` 后导入 patch → 未改的八项 + 未知键 `legacy.unknown.custom` 原样保留、零异常，`exportAll`/`Config.set` 不丢键。

---

## 3. P2 声明式 BrowserBatch / ComputerBatch 扩展（主线交付）

### 3.1 现有结构事实与落点

代码核实：`ComputerBatch` 本身是 `{steps:[{tool,args}]}` 1–20 步短批次；`BrowserBatchTool` 是按 CSV/XLSX 输入表逐行跑存好的 `BrowserFlow` 的批量作业，其声明式步骤数组在 `BrowserFlow.steps`，由 `BrowserFlowRunner` 逐步调原浏览器工具。因此扩展落在共享声明式步骤语义上：

- `ComputerBatch`（`src/main/java/com/minion/core/tools/computeruse/ComputerBatch.java`）：直接扩展步骤对象。
- `BrowserFlow.steps` / `BrowserFlowRunner`（`src/main/java/com/minion/core/tools/browser/BrowserFlowRunner.java`）+ `BrowserBatchRunner`：批量作业与 `flow_run` 共用；批量断点 `BrowserBatchState.Row` 新增可空字段 `stepReceipts`（Gson 默认忽略 null，旧断点文件逐字节格式不变），CSV 结果列完全不变。`BrowserBatchTool` 的 `start` 总确认、`ConfirmGate.nonInteractive` 非交互规则、`BrowserFlowStepGate`、`BrowserBatchScope` 门禁**一步没少**，全部步骤仍经 `gated(...)` 调原工具，没有另开直连 CDP 的通道。

### 3.2 开关与旧兼容

- 开关 `tools.batch.extendedSchema.enabled`（默认 **false**，`Config.java:340`、`FeatureFlags` 目录、`config.properties` 三处一致）。
- **开关关闭（默认）且旧批次不含新字段**：执行路径、参数、`steps` 行字段（`ComputerBatch` 不新增 `actionId` 等字段；`BrowserFlowRunner` 在未绑定外部账本时也不新增字段）、断点 CSV、异常处理与 2.4.32 一致；`BrowserFlowRunner` 旧失败截图逻辑在非扩展失败下原样保留。
- **开关关闭但携带新字段（`id`/`expect`/`onError` 或 `${step.*}`）**：整批在第一步前无副作用拒绝（`noSideEffect=true`，`failureClass=BATCH_EXTENSION_DISABLED`），绝不静默忽略断言当普通参数发给工具（`BrowserFlowRunner.callArgs` 也显式剥除 `id`/`expect`/`onError` 防止漏进工具参数）。

### 3.3 新字段说明与示例

步骤级新字段：

- `id`：字符串，`[A-Za-z_][A-Za-z0-9_-]{0,39}`，批次内唯一（浏览器侧若同时有 `name`，`id` 与 `name` 都可被 `step` 根引用；ComputerBatch 用 `id`）。不带 `id` 的旧步骤仍可用旧 `name` 模板（浏览器既有 `${name.field}` 语法 100% 兼容）。
- 步骤间引用 `${step.<id>.<field>[.<子字段或数组下标>...]}`：
  - 引用前一步已产出的结构化结果（JSON 对象字段原样可取；非 JSON 输出包装为 `result`/`output`；另附 `actionId`、`status`、`sendStatus`；若执行了 `expect` 只读探针，探针 JSON 字段也并入可引用结果）。
  - **安全上限与防注入/死循环**：引用路径最长 200 字符、最多 16 段；单值最长 8000 字符；代入后整串最长 16000 字符。前向引用或自引用在**执行前预检**直接拒绝（只允许引用前面步骤，不可能成环），未声明的 id 预检拒绝；字符串只做**单次代入**，被代入文本中的 `${...}` 不会二次展开；预检通过后运行期因前序跳过导致字段缺失也在当前步执行前拒绝且无副作用。
- `expect`（对象，非空且至少一个断言条件）：
  - 断言键：`urlContains`、`urlEquals`、`textContains`、`textEquals`、`valueEquals`（字符串/数字/布尔标量，数字支持数值等价比较）、`valueMatches`（正则 ≤200 字符，匹配输入截前 4000 字符防回溯爆炸）、`enabled`（严格布尔，不接受字符串 `"true"`）、`exists`（严格布尔）。
  - 可选 `field`：指定在合并后的读回 JSON 中按点路径取字段值再比较（不填按常用字段回退：`url`/`text`/`markdown`/`tree`/`value`/`result` 等）。
  - 可选 `readbackTool` + `readbackArgs`：声明宿主在动作后**额外调用的只读探针**（如重读 `ax_snapshot`/`ui_tree` 或状态查询）。严格校验该工具已绑定/装配且 `isReadOnly(probeArgs)==true`，否则预检 `BATCH_SCHEMA_INVALID` 零执行；探针本身执行也走原有门禁与工具调用链。不指定 `readbackTool` 时以动作自身结构化回执作为读回核对输入。
- `onError`：字符串枚举 `"stop"`（默认：任一步失败或断言失败即停，后续所有步骤 `not_executed`）或 `"continue_readonly"`（失败后**后续非只读写步骤一律跳过标记 `SKIPPED_AFTER_ERROR` 并落账本 `NOT_SENT`**，只继续执行 `isReadOnly=true` 的步骤；整批最终状态仍为 `status="failed"`、`ok=false`）。非法值预检拒绝。

`ComputerBatch` 示例（`tools.batch.extendedSchema.enabled=true`）：

```json
{
  "steps": [
    { "id": "snap", "tool": "Window", "args": { "action": "ui_tree" } },
    {
      "id": "fill", "tool": "Window",
      "args": { "action": "ui_set_value", "ref": "@c3", "observationId": "$latestObservation", "value": "${step.snap.value}" },
      "expect": { "textContains": "输入已生效", "enabled": true },
      "onError": "stop"
    }
  ]
}
```

（`expect` 值是断言期望值常量，不做模板代入；`${step...}` 用于后续步骤 `args`。示例窗口回执里若含 `text` 字段即可命中 `textContains`。）

浏览器 `BrowserFlow.steps` 示例：

```json
[
  { "id": "page", "name": "snap", "tool": "BrowserAction", "action": "ax_snapshot" },
  {
    "tool": "BrowserAction", "action": "submit_order",
    "value": "${step.page.orderId}",
    "expectedVersion": "${snap.pageVersion}", "receiptSelector": "#receipt",
    "expect": { "urlContains": "/order/ok", "readbackTool": "BrowserAction", "readbackArgs": { "action": "extract_content" }, "textContains": "提交成功" }
  }
]
```

### 3.4 与 P0 ActionLedger 对齐与回执字段

- 桥接类 `com.minion.core.p2.BatchStepLedger`（只调 `ActionLedger` 公开 API：`recordIntentWithId`、`markDispatched`、`markNotSent`、`resolvePreflightRefusal`、`recordReceiptObserved`、`recordReceiptLost`、`latest`；**未改 `ActionLedger` 任何内部键/参数摘要逻辑**）。
- `actionId` 用 `ActionLedger.actionIdFor(sessionId, turnId, toolCallId)` 标准确定性 UUID 生成（每次批次执行有独立 `runId`，步骤键含步骤序号与 `id`），回执中每个步骤行都有 `actionId`（即使账本未绑定也有可追踪标识；账本绑定且启用时可在账本精确查回）。
- 账本记录范围：**非只读写步骤**（判定 `tool.isReadOnly(args)` fail-closed）在派发前记 `NOT_SENT` 意图 + `markDispatched`；返回后按 P0 规则落状态：
  - `result.ok && settled` → `OBSERVED`（动作后 `expect` 失败也保持 `OBSERVED`——**动作已发**！）；
  - `!result.ok && noSideEffect` → `NOT_SENT`（`resolvePreflightRefusal`）；
  - `!result.ok && !noSideEffect`、异常、静置/状态未确认 → `UNKNOWN`（`recordReceiptLost`），**绝不自动重发非幂等动作**；
  - 因前一步失败/断言失败而未发出的后续写步骤（含 `onError` 跳过的写步、预检/引用代入失败的当前写步） → 在账本补记意图并 `markNotSent`，与回执 `not_sent` 一致。
- 每步回执字段（扩展或绑定账本时写入）：
  - `actionId`：36 位 UUID；
  - `actionStatus`：P0 `ActionStatus` wire（`not_sent` / `observed` / `unknown` / `verified`），账本启用时直接读账本 `latest` 值保证一致；
  - `sendStatus`：任务要求的直观三态——`sent`（已发）/ `not_sent`（未发）/ `unknown`（未知）；
  - `readback`：读回摘要（截断 300 字符内）；
  - `failureClass`：失败分类（成功无此字段），主要取值：
    - `ASSERTION_FAILED`（读回断言不满足）
    - `STALE_OBSERVATION`（读回/错误含 stale/过期/失效或快照版本漂移特征，或只读探针报 stale）
    - `BATCH_EXTENSION_DISABLED` / `BATCH_SCHEMA_INVALID`（预检未启用或字段严格校验失败，整批零副作用）
    - `REFERENCE_NOT_FOUND` / `REFERENCE_INVALID` / `REFERENCE_TOO_LARGE` / `REFERENCE_FORWARD_OR_CYCLE`（引用分类）
    - `PRECHECK_REFUSED` / `ACTION_FAILED` / `EXECUTION_EXCEPTION` / `UNCERTAIN` / `SKIPPED_AFTER_ERROR` / `NOT_SENT_AFTER_ABORT` / `BATCH_BINDING_REJECTED`
  - `BrowserBatchRunner` 行为补充：行 `Outcome` 一旦出现非空 `failureClass`（如 `ASSERTION_FAILED`）则 `noAutoRetry=true`，即使配置了 `retries>0` 也**不自动重跑该行**（`BrowserBatchRunner.java` 重试条件增加 `outcome.noAutoRetry`），且步骤回执落 `row.stepReceipts` 持久化到断点 JSON。扩展失败路径不再额外触发一张未计账的浏览器截图调用；旧路径截图行为不变。
- 生产账本绑定：`AgentLoop` 构造尾部 2 行（`AgentLoop.java:700-701`）调 `BatchStepSupport.bindRegistry(registry.all(), ledgerEnabled ? actionLedger() : null, session.id, config)`，把共享账本和实时 `config.batchExtendedSchemaEnabled()` 注入本会话注册表里的 `ComputerBatch`、`BrowserBatchTool`、`BrowserActionTool`（`BrowserFlowRunner` 从 `BrowserActionTool` 继承默认绑定，`BrowserBatchRunner` 由 `BrowserBatchTool` 透传），无跨会话静态账本串台。测试也可通过实例 setter 独立注入而不碰静态状态。

---

## 4. P2-E 原生 C++ helper 与通用 code mode 评估

### 4.1 原生 C++ helper 必要性评估（失败谱系归因）

代码事实依据：

- 现有 UIA 路径为 PowerShell 常驻桥（`UiaBridge` + `UiaDaemon`）：`UiaBridge.java:28` 默认单次超时 `30000ms`；`UiaBridge.java:164` 调桥前已做 `IsHungAppWindow` 假死预检并返回 `window not responding`；`UiaBridge.java:227` 一次性模式超时文案「已终止」；`UiaDaemon.java:12` 注释「单请求占用…超时即销毁，空闲两分钟自动回收」、`UiaDaemon.java:91` 超时返回「动作结果未知，不自动重发」。`UiaDaemon` 脚本单行协议超时、`UiaBridge` 脚本大小上限与 PS 2.0 约束属于**桥封装层**。
- `ActionSettler.java:31-38` 后台静置健康检查要求 `isWindow && !isHung && !isIconic`；`WindowTool` 后台静默严格限定 UIA Pattern 白名单（Invoke/Value/Scroll/Toggle/Select/Expand/Collapse），`CLAUDE.md` 规约 21 明确后台失败绝不回退 `clickControl` 或物理点击。
- `Win32Gui.ActivateStatus` 已有 `HUNG` / `INVALID_WINDOW` / `FOREGROUND_LOCKED` 等结构化失败分类（CLAUDE 规约 20）；`WindowTool` 对 `HUNG`/`INVALID_WINDOW` 返回 `errorWithoutSideEffects` 且不签发 `inputTargetId`。

离线归因分类器：`com.minion.core.p2.nativecua.CuaFailureClassifier`（输入完整性 RID、session id、安全桌面/RDP/最小化/假死/遮挡/自绘/DPI/前台锁/桥超时等事实，输出 `code`、`boundaryType`、`osHardBoundary`、`cppProcessAloneSolves` 与代码依据）。**OS 硬边界永远先于桥超时判定**，防止把跨权限/锁屏误诊为桥慢。

| 失败场景 | 归因分类（`boundaryType`） | 典型 code | 换普通 C++ 进程单独能否解决 | 正确解法 |
|---|---|---|---|---|
| 跨完整性级别（Medium→High/System）UIPI | `OS_SESSION_PERMISSION_BOUNDARY` | `OS_UIPI_CROSS_INTEGRITY` | **不能**：UIPI 按进程 token 完整性级拦截消息/输入注入，C++ 同 IL 一样被拦 | 首批只做同 IL；跨级须宿主提权或同等级受控服务代理并重新审批，或人工接管 |
| 锁屏 / UAC 安全桌面 | `OS_SESSION_PERMISSION_BOUNDARY` | `OS_SECURE_DESKTOP_LOCKSCREEN` | **不能**：属于 Winlogon 安全桌面 | 返回明确状态码，人工解锁/处理；不要试图后台代输密码 |
| Session 0 服务窗口 | `OS_SESSION_PERMISSION_BOUNDARY` | `OS_SESSION0_ISOLATION` | **不能**：Session 0 窗口站隔离 | 专门的会话内服务/代理架构（非普通 C++ helper 改名），或判不支持 |
| RDP 断开/无交互桌面 | `OS_SESSION_PERMISSION_BOUNDARY` | `OS_RDP_SESSION_DISCONNECTED` | **不能**：会话没有活动输入桌面 | 会话保活/重连策略或人工接管，明确报断连分类 |
| 窗口最小化 | `WINDOW_OR_CONTROL_CONDITION` | `WINDOW_MINIMIZED_BACKGROUND_LIMIT` | **不能**（自动还原改窗口状态与焦点）：当前策略明确拒绝最小化后台写 | 遵循现有白名单拒绝并报 `WINDOW_MINIMIZED` 类原因；由用户恢复窗口 |
| 目标进程假死 | `WINDOW_OR_CONTROL_CONDITION` | `TARGET_PROCESS_HUNG` | **不能**：目标不响应 UIA provider | 已有 `UiaBridge.java:164` 预检与结构化报错；等待恢复或人工处理 |
| 自绘控件无 UIA provider/Pattern | `WINDOW_OR_CONTROL_CONDITION` | `CONTROL_NO_UIA_PATTERN` | **基本不能**：C++ 调的是同一个 UIA provider 树，缺 Pattern 仍缺 | 维持白名单拒绝不盲目回退坐标；仅在审批与独立夹具验证后评估特定控件的 Win32 消息通道 |
| 遮挡下误用坐标点击 | `BRIDGE_CAPABILITY_GAP`（路径选择问题） | `OCCLUSION_COORDINATE_FALLBACK` | 若 C++ 仍走坐标点击照样被挡；走 UIA 后台通道即可避免 | **优先用现有 UIA Pattern 后台通道**（无需 C++） |
| DPI 逻辑/物理像素比例不一致 | `BRIDGE_CAPABILITY_GAP` | `DPI_COORDINATE_SCALE_MISMATCH` | **不需要换 C++**：JNA 设置 DPI 感知/坐标换算即可 | 桥配置层统一 DPI 感知声明与矩形换算，并用独立程序回读校准 |
| 前台锁 `FOREGROUND_LOCKED` | `WINDOW_OR_CONTROL_CONDITION` | `OS_FOREGROUND_LOCK` | **不能**：Windows 前台锁对 C++ 同样生效 | 已有结构化 ActivateStatus，明确报错不冒充激活成功 |
| 桥脚本字段/Pattern 未封装、PS 序列化往返慢/桥超时 | `BRIDGE_CAPABILITY_GAP` | `BRIDGE_FIELD_OR_SCRIPT_GAP` / `BRIDGE_ROUNDTRIP_TIMEOUT` | 部分能（省 PowerShell 进程/pipe 开销），但目标应用慢响应 C++ 也救不了；字段缺失先补脚本即可 | 先增量补 `UiaBridge` 字段/Pattern 与常驻桥复用（现有路线）；确证桥开销为主再考虑原生桥 |

**决策树与立项门槛指标**：

```text
失败发生 → 属跨 IL / 锁屏安全桌面 / Session 0 / RDP 断连？
  ├─ 是 → OS 硬边界：走权限/服务/会话架构或人工接管（C++ 用户态 helper 不立项）
  └─ 否 → 最小化/假死/无 UIA provider/前台锁？
            ├─ 是 → 窗口与控件条件：保持明确失败分类与策略拒绝（C++ 不立项，按项优化 UIA 能力或人工路径）
            └─ 否 → DPI 映射/遮挡下坐标误用/桥字段缺失？
                      ├─ 是 → 先改现有 JNA/UIA 桥配置、坐标换算与 Pattern 封装
                      └─ 否 → 同权限支持范围 Win7 实测仍失败，才看 C++ helper 门槛
```

C++ helper 原型**立项门槛（全部同时满足，且在 Win7 SP1 x64 实机 L3 同权限夹具上测得）**：

1. 排除 OS 硬边界、最小化、假死、无 UIA provider 之后，现有 `JNA/UIA` 桥在**支持范围内**失败率仍 **>5%**（即支持范围成功率 <95%，对应主方案验收门槛），或普通 UIA 简单动作 **p95 >1.5s**；
2. 失败主因可证明是 **PowerShell 常驻桥启动/管道/脚本序列化往返**（同一动作同机对照：桥纯往返开销占动作总耗时 >40%，且 P95 桥开销显著高于原生 UIA 调用），而非目标应用响应慢；
3. helper 必须独立进程、默认关闭、协议契约版本化（已实现 `NativeCuaHelperContract` v1 + 白名单 4 动作 + `timeoutMs` 上限 30s + 动作发送状态 wire 对齐 P0 `ActionStatus`）、Win7 导入表/运行库静态依赖核验通过、不破坏 Win7 离线包默认路径。

**当前结论：暂不立项独立 C++ helper（不编译、不分发 C++ DLL），维持现有 JNA/UIA 桥 + 明确失败分类。**
本次交付纯 Java 接口/契约与默认关闭网关：`NativeCuaHelperContract`（版本 1、白名单操作校验、动作状态 wire）、`NativeCuaHelperGateway`（系统属性 `minion.p2.nativeHelper.enabled` 默认 false；无 Peer 时即使误开也只返回 `DISABLED/not_sent`，**绝不启动任何进程**），未接入 `Main`/`Boot` 启动路径（测试断言源码不含引用），Win7 离线包零影响。

原生协议契约进程内序列化微基准（Java/Gson 对象→JSON→对象往返，非 C++ IPC、非 Win7 实测，仅证明协议序列化本身不是瓶颈）：

- 本轮 L0 实测（`NativeHelperProtocolBench.run(800)`，先 200 次预热；每轮执行 **2 次 JSON 编码 + 1 次 JSON 解码** 的请求对象往返，纯进程内 JVM/Gson）：
  - 平均耗时 **22.47 µs/轮**（精确值 `22.468125` µs），P95 **46.7 µs**，平均报文 **191 字节**。
  - 结果落盘：`target/p2-native-helper-bench.json`（JSON 键 `iterations/avgMicros/p95Micros/avgJsonBytes`）。
  - 解读：即使按一轮 2 编码 + 1 解码算，P95 也不到 0.05ms；对照主方案「普通 UIA 简单动作 p95 ≤1.5s（1,500,000 µs）」预算，协议 JSON 序列化本身占比约 **0.003%**，根本不是瓶颈。C++ helper 若带来收益只能来自消除 PowerShell 子进程/常驻桥脚本调度开销，而这个收益有多大必须在 Win7 SP1 实机同夹具计时才能知道（未实测项，不拍脑袋编数字）。

### 4.2 通用 code mode（JS/Python 脚本回调工具） vs 声明式批次

未引入 Node/Electron/Jython/Nashorn 任意脚本执行器。用纯 Java 写的确定性脚本回调模型（`ScriptSim`）模拟典型 code mode 脚本行为：脚本内工具调用经回调 RPC 边界（每次回调一次跨边界序列化往返）、工具返回 `ok=false` 时 Promise reject 抛 `ScriptRuntimeError`、脚本内部控制流/字符串处理是宿主看不见步骤回执的「不透明语句」，并建模两种常见写法：场景 4 脚本 catch 过期异常后自行重观察并重发非幂等点击；场景 5 脚本为省回调在脚本内直连 HTTP POST 提交（不经工具回调桥与 P0 账本），超时后脚本内盲重发一次。声明式一侧跑的是**真实生产 `ComputerBatch` 扩展路径 + 真实 `ActionLedger`（写盘 JSONL）**，通过 `WhitelistDslInterpreter` 调用。

- 纯 Java 受限步骤 DSL 接口 `com.minion.core.p2.code.StepDslInterpreter` + `WhitelistDslInterpreter`：**本质是白名单工具编排（`Mouse/Keyboard/Window/Screen` 白名单 + 1..20 步 + 引用/onError/expect 严格校验），直接委托 `ComputerBatch` 同一执行链**，不是任意代码解释器；独立开关 `minion.p2.codeModeDsl.enabled`（默认 false，关闭时 `execute` 直接 `errorWithoutSideEffects` 拒绝执行）。
- 基准类 `com.minion.core.p2.bench.CodeModeBenchmark`：5 类合成场景 × 每场景 12 次重复（共 60 次/方案），token 全部用 `TokenCounter.estimate`（CJK 0.7、非 CJK 0.25、向上取整）。测试 `P2EvaluationBenchmarkAndNativeContractTest` 连续跑两遍断言**指标 JSON 完全一致**，并把表与 JSON 写到 `target/p2-code-mode-benchmark.json`。

口径公式（全部在基准源码注释中写明，可离线复算）：

- LLM 轮次：首轮工具调用 + 最终模型回答 = 2 轮；模型需要再发一次只读核对/诊断调用再拿最终回答 = 4 轮。
  - 声明式：场景 3 断言失败回执已含每步 `sendStatus`/`actionId`/未发步骤与 `expectFailure` 详情，模型可直接向用户汇总（2 轮）；场景 4（过期观察需重观察）与场景 5（UNKNOWN 禁止盲重发、须只读核对票据）需补一轮只读核对调用（4 轮）。
  - code mode：场景 3 脚本断言异常只抛字符串错误（无逐步发送状态表），模型需补发一次只读诊断脚本（4 轮）；场景 4/5 脚本在脚本内 `catch` 自行重观察或重发（LLM 轮次仍为 2 轮，但付出了非幂等自动重放与账本盲区代价）。
- 累计 schema token = 单次请求 tools schema JSON 的 `TokenCounter.estimate` × LLM 轮次（OpenAI 兼容端点每次模型请求都重发 `tools` 数组）。
- 结果回传 token = 所有送回模型的工具/脚本结果字符串的 `TokenCounter.estimate` 之和（声明式回传逐步结构化回执；code mode 回传脚本自己精简后的摘要或错误字符串）。
- 账本覆盖率：声明式按回执中所有非只读步骤（含被跳过的写步）逐条 `ledger.latest(sessionId, actionId)` 实查存在且账本状态 wire 与回执 `actionStatus` 完全一致的比例；code mode 按脚本实际发起的非幂等写动作（含脚本内直连 HTTP）中有多少在对应回调账本 session 中有 P0 记录的比例。

实测结果（离线 L0 实跑输出）：

声明式 schema 为实际发布的 `ComputerBatch.schema()`（`steps.items` 采用紧凑对象、字段细节渐进披露，符合 M1 schema 瘦身口径），`TokenCounter.estimate` 实测 **128 token/请求**；code mode 模型载荷为 1 个 `run_code` 工具 + 4 个宿主工具回调委派工具（`Window`/`Keyboard`/`Mouse`/`Screen`）的真实 JSON schema，实测 **495 token/请求**。两侧输入步骤面对的是**同一个世界状态模型**（由测试替身工具按场景与当前观察 ID 决定返回，两侧步骤 args 均不带任何注入标志；声明式 `${step...}` 代入结果另有 `bindingErrors==0` 硬校验）。下表为 L0 实跑原样输出（每格 12 次重复的均值或比率）：

| 场景 | 次数 | 声明LLM轮 | 脚本LLM轮 | 声明schemaTok/请求 | 脚本schemaTok/请求 | 声明累计schemaTok | 脚本累计schemaTok | 声明回传Tok | 脚本回传Tok | 声明可审计步 | 脚本回调可审计步 | 声明账本覆盖 | 脚本账本覆盖 | 声明actionId覆盖 | 脚本回调RPC次数 | 脚本非幂等自动重放次数 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| `form_fill`（表单填写） | 12 | 2 | 2 | 128 | 495 | 256 | 990 | 256 | 9 | 3 | 3 | 100% | 100% | 100% | 3 | 0 |
| `cross_region_collect`（跨区域采集汇总+引用绑定） | 12 | 2 | 2 | 128 | 495 | 256 | 990 | 219 | 6 | 3 | 3 | 100% | 100% | 100% | 3 | 0 |
| `assertion_fail_stop`（写后断言失败停止写） | 12 | 2 | 4 | 128 | 495 | 256 | 1980 | 296 | 43 | 3 | 3 | 100% | 100% | 100% | 3 | 0 |
| `stale_observation_guard`（过期观察防护） | 12 | 4 | 2 | 128 | 495 | 512 | 990 | 250 | 9 | 3 | 4 | 100% | 100% | 100% | 4 | 1 |
| `unknown_commit_no_replay`（非幂等回执丢失防重放） | 12 | 4 | 2 | 128 | 495 | 512 | 990 | 242 | 13 | 3 | 0 | 100% | 0% | 100% | 0 | 1 |

补充指标（JSON 中原样有记录）：声明式内部跨 RPC 回调次数在 5 个场景全为 **0**（步骤为进程内 Java 调用）；脚本内部无宿主回执的不透明语句数平均分别为 **6 / 8 / 10 / 12 / 9 条**；声明式可直连宿主 API 类别 **0**（只有白名单工具），脚本通用运行时可直连宿主 API 类别 **3**（子进程、文件系统、直接网络）；脚本任意代码执行能力 = **true**，声明式 = **false**。L0 测试连续独立跑两遍（不同临时账本目录）断言 `toJson()` 逐字节完全一致，并全部通过上述断言。

核心解读与明确立项建议：

1. **声明式批次扩展：按 P2 高优先已交付主线，继续作为默认编排路线。**
   - 硬指标达标：声明式非幂等账本覆盖率 **100%**、回执 actionId 覆盖率 **100%**、非幂等自动重放 **0 次**，且 `sent`（已发但断言失败）与 `not_sent`（未发）与账本状态严格一致——场景 3 的脚本「回调可审计步」只有 2 步而声明式回执完整记录 3 步（含 1 个明确未发的写步）。
   - 安全与协议开销：声明式 schema 128 token/请求（约为脚本的 26%）；在断言失败场景 3，声明式无需补诊断往返（LLM 2 轮 vs 脚本 4 轮），累计下发 schema token 256 vs 1980（脚本约为 7.7 倍）；声明式没有内部工具回调 RPC（0 次跨边界往返）。
2. **通用 code mode（任意 JS/Python 脚本解释环境）：建议「不立项」进 Win7 运行时与离线部署包。**
   - 如实承认数据里脚本占优的部分：在脚本内自行 `catch` 重观察/重试的场景 4、5，脚本能用 2 轮 LLM（声明式保守策略需 4 轮）和极小的回传 token（6–13 token vs 声明式 242–250 token）完成任务。声明式用更多 LLM 核对轮次和更大的结构化回执换来「写动作不盲目重发、UNKNOWN 先只读核对」。
   - 但脚本那 2 轮优势在这两个场景里是靠**脚本内部自动重发非幂等写动作**换来的（场景 4 每次运行自行重发 1 次点击；场景 5 每次运行盲重发 1 次直连 HTTP POST），且场景 5 脚本直连 HTTP 完全绕过工具回调桥：**账本覆盖率跌到 0%、宿主可审计业务步骤为 0、非幂等重放 1 次/次**，模型只收到 `{"ok":false,"status":"submit_unknown","httpPosts":2}`。
   - 沙箱面与部署成本：任意脚本代码能力意味着必须额外建设并长期维护进程级沙箱、回调会话鉴权（防脚本伪造回调）、内存/CPU/超时隔离，同时面对子进程/文件/网络三类无中介 API；而声明式白名单根本不暴露这些 API。方案亦要求不引入 Node/Electron 进 Win7 包——通用 code mode 的运行时与沙箱成本不成比例。
3. **受限步骤 DSL 占位：只作为声明式批次的同构白名单接口，不另立通用解释器项目。**
   - 已交付 `StepDslInterpreter` / `WhitelistDslInterpreter`（纯 Java 校验 + 直接复用 `ComputerBatch` 白名单与账本链），独立开关 `minion.p2.codeModeDsl.enabled` 默认 false。如后续内网模型对「脚本式控制流语法糖」有明确偏好，只在这个白名单接口内演进，不引入任意代码解释环境；当前不单独追加投入。

### 4.3 原型与特性开关总表

| 开关 | 默认 | 作用 |
|---|---|---|
| `mcp-readonly-trust.json`（或 `mcp.readonly.trustFile`） | 文件不存在 | 不存在即全 false 保守（2.4.32 行为） |
| `mcp.trustedConcurrencyServers` | `""` | `parallelSafe` 白名单收窄（非空时仅名单内 server 可给并发，仍需信任目录证明） |
| `tools.batch.extendedSchema.enabled` | `false` | P2 批次 `id`/`expect`/`onError`/`${step.*}` 严格校验与执行；false 时带新字段整批无副作用拒绝 |
| `-Dminion.p2.nativeHelper.enabled` | `false` | 原生 C++ helper Java 契约网关开关；未注入 Peer 时开了也只回 `DISABLED`，不启进程 |
| `-Dminion.p2.codeModeDsl.enabled` | `false` | `WhitelistDslInterpreter.execute` 独立开关；关闭时 `noSideEffect=true` 拒绝执行 |

## 5. 测试与验收记录（离线确定性 JUnit4）

### 5.1 新增测试类与用例

| 新增测试类 | 用例数 | 覆盖要点 |
|---|---|---|
| `McpReadOnlyTrustCatalogTest` | 9 | canonical SHA-256 空白/key 顺序稳定与结构漂移变化；缺文件/未登记全 false 且 hint 不自证；readOnly 与 parallelSafe 独立；Plan 只读放行与非 Plan 仍 ASK 弹审批；缓存预热后原地改 schema 立即撤销；工具版本强校验与版本省略兼容；连接身份/profile/connectionHash 与 URL query token 剔除；含 token/headers 字段条目作废；精确遮蔽前缀、前缀匹配与 expiresAt 过期；mtime 热加载移除与损坏回退空目录；CLI 指纹生成；`mcp.trustedConcurrencyServers` 白名单与信任目录联动（白名单含 server 但指纹漂移仍不授予并发） |
| `NineFeatureFlagsWiringTest` | 5 | 九项状态枚举/UI 文案/`uiEditable` 与合并布尔翻转；旧 `config.properties` 导入/导出/`Config.set` 保留全部九项与未知键及回滚说明；`hooks.enabled=false` 只停项目 hook、已批准插件安全策略 hook 仍阻断不被绕过、`hooks.disableAll` 总闸有效；`hooks.timeoutBehavior` 真实超时进程在 ask/deny 下行为不同；`skills.shellInjection` 默认 false 拒绝、显式 true 放行但仍禁插件来源；`session.cleanupPeriodDays` 只删过期未保护会话，保护活跃（按 `.events` 新活动判定）与索引/未知文件 |
| `ComputerBatchDeclarativeExtensionTest` | 7 | 旧 JSON 零改动行为不变；扩展关时带新字段零执行拒绝；嵌套引用/跨步引用正确代入；前向/自引用/幽灵 id/运行期缺字段分类与无副作用；超深/超长路径/未闭合/超长值拒绝；expect 成功继续与失败停止写且回执 `actionId`/`sendStatus`/账本一致（`sent` vs `not_sent`）；stale 探针分类与非只读 readbackTool 拒绝；`onError=continue_readonly` 只继续只读且总状态 failed；UNKNOWN 发送状态 |
| `BrowserDeclarativeBatchExtensionTest` | 5 | 旧流程 `${name.field}` 不变且扩展字段默认禁用零执行（`BrowserFlow.problems` 兼容新字段）；`${step.id}` 与 `id/name` 引用、只读探针 `expect` 与 `outputs` 引用、P0 账本写步核对；断言失败停止写、`notExecuted`/`steps` 回执含 actionId 与状态、失败路径不额外截图；预检各类引用/schema/重复 id/非只读探针错误零调用；`BrowserBatchRunner` 在 `retries=2` 时断言失败仍只跑 1 次且 `stepReceipts` 持久化可重载 |
| `P2EvaluationBenchmarkAndNativeContractTest` | 5 | code mode 基准两遍完全一致、声明式账本与 actionId 100%、不自动重放、脚本重放与直连绕过指标达标；`WhitelistDslInterpreter` 默认关闭拒绝与非白名单拒绝；CUA 失败谱系分类（OS 硬边界优先与 `cppProcessAloneSolves` 标志）；原生 helper 默认关闭不调用 Peer、参数契约校验、协议往返与微基准、生产启动类无引用检查 |

新增合计 **5 个类、31 个 `@Test` 方法**（其中基准用例内部执行了 5 场景 × 12 重复 × 两套方案 = 120 次场景运行，并重复两遍做一致性校验）。

### 5.2 门禁执行结果

- **L0（离线门禁脚本）**：39 个测试类（上表 5 个新增类 + MCP/Hook/Skill/权限/ComputerBatch/BrowserFlow/BrowserBatch 相关 34 个既有类），`Tests run: 355, Failures: 0, Errors: 0, Skipped: 0`，Maven 退出码 **0**，门禁结论 **PASS**。回执：`target/test-gate-receipts/20261223-004306-838-L0/receipt.json`（提交后洁净树上 L0/L1 回执见下方补充记录）。
- **基线固有失败说明（不算本次新增失败，未改弱断言）**：扩大跑时曾把 `HookSystemTrustTest` 一并跑入，其中 `HookSystemTrustTest#midSessionScriptChangeSkipsOnlyChangedHook` 在本机失败于基线第一次 `a-marker.txt` 5s 等待。核对任务指定的基线证据 `C:/Users/zhangminjie/rea-analysis-mainstream/p0-coord/l2-baseline-comparison.json`：该方法同时出现在 `l2FailedMethods` 与 `baselineIsolatedFailedMethods`（基线隔离单跑即失败的 13 个固有方法之一）。本任务**未修改** `HookSystemTrustTest.java` 或该断言，也未通过改弱测试掩盖；定向 L0 全绿集只含非固有失败的相关类。
- **L1（离线门禁脚本，固定 8 类自动并入 + 本批新增/相关 18 个测试类，去重后共 26 类）**：在洁净本地提交 `d2a81a5882bc48d63b6fd1324eedfbe0ae59a37f` 上执行，`Tests run: 352, Failures: 0, Errors: 0, Skipped: 0`，Maven 退出码 **0**，门禁结论 **PASS**。固定 8 类明细：`PermissionEngineTest` 30、`RestrictedPolicyTest` 8、`CrashDiagnosticsTest` 18、`AgentLoopTest` 95、`ParentResumeDispatchTest` 5、`BrowserMirrorTest` 23、`AgentActionRecoveryV27Test` 7、`AgentHttpActionRecoveryV27Test` 1（全绿）。回执：`target/test-gate-receipts/20261223-005400-143-L1/receipt.json`（Maven 用时 245.5s，门禁总耗时含等锁 697s）。

## 6. 公共/跨边界文件改动点（供集成合并精确定位）

本分支仅本地 commit，未 push；`ActionLedger` 内部键逻辑、`ContextManager`、`ProcessTool` 内部流、`ChildTaskCoordinator`、`ChildTaskIsolation`、`ProjectMemoryStore`、`DatabaseTool`/`ExcelTool`/`OfficeArtifactVerifier` 均未改。跨边界公共文件改动如下（行号以本分支 HEAD 为准）：

1. **`AgentLoop.java`（共 3 行新增，未碰并发调度与上下文组装逻辑）**
   - `:620` 一行：`this.ccHookSystem.bindRuntimeConfig(...)`（绑定 Hook 运行时配置 lambda）。
   - `:700-701` 两行（一条语句）：`com.minion.core.p2.BatchStepSupport.bindRegistry(registry.all(), p0Recovery.ledgerEnabled() ? actionLedger() : null, session.id, config)`（给本会话注册表内批次工具绑定共享 P0 账本与扩展开关读取）。
2. **`ConfirmGate.java`**：两处 toolCheck 计算改为 `toolCheckFor(tool, args)`（`:397` 与 `:595`）；新增 `toolCheckFor` 方法（`:522-525`，仅 Plan 模式且 `tool.isReadOnly` 时返回 `ALLOW`）；`checkLegacy` 的 read-only 分支（`:797`）对 `tool.isReadOnly(args)` 放行。
3. **`ToolExecutionGuard.java`**：`readOnly(Tool, JsonObject)` 删除 `McpProxyTool` 硬编码 false 特判 1 行（现 `:175`），统一走 `tool.isReadOnly(args)`。静态 `readOnly(String, JsonObject)`（变更证据口径）未动。
4. **`ToolAssembler.java`**：新增私有 `mcpProxyTool` 帮助方法（`:300-302`，传信任文件路径、`McpServer` 与 `mcp.trustedConcurrencyServers` lambda），`registerMcpTools` 三处构造改调它（参数个数/重名逻辑/确认开关不变）。
5. **`HeadlessPlugins.java`**：`syncMcpTools` 增加末参 `Config config`（调用点 `:191`、`:205` 与监听器内同步传入 `loop.confirmGate().config()`），`new McpProxyTool` 改传配置信任文件路径、server 与并发白名单 lambda（`:242-245`）。
6. **`SkillTool.java`**：`expandBody` 在 `injections.isEmpty()` 之后、`skillShellRunner` 取用处之前插入 `skillsShellInjectionEnabled()` 检查（`:234-236`）与私有辅助方法（`:218-223`）；对应既有测试 `SkillToolAuditFixTest.setup` 显式设 `skills.shellInjection=true`（只改测试夹具配置以继续覆盖原有 shell 链路，未改其断言）。
7. **`FeatureFlags.java`**：`skills.shellInjection` 目录默认由 `"true"` 改为 `"false"`（`:79`）；目录新增 `mcp.readonly.trustFile`、`tools.batch.extendedSchema.enabled`（`:60-61` 附近）；`UNWIRED` 移除 5 个已接线键（现剩 6 个，`glob.ccSemantics` 与 3 外部项如实保留）；`render` 接 `FeatureWiringStatusCatalog.renderSuffix/describe`。
8. **`Config.java`**：`hooksEnabled` javadoc 更新并新增 `hooksProjectEnabled`（`:311`）；`hooksTimeoutBehavior` 注释更新；新增 `skillsShellInjection`、`sessionCleanupPeriodDays`、`mcpReadonlyTrustFilePath`、`mcpTrustedConcurrencyServers`、`batchExtendedSchemaEnabled`（`:323-340`）。无新增包依赖。
9. **配置模板与测试扫描器**：`src/resource/config.properties` 末尾新增 4 个键的默认值与注释；`src/resource/replica-offline.properties` 只更新 `bash.sessionEnv`/`bash.autoBackground` 与 `hooks.*` 注释（预设值未改）。`ConfigFactScanner.REGISTRIES` 增加 `FeatureWiringStatusCatalog.java`（它是状态登记表）；`ConfigFactTableTest.PRESET_NO_OP` 移除 3 个已接线项（保留的 6 项为 `tools.maxConcurrency`、`bash.autoBackground`、`bash.sessionEnv.enabled`、`glob.ccSemantics` 与 2 项 P0-A 预留）；`UnwiredFlagCatalogWiringTest` 与 `FeatureFlagsTest.unwiredSwitchesAreMarkedInTheView` 同步更新为接线后的真实预期，安全断言保留。
10. **MCP 元数据与展示**：`McpServer` 增加非敏感 `profile` 字段并在 `launchSnapshot` 复制；`McpToolInfo` 增加 `version`；`AjMcpClient.listTools` 读取工具条目 `version`/`toolVersion` 字符串。`SettingsDialog` 只新增「配置状态」导航项与只读 `configStatusPane`（未改 BasicPane 布局与保存逻辑）；`PluginCenter` 仅加一行 doctor `check`；`WorkspaceRegistry` 仅在工作空间 `SessionStore` 初始化后加 `SessionCleanup.cleanupAsync` 与私有 `loadedSessionIds` 方法。

## 7. 提交与洁净树最终验收记录

本地提交链（均未 push，分支 `zhangminjie/p1d-p2-mcp-config-native`）：

1. `84cc516b` `feat(p1d): MCP 只读信任目录与九项配置接线收尾、状态页可见与导入回滚兼容`
2. `bc4f6318` `feat(p2): 声明式 ComputerBatch/BrowserFlow 引用绑定、expect 读回断言与 P0 账本回执扩展`
3. `88339d3c` `feat(p2e): 原生 C++ helper 契约/失败谱系分类与通用 code mode 离线评估基准原型`
4. `d2a81a5882bc48d63b6fd1324eedfbe0ae59a37f` `docs: P1-D 与 P2 配置收尾、声明式批次与原生/code-mode 评估实施记录`（**L1 即在此洁净提交上跑出 PASS，exit 0，352/352 通过**）
5. 其后一个纯文档收尾提交：把本节 L0/L1 精确数字写回报告；Java 代码与第 4 个提交完全相同，因此第 4 个提交上的 L1 回执对本分支代码内容同样有效。

- L0 结果汇总：**退出码 0 / PASS**，39 个类，**355** 个用例（新增 5 类 31 个方法 + 34 个相关既有类），0 失败 0 错误 0 跳过。L0 运行时工作区内容与第 1–4 个提交合计后的 Java/资源内容完全一致（仅报告后补 L1 数字）。L0 回执：`target/test-gate-receipts/20261223-004306-838-L0/receipt.json`。
- L1 结果汇总：**退出码 0 / PASS**，26 个类（固定 8 + 新增 5 + 相关 13），**352** 个用例，0 失败 0 错误 0 跳过，候选提交 `d2a81a5882bc48d63b6fd1324eedfbe0ae59a37f`，工作区干净（`receipt.json` 记录 `worktreeDirtyFiles` 为空）。回执：`target/test-gate-receipts/20261223-005400-143-L1/receipt.json`。
- 未做项（如实声明）：未跑全量 L2（任务禁止 worker 自行全量 L2）；未做 Win7 SP1 / Chrome 109 实机 L3、未做跨完整性 UIPI / 锁屏 / Session 0 / RDP 真机实验、未连两个内网模型做真实 code mode 横评、未编译或分发任何 C++ 二进制。



### 4.3 未实测项与 L3 边界

- **Win7 SP1 x64 实机 L3 未测**：跨完整性窗口（记事本 High IL vs 标准账户）、锁屏/UAC 安全桌面、Session 0 服务窗口、RDP 断开与重连、DPI 多显示器缩放、自绘无 UIA 控件的真实失败率与 p95 时延全部属于 L3 实机项，本记录只用代码常量与离线分类夹具归因，**不把离线基准冒充 Win7 实机验收**。
- 浏览器内网闭环（Chrome 109 独立 profile 的 OA 表单、跨 tab 采集、下载稳定与接管）未在本批起真实 Chrome 验证：新增测试全部用 fake/stub 工具与 `BrowserFlowRunner`/`ComputerBatch` 替身，符合「不弹真浏览器、不抢桌面焦点」要求；真实浏览器 L3 验收仍需在 Win7/Chrome 109 环境执行。
- code mode 的 LLM 轮次与脚本内行为属于**确定性策略模型推导**，不是真实内网模型实测（两个内网模型档各 3 次复测未做）；真实内网模型数据出来之前，通用 code mode 结论保持「不立项通用解释环境」。
- P1-C / P1-A 三个外部配置项运行逻辑未在本分支合并验证；`FeatureWiringStatusCatalog` 已留单行翻转位。

### 集成后实测核对更正（2026-12-23 P1/P2 三分支集成合并，覆盖上文 §2.2/§2.3 的待合并预期）

上文 §2.2、§2.3 与「4.3 未实测项」中关于「3 项由并行开发包提供运行逻辑，合并后自动生效」「翻转 MERGED_* 布尔位即生效」的表述是 P1-D 单分支开发阶段的预期，**不是三分支合并后的真实运行事实**。三分支（P1-A+B、P1-C、P1-D+P2）实际合并进 `zhangminjie/p1p2-integration` 后逐项核对代码消费点并实测，结论更正如下（历史章节保留不删，以本更正为准）：

1. **`tools.maxConcurrency`：已接线（有条件生效，`WIRED`）**。P1-C 的 `AgentLoop.dispatchToolBatch` 在 `orderedConcurrencyEnabled=true` 分支调用 `ReadWriteToolScheduler.maxConcurrencyFromFlags(new FeatureFlags(config), fallback, threads)`，经 `FeatureFlags.value("tools.maxConcurrency")` 实际读取该键；出厂默认 `tools.orderedConcurrency.enabled=false` 时走旧 `ToolBatchScheduler` 路径，此时该值不改变并发行为。已从 `FeatureFlags.UNWIRED` 移出（UNWIRED 由 6 项减为 5 项），`FeatureWiringStatusCatalog` 固定返回 `WIRED`（`shortScope` 明确标注受 `tools.orderedConcurrency.enabled` 门控），移除 `MERGED_TOOLS_MAX_CONCURRENCY` 易变翻转字段。
2. **`bash.autoBackground` 与 `bash.sessionEnv.enabled`：未接线延期（`DEFERRED_UNWIRED`），本次合并未生效**。合并后用 `git grep` 核查 `src/main/java` 全库，二者除 `FeatureFlags` 目录登记与状态目录文案外无任何生产读取点（`SessionContextConfig` 注释亦明确刻意不读二者），P1-A 的 `ProcessSessionManager`/`ProcessTool` 只消费 `bash.session.cursor.enabled` 等会话参数，**并未接入超时自动转后台或跨命令环境保留**。因此绝不能标为 `WIRED`，也不再保留「合并后自动生效」文案：`FeatureWiringStatusCatalog` 固定返回已有的 `Status.DEFERRED_UNWIRED`（「未接线延期（当前版本不生效）」），`uiEditable=false` 禁止编辑，文案明确写「当前版本未接线，不生效（本次开发未接入 ProcessTool/后台调度）」，二者继续保留在 `FeatureFlags.UNWIRED` 与 `UnwiredFlagCatalog` 中；`ConfigMigration` 导入导出与 `Config.set` 原样保留旧值不报错。
3. **`MERGED_*` 三个静态可变翻转开关已删除**：`statusOf` 直接按代码事实返回固定枚举，不再存在运行期把未接线项翻成 WIRED 的后门。集成后九项分布为：5 项 `WIRED`（`hooks.enabled`、`hooks.timeoutBehavior`、`mcp.trustedConcurrencyServers`、`skills.shellInjection`、`session.cleanupPeriodDays`）+ 1 项有条件 `WIRED`（`tools.maxConcurrency`）+ 2 项 `DEFERRED_UNWIRED`（`bash.autoBackground`、`bash.sessionEnv.enabled`）+ 1 项 `DEPRECATED_IGNORED`（`glob.ccSemantics`）。
