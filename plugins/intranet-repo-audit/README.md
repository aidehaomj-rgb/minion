# intranet-repo-audit

内网仓库只读巡检插件，不访问网络，不修改工作区。

## 内容

- 脚本工具 `plugin_intranet_repo_audit_git_change_summary`：Git 分支、未暂存/已暂存变更摘要。
- 脚本工具 `plugin_intranet_repo_audit_release_audit`：20MiB 以上文件、疑似凭据、缓存与构建产物预检。
- 技能与命令 `/intranet-repo-audit:release-audit`。
- 只读 Agent `release-reviewer`。

## 环境

Git Bash；Git 变更功能另需 Git。无 Python、Node 或第三方包依赖。

## 安装

1. `/plugin install <路径>/intranet-repo-audit-1.0.0.zip`
2. 核对权限声明与脚本指纹后执行 `/plugin approve intranet-repo-audit`。
3. `/plugin health intranet-repo-audit` 检查状态，`/plugin reload` 重载。

`plugins.requireSignature=true` 的环境需要由企业管理员另行签名；本包带完整 integrity，但不伪造企业签名。

## 边界

巡检是启发式预检，可能误报或漏报，不能替代完整秘密扫描、安全审计、测试和发布审批。疑似秘密只显示路径，不输出正文。
