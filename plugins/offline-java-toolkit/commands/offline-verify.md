---
description: 离线检查 Java 环境并执行 Maven 验证
argument-hint: "[compile|test|package，默认 test]"
---

使用 offline-java-delivery 技能：先做运行时检查，再根据用户指定目标执行唯一的离线 Maven 固定入口；未指定时选择 test。不得联网补依赖。最后报告实际命令、结果、失败根因与未验证项。目标：$ARGUMENTS
