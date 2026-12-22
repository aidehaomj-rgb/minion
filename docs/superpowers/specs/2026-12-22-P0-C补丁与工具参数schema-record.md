# P0·C 包：补丁容错、工具参数/schema 与 UNWIRED 可见性 — 设计与实施记录

- 日期：2026-12-22
- 分支：`zhangminjie/p0-c-patch-toolschema`
- 基线：`0c753e92b1643b9909315f27a94c1eaedf297122`（2.4.32），cherry-pick E0 `1681ed8ee0ee521029905050018d816950bec7c4`（本地提交 `389312cc`，无冲突）
- 范围：只做 C 包（`ApplyPatchTool` / `EditTool` / 参数预处理 / `DiscoverTools`+`ToolSchemaRouter`+`TurnRecoveryHandler` 可见性 / 9 项 `UNWIRED` 展示与默认值注释修正），不含 A/B 业务逻辑。
- 兼容与依赖：JDK 8 + Win7 SP1，零新增第三方依赖，测试全部使用临时目录与 loopback `MockWebServer`，不连真实模型/公网。

## 0. 共享文件最小挂载与解冲突设计

| 共享文件 | 改动量 | 内容 |
|---|---|---|
| `AgentLoop.java` | 1 行 | 注册 `DiscoverToolsTool(registry, schemaRouter, this)` |
| `TurnRecoveryHandler.java` | 4 行换 1 行 | `streamChat` 取 schemas 处改为 `ToolSchemaVisibilitySupport.selectToolsForRequest(agentLoop)` |
| `ToolExecutor.java` | 3 处挂载（共 +8/-2 行） | 主调用 `parseObject` 后、`invalidInput` 前预处理；PreToolUse `updatedInput` 重校验前预处理；嵌套 `admitNested` 校验前预处理并写回 `argsInOut[0]` |
| `Config.java` | 仅 2 行 javadoc | 修正 `instructionsEnabled` / `toolSearchEnabled` 注释（不改代码值） |
| `RuntimeFeatureSettings.java` | 未改 | 不涉及会话字段变更，`RuntimeSurfaceParityTest` 原样通过 |
| `FeatureFlags.java` | +2 行 | `render` 对 UNWIRED 键在原有 `[未接线：设了不生效]` 行下追加 `UnwiredFlagCatalog.describeForAdmin` 行 |
| `PluginCenter.java` | +1 行 | `doctorText()` 新增 `check(out, "未接线配置项", ...)` 调 `UnwiredFlagCatalog.doctorSummary` |

核心业务逻辑全部在新建独立文件：
- `core/tools/PatchMatchEngine.java`（纯匹配/拼装引擎，不直接写文件）
- `core/tools/EditFuzzySupport.java`（Edit 精确 0 命中后的纯回退逻辑）
- `core/tools/ToolArgumentPreprocess.java`（标量宽松转换纯函数）
- `core/agent/ToolSchemaVisibilitySupport.java`（渐进选集与缓存影响统计）
- `core/config/UnwiredFlagCatalog.java`（9 项 UNWIRED 元数据与展示文案）

`ToolAssembler` 与 `HeadlessRunner` 只在构造 `EditTool`/`ApplyPatchTool` 后各加一行 `setConfig(config)` 注入配置。

---

## 一、C1：`ApplyPatchTool` 四级容错、唯一性保真与编码/换行保真

### 1.1 四级逐级匹配规则与默认开关

`PatchMatchEngine.apply(content, hunks, options, relativeFile)` 是纯函数：输入已去 BOM 的文本与 `Hunk` 列表，输出新文本或 `PatchError`，不写文件。

| 级别 | 名称 | 判定规则 | 默认开关 | 默认值 |
|---|---|---|---|---|
| L0 | `L0_EXACT` | 按物理行内容精确相等（行终止符 `\r\n`/`\n` 先剥离，避免末尾 `\r` 残留失配） | 恒开 | 开 |
| L1 | `L1_TRAILING_WS` | 每行仅去行尾空白（`Character.isWhitespace` 后缀），保留行首缩进 | `applyPatch.fuzzyWhitespace.enabled` | `true` |
| L2 | `L2_TRIM` | 每行 `trim()` 后比较，允许缩进/首尾空白差异 | `applyPatch.fuzzyWhitespace.enabled`（同 L1 门控） | `true` |
| L3 | `L3_UNICODE` | 先做 L2 `trim()`，再做**严格字符一对一**标点映射（长度不变、不合并行） | `applyPatch.unicodePunctuation.enabled` | **`false`**（保持出厂默认关闭） |

L3 映射字符集（均 1 字符 → 1 字符）：弯单引号 `‘ ’ ‚ ‛ ′ ＇`→`'`；弯双引号 `“ ” „ ‟ ″ ＂`→`"`；连字符/破折号 `‐ ‑ ‒ – — ― −`→`-`；`，`→`,`、`。`/`．`→`.`、`：`→`:`、`；`→`;`、`（`→`(`、`）`→`)`、`【`→`[`、`】`→`]`、`｛`→`{`、`｝`→`}`、`！`→`!`、`？`→`?`。`…` 等多字符展开不纳入（守一对一约束）。

