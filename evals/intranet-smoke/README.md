# 内网冒烟套件（intranet-smoke）

对应《Win7 内网适配与缺陷修复开发文档》T3。随包放在 jar 里，内网机器上在 jar 所在目录执行：

```
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite intranet-smoke --run --probe --out smoke-report
```

`--probe` 先做一次模型能力探测（合成内容，不发项目文件）并把档案写进各用例的工作目录——没有它，
只读工具的批量试用不会发生，“2 个只读工具”用例必然串行。模型取界面里配置的默认模型。

| 用例 | 验证什么 | 通过条件（机器判定） | 另看报告里的 |
| --- | --- | --- | --- |
| single-tool | 基线：模型能响应、工具能执行 | 回合完成、没有失败请求、文件第一行写对 | 请求数、finish_reason、token、首字耗时 |
| two-read-tools | 模型能否一轮给出两个只读调用 | 回合完成、出现过 tool_calls、数字写对 | “验证通过的批”“最宽并行波” |
| two-subagents | 两个子 Agent 并行 | 启动了 2 个子 Agent、合并文件含两份材料 | “子Agent(峰值)” |
| output-length | 输出上限处的续接 | 出现过 finish_reason=length 且文件不少于 1200 字 | length 次数 |
| compaction | 压缩后继续 | 发生过压缩、总和写对 | “压缩”列 |

“崩溃后重启续跑”需要在界面里做（无界面模式没有会话恢复），步骤见
docs/superpowers/specs/2026-12-06-内网真实模型冒烟-record.md 第 4 节。

与基线对比：第二次运行加 `--baseline smoke-report/results.json`。
