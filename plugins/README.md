# Minion 内网离线插件包

本目录包含三个可直接导入的插件源码；构建后的 ZIP 位于 `dist/minion-plugins/`。

| 插件 | 用途 | 运行时/副作用 |
|---|---|---|
| `intranet-repo-audit` | Git 变更摘要与发布前只读巡检 | Git Bash；只读，需批准脚本 |
| `offline-java-toolkit` | Java 环境检查与 Maven 离线构建 | Git Bash + JDK + Maven + 离线仓库；构建写 target，每次确认 |
| `intranet-office-workflows` | 周报、会议纪要、数据报告与文档复核 | 无脚本、无额外依赖，复用 Minion 文档能力 |

## 内网安装

将所需 ZIP 和 `SHA256SUMS.txt` 复制到内网机器，先核对 SHA-256，再在 Minion 中执行：

```text
/plugin install <完整路径>/intranet-repo-audit-1.0.0.zip
/plugin approve intranet-repo-audit

/plugin install <完整路径>/offline-java-toolkit-1.0.0.zip
/plugin approve offline-java-toolkit

/plugin install <完整路径>/intranet-office-workflows-1.0.0.zip
```

随后执行 `/plugin health <插件名>` 和 `/plugin reload`。审批前逐项查看权限声明、命令和脚本指纹；办公插件没有脚本工具，无需 `/plugin approve`。

## 使用示例

```text
/intranet-repo-audit:release-audit 本周发布范围
/offline-java-toolkit:offline-verify test
/intranet-office-workflows:weekly-report 读取本周工作记录，生成 Markdown 周报
/intranet-office-workflows:meeting-minutes 整理会议记录，列决定与行动项
/intranet-office-workflows:data-report 分析销售表.xlsx，生成图表与数据报告
```

## 签名与限制

- 三个包都生成完整 `integrity`，但未附带企业数字签名。`plugins.requireSignature=true` 时须由企业管理员使用受信私钥签发，并将公钥放入 `.minion/trusted-keys`。
- `permissions` 是审批和一致性检查声明，不是 OS 沙箱。脚本以当前用户权限运行。
- Maven `-o` 只表示 Maven 离线，不限制项目构建插件自身行为。
- 办公技能依赖真实模型遵循指令，必须用真实材料和产物复核，不能把“技能加载成功”当成“报告质量验收通过”。

## 本次验证状态

已通过：Bash 语法、ZIP 完整性、integrity 全覆盖及 SHA-256、重复构建一致性、真实仓库只读变更摘要、临时工作区凭据路径命中且不输出正文、缺 Java/Maven 时正确失败。

尚未验证：本机 PATH 无 JDK/Maven，未做 Minion GUI 实装与 Maven 构建；未做 Win7 和真实内网模型验收。请将本批包视为离线预发布候选，首次内网导入后先执行 `/plugin health`、`/plugin reload` 和各自最小用例。

## 重新打包

在源码仓库根目录执行（Python 3.7+，只用标准库）：

```bash
python plugins/build_offline_plugins.py
```

打包器会校验 JSON、脚本入口、版本、符号链接和 Python 缓存，重写完整性清单，生成 ZIP 与 `SHA256SUMS.txt`。
