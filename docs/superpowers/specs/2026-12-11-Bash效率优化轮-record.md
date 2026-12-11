# Bash 工具效率优化轮（2026-12-11）

针对用户提出的「内网已有 Git、运行正常，想让效率更高」，先量后改。
结论：**PowerShell 不是效率项（实测慢 4.4 倍），不补**；真正可省的是两处，已改；并发放宽一项**因风险不可接受未做**。

## 一、实测数据（本机 Win11 + Git Bash）

| 项目 | 耗时 |
|---|---|
| bash 进程启动（`-c true`） | 70 ms/次 |
| cmd 进程启动 | 51 ms/次 |
| **PowerShell 5.1 启动（`-NoProfile`）** | **309 ms/次（慢 4.4 倍）** |
| bash 启动 → pid 探针写入 | ~104 ms |

36MB 中文文件搜索：

| 方式 | 耗时 |
|---|---|
| bash grep（默认环境） | 0.368 s |
| bash grep（`LC_ALL=C`） | 0.076 s（但中文乱码，不可用） |
| 随包 `rg.exe` | **0.058 s（快 6.3 倍，中文正确）** |

## 二、已改动（`BashTool.java`）

### 1. 描述引导用 Grep 工具替代 bash grep

原描述只说「解析 HTML/JSON 用 Python」，没提搜索该用哪个工具。
实测 rg 比 bash grep 快 6.3 倍且中文正确，改为明确引导。

**措辞用「优先」而非「一律」**：`GrepTool` 在没有随包 rg 时会回退纯 Java 遍历
（`GrepTool:35`），写「一律用 Grep 走 rg」在无 rg 环境下是错的。

### 2. `awaitPid` 轮询 50ms → 2ms 起指数退避（封顶 50ms）

`awaitPid` 与命令执行是**并行**的（命令在 bash 里跑，Java 只等 pid 文件），
所以固定 50ms 步长只对**短命令**是净损失（总耗时 100ms 出头，多等平均 25ms），
长命令的等待被 `waitFor` 吸收，收益为零。指数退避保证 pid 迟迟不出现时
（极少见）总读取次数与原实现同量级。

**顺带修一个被调密轮询放大的隐患**：`readPid` 现在要求内容以换行结尾。
探针用 `echo "$$"` 写出，内容必为 `<pid>\n`；原实现 `readAllLines().get(0)`
会把「已 truncate 但只写了半截」的 pid（如 12345 读成 123）正常解析并拿去
组杀——轮询间隔调密后命中这个窗口的概率上升。仍只取首行，与原实现语义一致。

### 3. `detectCharset` 小输出跳过 —— **核实后取消**

原计划想跳过小输出的编码探测。核实后发现：它跑在 reader 线程里与主流程并行，
`in.read(probe)` 只等首字节，8192 字节数组 + 严格解码是微秒级。
**「每轮省几 ms」的判断是错的，收益为零，不改。**

## 三、`isConcurrencySafe` 放宽 —— 核实后**不做**（原评估「中风险」偏低）

原计划：让 `isConcurrencySafe` 改用 `BashCommandAnalyzer` 的只读结论，
使 `git status` / `rg` / `find` 这类只读命令可并行（省掉串行的 100ms×N）。

### 核实结果：`isReadOnly` 是授权门，不只是并发开关

`BashTool.isReadOnly` 被 `ToolExecutionGuard.readOnly(tool,args)` 用在 5 处：

| 行 | 用途 | 放宽后果 |
|---|---|---|
| 73 | 定时任务只读闸 | 定时任务可执行更多命令 |
| 239 / 284 | `readOnlyTurn`（计划/审查模式） | **计划模式下更多命令免确认放行** |
| 312 | 文件锁读写选择 | 拿读锁而非写锁 |
| 361 | `sideEffect` → worktree 写边界、mutation authorizer、可靠性账本 mutation 标记 | **跳过写入范围核对与调度授权** |

`isConcurrencySafe` 本身只被 `ToolBatchScheduler:167` 调用，但 `BashTool:84`
实现是 `return isReadOnly(args)` —— **两者共用同一个判定**。
要放宽并发就必须放宽 `isReadOnly`，而后者直接决定计划模式放行范围、
worktree 写边界与 mutation 授权。

### 结论

放宽 `isReadOnly` 的爆炸半径远超「让只读命令并行」这一性能目标，
且 `ToolExecutionGuard` 的写边界与授权正是前三轮审计（12-09 / 12-10 两轮）
的重点修复对象。在没有独立回归覆盖的情况下改动，**风险不可接受，本次不做**。

若后续要做，正确路径是：新增一个独立的 `isConcurrencySafe` 判定
（不复用 `isReadOnly`），并先补齐「分析器判只读但实际有副作用」的对抗测试。

## 四、PowerShell 工具 —— 不补

实测 PowerShell 冷启动 309ms，是 bash（70ms）的 4.4 倍，内网 Win7 的
PowerShell 2.0 只会更慢。补它是**加功能不是加效率**。

现状补充（供后续决策）：`core/security/cmd/CmdCommandAnalyzer.java`（194 行）
与 `core/security/powershell/PowerShellCommandAnalyzer.java`（218 行）
**已写好但主代码零引用**，只有两个测试类 import。属死代码。
当前 PowerShell 命令的安全兜底靠 `BashChecks.checkInterpreter` 的
「首词是子解释器」这一条，不是 PowerShell 语义分析。

若要接线这两个分析器，成本远低于新写，但属安全面改动，不在本轮效率优化范围内。

## 五、未验证项

**本机无 JDK / Maven**（`java`、`mvn` 均不在 PATH，Program Files 下无 Zulu），
**改动未经编译与测试验证**。已做的静态核对：

- `read_lints` 无报错
- `readPid` / `awaitPid` 均为 `private static`，仅 `BashTool` 内部调用；
  `BashToolTest` 有自己独立的 `readPid` 副本（`BashToolTest:205`），不受影响
- `Files` / `StandardCharsets` 已 import；已无 `readAllLines` 残留
- 无测试断言 `BashTool.description()` 文本

需在有 JDK 的环境执行：`mvn -q compile` + `BashToolTest` 全量回归
（该类含超时组杀、孤儿回收、pid 探针相关用例，是本次改动的直接覆盖）。

**补记（2026-12-11 复核，开发机 Zulu 8u514 + 离线 Maven）**：上一条已在开发机补跑，编译通过；
`BashToolTest` 30 项全过（17.3 s）；再连同 Bash 分析器、只读策略、确认门白名单、Grep 工具
一组共 14 个套件 133 项全过，0 失败 0 错误。
