# offline-java-toolkit

内网 Java/Maven 离线构建插件。

## 内容

- `plugin_offline_java_toolkit_runtime_check`：Java/Maven/Git/Bash 环境检查。
- `plugin_offline_java_toolkit_mvn_compile`：固定 `mvn -o -q compile`。
- `plugin_offline_java_toolkit_mvn_test`：固定 `mvn -o -q test`，不跳过测试。
- `plugin_offline_java_toolkit_mvn_package`：固定 `mvn -o -q package`，不跳过测试。
- 技能与命令 `/offline-java-toolkit:offline-verify`。
- 只读 Agent `offline-reviewer`。

## 环境

Git Bash、Java、Maven 和已准备好的本地 Maven 仓库。Minion 项目自身要求 JDK 8；其他项目按各自 pom 要求选择 JDK。

## 安装

1. `/plugin install <路径>/offline-java-toolkit-1.0.0.zip`
2. 核对权限声明、构建范围和脚本指纹后执行 `/plugin approve offline-java-toolkit`。
3. 先调用 runtime_check，再选择一个固定 Maven 目标。

`plugins.requireSignature=true` 的环境需要由企业管理员另行签名；本包带完整 integrity，但不伪造企业签名。

## 安全边界

Maven 会写 target 并执行项目构建插件和测试，因此三个 Maven 工具均为 `highRisk=true`，每次调用都要确认。`mvn -o` 只是 Maven 离线模式，不是操作系统网络隔离；项目自己的构建插件仍可能产生其他副作用。插件不接收任意 Maven 参数，不下载依赖、不 deploy、不升级版本。
