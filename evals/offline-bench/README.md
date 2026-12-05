# 离线评测集（offline-bench）

对应《Win7 内网适配与缺陷修复开发文档》T6：12 条内网可跑的任务，每条的通过条件都可机器判定
（文件内容、是否出现某个 finish_reason、是否启动子 Agent……），不以“模型自己说完成了”为依据。

```
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --out bench-baseline
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --out bench-after --baseline bench-baseline\results.json
```

第一条命令录基线；之后每次改动用第二条，报告里会列出回归（基线通过、本次失败）与修复，以及成功率、
平均耗时、token 合计的差值。run-script 一条需要 PATH 里有 python，没有的内网机器可以把它当作已知失败，
或在运行前从套件里去掉。

| 用例 | 类别 | 考什么 |
| --- | --- | --- |
| read-and-summarize | read | 读代码、按要求提炼 |
| fix-bug | edit | 改一处逻辑并运行验证 |
| rename-symbol | multi-file | 三个文件一致改名、不动别的、不跑命令 |
| csv-total | data | 读表格、算总和、按格式输出 |
| todo-count | search | 全目录检索并计数 |
| two-subagents-merge | subagents | 两个子 Agent 分工后合并 |
| long-document | write | 长文写作 |
| edit-one-line | edit | 只改一行，别的文件不动 |
| run-script | shell | 运行脚本并保存输出 |
| table-report | data | 结构化转换 |
| no-shell | instruction | 遵守“不要用 Bash” |
| find-marker | search | 多文件定位并给出文件名 |
