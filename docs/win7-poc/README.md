# Win7 SP1 x64 环境 POC 取证清单（切片 26c，v2.4 §14.2）

目标环境：Windows 7 专业版 SP1 x64、8GB 内存、内网无外网。
执行人：用户在 Win7 实机操作；每项记录「证据」（命令输出/截图路径/日期）。
判定：任何一项失败 → 先修复或回退，不得带入主线（§14.1 工作守则第 6 条）。

## 使用方法

1. 将 `minion/` 发布目录与 `docs/win7-poc/win7-poc.sh` 拷到 Win7 实机（Git Bash 可用）。
2. Git Bash 内运行：`bash docs/win7-poc/win7-poc.sh <minion目录>`（自动跑可在脚本内验证的项并汇总）。
3. 手工项（标注 ✋）逐项操作并截图/记录到本文件「证据」栏。
4. 全部完成后把本文件提交回开发机仓库，作为切片 38（IDE 桥接）与 §14.4 总验收的前置证据。

## 清单

| # | 项目 | 验证方式 | 通过标准 | 证据（实机填写） |
|---|------|----------|----------|------------------|
| 1 | Zulu 8 x64 + JavaFX | `java -version`；启动 minion GUI | 显示 1.8.0_222（64-bit）；窗口正常渲染 | ✅ 2026-11-23 Win7 专业版 SP1 x64 (i5-6600) `/doctor`：`JDK 1.8.0_222（64 位）`，`JavaFX 可用`，堆上限 1.9 GB，GUI 正常启动 |
| 2 | JNA / DPAPI | GUI 内 `/doctor` → JNA/DPAPI 行 | 「Crypt32 可用（DPAPI 正常）」 | ✅ 2026-11-23 `/doctor`：`Crypt32 可用（DPAPI 正常）`；PowerShell `ProtectedData` 往返 PASS |
| 3 | rg.exe 架构/版本/哈希 | `ripgrep/rg.exe --version`；`sha256sum` | x64；版本 ≥ 13；记录 SHA-256 | ✅ 2026-12-05 核实（外网机）：随包 rg.exe 在 jar 内（`/ripgrep/rg.exe`，ripgrep 13.0.0 rev af6b6c543b，x64，exe SHA-256 `ab5595a4f7a6b918cece0e7e22ebc883ead6163948571419a1dd5cd3c7f37972`，与 `RipgrepSidecar` 期望的一致），首次 Grep / Glob 时自解压到 `.session/tools/ripgrep-13.0.0-<哈希前 12 位>/rg.exe`。11-23 的观察早于随包机制（12-01 加入），不是现状。PE 导入表只有 ADVAPI32 / KERNEL32 / WS2_32 / USERENV，CRT 静态链接、不需要 VC++ 运行时，未导入 Win8+ 才有的函数（`RipgrepBinaryCompatibilityTest` 钉住，换二进制会被拦）。Win7 实机 `/doctor` 复测随 T3 冒烟在内网做 |
| 4 | Git Bash | `bash --version`；Bash 工具跑 `echo ok` | ≥ 4.x；工具输出 ok | ✅ 2026-11-23 `/doctor`：`C:\Users\4602\AppData\Local\Programs\Git\bin\bash.exe`；实测「用 Bash 执行 echo ok」正常通过 |
| 5 | Git x64 | `git --version` | x64 或 32 位可用（记录即可） | ✅ 2026-11-23 `git version 2.46.2.windows.1 (arch=x64)`；另测 Python 3.7.6 (`D:\Anaconda3\python.exe`) + `sqlite 3.39.4` 通过；Office COM `PowerPoint=True, Word=True` |
| 6 | SystemTray + 声音 | ✋ GUI 通知（notify.channel=tray）出现气泡；声音播放 | 气泡可见、声音可闻 | 待实机确认 |
| 7 | LSP server | ✋ 配置 `lsp.servers.python=<内网 server 命令>` 后 LSP 工具 hover | 至少一个 server 握手成功并返回结果 | ℹ️ 2026-11-23 内网机 PATH 未检测到常见 LSP server，保持 `lsp.enabled=false` |
| 8 | jsoup/html2md | 脚本项 8（内网 WebFetch 抓取本机测试页） | 正文提取为 Markdown | 待实机确认 |
| 9 | WebP 解码 | 脚本项 9（读 WebP 样例图） | ✋ 用真实 WebP 样例验证；失败则登记「放弃 WebP，降级不支持」（裁决 2026-11-22） | 待实机确认 |
| 10 | 候选 IDE + 插件 API | ✋ 列出内网可用 IDE（VS Code 离线版/Eclipse/IDEA 离线）及其插件 API 摘要 | 满足 §12.3 证据要求或取得正式例外 | ✅ 2026-11-23 实机截图确认已安装 **Visual Studio Code 1.70.2**（Commit `e4503b30fc78200f846c62cf8091b76ff5547662`，Electron `18.3.5`，Chromium `100.0.4896.160`，Node.js `16.13.2`，OS `Windows_NT x64 6.1.7601`）；已按路径 A 实施 `IdeBridge` + `/ide` + 离线插件 `tools/vscode-minion-bridge/` |
| 11 | 8GB 并发压测 | ✋ 开 2 个会话 + 1 teammate + MCP server | 无 OOM、无句柄泄漏（任务管理器观察 10 分钟） | 待实机确认 |
| 12 | 断网防逃逸 | ✋ 拔网线后 WebFetch 白名单外域名 | 拒绝且不挂起 | ✅ 2026-11-23 内网模型端点 `http://10.56.207.243:3001/v1/chat/completions` 可达，`https://example.com` 外网不可达（NameResolutionFailure） |

## 脚本覆盖项（win7-poc.sh 自动输出）

- java -version / os.arch / sun.arch.data.model
- javap 探测 JavaFX（jfxrt.jar 存在性）
- DPAPI 经 Crypt32（调用 minion 内置探针不可行时，用 PowerShell ConvertTo-SecureString 替代初判）
- rg.exe --version + PE Machine 类型 + SHA-256
- bash/git 版本
- 内网 HTTP 连通（model.url 探测）

## 结论栏（全部完成后填写）

- 日期：
- 执行人：
- 总体判定：☐ 全部通过 ☐ 有失败项（列明处置）
- 失败项处置：
