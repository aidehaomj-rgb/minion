# 上下文策略对比套件（context-ab）

对应《能力补齐插件体系与自动化融合实施开发说明》WP7：同一套固定任务，按两种上下文配置各跑一遍，比较压缩次数、
token、首字 / 总时延、缓存、交付通过率和关键错误保留率。**本轮不改任何默认值**：出厂仍是 A，两种配置都由使用者自己选。

| 配置 | context.preservePrefixCache | toolResults.budget.enabled | 发给模型的请求里，工具结果是什么样 |
| --- | --- | --- | --- |
| A 前缀稳定（出厂默认） | true | 无所谓（开着也不生效） | 成功的输出超过 12000 字符时按内容留头 8000 + 尾 4000，与它排在第几条无关；失败的整段保留。一条消息发出去以后投影不再变（唯一的例外：请求里最后一条消息带着尾部动态控制块，每轮会变） |
| B 有界历史 | false | true | 一条消息还在保护窗（最近 12 条）里时，内容与 A 相同（被截短的另附一行来源引用）；滑出保护窗之后，超过预算（默认 2000 字符）的结果在**请求副本**里折叠：成功的只留开头 500 字符，失败的只留结尾 1500 字符 |

单轮任务里，A 与 B 的差别只出在消息滑出保护窗之后。microcompact 是单独的 C 变量，用自己的套件 `context-c`，
不要和 A / B 混成一组。

## 怎么跑（内网机、真实模型）

```
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite context-ab --run --probe --out ctx-A
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite context-ab --run --probe --out ctx-B --config context.preservePrefixCache=false --config toolResults.budget.enabled=true
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite context-ab --trace-a ctx-A\traces --trace-b ctx-B\traces --out ctx-AB
```

报告 `ctx-AB\summary.md` 里「上下文策略对比（A/B）」一节每格是 A / B，后面把三组分开列：

- **压缩收益**：压缩次数、峰值输入 token、输入 token 合计；
- **缓存损失**：接口报的缓存命中 / 未命中 token 与命中率。接口不报缓存字段（`prompt_cache_hit_tokens` 或
  `prompt_tokens_details.cached_tokens`）时这一组写「无法比较」，不编数字；
- **任务质量**：通过数、关键错误保留（标了 `keyError: true` 的断言过了几条）、A 过 B 不过 / A 不过 B 过的用例。

每一臂的策略名取自各用例子进程 init 事件里报的**实际值**（不是命令行里写的）。`--run` 时还会核对它与
「命令行配置 + 用例配置」算出来的是否一致，不一致在报告里点名——`--config` 的键写错时，不会把跑错的当成另一种策略。

真实模型每次回答都有随机性：每种配置用 `--repeat 3`（或更多）重复跑，再下结论。

## microcompact 单独看（套件 `context-c`）

```
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite context-c --run --probe --out ctx-C0
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite context-c --run --probe --out ctx-C --config microcompact.enabled=true --config microcompact.idleMinutes=1
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite context-c --trace-a ctx-C0\traces --trace-b ctx-C\traces --out ctx-CDiff
```

只有一例 `idle-microcompact`：读 6 份材料 → 等 70 秒（`wait.cmd`）→ 再读第 7 份 → 写答案。闲置阈值要调小（默认 60 分钟，每例等不起），
所以 C 臂必须带 `microcompact.idleMinutes=1`；第一条是不开 microcompact 的对照。看三样：init 帧里 `context_strategy.microcompact` 是不是 true、
trace 里有没有 `microcompact` 帧（`cleaned` 是这一次清掉的条数）、`results.json` 里这一例的 `metrics.microcompactCleaned`（`summary.md` 的用例表里没有这一列）和答案对不对。
对照和 C 可以放进一张表里看（第三条命令；表头仍写 A/B：A 是对照，B 是 C；microcompact 清理过时报告会提示它改的是持久会话）。
不要给 A / B 的两臂加 microcompact 的 `--config`：C 是单独的变量。

## 用例

| 用例 | 场景 | 考什么 | A / B 的差别在哪 |
| --- | --- | --- | --- |
| grep-wide-output | 大 grep | 240 行、约 2.6 万字符的检索结果里找出唯一一处格式不同的登记；搜完读 6 份材料，最后才写答案 | 搜索结果被后面的读取挤出保护窗后：B 折成开头 500 字符，要重搜；A 不变 |
| long-log-scan | 长日志 | 翻 7 页读完约 19.8 万字符的日志，3 条 ERROR 都要写进交付 | 第 1 页滑出保护窗后：B 折成开头 500 字符，那条 ERROR 得重读；A 不变 |
| failed-stack-trace | 失败堆栈 | 一条失败命令的输出被后面 6 次读取挤出保护窗后，根因还在不在 | A 失败的输出整段保留；B 只留结尾 1500 字符，带 errorCode 的根因被折掉，得重新运行命令 |
| multi-round-read-write | 多轮工具、文件读写 | 读 8 份（每份不到 1000 字符）→ 写汇总 → 改配置 → 追加备注 | 不超过预算的小结果两种策略都不动，理论上没差别：对照组，用来分辨策略差别和模型随机性 |
| long-compaction | 长上下文压缩 | 小窗口下读完 5 份材料越过压缩点，开头的合计和错误码还在不在 | 压缩把整段历史重写，两种策略的前缀缓存在这里都断一次 |

`long-compaction` 把窗口调到 16000、比例 0.5，模型窗口小于它的机器上属于前提不具备（同 offline-bench 的长上下文用例）。
超过 12000 字符的成功输出，第一次请求里两种策略都只留头去尾（中间那段要缩小范围重读 / 重搜）——这是两种策略共有的行为，
不是 A 与 B 的差别。

## 数据与回滚

- 工具结果预算只改**请求副本**：会话原文不动，关掉 `toolResults.budget.enabled` 就停止折叠，不需要恢复什么。
- 评测在素材的拷贝目录（`ctx-X\fixtures\<用例>`）里跑，会话是新的，不碰真实会话。
- 拿真实会话在界面里做实验、并且要试 microcompact 时：**先备份会话目录**（界面：jar 目录下 `session\<工作区名>`；
  命令行 / SDK：工作目录下 `.minion\headless-sessions`）。microcompact 已清理的正文关掉开关不会恢复。