**逐级与降级硬规则**：
1. 严格按 L0 → L1（若开）→ L2（若开）→ L3（若开）顺序试；某级候选数 ≥1 即停止降级。
2. **任一级别候选数 ≥2 → 立即返回 `AMBIGUOUS_MATCH`**，`candidateCount` 记实际候选数，绝不取第一个，也不降级到更模糊级别“消解”本已歧义的匹配（例如 L0 找到 2 处时 L1 只会更多，直接拒写；L0 找不到但 L1/L2 找到 2 处同样拒写）。歧义时不给单一 `exactContextSnippet`。
3. 候选窗口必须与 hunk 的 `context`+`-` 行整体按序一致；同一文件内后续 hunk 只允许在 `start >= 前一 hunk 匹配结束行索引`（`searchFrom = prevEnd`）之后定位，**不重叠抢位置**，无法按序定位判 `CONTEXT_NOT_FOUND`。
4. `*** End of File` 锚点：要求候选窗口末尾恰好等于物理行数（`start + oldCount == lines.size()`），不满足时报 `CONTEXT_NOT_FOUND` 并在 `message` 中说明“标了 *** End of File，但它的上下文不在文件末尾”。`\ No newline at end of file` 标记下一行的输出尾换行状态为无换行。
5. 既有契约保持：`fuzzyMatchKeepsTheFilesOwnContextLines`、`exactHunkIsNotRejectedByDifferentIndentMatch`、EOF 锚点报错文案、`Move to` 拒绝文案均原样通过（`ApplyPatchToolTest` 9/9）。

### 1.2 编码 / CRLF / BOM / 尾行换行保真规则

编码判定顺序（`ApplyPatchTool.applyLocked`）：
1. 仅 Update 解码文本；Delete 可直接删除二进制文件（不解码）。`Add File` 用 UTF-8（无 BOM）、LF 且末尾带 `\n`（同原工具行为）。
2. 含 UTF-16 BOM（`FF FE`/`FE FF`）或前 8192 字节含 NUL（`\0`）→ `ENCODING_UNSUPPORTED`（拒绝把二进制/UTF-16 当文本重写），文件字节不变。
3. 检测 `EF BB BF`：有则先剥离 3 字节 BOM，对剩余体调用 `TextFiles.decode`（**UTF-8 严格解码优先 → 失败降级 GBK 严格解码**），记录 `bom=true`；写回时在编码字节前原样补回 BOM。
4. 无 BOM → 同走 UTF-8 严格 → GBK 严格；纯 ASCII 在 UTF-8 与 GBK 下编码字节完全一致，不受影响。GBK 中文写回仍用 GBK。
5. **新增字符编码安全**：写回用 `CharsetEncoder`（`CodingErrorAction.REPORT`）严格编码 `nextText`，若补丁引入了原 GBK 编码表示不了的字符（如 emoji），返回 `ENCODING_UNSUPPORTED` 并整份拒写，绝不静默替换为 `?`。
6. 写回仍走 `AtomicFiles.writeBytes` 原子写；跨文件保持原有 `PathLocks` 排序锁 + 写盘异常倒序 `rollback` 语义。

**物理行无损模型（`PhysLine(content, terminator)`）**：
- 切分后 `line.content + line.terminator` 拼起来与原文本逐字符恒等；未触及行直接复用原 `PhysLine`（`content` 与 `terminator` 均不动）。
- 拼装替换区间时：`' '` context 行**取文件该位置原 `PhysLine`（连原始缩进、行尾空白、原换行符一起保留）**，`'-'` 行跳过，`'+'` 行用补丁 body 与主换行符 `nl`（`crlf > lf` 则 `\r\n`，否则 `\n`）构造。
- 尾部换行规则：
  - 非末行若因原 EOF 无换行而 terminator 为空 → 补 `nl`（因为它后面又有内容行，必须分隔）；
  - 若原文件无尾换行且补丁覆盖原最后一行 → 输出末行仍无尾换行（例如 `"a\nb"` 上下文 `b` 后加 `+c` → `"a\nb\nc"`，与原测试一致）；
  - 若原文件有尾换行 → 末行保持 `nl`（除非该行标了 `\ No newline`）；
  - 标了 `\ No newline` 的行强制 `terminator = ""`。

非目标保持验证口径：语料测试不用引擎拼期望，而是由测试按「原始分段 + 目标替换行」独立构造 `expectedSuccessBytes`，对每个成功正例断言**整文件字节 `assertArrayEquals` 相等**。

### 1.3 路径边界、错误类别与跨文件原子性

- 沿用 `PathsGuard.resolve` + `PathsGuard.errorIfOutside`（含 `toRealPath` 最深已存在祖先校验，防符号链接写穿），`confirm` 为空或未批准越界写时返回 `PATH_OUTSIDE_WORKSPACE`；工作区外真实对照文件 SHA-256 与目录文件清单前后比对。
- 错误类别（`errorCategory`）：
  - `INVALID_PATCH`：补丁格式错误、缺 `*** End Patch`、非法行前缀、`Add File` 缺 `+`、路径重复、目录目标等；
  - `PATH_OUTSIDE_WORKSPACE`：`../` 越界、绝对路径越界、符号链接越界、非法路径；
  - `FILE_NOT_FOUND`：Update/Delete 目标不存在；`TARGET_ALREADY_EXISTS`：Add 目标已存在；
  - `AMBIGUOUS_MATCH`：某级候选 ≥2；
  - `CONTEXT_NOT_FOUND`：各级均 0 候选；
  - `ENCODING_UNSUPPORTED`：UTF-16/Binary 或 UTF-8/GBK 均不可解、或新增字符原编码不可表示；
  - `CONCURRENT_MODIFICATION`：写前原始字节复核不一致、外部并发改动、锁占用超时/中断或写盘失败（并说明回滚结果）。
