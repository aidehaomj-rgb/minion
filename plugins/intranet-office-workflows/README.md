# intranet-office-workflows

内网办公工作流插件，复用 Minion 已有文档、表格、图表与预览能力。没有脚本工具、Hook、MCP、网络访问或额外依赖，因此不需要批准脚本执行权限。

## 技能与命令

- `/intranet-office-workflows:weekly-report`：周报与下周计划。
- `/intranet-office-workflows:meeting-minutes`：会议决定、行动项和待确认事项。
- `/intranet-office-workflows:data-report`：表格分析、真实数据图表和报告。
- 只读 Agent `document-reviewer`：复核事实、数字、行动项与交付完整性。

## 安装

1. `/plugin install <路径>/intranet-office-workflows-1.0.0.zip`
2. `/plugin health intranet-office-workflows` 检查状态，`/plugin reload` 重载。
3. 在命令后提供材料路径、时间范围、汇报对象和输出格式。

`plugins.requireSignature=true` 的环境需要由企业管理员另行签名；本包带完整 integrity，但不伪造企业签名。

## 边界

技能和 Agent 提供流程约束，不会替代事实核验。缺失信息必须标为待确认。生成 DOCX/PPTX/XLSX 时依赖 Minion 当前可用的文档与图表工具，需回读核验产物。
