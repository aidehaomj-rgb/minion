---
name: offline-java-delivery
description: 内网 Java/Maven 项目离线构建、测试与交付。适用于无公网环境下的编译排障、测试、打包和交付核对。
when_to_use: 用户要求在 Java 项目中离线编译、跑测试、打包、检查构建环境或准备内网交付时使用。
argument-hint: "[可选：模块、目标或交付说明]"
version: 1.0.0
---

执行内网 Java 交付流程：

1. 先读项目 `pom.xml`、项目指令和已有构建说明，确认 JDK、Maven、模块及本地仓库要求。不要自行升级 Java 或依赖版本。
2. 调用 `plugin_offline_java_toolkit_runtime_check`，确认 Java、Maven、Git、Bash 可用。缺运行时先报告，不尝试联网安装。
3. 按需选择且只选择一个固定目标：
   - 编译检查：`plugin_offline_java_toolkit_mvn_compile`
   - 真实测试：`plugin_offline_java_toolkit_mvn_test`
   - 完整打包：`plugin_offline_java_toolkit_mvn_package`
4. 所有 Maven 调用必须使用插件的 `mvn -o` 固定入口，不改成在线命令，不追加 `dependency:get`、deploy、版本升级或依赖下载。离线依赖缺失时记录缺失坐标，由用户离线补齐。
5. 构建插件和测试可能产生副作用或访问网络，运行前如实提示并取得确认。不要把 `network: []` 的插件声明理解为操作系统网络隔离。
6. 失败后先读首个有效错误，区分 JDK 不兼容、依赖缺失、测试失败、环境问题和代码问题；不盲目重试。
7. 交付前复核变更、测试报告和产物路径。若安装 `intranet-repo-audit`，再执行一次只读发布巡检。
8. 回复中明确：实际执行命令、测试是否真实运行、成功/失败、产物、未验证项。不得把 compile 通过写成 test 通过。

不执行任意 shell 参数，不修改 Maven 设置，不安装依赖，不提交、不推送。