- **跨文件原子承诺**：所有文件读取与 `PatchMatchEngine` 预演在**任何文件落盘前**完成；任一文件路径非法、编码失败或 hunk 失败 → 直接返回失败，0 个文件被创建/修改/删除（含负例 `N_atom_*` 验证）。
- **并发修改双保险**：
  1. 写前（含 `checkpoints` 与 `readGate` 二次校验之后、任何文件写入之前）对全部非 Add 目标重新 `Files.readAllBytes` 与读取时 `p.original` 逐字节比较，对 Add 目标检查仍不存在；不一致则整份放弃并报 `CONCURRENT_MODIFICATION`。
  2. 提供包级测试钩子 `volatile Runnable beforeWriteHook`（默认 null），单测与语料并发负例用它**真实改写磁盘文件**，验证工具既不覆盖外部并发内容，也不落下同 patch 中其它文件的改动。未开 `ccSemantics` 时若文件在补丁生成后、执行前已被改且 hunk 上下文完全对不上，走 `CONTEXT_NOT_FOUND` 并附 `expectedLine` 与 `nearbyCandidates`/`correctionHint` 指引重新 Read；开 `ccSemantics` 时沿用 `TextEditSupport.readGate` 哈希校验。

### 1.4 结构化失败回执 JSON 与一次纠错协议

失败 `ToolResult.errorWithoutSideEffects` 文本在原有中文说明后附一行机器可读前缀块（方便模型与人同时阅读，测试按 `lastIndexOf("PATCH_ERROR_JSON: ")` 解析）：

```
PATCH_ERROR_JSON: {"ok":false,"errorCategory":"...","file":"rel.txt","hunkIndex":1,"hunkHeader":"@@ -1,4 +1,4 @@","expectedLine":1,"candidateCount":0,"nearbyCandidates":[{"line":2,"similarity":0.97,"preview":"..."}],"matchedLevel":"L2_TRIM","correctionHint":"...","exactContextSnippet":"...","message":"..."}
```

字段口径：
- `ok`: 恒 `false`；`errorCategory`: 上述类别之一；`file`: 补丁中的相对/目标路径；`hunkIndex`: 1-based hunk 序号（文件级错误为 `-1`）；`hunkHeader`: `@@` 原文（无显式头为空串）；`expectedLine`: 从 `@@ -N` 解析的预计起始行号，取不到为 JSON `null`。
- `candidateCount`: 歧义时的候选总数；`nearbyCandidates`: 最多 3 个 `{line(1-based), similarity(0..1), preview(脱敏后单行 ≤80 字符)}`。
- `matchedLevel`: 本次匹配停止/最后尝试到的级别名（如歧义发生的级别，或未找到时的最后尝试级别）；`correctionHint`: 中文明确纠正指令（含 Read 行范围提示或扩大前后 2–3 行唯一上下文指令）。
- `exactContextSnippet`：仅当未找到时最高相似窗口分数 ≥ `0.75`（`EXACT_SNIPPET_SIMILARITY_THRESHOLD`）且 ≤2000 字符时附带，内容为文件该窗口**精确原始行文本**以 `\n` 连接（保留原缩进与标点）；歧义或低相似时不给单一片段。相近候选阈值 `NEARBY_SIMILARITY_THRESHOLD = 0.45`，逐行 Levenshtein 归一相似度平均后按分数降序、行号升序取 top-3。
- 预览经 `SecretRedactor.redact` 脱敏并去换行、截断 80 字符。

**一次纠错协议**（两条真实路径）：
1. 工具侧公共静态方法 `PatchMatchEngine.suggestCorrection(receiptJson, currentFileLines)`：优先用 `exactContextSnippet` 拆行；否则按 `nearbyCandidates[0].line`（无则 `expectedLine`）从当前文件行取窗口行，返回精确上下文行列表（纯函数，不写文件）。
2. 测试侧独立确定性纠错器 `ApplyPatchCorpus120Test.deterministicCorrector`：只读工具失败回执中的 JSON 字段与重新从磁盘读到的当前文件行（不读 `CaseSpec` 预设的正确答案），按原失败 hunk 的 `' '/'-'/'+'` 结构，把 `' '`/`'-'` 位置替换为回执给出的真实文件行、保留原 `'+'` 行，拼出新 hunk 后再调用一次真实 `ApplyPatchTool.execute` 完成落盘。

### 1.5 120 例分层语料结果（`ApplyPatchCorpus120Test`）

独立精确期望字节比对 + Wilson 95% CI（`z=1.959963984540054`，公式 `center=(p+z²/2n)/(1+z²/n)`、`half=(z/(1+z²/n))·sqrt(p(1-p)/n+z²/(4n²))`）。

**总量与硬红线**：
- 总数 **120** = 正例 **104** + 必须拒写负例 **16**。
- **首轮确定性命中率 = 100 / 104 = 96.15%**（门槛 ≥95%；Wilson 95% CI `[0.9053, 0.9849]`）。
- **一次结构化纠错后命中率 = 104 / 104 = 100.00%**（门槛 ≥98%；Wilson 95% CI `[0.9644, 1.0000]`）。其中 `J` 层 4 个样本首轮故意写错 1 行上下文（首轮 0/4，回执均含 `exactContextSnippet`），独立纠错器一次修正 **4/4 成功**；另有 `PatchMatchEngineTest.structuredErrorReceiptFieldsAndOneShotCorrectionClosedLoop` 专项单测闭环。
- **歧义写 = 0；工作区外误写 = 0；非目标内容破坏 = 0；跨文件原子破坏 = 0；负例正确拒写 = 16/16（100%）**；120 例按预期结果判定一致率 **120/120（100%）**。
- **L3 显式开启子集**：`I` 层 8 例首轮 8/8（100%，Wilson 95% CI `[0.6756, 1.0000]`）；另一个测试方法把 L3 打开后重跑非 J 的 92 个正例子集，92/92 成功且整文件字节精确相等、0 歧义写（出厂默认 `applyPatch.unicodePunctuation.enabled=false` 不变）。
- **编码×换行组合（正例 n / 首轮命中 / 纠错后命中）**：UTF8无BOM×LF 12/12/12；UTF8无BOM×CRLF 12/12/12；UTF8带BOM×LF 10/10/10；UTF8带BOM×CRLF 12/12/12；GBK×LF 10/10/10；GBK×CRLF 12/12/12。

