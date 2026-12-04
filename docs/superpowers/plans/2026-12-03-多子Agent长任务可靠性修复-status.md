# Minion 多子 Agent 长任务可靠性修复状态

基线：`main` / `2.4.20` 之后的工作包 A-F 及 2.4.22 复审收口。目标仍为 Windows 7 SP1 x64、8GB、JDK 8、JavaFX 8、内网离线。

## 已完成代码与定向测试

- [x] A 消息可靠性、执行租约与身份：`1c0b8b45` / `TeamDeliveryLedger`、损坏隔离、真实成员身份。
- [x] B OutputMerge 三方合并：`f9661892` / `ThreeWayMerge`、冲突不覆盖、编码/换行保持。
- [x] C 增量转录与协调恢复：`244ebf6c` / `ChildTranscript`、流式 JSONL、快照校验、协调器缓存与合并落盘。
- [x] D 持久 Teammate：`0e5aea7a` / 同成员复用 Session/AgentLoop/client，重启恢复，单成员资源隔离。
- [x] E 共享预算、准入与 headless：`8c5aebb8` / `AgentRunBudget`、准入超时 fail-closed、独立子客户端。
- [x] F 自动化收口：全量 `mvn test`、Surefire XML 核对、README/ARCHITECTURE/实施状态同步。
- [x] 复审收口：dead_letter 不 ack、持久化失败不 ack、稳定 deliveryId 防重、租约心跳/TTL、账本与成员 Runner 跨进程锁、普通子 Agent 身份隔离、预算原子准入与 reasoning token、ChildTranscript 单写者与大正文外置。
- [x] 2.4.24 审查复核修复轮：预算的“耗尽”与“准入”拆开，拿到名额的子 Agent / 手工重试不再被误停，主 Agent 不再整轮 `task_budget` 暂停；转录识别同条数的原地修改、日志归档后强制新快照、外置正文按内容哈希复用；压缩占位改用 Gson 构造（`38a5af0a` / `4319fad1` / `4522b840`，[记录](../specs/2026-12-04-2.4.24审查复核修复轮-record.md)）。

## 明确未完成的外部验收

- [ ] 真实内网模型：4/8/16 子 Agent 并行长任务。
- [ ] 持续 429/529：验证不会等待超时后齐发。
- [ ] 100K+ 上下文压缩、取消与恢复目标不漂移。
- [ ] 输出截断的 `output_limit` 有界恢复。
- [ ] 执行中与投递/ack 前分别杀进程，确认副作用不重复。
- [ ] 两子任务修改同一文件不同区域/同区域：自动合并/明确冲突。
- [ ] 大转录、多 worktree、长归档的恢复与清理。
- [ ] 8GB Win7 连续 30 分钟内存、句柄、线程、队列压测。

## 结论

代码侧 A-E 已接线，F 的自动化回归完成后可进入待实机验收状态。上述外部场景未执行前，只能写“部分完成”，不能宣称全部修复或生产验证完成。

## 本机自动化结果

- 全量 `mvn test`（2.4.22 收口时）：`3760` 项，`0` 失败，`0` 错误，`42` 跳过，`510` 个 Surefire 测试类。
- 全量 `mvn test`（2.4.24 审查复核修复轮之后，`4522b840`，独立工作树）：`3773` 项，`0` 失败，`0` 错误，`43` 跳过，`510` 个测试类。多出的 1 项跳过是 `NativeLibraryBootstrapTest` 的 JNA 用例，它需要 `target/minion-0.1.0.jar` 存在才执行，回归工作树里没有打包产物。
- 下面的构建产物信息是 2.4.22 收口时留下的，之后这轮没有打包。
- 新增跳过项：Windows Job Object 拒绝 `taskkill` 子进程时，孤儿进程真实清扫测试按环境限制跳过；普通 Win7/桌面环境仍须实测。
- JDK 8 `mvn -DskipTests package`：通过。
- 构建产物：`target/minion-0.1.0.jar`，`28,765,481` bytes。
- SHA-256：`6FC5E1574822B34BA7B823FB6955CA9A7400FF017119CB07013C8CE50C71BF84`。
- 字节码 major `52`。
