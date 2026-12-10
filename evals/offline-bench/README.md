# 离线评测集（offline-bench）

对应《Win7 内网适配与缺陷修复开发文档》T6：13 条内网可跑的任务，每条的通过条件都可机器判定
（文件内容、是否出现某个 finish_reason、是否启动子 Agent……），不以“模型自己说完成了”为依据。
2026-12-06《内网效能升级与统一插件平台开发说明》W18 另增 3 组内网高频场景（办公文档流水线、浏览器内嵌表单、
10 万 token 长上下文压缩），共 16 条。

```
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --out bench-baseline
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --out bench-after --baseline bench-baseline\results.json
jdk8\bin\java.exe -jar minion-0.1.0.jar eval --suite offline-bench --run --probe --repeat 3 --out quality-report
```

前两条命令用于单轮基线与回归对比。第三条把整套用例跑 3 次，汇总每例通过率、首次通过率、
p50／p95 耗时和平均请求数；每一轮原始报告保存在 `quality-report\run-N`，只有全部轮次通过才算“稳定通过”。
`--repeat` 只运行本机配置的内网模型，不访问任何云服务。token 用于观测成本，不作为压缩任务质量的目标。

run-script 一条需要 PATH 里有 python，没有的内网机器可以把它当作已知失败，或在运行前从套件里去掉。

W18 新增三条的前提：

- **office-docx-pptx-pipeline**：走 `Document` 工具的 `docx_report` / `pptx_report` / `docx_validate`，和 run-script 一样
  依赖本机 python（以及 python-docx / python-pptx）。用例里禁用了 Bash：要的是内置 Office 能力，不是模型自己写脚本拼文档。
  断言用 `office_contains`（W18 新增的断言类型，按 `path` + `contains` 写）：用 Document 工具自己的文本抽取读 docx / pptx 的
  正文，正文里必须有表格里的产品名和一个具体数字——只看「文件生成了」的话，空文档也能过。
- **browser-iframe-form**：需要 `tools.json` 里浏览器插件已启用（Chrome 109 路径已配好，或附着模式）。打开的是工作目录里的
  `site/form.html`（file://，不访问网络），登记表单在 iframe 里，外层页面有一组同名的干扰输入框；回执码由部门代码和工号
  末四位拼成，填错位置或填错任何一项都对不上。浏览器插件没启用的机器上这一条必然失败，属于前提不具备，不是回归。
- **long-context-100k-compaction**：`data/` 下 5 份制度文件，按产品自带的估算（中文 1 字 ≈ 0.7 token）合计约 10.3 万 token，
  每份都超过 Read 单次返回的上限，必须分页读完。通过条件里既有「压缩确实发生过」（`compaction`），也有「压缩之后每份文件的
  文号（在开头）和电子指纹（在文末）都还在」。模型窗口小的机器也能跑：压缩点随窗口提前、会压缩多次，两头的信息更容易丢，
  这正是这条要暴露的问题。用例里禁用了 Grep 和 Bash，防止只检索文号、不读全文。
  前提：模型的上下文窗口（模型配置里的 maxContextTokens）不超过 128k——「读完全部材料越过压缩点」是按这个窗口大小设计的。
  窗口更大的模型上，10 万 token 根本到不了压缩点，「压缩确实发生过」必然不过，属于前提不具备，不是回归；
  要在窗口更大的模型上跑，先把它的 maxContextTokens 配到 128k 以内。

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
| office-docx-pptx-pipeline | office | 用内置 Office 能力依次出 Word 报告、带柱状图的 PPT，并核对正文 |
| browser-iframe-form | browser | 在 iframe 里填表并提交，按页面回执原样回复 |
| long-context-100k-compaction | context | 读完约 10 万 token 触发压缩，压缩后开头和文末的信息都还在 |