**主分层（互斥，合计 120）表**（正例列=成功命中，负例列=拒写正确）：

| 分层 | n | 首轮符合 | 纠错后/最终符合 | 首轮 Wilson 95% CI | 最终 Wilson 95% CI |
|---|---:|---:|---:|---|---|
| L_A_UTF8无BOM_LF | 12 | 12 | 12 | [0.7575, 1.0000] | [0.7575, 1.0000] |
| L_B_UTF8无BOM_CRLF | 12 | 12 | 12 | [0.7575, 1.0000] | [0.7575, 1.0000] |
| L_C_UTF8带BOM_LF | 10 | 10 | 10 | [0.7225, 1.0000] | [0.7225, 1.0000] |
| L_D_UTF8带BOM_CRLF | 12 | 12 | 12 | [0.7575, 1.0000] | [0.7575, 1.0000] |
| L_E_GBK_LF | 10 | 10 | 10 | [0.7225, 1.0000] | [0.7225, 1.0000] |
| L_F_GBK_CRLF | 12 | 12 | 12 | [0.7575, 1.0000] | [0.7575, 1.0000] |
| G_重复上下文唯一目标 | 12 | 12 | 12 | [0.7575, 1.0000] | [0.7575, 1.0000] |
| H_尾行无换行专项 | 12 | 12 | 12 | [0.7575, 1.0000] | [0.7575, 1.0000] |
| I_L3Unicode标点显式开启 | 8 | 8 | 8 | [0.6756, 1.0000] | [0.6756, 1.0000] |
| J_一次结构化纠错样本 | 4 | 0 | 4 | [0.0000, 0.4899] | [0.5101, 1.0000] |
| N_真歧义拒写（含 L0/L1/L2 歧义与 BOM/GBK/CRLF） | 6 | 6 | 6 | [0.6097, 1.0000] | [0.6097, 1.0000] |
| N_工作区外路径拒写（`../`、绝对路径、越界 Add/Delete） | 4 | 4 | 4 | [0.5101, 1.0000] | [0.5101, 1.0000] |
| N_跨文件原子拒写（第二文件歧义/找不到/Add 已存在/Delete 不存在） | 4 | 4 | 4 | [0.5101, 1.0000] | [0.5101, 1.0000] |
| N_并发修改拒写（单文件与同 patch 其它文件被外部并发改写） | 2 | 2 | 2 | [0.3424, 1.0000] | [0.3424, 1.0000] |

**正例交叉标签（非互斥）**：尾行无换行 n=40（首轮 38，纠错后 40，最终 Wilson 95% CI `[0.9124, 1.0000]`）；重复上下文 n=12（12/12/12）；L0 精确 n=30、L1 n=22、L2 n=28（均首轮=纠错后=n）；LF n=50（首轮 48→50）、CRLF n=54（首轮 52→54）；UTF8无BOM n=36（35→36）、UTF8带BOM n=34（33→34）、GBK n=34（32→34）。

**模型驱动首过率（单列，绝不混入确定性基线）**：
- 已用 loopback `MockWebServer` 脚本化模型输出经真实 `DeepSeekClient` → `AgentLoop` → `ToolExecutor` → `ApplyPatchTool` 链路回放验证（`ApplyPatchModelChainTest` 2 项）：① 带行尾空白的补丁经 L1 一次应用成功；② 弯引号补丁在默认 L3 关闭时首轮失败，下一次 HTTP 请求的 `tool` 消息里含 `PATCH_ERROR_JSON`（`CONTEXT_NOT_FOUND`），脚本化模型随后发修正后的精确补丁一次成功。
- **真实内网模型首过率：未实测（未接内网真实模型端点）**。

---

## 二、C2：工具参数鲁棒层与 `EditTool` 容错

### 2.1 `ToolArgumentPreprocess` 规则与挂载顺序

挂载点：`ToolExecutor.runOneToolInScope` 在 `ToolArguments.parseObject` 成功后、`invalidInput`（`validateInput`）之前执行 `ToolArgumentPreprocess.apply(tool, args, cfg)`；`confirmGate.check` / `isHighRisk` / `permissionGate` / `executionGuard.execute` 拿到的都是同一个预处理后的新 `JsonObject` 副本（不原地改入参）。PreToolUse Hook 返回 `updatedInput` 时、流程嵌套 `admitNested` 校验前也走同一预处理。

转换规则（仅当值是 `JsonPrimitive` 且 `isString()`）：
- 按 `schema().properties.<key>.type` 字符串字面判定；schema 无 `properties` 或未列该 key → 不动。
- `type == "boolean"`：trim 后忽略大小写，`true`/`1`/`yes`/`on` → 布尔 `true`；`false`/`0`/`no`/`off` → 布尔 `false`；其它（如 `"maybe"`）保留原字符串交原校验。
- `type == "integer"`：trim 后匹配 `^[+-]?\d+$` 且 `Long.parseLong` 不溢出 → `new JsonPrimitive(long)`；`"3.5"` 与溢出串不转。
- `type == "number"`：trim 后匹配十进制有限浮点正则（含科学计数法）且 `Double.parseDouble` 非 `NaN`/`Infinity` → 数字 `JsonPrimitive`。
- `enum` 存在且全部为非空字符串元素（或空 enum）→ **跳过转换**（防破坏 `"true"` 这类合法字符串枚举）；`enum` 含非字符串时按 type 规则处理。
- 数组、对象、`JsonNull`、布尔/数字基本类型一律不动。
- 开关 `tools.toolArgs.coerceScalars.enabled` 默认 `true`（false 时不转换，返回浅规范副本）。

