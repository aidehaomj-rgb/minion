---
description: 只读执行 Git 变更与发布前巡检
argument-hint: "[可选：发布范围或特别关注项]"
---

使用 release-audit 技能完成只读发布预检，依次调用 Git 变更摘要和发布巡检工具，输出阻断项、清理项与待人工复核项。不要修改文件或执行发布。额外关注：$ARGUMENTS
