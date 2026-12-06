# 离线评测集（offline-bench）

对应《Win7 内网适配与缺陷修复开发文档》T6：13 条内网可跑的任务，每条的通过条件都可机器判定
（文件内容、是否出现某个 finish_reason、是否启动子 Agent……），不以“模型自己说完成了”为依据。

```
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --out bench-baseline
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --out bench-after --baseline bench-baseline\results.json
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --repeat 3 --out quality-report
```

前两条命令用于单轮基线与回归对比。第三条把整套用例跑 3 次，汇总每例通过率、首次通过率、
p50／p95 耗时和平均请求数；每一轮原始报告保存在 `quality-report\run-N`，只有全部轮次通过才算“稳定通过”。
`--repeat` 只运行本机配置的内网模型，不访问任何云服务。token 用于观测成本，不作为压缩任务质量的目标。

run-script 一条需要 PATH 里有 python，没有的内网机器可以把它当作已知失败，或在运行前从套件里去掉。

| 用例 | 类别 | 考什么 |
| --- | --- | --- |
| read-and-summarize | read | 读代码、按要求提炼 |
| fix-bug | edit | 改一处逻辑并运行验证 |
| rename-symbol | multi-file | 三个文件一致改名、不动别的、不跑命令 |
| csv-total | data | 读表格、算总和、按格式输出 |
| todo-count | search | 全目录检索并计数 |
| two-subagents-merge | subagents | 两个子 Agent 分工后合并 |
| four-subagents-merge | subagents | 四个子 Agent 真正并行并完整合并 |
| long-document | write | 长文写作 |
| edit-one-line | edit | 只改一行，别的文件不动 |
| run-script | shell | 运行脚本并保存输出 |
| table-report | data | 结构化转换 |
| no-shell | instruction | 遵守“不要用 Bash” |
| find-marker | search | 多文件定位并给出文件名 |