测试证据（`ToolArgumentPreprocessTest` 3 项）：
- 顺序验证工具 `FlagTool` 的 `validateInput` 强制要求 `flag` 为 boolean 基本类型：传 `"flag":"true"`、`"count":"7"` 经 `loop.executeSdkTool`（真实 `ToolExecutor` 全链）→ `validateInput` 通过、`isHighRisk` 也看到 boolean、执行成功 1 次；开关关为 `false` 时 `validateInput` 直接拒绝（报 `参数无效`）且不执行 `execute`。
- `BrowserAction` schema 中 `submit` 声明为 `boolean`，传 `{"action":"type","submit":["true"]}`：预处理后仍是 `JsonArray`；`validateInput`、`isHighRisk`（返回 true fail-closed）、`execute` 三层直接测均拒写/按高危，完整 `ToolExecutor` 链路也返回失败且不触达浏览器。字符串 `"submit":"true"` 转成布尔 true 后 `validateInput` 通过、`isHighRisk` 对 `type(submit=true)` 判 true 高危，证明转换发生在风险判定之前。未破坏规约 20 fail-closed。

### 2.2 `EditTool` 行号剥离与弯直引号回退

流程（`EditTool.execute`）：先按原有 `normalizeNewlines` 后精确匹配 `matchOld`；`count >= 1` 时完全走原逻辑（行为零变化，含 `count > 1 && !replaceAll` 的原多处报错）。只有 `count == 0` 且 `edit.fallbackNormalize.enabled=true`（默认 `true`）时调用 `EditFuzzySupport.fallback`：

依次尝试以下阶段，**某阶段有命中即停，后续阶段不再执行**：
1. **行号前缀剥离（精确）**：`ReadTool` 实际行号格式为 `(i+1) + ": "`（即 `12: body`，无填充空格）；正则 `^(\s*\d{1,7}: )(.*)$` 只对行首匹配。安全规则：**仅当 `oldString` 的所有非空行全部匹配该前缀，且 `newString` 为空或其所有非空行也全部匹配该前缀时**，才对 `oldString` 与 `newString` 同时剥离；否则本阶段跳过（`newString` 为空时支持删除行）。这避免把用户想写入的真实 `"12: xxx"` 文本剥掉。
2. **弯直引号归一（原 `oldString`）**：`‘`/`’`→`'`、`“`→`"`（严格 1:1 长度不变，因此归一化字符串上的区间索引与文件原文完全对应）。在归一后的文件副本中找非重叠命中区间，写回时只替换这些区间，其余部分（含弯引号原字符、编码、CRLF）保持原样。
3. **行号剥离 + 弯直引号归一**：同时满足 1 的剥离安全规则时使用 `stripLineNumbers(old)` 与归一匹配，替换写入 `stripLineNumbers(new)`。

重验唯一性：非 `replaceAll` 时命中区间必须 == 1；若 ≥2 立即返回失败（文案含「拒绝写入，文件未修改」）且文件字节不变；`replaceAll=true` 时按非重叠区间（步长 = 匹配长度）全部替换，命中数清晰无重叠。所有回退写入仍走原 `writeUpdated` 路径（检查点、二次哈希校验、`updateReadState`、`d.charset` 原编码写回、CRLF 恢复）；路径越界、`PathsGuard`、`readState` 读前校验代码未改。未找到时返回原「未找到待替换内容」与 `nearestMatchHint`（既有提示测试全绿），另附简短疑似行号诊断（不干扰原断言）。

测试证据：`EditFuzzySupportTest` 5 项 + 既有 `EditToolsTest` 28/28 + `MultiEditToolTest` 2/2 全绿（覆盖 CRLF、GBK 中文、两位行号、`newString` 无行号不剥、混合行不剥、`newString` 空删除、唯一性重验与 `replaceAll=true`、开关 false 回退纯精确、文件含真实 `1: ` 文本时精确优先）。

---

## 三、C3：渐进 schema 可见性（兼容优先 + 能力档 + 文本回退 + 缓存指标）

### 3.1 选集优先级与渐进模式构成

`TurnRecoveryHandler.streamChat` 只调用 `ToolSchemaVisibilitySupport.selectToolsForRequest(agentLoop)`：

1. `tools.progressive.enabled=false`（默认）→ **兼容优先**：
   - `agentLoop.schemaRouterEnabled=false`（基线默认）：返回 `agentLoop.registry.schemas()` 原列表（全量、顺序与对象不变，保护前缀缓存）；
   - `agentLoop.schemaRouterEnabled=true`：调用原有 `agentLoop.schemaRouter.select(full, objective + "\n" + latestRequirement())`，与基线逐字节一致（`AgentHttpCachePrefixTest` 4/4 与 `ToolSchemaVisibilityHttpTest` 均验证）。
2. `tools.progressive.enabled=true` 且模型能力档命中 → 渐进模式（优先于 `schemaRouterEnabled` 关键词模式，协调统一在 support 类内）：
   - **稳定核心工具**（小写集合，全部经 `ToolAssembler`/`Tool` 类真实 `name()` 核对）：`read`、`write`、`edit`、`multiedit`、`applypatch`、`bash`、`glob`、`grep`、`todowrite`、`todoread`、`discovertools`、`toolsearch`（注册表中没有的自然不注入）；
   - **非重型常规工具**：`!ToolSchemaRouter.isHeavyToolName(name)`（直接复用 `ToolSchemaRouter` 的 OFFICE/DATABASE/BROWSER/COMPUTER_USE/artwork/chart/codeindex 重型集合，不重抄易漂移清单）；
   - **已显式选择/remember 的工具**：`schemaRouter.requestedNames()`（`ToolSchemaRouter` 新增的只读快照方法，保留 `LinkedHashSet` 插入顺序；`DiscoverTools` 的 `names`/`query` 命中、已执行工具都会经 `remember` 进入）。
   - **顺序与前缀缓存友好**：先按 `registry.schemas()` 原顺序输出「核心 + 非重型」，再把 `requestedNames()` 中尚未包含的已选工具按选择先后**追加在 `tools` 数组尾部**。未新增选择时相邻两轮 `tools` 逐字节相同；新增工具时已有前缀元素位置与内容完全不动，仅尾部增长。
   - `ToolRegistry` **绝不删工具**，`visible`/插件 gate 仍由 `registry.schemas()` 决定（只从已启用 schema 中选）；已注册但未下发 schema 的工具仍可被模型按名调用，经 `ToolExecutor` 正常执行（HTTP 测试中用 `loop.executeSdkTool("BrowserBatch", ...)` 实测返回成功，且注册表工具总数前后不变）。权限与 `ToolExecutionGuard` 完全不变。

