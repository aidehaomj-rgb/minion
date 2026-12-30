package com.minion.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FeatureFlags（开发说明 v2.4 §13.1）：全部行为开关的统一读取口。
 *
 * <p>读取层次（后覆盖前）：classpath 默认值 → config.properties（显式）→ 会话内存覆盖
 * （{@link #override}，最高层）。每个 flag 的<b>来源可追溯</b>（值来自哪一层），
 * <b>生效范围</b>标注在目录里（立即 / 下一轮 / 新会话 / 重启）。无远程求值。
 * 运行中修改：/config 或 {@link #override} 即时生效于后续读取；各消费方按自身节约定
 * 在下一轮或新会话应用（开关值读取不做缓存，天然失效）。未知键仅告警（doctor 口径），
 * 不抛异常——老配置文件里的已废弃键不能让启动失败。
 */
public final class FeatureFlags {

    /** 单个开关的目录条目（14.3 总表） */
    public static final class Flag {
        public final String key;
        public final String legacyDefault;
        public final String section;
        public final String scope;      // 生效范围：立即 / 下一轮 / 新会话 / 重启
        public final boolean securityException;   // 0.3 明示安全修复例外（默认值提高安全级别）

        Flag(String key, String legacyDefault, String section, String scope, boolean securityException) {
            this.key = key;
            this.legacyDefault = legacyDefault;
            this.section = section;
            this.scope = scope;
            this.securityException = securityException;
        }
    }

    /** 14.3 开关默认值总表（顺序即展示顺序；安全例外单独标注） */
    private static final Map<String, Flag> CATALOG = buildCatalog();

    private static Map<String, Flag> buildCatalog() {
        Map<String, Flag> m = new LinkedHashMap<String, Flag>();
        Object[][] rows = {
            {"cost.tracking.enabled", "true", "1.1", "新会话", false},
            // 成本账本这两个键每次用到都现读配置，所以是「立即」
            {"cost.ledger.enabled", "false", "1.1", "立即", false},
            {"cost.ledger.token.warn", "0", "1.1", "立即", false},
            {"cost.cachebreak.detect", "true", "1.1", "新会话", false},
            {"retry.profile", "legacy", "1.2", "新会话", false},
            {"model.fallbackChain", "", "1.3", "新会话", false},
            {"llm.autoContinue.enabled", "true", "1.4", "下一轮", false},
            {"budget.enabled", "true", "1.5", "下一轮", false},
            {"tools.parallel.metadataDriven", "true", "2.2", "下一轮", false},
            {"tools.maxConcurrency", "legacy", "2.2", "下一轮", false},
            {"bash.analyzer.enabled", "true", "4.4", "下一轮", true},
            {"bash.snapshot.enabled", "false", "3.2", "下一轮", false},
            {"bash.autoBackground", "false", "3.3", "下一轮", false},
            {"bash.sessionEnv.enabled", "false", "3.3", "下一轮", false},
            {"permission.engine.v2", "true", "4.1", "下一轮", true},
            {"mcp.confirm.skip", "false", "3.7", "下一轮", false},
            {"mcp.trustedConcurrencyServers", "", "3.7", "下一轮", false},
            {"mcp.readonly.trustFile", "", "P1-D", "下一轮", false},
            {"tools.batch.extendedSchema.enabled", "true", "P2", "下一轮", false},
            {"secret.store.v2", "true", "4.6", "重启", true},
            {"hooks.enabled", "false", "4.7", "下一轮", false},
            {"hooks.timeoutBehavior", "ask", "4.7", "下一轮", false},
            // 应急总闸：2026-12-13 审查整改接线（以前取值器没有调用点）。每次用到 hook 时现读，所以是「立即」
            {"hooks.disableAll", "false", "4.7", "立即", false},
            {"ssh.strictHostKey", "true", "4.8", "下一轮", true},
            {"trust.store.v2", "true", "10.9", "重启", true},
            {"microcompact.enabled", "false", "5.1", "下一轮", false},
            {"autocompact.formula", "false", "5.2", "新会话", false},
            {"compact.restore.enabled", "true", "5.3", "新会话", false},
            {"toolsearch.enabled", "true", "5.4", "下一轮", false},
            {"toolResults.budget.enabled", "false", "5.6", "下一轮", false},
            {"compact.sessionMemory.enabled", "false", "5.7", "新会话", false},
            {"toolSummary.enabled", "false", "5.8", "下一轮", false},
            {"instructions.enabled", "true", "6.1", "新会话", false},
            {"memory.dream.enabled", "true", "6.2", "新会话", false},
            {"skills.enabled", "true", "7.1", "下一轮", false},
            {"skills.shellInjection", "false", "7.1", "下一轮", false},
            {"team.enabled", "false", "8.2", "重启", false},
            {"agent.coordinatorMode", "false", "8.3", "重启", false},
            {"session.transcript.jsonl", "false", "9.1", "新会话", false},
            {"checkpoint.messageLevel", "true", "9.2", "新会话", false},
            {"session.cleanupPeriodDays", "0", "9.1", "重启", false},
            {"lsp.enabled", "false", "3.1", "重启", false},
            // ===== 2026-12-30 组合 3 第二批：编辑成功后向已在运行的 LSP server 要新版本诊断（每次编辑后现读，所以是「立即」） =====
            // 默认 true，但只在 lsp.enabled=true 且该语言的 server 已在会话里运行时才生效；关掉后编辑后只有离线语法诊断
            {"lsp.editDiagnostics.enabled", "true", "3.1", "立即", false},
            {"ide.bridge.enabled", "false", "12.3", "重启", false},
            {"tools.monitor.enabled", "false", "3.2", "下一轮", false},
            {"tools.webfetch.intranet.enabled", "false", "3.9", "下一轮", false},
            {"glob.ccSemantics", "false", "3.1", "下一轮", false},
            {"read.ccSemantics", "true", "3.1", "下一轮", false},
            {"permissions.managedOnly", "false", "4.1", "新会话", false},
            {"notify.channel", "tray", "10.8", "立即", false},
            {"knowledge.search.index.enabled", "true", "三批B1", "立即", false},
            {"knowledge.site.enabled", "false", "T19", "新会话", false},
            {"knowledge.site.urls", "", "T19", "新会话", false},
            {"session.recall.enabled", "true", "三批B3", "新会话", false},
            {"intent.clarify.policy", "conservative", "三批D1", "新会话", false},
            {"intent.ledger.dedupe", "true", "三批D4", "新会话", false},
            {"intent.guard.mode", "OFF", "Sprint3-T16", "新会话", false},
            {"intent.guard.timeoutMs", "3000", "Sprint3-T16", "新会话", false},
            {"agent.child.maxEmptyRounds", "2", "v2.5", "新会话", false},
            {"agent.child.worktreeSelfTest", "true", "v2.5", "新会话", false},
            {"memory.episodes.enabled", "true", "v2.5", "新会话", false},
            // ===== 2026-12-03（2.4.20）=====
            {"tools.webfetch.userAgent", "minion/0.1", "2.4.20", "立即", false},
            {"autocompact.resetAfterTurns", "5", "2.4.20", "立即", false},
            {"sidequery.rateLimitBudgetMs", "180000", "2.4.20", "立即", false},
            {"agent.child.maxTokensPerRun", "3000000", "2.4.20", "新会话", false},
            {"agent.child.readLockWaitMs", "2000", "2.4.20", "下一轮", false},
            {"agent.admission.enabled", "true", "2.4.20", "下一轮", false},
            {"agent.worktree.timeoutMs", "120000", "2.4.20", "立即", false},
            {"checkpoint.maxEntries", "300", "2.4.20", "立即", false},
            {"ui.font.family", "", "2.4.20", "重启", false},
            {"team.outbox.maxAttempts", "300", "长任务可靠性-A", "下一轮", false},
            {"agent.child.transcript.snapshotEvery", "20", "长任务可靠性-C", "新会话", false},
            {"agent.run.maxTokens", "30000000", "长任务可靠性-E", "新任务", false},
            {"agent.run.maxWallMillis", "86400000", "长任务可靠性-E", "新任务", false},
            {"agent.run.maxRequests", "400", "长任务可靠性-E", "新任务", false},
            {"agent.run.maxChildren", "24", "长任务可靠性-E", "新任务", false},
            {"agent.run.maxManualRetries", "6", "长任务可靠性-E", "新任务", false},
            // ===== 2026-12-05（Win7 内网适配）=====
            {"agent.childConcurrency", "2", "Win7内网适配-T2", "新会话", false},
            // ===== 2026-12-06（内网效能升级与统一插件平台）=====
            // 开发说明 §7「新增配置键总表」：W1～W16 的键当时没有收进来，Phase 3 收口时补上；生效范围按各自的读取点标
            // 2026-12-10 审计 P2：Qwen 并行工具调用的出厂值是启动时在 SessionManager 构造里设一次的，改了要重启才生效
            //（另两个是建会话 / 装载会话时读的，才是「新会话」）；凭据保护和脚本工具免确认两个开关当时也漏了
            {"llm.qwen.parallelToolCalls", "auto", "W1 模型提速", "重启", false},
            {"context.preservePrefixCache", "true", "W1 模型提速", "新会话", false},
            {"tools.schemaRouter.enabled", "false", "W1 模型提速", "新会话", false},
            {"credentials.protect", "true", "W4 凭据收口", "重启", true},
            {"plugins.requireSignature", "false", "W8 离线分发与验签", "立即", false},
            {"plugins.scriptTools.readOnlySkipConfirm", "false", "W7 声明式脚本工具", "重启", false},
            {"plugins.scriptTools.fullHostEnv", "false", "能力补齐-WP15 脚本环境", "新会话", false},
            {"mcp.ssl.trustStore", "", "W10 MCP 协议加固", "重启", false},
            // 密钥库口令：/config 里只显示有没有设置（display），值不进展示
            {"mcp.ssl.trustStorePassword", "changeit", "W10 MCP 协议加固", "重启", false},
            {"agent.child.permissionBubble", "true", "W13 子 Agent 权限冒泡", "新会话", false},
            {"memory.autoApproveVerified", "false", "W16 AutoDream 长期记忆", "立即", false},
            {"memory.llmRecall.enabled", "false", "W16 AutoDream 长期记忆", "新会话", false},
            // ===== 2026-12-14 能力补齐 WP6：记忆精排的预算（数值，不是开关；只在 memory.llmRecall.enabled 打开时起作用） =====
            {"memory.llmRecall.timeoutMs", "5000", "能力补齐-WP6", "新会话", false},
            {"memory.llmRecall.maxTokens", "256", "能力补齐-WP6", "新会话", false},
            {"trace.enabled", "true", "W18 任务时间轴", "新会话", false},
            // ===== 2026-12-13 能力补齐 WP13：子 Agent 通知与安全恢复 =====
            // 两个都默认关：真实模型 / Win7 基线门禁（WP0）未过，新行为只做 opt-in（开发说明 WP0 节）。
            // 空闲续接 = 子 Agent 返回时主 Agent 空闲，自动续接没做完的任务（有界、不重放用户指令）；单次 -p 不支持
            {"agent.resumeOnChildReturn", "false", "能力补齐-WP13", "新会话", false},
            // 无进展提醒 off / ui / model：ui 只在界面提醒；model 另把提醒送进对话，没做过真实模型 token / 时延实测
            {"agent.noProgressReminder", "off", "能力补齐-WP13", "新会话", false},
            {"agent.noProgressReminder.firstMinutes", "15", "能力补齐-WP13", "新会话", false},
            {"agent.noProgressReminder.maxMinutes", "240", "能力补齐-WP13", "新会话", false},
            // ===== 2026-12-14 能力补齐 WP14：自动化调度参数（都是数值，不是开关；不打开任何新默认行为） =====
            {"automation.misfireGraceSeconds", "300", "能力补齐-WP14", "新会话", false},
            {"automation.retry.baseSeconds", "30", "能力补齐-WP14", "新会话", false},
            {"automation.retry.maxSeconds", "900", "能力补齐-WP14", "新会话", false},
            {"automation.retry.maxAttempts", "5", "能力补齐-WP14", "新会话", false},
            {"automation.historyPerJob", "20", "能力补齐-WP14", "新会话", false},
            // ===== 2026-12-15 内网浏览器方案 BR12：浏览器专用子 Agent =====
            // 方案 §5.2 里唯一一个默认打开的新键：只在浏览器插件（默认关）启用之后才起作用——主 Agent 被提示把网页上的多步操作派给 browser 子 Agent。
            // 实施记录第十节第 34 条单列等用户确认；写 false 后只剩显式 /browser 和直接调浏览器工具
            {"browser.subagent.auto", "true", "内网浏览器方案-BR12", "新会话", false},
            // ===== 2026-12-15 内网浏览器方案 BR13：右侧「浏览器」面板的实时画面 =====
            // 帧率上限（数值，不是开关）：面板开着时每秒最多交 2 帧给界面；到得更密的帧只回执不显示，省 CPU（Win7 老机器）
            {"browser.screencast.fps", "2", "内网浏览器方案-BR13", "新会话", false},
            // ===== 2026-12-30 2.4.46 工作区显示内容-53：浏览器自动挂载与镜像观看（每次用到时现读，所以是「立即」） =====
            {"browser.workspaceAutoShow.enabled", "true", "工作区显示内容-53", "立即", false},
            {"browser.mirrorLeaseFollowEnabled", "true", "工作区显示内容-53", "立即", false},
            {"browser.mirrorHiddenShotRecoverEnabled", "true", "工作区显示内容-53", "立即", false},
            {"browser.mirrorHiddenRetryMs", "4000", "工作区显示内容-53", "立即", false},
            {"browser.mirrorSessionSwitchFollowEnabled", "true", "工作区显示内容-53", "立即", false},
            {"browser.mirrorViewerSuspendedEnabled", "true", "工作区显示内容-53", "立即", false},
            {"browser.runtimeReceiptSessionScopeEnabled", "true", "工作区显示内容-53", "立即", false},
            // ===== 2026-12-31 2.4.46 委托批：browser 子 Agent 继承父页面租约、预览页成果列表跟随切对话 =====
            {"browser.childInheritParentTab.enabled", "true", "2.4.46-委托批", "立即", false},
            {"browser.workspacePreviewSyncEnabled", "true", "2.4.46-委托批", "立即", false},
            // ===== 2026-12-22 P0-A 任务状态恢复与 StopGate capability 路由 =====
            {"recovery.ledger.enabled", "true", "P0-A", "立即", false},
            {"recovery.autoRetry.maxAttempts", "1", "P0-A", "未接线（预留）", false},
            {"recovery.ticketQuery.timeoutMs", "800", "P0-A", "未接线（预留）", false},
            {"stopgate.capability.routing.enabled", "true", "P0-A", "立即", false},
            {"stopgate.capability.isolatedReview", "auto", "P0-A", "立即", false},
            {"stopgate.capability.sfmIsolatedUrl", "", "P0-A", "立即", false},
            // ===== 2026-12-23 P1-C 并发按序回执与后台通知模式（默认安全值=旧行为） =====
            {"tools.orderedConcurrency.enabled", "false", "P1-C", "下一轮", false},
            {"agent.childNotice.mode", "batch_boundary", "P1-C", "下一轮", false},
            // ===== 2.4.38 运行中引导直接送达：每次用到时现读配置，所以是「立即」 =====
            {"steer.immediateDelivery", "true", "2.4.38", "立即", false},
            // ===== 2026-12-27 P0-3 功能 A：对账时向外部任务提供方做一次只读核验（默认关闭） =====
            // 建会话装配 RuntimeJobs 工具时读一次，所以是「新会话」；地址模板只能写在配置里，模型给不了
            {"job.probe.enabled", "false", "P0-3A", "新会话", false},
            {"job.probe.urlTemplate", "", "P0-3A", "新会话", false},
            {"job.probe.timeoutMs", "5000", "P0-3A", "新会话", false},
            {"job.probe.statusField", "status", "P0-3A", "新会话", false},
            {"job.probe.doneValues", "success,succeeded,completed,done,finished", "P0-3A", "新会话", false},
            {"job.probe.runningValues", "running,pending,queued,processing", "P0-3A", "新会话", false},
            {"job.probe.notStartedValues", "not_started", "P0-3A", "新会话", false},
            // P3-3 固定鉴权请求头：值是敏感凭证，只由探针设进请求；视图里按秘密键只显示有没有设置。同上，建会话装配时读一次
            {"job.probe.headerName", "", "P3-3", "新会话", false},
            {"job.probe.headerValue", "", "P3-3", "新会话", false},
            // ===== 2026-12-27 P0-3 功能 B：会话短时审批窗口（默认关闭、名单默认空） =====
            // 每次用户批准默认询问时现读配置，所以是「立即」；名单只能写在配置里，模型在工具参数里给不了
            {"permission.window.enabled", "false", "P0-3B", "立即", false},
            {"permission.window.tools", "", "P0-3B", "立即", false},
            {"permission.window.ttlMs", "300000", "P0-3B", "立即", false},
            {"permission.window.maxUses", "20", "P0-3B", "立即", false},
            // ===== 2026-12-27 P2-2：交付物摘要清单（默认关闭，只记哈希与计数、不记正文） =====
            // 每条工具结果入历史、ContextTool status、回合收尾时都现读配置，所以是「立即」
            {"deliverable.manifest.enabled", "false", "P2-2", "立即", false},
            // ===== 2026-12-30 组合 2 第一批：证据图摘要导出（默认开启，只导出哈希、计数与引用，不存正文） =====
            // 导出时现读配置，所以是「立即」
            {"evidence.graph.enabled", "true", "P2-2", "立即", false},
            // ===== 2026-12-30 组合 2 第二批：表单提交前预演（默认开启：确认卡显示字段预演，执行前核对页面未变） =====
            // 弹确认卡时现读配置，所以是「立即」
            {"evidence.formPreview.enabled", "true", "P2-2", "立即", false},
            // ===== 2026-12-30 组合 2 第三批：/work 多对话任务总览（默认开启；只读，不自动接管浏览器） =====
            // 每次执行 /work 时现读配置，所以是「立即」
            {"work.queue.enabled", "true", "会话与存储", "立即", false},
            // ===== 2026-12-28 P2-3：跨工具诊断 ring buffer（默认关闭，只存工具名 / 耗时 / 成败 / 错误码 / 会话哈希） =====
            // 开关每次工具调用、每次 metrics-export 时现读，所以是「立即」；容量在新建会话装配工具时读，所以是「新会话」
            {"diagnostic.ring.enabled", "false", "P2-3", "立即", false},
            {"diagnostic.ring.capacity", "256", "P2-3", "新会话", false},
            // ===== 2026-12-28 2.4.44 M1：输入框空时上、下键翻已发送的正文（程序目录 .minion/prompt-history.json） =====
            // 发送时和按键时都现读配置，所以是「立即」
            {"input.promptHistory.enabled", "true", "2.4.44-M1", "立即", false},
            // ===== 2026-12-28 2.4.44 M3：输入框草稿跨重启落盘（程序目录 .minion/drafts） =====
            // 草稿每次变化、切换会话、退出时都现读配置，所以是「立即」
            {"composer.draft.persist.enabled", "true", "2.4.44-M3", "立即", false},
            // ===== 2026-12-28 2.4.44 M7：子任务成果待回看提示（复用 NeedsYou 角标，无新按钮） =====
            // 每秒采集时现读配置，所以是「立即」
            {"ui.childResultReviewHint.enabled", "true", "2.4.44-M7", "立即", false},
            // ===== 2026-12-29 2.4.45 B1：子任务结构化成果清单（核对后登记，无新按钮） =====
            // 每个子任务返回时现读配置，所以是「立即」
            {"agent.structuredArtifacts.enabled", "true", "2.4.45", "立即", false},
            {"agent.partialResults.enabled", "true", "2.4.45", "立即", false},
            {"memory.procedureRecall.enabled", "true", "2.4.45", "立即", false},
            // 每次 aim/press/release/tick 现读：关掉立即回退旧光标的直接落点与立即按压行为
            {"ui.cursor.smoothGlide.enabled", "true", "2.4.45", "立即", false},
            // 静止呼吸动画：默认 false = 光标静止时不再维持呼吸动画、光晕固定；动作、按压、波纹照常。每次渲染现读
            {"ui.cursor.idleAnimation.enabled", "false", "2.4.46-光标", "立即", false},
            // ===== 2026-12-30 组合 A P0-1：/btw 旁路只读问答（每次发命令时现读，所以是「立即」） =====
            // 关掉后 /btw 逐字回到接线前的占位提示；旁路请求本来就不带任何工具
            {"agent.sideConversation.enabled", "true", "组合A-P0-1", "立即", false},
            // ===== 2026-12-30 2.4.45 启动提速：产物清理的引用集后台收集（启动时读一次，所以是「重启」） =====
            {"session.artifactCleanup.async.enabled", "true", "会话与存储", "重启", false},
            // ===== 2026-12-30 组合 A P0-2：额度/余额不足时按降级链自动换模型（装配会话时读一次） =====
            // 默认 false：429 且响应体指向额度/余额不足时不长重试，只给一句可读的话；写 true 才允许自动换到 model.fallbackChain 的下一个模型
            {"model.quotaFallback.enabled", "false", "组合A-P0-2", "新会话", false},
            // ===== 2026-12-30 2.4.46 组合 1：任务级模型路由（装配会话时读一次） =====
            // 默认 false：额度不足时仍是 model.quotaFallback.enabled 的行为；true 时候选模型先过白名单、上限、已试、高风险四道判定
            {"model.taskRouting.enabled", "false", "组合1-路由", "新会话", false},
            // 每个根任务里最多自动切换几次（1..20）；路由打开才生效
            {"model.taskRouting.maxSwitches", "3", "组合1-路由", "新会话", false},
            // 允许自动切换到的模型白名单（逗号分隔、精确匹配、忽略大小写）；空 = 路由打开时不自动切任何模型
            {"model.taskRouting.whitelist", "", "组合1-路由", "新会话", false},
            // 高风险任务不自动切换模型（路由打开才生效）
            {"model.taskRouting.highStakes", "false", "组合1-路由", "新会话", false},
            // ===== 2026-12-30 2.4.46 组合 1：/btw 旁路问答附带只读工具（每次发命令时现读） =====
            // 默认 false：旁路请求不带任何工具，与接线前逐字一致
            {"agent.sideConversation.readTools", "false", "组合1-路由", "立即", false},
            // ===== 2026-12-30 组合 A P0-3：自动压缩「刚压完又被撑满」保护（经 RuntimeFeatureSettings 装配会话时读一次） =====
            // 默认 true：连续 3 次「成功压缩后 3 轮内又达到自动压缩阈值」就挂起本会话的自动压缩（手动 /compact 仍可用）；
            // false 回到接线前的自动压缩逻辑
            {"compaction.refillGuard.enabled", "true", "组合A-P0-3", "新会话", false},
        };
        for (Object[] r : rows)
            m.put((String) r[0], new Flag((String) r[0], (String) r[1], (String) r[2], (String) r[3], (Boolean) r[4]));
        return Collections.unmodifiableMap(m);
    }

    public static List<Flag> catalog() { return new ArrayList<Flag>(CATALOG.values()); }

    public static boolean known(String key) { return CATALOG.containsKey(key); }

    /**
     * 目录里登记了、实现里却没有读取点的开关（2026-12-13 配置事实表逐个核实）：写进 config.properties、
     * settings.json 或离线预设都不会改变行为。留在目录里是为了让 /config 把它们标出来，不再让人以为设了就生效；
     * 接了线就从这里删掉——ConfigFactTableTest 核对这张表与代码一致。清理目录还是接线，另行决定。
     *
     * <ul>
     *   <li>P1-D 已接线 5 项（hooks.enabled、hooks.timeoutBehavior、mcp.trustedConcurrencyServers、skills.shellInjection、
     *       session.cleanupPeriodDays）已移出本集合，真实生效条件统一见 {@link FeatureWiringStatusCatalog}；</li>
     *   <li>tools.maxConcurrency：已移出 UNWIRED（P1-C ReadWriteToolScheduler.maxConcurrencyFromFlags 经 FeatureFlags.value 消费，
     *       受 tools.orderedConcurrency.enabled 门控，默认 false 走旧 ToolBatchScheduler 路径）；</li>
     *   <li>bash.autoBackground / bash.sessionEnv.enabled：集成合并后仍无生产消费点，保持 UNWIRED（DEFERRED_UNWIRED 延期未生效）；</li>
     *   <li>glob.ccSemantics：明确弃用忽略（DEPRECATED_IGNORED），保留兼容导入。</li>
     *   <li>recovery.autoRetry.maxAttempts / recovery.ticketQuery.timeoutMs：生产只做账本观测、Esc 宿主事实提示与人工核对入口，
     *       不自动查票、不自动重发非幂等动作（P2-1 裁决）；getter 仅为测试/预留保留，生产无调用。</li>
     * </ul>
     */
    static final java.util.Set<String> UNWIRED = Collections.unmodifiableSet(new java.util.HashSet<String>(
            java.util.Arrays.asList("bash.autoBackground", "bash.sessionEnv.enabled",
                    "glob.ccSemantics", "recovery.autoRetry.maxAttempts", "recovery.ticketQuery.timeoutMs")));

    /** 这个开关有没有读取点（{@link #UNWIRED} 里的没有：设了不生效） */
    public static boolean wired(String key) { return !UNWIRED.contains(key); }

    private final Config config;
    /** 会话内存覆盖（最高层）：/config override 与测试注入用 */
    private final Map<String, String> overrides = new ConcurrentHashMap<String, String>();

    public FeatureFlags(Config config) { this.config = config; }

    /** 生效值：企业锁定 → 会话覆盖 → 显式 config.properties → 目录默认值；未知键返回 null 并告警 */
    public String value(String key) {
        String locked = config.lockedValue(key);
        if (locked != null) return locked;   // 企业锁定的键（WP4）：会话内存覆盖也压不过企业策略
        String o = overrides.get(key);
        if (o != null) return o;
        Flag f = CATALOG.get(key);
        if (f == null) {
            com.minion.core.diagnostics.DiagnosticLog.warn("config", "未知 FeatureFlag 键（doctor 可见）: " + key);
            return config.get(key, null);
        }
        return config.get(key, f.legacyDefault);
    }

    public boolean enabled(String key) { return Boolean.parseBoolean(value(key)); }

    /** 来源追溯：企业策略（已锁定）/ 会话内存覆盖 / 运行期覆盖 / settings 分层链（§13.1）/ config.properties（显式覆盖默认）/ 默认值（legacy） */
    public String source(String key) {
        // 企业锁定的键（2026-12-13 WP4）：值只可能来自企业策略，别的来源都被忽略（ignoredFor 列出来）
        if (config.isLocked(key)) return "企业策略（已锁定）";
        if (overrides.containsKey(key)) return "会话内存覆盖";
        // 命令行 --config 只在本次运行期生效、不写文件；以前被报成「config.properties（显式）」，
        // 用户照着提示去改文件，找不到那一行（2026-12-13 配置事实表）
        if (config.isTransient(key)) return "运行期覆盖（--config）";
        // §13.1 分层链命中 → 报告层名（企业策略/用户/项目/本地/CLI/环境变量）
        com.minion.core.config.SettingsChain chain = config.settingsChain();
        if (chain != null) {
            String layer = chain.sourceOf(key);
            if (layer != null) return "settings:" + layer;
        }
        Flag f = CATALOG.get(key);
        String def = f != null ? f.legacyDefault : null;
        String fromDefault = config.defaultOf(key);
        String effective = config.get(key, def);
        // 生效值 ≠ classpath 默认 → 外部文件显式设置过；等于默认（或默认资源里没有该键）→ 默认值
        if (fromDefault != null && !fromDefault.equals(effective)) return "config.properties（显式）";
        if (fromDefault == null && def != null && !def.equals(effective)) return "config.properties（显式）";
        return "默认值（legacy）";
    }

    /** 会话内存覆盖（最高层，不落盘）；null 值 = 清除该键覆盖。企业锁定的键不接受会话覆盖 */
    public void override(String key, String value) {
        if (config.isLocked(key)) {
            com.minion.core.diagnostics.DiagnosticLog.warn("config", "会话覆盖被忽略：这个键由企业策略锁定（management.lockedKeys）: " + key);
            return;
        }
        if (value == null) overrides.remove(key);
        else overrides.put(key, value);
    }

    /**
     * 企业锁定键上被忽略的来源（2026-12-13 WP4）：写了这个键的其它层，加上命令行 --config 和会话内存覆盖。
     * 键没被锁定返回 null
     */
    public String ignoredFor(String key) {
        if (!config.isLocked(key)) return null;
        List<String> ignored = new ArrayList<String>();
        com.minion.core.config.SettingsChain chain = config.settingsChain();
        if (chain != null) {
            String canonical = com.minion.core.config.SettingsChain.canonicalKey(key);
            for (com.minion.core.config.SettingsChain.Layer layer : chain.layers()) {
                String value = layer.flat.get(canonical);
                if (layer.present && !com.minion.core.config.SettingsChain.ENTERPRISE.equals(layer.name)
                        && value != null && !value.isEmpty()) ignored.add(layer.name);
            }
        }
        if (config.transientSetting(key) != null) ignored.add("--config");
        if (overrides.containsKey(key)) ignored.add("会话覆盖");
        return ignored.isEmpty() ? null : String.join("、", ignored);
    }

    /** 清除全部会话覆盖（config 重载/新会话时失效相关缓存） */
    public void clearOverrides() { overrides.clear(); }

    /** 值是秘密的键：最后一段是 key / token / apikey / headerValue，或以 password / passwd / secret 结尾，或带 credential。
     *  maxTokens、tokenBudget 这类额度键不算（它们是数量，不是凭据） */
    static boolean secretKey(String key) {
        String last = key.substring(key.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        return last.equals("key") || last.equals("token") || last.equals("apikey") || last.equals("headervalue") || last.contains("credential")
                || last.endsWith("password") || last.endsWith("passwd") || last.endsWith("secret");
    }

    /** /config 与 Config 工具显示的值：秘密一类的键只显示有没有设置 */
    static String display(String key, String value) {
        if (!secretKey(key)) return value;
        return value == null || value.trim().isEmpty() ? "(空)" : "(已设置)";
    }

    /** 上下文策略的两个键（能力补齐 WP7）：过滤词命中它们时，/config 先给一行实际生效的策略 */
    private static final String BUDGET_KEY = "toolResults.budget.enabled", PRESERVE_KEY = "context.preservePrefixCache";

    /** /config 展示：值 + 来源 + 生效范围（+ 安全例外标注；没有读取点的开关标「未接线」；企业锁定的键标上被忽略的来源；
     *  被别的键压住的键标「不生效」；过滤词命中上下文策略的两个键时，最前面给一行实际生效的策略）；keyFilter 为空展示全部 */
    public String render(String keyFilter) {
        boolean unfiltered = keyFilter == null || keyFilter.isEmpty();
        StringBuilder sb = new StringBuilder("FeatureFlags（值 ← 来源 | 生效范围）\n");
        // 能力补齐 WP7：前缀稳定开着时工具结果预算不生效。以前只有 config.properties 的注释里写了这一句，
        // /config 里 toolResults.budget.enabled 照样显示 true，看着像开着——现在把实际生效的策略写出来
        ContextStrategy.Effective strategy = ContextStrategy.of(config);
        if (unfiltered || BUDGET_KEY.contains(keyFilter) || PRESERVE_KEY.contains(keyFilter))
            sb.append("实际上下文策略（按当前配置新建会话；已开的会话按它创建时的配置）：")
                    .append(strategy.describe()).append('\n');
        for (Flag f : CATALOG.values()) {
            if (!unfiltered && !f.key.contains(keyFilter)) continue;
            String ignored = ignoredFor(f.key);
            sb.append(String.format("%-34s %-8s ← %-24s | %s%s%s", f.key, display(f.key, value(f.key)), source(f.key),
                    f.scope, f.securityException ? "  [安全修复例外]" : "",
                    FeatureWiringStatusCatalog.renderSuffix(f.key, wired(f.key), config)));
            if (BUDGET_KEY.equals(f.key) && strategy.budgetMasked)
                sb.append("  [不生效：被 context.preservePrefixCache=true 压住，见上面「实际上下文策略」]");
            sb.append(String.format("%n"));
            if (FeatureWiringStatusCatalog.isNine(f.key))
                sb.append(String.format("    %s%n", FeatureWiringStatusCatalog.describe(f.key, config)));
            else if (!wired(f.key))
                sb.append(String.format("    %s%n", UnwiredFlagCatalog.describeForAdmin(f.key, config)));
            if (ignored != null) sb.append(String.format("%-34s   [企业锁定；已忽略：%s]%n", "", ignored));
        }
        return sb.toString();
    }
}