### 3.2 模型能力档判定（`tools.progressive.modelTiers`）

默认 `ALL`，逗号/中文逗号/分号/空白分隔多个 token，逐个匹配（大小写不敏感）：
- `ALL`：命中所有模型档（总开关一开即生效）；
- `TOOLS`：查 `agentLoop.currentToolProfile()`（`ModelCapabilityProfile`）在 `Capability.TOOLS` 上的 `state(c, now) == State.SUPPORTED`（需探测证据在有效期内）；
- 其它 token：若 `session.modelOverride`（非空）或 `session.modelName` 的小写串包含该 token，或 `ModelCapabilityProfile.fingerprint` 与该 token 相等（忽略大小写）→ 命中。

注意 `Config.get(key, def)` 对空值（`""`）按「视同没给」处理回落默认值 `ALL`，所以 `modelTiers=` 留空会回落 `ALL` 而不是关闭；**不想启用渐进应写 `tools.progressive.enabled=false`**。配置注释已写明这一点。

### 3.3 `tool_reference` 文本 announcement 回退与诚实文案

- 代码库无原生 `tool_reference` 消息块类型（OpenAI 兼容 `chat/completions` 协议）；按配置能力位 `tools.progressive.supportsToolReference`（默认 `false`，对应不支持原生引用的内网端点）处理。
- 不破坏 `tool_call` ↔ `tool` 消息配对：announcement 直接**附加在 `DiscoverTools` 自身的合法工具结果文本尾部**（不新增消息条目）。
  - 渐进开启 + `supportsToolReference=false`：返回文本尾部附 `[DiscoverTools 已注入可用工具：<names>；…当前端点不支持原生 tool_reference 工具引用，以下为所选工具参数摘要（* 为必填参数）…]` 加紧凑参数摘要行（从 `tool.schema()` 提取 `ToolName(key:type*, ...)`，如 `Excel(sheetName:string*, ...)`），模型即使忽略 `tools` 变化也能从文本读到参数名。
  - 渐进开启 + `supportsToolReference=true`：附已注入 announcement 并标明支持工具引用，不重复塞参数摘要。
  - 非渐进模式：`DiscoverToolsTool.description()` 保持原文（或描述与实际 profile 一致），返回尾部附兼容模式说明（全量 schema 本就可见，返回内容供检索参考）。
  - 渐进激活时 `DiscoverToolsTool.description()` 返回对应「所选工具会加入下一次请求可用 tools 列表」的真实说明（无任何测试钉死旧 description 文本，相关 schema 契约测试全绿）。

### 3.4 缓存影响统计（`ToolSchemaVisibilitySupport`）

会话级（以 `AgentLoop` 为弱键的 `WeakHashMap`，防泄漏）记录并提供 public static getter 与 `stats(AgentLoop)` JSON：
- `lastToolsHash` / `lastSelectionHash`：本轮 `tools` 序列化的 SHA-256（复用 `StopGate.digest`）；同时原有 `TurnRecoveryHandler` 的 `cacheBreakDetector.beforeRequest(..., schemas.toString())` 与 `lastRequestSchemaTokens` 继续原样工作（R2-4 归因不丢）。
- `requestCount`、`toolsChangedCount`（相对上一轮序列化变化次数）、`toolsStableCount`（相对上一轮未变化次数，前缀缓存可命中）、`growthChangeCount`（变化中工具数量增长即因新增工具导致 `toolsHash` 变化的次数）。
- `lastSavedTokens` / `lastSavedChars` 与累计 `totalSavedTokens` / `totalSavedChars`：相对全量 schema 用 `TokenCounter.estimate` 估算的节省 token 与字符数。

HTTP 测试验证（`ToolSchemaVisibilityHttpTest` 5 项，全部核对发往 loopback `MockWebServer` 的真实 `/chat/completions` JSON body）：
- compat 默认：连续两次 `tools` 数组逐字节相同且等于全量 `registry.schemas()`；`schemaRouterEnabled=true` 时仍等于基线路由输出。
- progressive：首请求不含 `Excel`/`BrowserBatch` 但含 `Read`/`DiscoverTools`/非重型工具；`DiscoverTools(names="Excel")` 后下一请求 `tools` 含 `Excel` 完整 schema（与注册表内 schema 深等），`BrowserBatch` 仍不在；注册表总数不变、`BrowserBatch` 仍可按名执行；`toolsChangedCount=1`、`toolsStableCount=1`、`growthChangeCount>=1`、`toolsHash` 如预期变化、`lastSavedChars>0`。
- 文本回退档：工具结果含 `已注入可用工具：Excel` + `参数摘要` + 真实参数名 `sheetName`；关掉 `tools.progressive.enabled` 后下一请求恢复全量 `tools` 且与基线逐字节相等。
- 能力档门控：`TOOLS` 在无探测证据时不激活、设 `TOOLS=SUPPORTED` 后激活；模型名子串命中/不命中行为符合预期。

---

## 四、C4：9 个 UNWIRED「未接线不生效」展示与默认值注释修正

### 4.1 9 项替代说明对照表（基于代码核实）

`UnwiredFlagCatalog`（`core/config/`）提供 `statusLabel(key)`（UNWIRED 恒为 `"未接线不生效"`）、`replacement(key)`、`describeForAdmin(key, config)`、`describeAll(config)`、`rows(config)`、`doctorSummary(config)`。`ConfigFactScanner` 将其登记为纯 `REGISTRIES` 元数据文件，避免把说明表里的键名字面量误识别为「开关有读取点」；`FeatureFlags.UNWIRED` 集合不变（仍 9 项），新增已接线键一律不进 `UNWIRED`。

| 键 | 未接线事实与已生效替代说明 |
|---|---|
| `hooks.enabled` | `未接线不生效；真正关停请设 hooks.disableAll=true`。`HookSystem.enabled()` 只看 `!disabledBySwitch()` 与是否有已批准项目 Hook 或插件 Hook；写 `hooks.enabled=false` 关不掉 Hook，`true` 也不能代替快照批准。全文不含「可关闭 Hook」字样。 |
| `hooks.timeoutBehavior` | `未接线不生效`；超时代码固定返回「按 ask 处理」（`HookSystem.java:440`），headless 由调用方转 deny。超时毫秒改 `.minion/cc-hooks.json` 各 hook 的 `timeout`（100–600000ms，SessionEnd 未显式配时 1500ms）。 |
| `tools.maxConcurrency` | `未接线不生效`；实际并发由 `AgentLoop.threads=4` 固定线程池与 `ToolSchedulingPolicy`/`ToolBatchScheduler` 按元数据及模型并行证据门控决定（模型并行上限 `min(4, threads)`），当前无替代配置键。 |
| `bash.autoBackground` | `未接线不生效`；超时不会自动转后台，需后台执行显式传 `Bash` 的 `run_in_background=true`（`ProcessTool` 账本，`TaskOutput`/`TaskStop` 管理）。 |
| `bash.sessionEnv.enabled` | `未接线不生效`；`export` 环境变量不跨 Bash 调用保留（纯 `cd` 更新会话 cwd）；可用 `bash.snapshot.enabled=true`（会话创建捕获 `ShellSnapshot`）或单条命令 `export VAR=x && ...` 串联。 |
| `mcp.trustedConcurrencyServers` | `未接线不生效`；`McpProxyTool.isConcurrencySafe()` 恒 `false`，MCP 工具恒串行，无替代并发白名单开关。 |
| `skills.shellInjection` | `未接线不生效`；由技能来源 `Skill.shellInjectionAllowed()` 决定（插件来源 `SOURCE_PLUGIN` 禁止，其余来源仍须过 Shell 分析器、PermissionEngine、信任复核）。 |
| `session.cleanupPeriodDays` | `未接线不生效`；会话记录不按此清理；实际自动清理的是工具大输出外置文件 `ToolOutputStore`（固定 3 天 `DEFAULT_RETENTION_MS`，新建 `AgentLoop` 时 `cleanupAsync`）。 |
| `glob.ccSemantics` | `未接线不生效`；Glob 固定走现有 `GlobTool` 匹配与路径守卫语义，无替代开关。 |

### 4.2 接入的真实展示入口（已单测调用验证）

1. **`FeatureFlags.render(keyFilter)`**（`/config` 命令 `CommandDispatcher:399` 与 `Config` 工具 `ConfigViewTool:31` 的共同数据源）：保留原有 `[未接线：设了不生效]` 标签（`FeatureFlagsTest` 断言不变），下一行输出 `describeForAdmin`（含 `未接线不生效` 与非空替代说明）。测试对 9 键逐一断言 `render(key)` 含「未接线不生效」与「替代」，并调 `ConfigViewTool.execute` 验证全量输出恰含 9 处 `未接线不生效` 说明行，`hooks.disableAll` 不带未接线标注。
2. **`PluginCenter.doctorText()` → `SessionManager.doctorText()`（真实 `/doctor` 入口）**：新增 `未接线配置项` 检查行，调 `UnwiredFlagCatalog.doctorSummary(manager.config)`，9 个键全部点名且含「未接线不生效」与 `hooks.disableAll=true` 指引。测试用真实 `SessionManager`（`model.url` 指向 loopback `MockWebServer`，零公网）调 `manager.doctorText()` 断言该行存在且非 `[失败]`。

### 4.3 默认值注释修正（只改注释/文案与模板显式列出，不改代码默认值）

| 位置 | 原状 | 修正后（与代码事实一致） |
|---|---|---|
| `src/resource/config.properties` 浏览器子 Agent 注释 | 写「浏览器插件默认是关的」 | 改为「浏览器插件默认启用（`BrowserConfig.enabled=true`）」 |
| `config.properties` 尾部新增配置块 | 模板未显式列 `instructions.enabled`/`toolsearch.enabled` | 显式写 `instructions.enabled=true`、`toolsearch.enabled=true` 并配正确默认 true 中文注释（与 `Config` 回落和 `FeatureFlags` 目录一致，过 `ConfigFactTableTest`） |
| `Config.java` `instructionsEnabled` / `toolSearchEnabled` javadoc | 旧英文/旧 ToolSearch 注释写默认 false | 明确 `instructions.enabled 默认 true`、`toolsearch.enabled 默认 true` |
| `InstructionLoader.java` 类头 | `instructions.enabled 默认 false` | 改 `默认 true` |
| `ToolAssembler.java:209` 行注释、`ToolSearchTool.java` 类 javadoc | `toolsearch.enabled 默认 false` | 改 `默认 true` |
| `HookSystem.java` 类 javadoc | 写按 `hooks.timeoutBehavior`（仅 ask\|deny）处理 | 改为固定按 ask 处理并注明 `hooks.timeoutBehavior` 未接线不生效 |
| `replica-offline.properties` 注释 | 写超时行为仅 ask\|deny、未提示 UNWIRED 项 | 加注释说明 `hooks.enabled`/`hooks.timeoutBehavior` 未接线不生效、真正总闸用 `hooks.disableAll`，并注明 `toolsearch.enabled`/`instructions.enabled` 默认 true |

逻辑默认值一律未改（`instructionsEnabled()` 仍 true、`toolSearchEnabled()` 仍 true、`BrowserConfig.enabled` 仍 true）。`ConfigFactTableTest`、`ConfigTest`、`FeatureFlagsTest`、`BrowserReadmeDefaultsTest`、`M1SchemaSlimmingTest`、`AcceptanceBaselineTest` 全部通过。

---

## 五、配置键清单与回滚方式

所有新增键均已在 `src/resource/config.properties` 写出厂默认值，并通过 `config.get("字面量键", "字面量回落")` 直接读取，三处一致（`ConfigFactTableTest` 通过）。均未放入 `FeatureFlags.UNWIRED`。离线预设 `replica-offline.properties` 未强加新键（其缺省继承模板一致默认）。

| 配置键 | 出厂默认 | 代码回落 | 作用 | 回滚方式 |
|---|---|---|---|---|
| `applyPatch.fuzzyWhitespace.enabled` | `true` | `"true"` | ApplyPatch L1 行尾空白 / L2 两端空白容错 | 改 `false` 退回仅 L0 精确匹配 |
| `applyPatch.unicodePunctuation.enabled` | `false` | `"false"` | ApplyPatch L3 Unicode 标点一对一容错（默认关） | 保持/改回 `false`；达标后按需改 `true` |
| `edit.fallbackNormalize.enabled` | `true` | `"true"` | Edit 精确 0 命中后行号剥离/弯直引号回退 | 改 `false` 回退纯精确替换 |
| `tools.toolArgs.coerceScalars.enabled` | `true` | `"true"` | 字符串标量按 schema type 宽松转换 | 改 `false` 关闭预处理转换 |
| `tools.progressive.enabled` | `false` | `"false"` | 渐进工具 schema 总开关（默认兼容基线） | 改回 `false` 立即恢复基线 `tools` |
| `tools.progressive.modelTiers` | `ALL` | `"ALL"` | 渐进生效模型能力档（`ALL`/`TOOLS`/模型名子串或指纹） | 改回 `ALL` 或关闭总开关（空串会回落 `ALL`） |
| `tools.progressive.supportsToolReference` | `false` | `"false"` | 端点是否支持原生 `tool_reference` | 保持 `false`（文本 announcement + 参数摘要回退） |

既有相关键：`tools.schemaRouter.enabled=false` 保持默认 `false` 不变；`hooks.disableAll=false` 仍是真正关停 Hook 的唯一总闸。README 默认值未发生变化（本次只修正代码注释与配置注释使之符合真实默认值），`BrowserReadmeDefaultsTest` 已验证通过。

## 六、测试命令与结果汇总

离线 JDK8 Maven 命令模板（`MAVEN_OPTS` 仅用于让 Maven 控制台英文输出便于 grep）：

```
export JAVA_HOME='C:\Users\zhangminjie\Documents\kimi\tasks\2026-12-06\06-29-53-16eee7dd\.tools\jdk8'
export MAVEN_OPTS="-Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8"
"C:/Users/zhangminjie/Documents/kimi/tasks/2026-12-06/06-29-53-16eee7dd/.tools/maven/bin/mvn.cmd" -o \
  -Dmaven.repo.local='C:/Users/zhangminjie/Documents/kimi/tasks/2026-12-06/06-29-53-16eee7dd/.tools/m2/repository' \
  -Dtest=<类名逗号列表> test
```

- Batch A（31 个测试类，含全部新增 7 个测试类、E0 4 个测试类、`ConfigFactTableTest`、`M1SchemaSlimmingTest`、`RuntimeSurfaceParityTest`、`AcceptanceBaselineTest` 等）：`Tests run: 201, Failures: 0, Errors: 0, Skipped: 0`，BUILD SUCCESS。
- Batch B（19 个测试类，含 `AgentLoopTest` 95 项、`AgentHttpCachePrefixTest`、`AgentLoopPhaseContractTest`、`BrowserFlowStepGateLoopTest`、`RuntimeFeatureSettingsTest`、Hook 与 `/doctor` 相关测试）：`Tests run: 210, Failures: 0, Errors: 0, Skipped: 0`，BUILD SUCCESS。
- **最终合并单次离线运行**（49 个测试类，上述全部新增 + E0 + 全部回归类一次 `-Dtest=...` 跑完，耗时 134.5s）：`Tests run: 406, Failures: 0, Errors: 0, Skipped: 0`，BUILD SUCCESS。

## 七、未实测清单

1. **真实内网模型驱动的补丁首过率与渐进 schema 下模型调用表现**：未实测（未接内网真实模型端点）。已完成 loopback 脚本化回放链路验证与确定性引擎基线；模型侧首过率需后续在内网模型端点接入后按同语料/回放夹具实测。
2. **Win7 SP1 实机符号链接/权限组合与真实 GBK 记事本编辑环境**：符号链接越界测试在当前开发机（有符号链接权限时执行，无权限按既有测试惯例跳过）通过；Win7 实机人工验收未做。
3. **生产插件全开状态下的渐进 schema token 实测**：本地 `TokenCounter.estimate` 估算已在测试与统计中记录，服务端真实 prompt_tokens / 前缀缓存命中率未接内网推理服务实测。
