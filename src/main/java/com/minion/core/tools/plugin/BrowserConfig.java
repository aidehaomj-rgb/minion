package com.minion.core.tools.plugin;

/**
 * 浏览器插件配置（tools.json 的 browser 段）。
 * 字段名即 JSON 键名；默认值就是 tools.json 首次生成时的内容。
 * 与 config.properties 完全解耦——不读也不写 browser.* 键。
 */
public class BrowserConfig {
    /** 浏览器控制默认启用；path 为空时首次调用在工具线程自动探测本机 Chrome。 */
    public boolean enabled = true;
    /** Chrome 可执行文件路径；空 = 未配置（工具调用时返回指引文案） */
    public String path = "";
    public int port = 9222;
    public String userDataDir = "./.minion/browser-profile";
    public boolean headless = false;
    public int timeoutMs = 30000;
    /**
     * 附着模式：只连接端口上已经运行的 Chrome（用户自己启动、带着 UKey/SSO 登录态的那个），
     * 绝不启动新进程；这时 path 可以为空。默认 false = minion 自己启动 Chrome。
     */
    public boolean attach = false;
    /**
     * 页面弹出 alert / confirm / prompt 时怎么办（内网浏览器方案 BR3，2026-12-15）：
     * ask（默认）= 停下来，把弹窗交给模型 / 用户决定（dialog_accept / dialog_dismiss）；
     * accept = 替用户点「确定」（等于授权 minion 自动确认页面上的每一次询问，慎重）；dismiss = 替用户点「取消」。
     * 不认识的值按 ask。
     */
    public String dialogPolicy = "ask";
    /**
     * 站点策略（内网浏览器方案 BR8，2026-12-15）：只操作这些站点。逗号分隔或 JSON 数组，每一项是一个源（scheme://host[:port]，
     * 比如 http://oa.corp）。空 = 不限制。非空时只放行列出来的站点（重定向到清单之外的也停）；空白页 about:blank 不算站点。
     */
    public String allowedOrigins = "";
    /** 站点策略：这些站点一律不操作；写法同上。空 = 不限制 */
    public String deniedOrigins = "";
    /**
     * 危险动作：点到的按钮 / 链接的可见文字里含这些字样（比如「删除」「作废」「审批通过」），或者 css= 开头的选择器命中，
     * 模型必须带 userConfirmed=true，并且要用户在确认卡上点头才执行；没有确认通道（后台子 Agent）就拒绝。空 = 不额外确认。
     */
    public String dangerousPatterns = "";
    /** 任意页面 JavaScript：默认不注入；开启后每次调用仍走高危确认。 */
    public boolean evalEnabled = false;
    /** 浏览器动作审计：每次工具调用往 <程序目录>/.minion/browser/audit.jsonl 追加一行摘要（输入的文字只记长度）。默认开 */
    public boolean auditEnabled = true;
    /**
     * 站点并发锁（内网浏览器方案 BR10，2026-12-15）：同一个站点（scheme://host[:port]）上别的操作正拿着站点的锁时，写动作
     * （click / type / select / upload / paginate / 富表单动作）最多排队等多少毫秒，等到上限还没轮到就报错（没有执行）；读动作不走这把锁。
     * 0（默认）= 不加锁；方案建议开了之后用 30000。负数按 0。今天的工具层里所有浏览器调用本来就共用一把会话锁，所以经由工具动作时
     * 它不会真的产生排队（见 {@link com.minion.core.tools.browser.SiteLockManager}）；给批量作业（BR17）和多站点并行（P4-3）用。
     */
    public int siteLockTimeoutMs = 0;
    /**
     * 下载目录（内网浏览器方案 BR11，2026-12-15）：download_setup / download_status / download_wait 不带 path 时用的目录。
     * 空（默认）= 工作区下的 browser-downloads；可以填工作区里的相对路径（如 downloads/oa）。和 path 参数一样只能在工作区内（越界会被拒）。
     */
    public String downloadDir = "";
    /**
     * 右侧「浏览器」面板可见时推不推实时画面（内网浏览器方案 BR13，2026-12-15）。true（默认）= 面板开着时另开一条只读的调试连接收画面帧；
     * false = 面板只显示状态、页签和操作按钮，不收帧（省 CPU）。只影响面板，不影响浏览器工具。
     */
    public boolean screencast = true;
    /**
     * 批量作业（内网浏览器方案 BR17，2026-12-16）的上限与等待。batchMaxRows：一批最多多少行数据（默认 500；超过就整份不收，让用户拆开）。
     * batchRowTimeoutMs：一行最多跑多久，到点打断、这一行按「超时」记（默认 600000 = 10 分钟；0 = 不限）。
     * batchRetries：一行失败之后自动再试几次（默认 0——失败的行可能已经提交过一半，重做就是把提交再做一遍；要打开请先确认流程可重入）。
     */
    public int batchMaxRows = 500;
    public long batchRowTimeoutMs = 600000;
    public int batchRetries = 0;
    /** 写动作后业务读回（tools.json browser 段，默认开）：在回执 closedLoop 块标注 verified/uncertain/not_sent；false 恢复基线动作路径 */
    public boolean postActionReadback = true;
    /** Business truth receipt is opt-in. */
    public boolean truthReceiptEnabled = false;
    /** Strict mode pauses the session when business truth cannot be verified. */
    public boolean truthReceiptStrict = false;
    public int truthReceiptMaxBodyChars = 4096;
    /** 浏览器闭环诊断、跨页签绑定保护与 ActionEvent 事件（默认开）：false 关闭新诊断与重观察，审批与接管门禁照常生效 */
    public boolean closedLoopDiagnostics = true;
    /**
     * 工作区可视化指针（纯显示开关，2026-12-23）：右侧「浏览器」面板上把模型正在做的动作（移动、按下、松开、滚动）
     * 画成一个指针。默认 true。只管面板上画不画——不动真实鼠标、不改动作本身；关掉之后事件发射器和订阅都不启动。
     * volatile：动作线程上的 hub 每次订阅 / 发射都现看这个值，界面线程也直接读，不走锁。
     */
    public volatile boolean agentCursorEnabled = true;
    /**
     * 右侧「浏览器」面板跟随模型（浏览器对标 P0-5，2026-12-25）：下拉里手动选页签只改面板看哪一页、进入「手动查看」，
     * 绝不改模型工具的页签句柄；不手动选时画面跟着模型正在操作的页签走，状态行有「恢复跟随」按钮。
     * false 恢复 2.4.40 的旧下拉逻辑：会话有页签句柄时，手动选页签会把这个会话的模型工具句柄改绑到选中的页签上——
     * 用户只是想在面板上看一眼别的页签，模型的下一条动作却落到那一页上（旧行为已知的风险，只留作回退）。
     */
    public boolean mirrorFollowModel = true;
    /**
     * 面板跟着 / 手动查看的那个页签在 Chrome 里已经找不到了（被关掉了）：false（默认）不换别的页来显示，状态行说明目标页签已关闭、
     * 可以点「恢复跟随」重新对齐；true 恢复 2.4.40 的旧行为——拿页签列表里的第一个页签顶上（那一页多半和模型正在看的无关）。
     */
    public boolean mirrorFallbackFirstTab = false;
    /**
     * 面板「接管 / 继续」按浏览器当时真实的状态分流（浏览器对标 P0-6，2026-12-25）：点「继续」时先问内核——没在接管 / 暂停就直接说明、
     * 登录暂停可以由用户确认已登录、结果不确定的动作让用户选「已执行 / 未执行」，提示语和模型实际被不被拦保持一致；
     * 点「接管」只走一条调用链（不重复置位）。内核有新入口就用新的，没有就退回它原来的公开方法。
     * false 恢复 2.4.40 的面板按钮逻辑（只认「用户接管」这一种状态，其余一律报「当前没有用户接管」）。
     * 和内核那一侧的 takeoverUnifiedResume 不是同一个开关。
     */
    public boolean takeoverPanelUnifiedResume = true;
    /**
     * 浏览器动作审计与 BrowserDebug 输出里的地址，查询串中敏感参数（令牌、口令、会话、票据……）的值先脱敏（浏览器对标 P1-4，2026-12-25）：
     * 参数名按编码解码后认（%73essionid 也认得出）。只影响敏感参数的值，主机、路径和普通参数照旧。
     * false 恢复 2.4.40 的打码口径（只按原始参数名认，编码过的参数名认不出）。
     */
    public boolean auditUrlRedact = true;
    /**
     * 右侧面板换到别的页签时沿用同一条调试连接（浏览器对标 P1-4，2026-12-25）：在同一条连接上换附着的页签，不再每次都断开重连
     * （少一次握手，画面切得快）。软切换中途失败会自动退回断开重连。false 恢复 2.4.40 的旧行为：每次换页签都断开重连。
     */
    public boolean mirrorReuseConnection = true;
    /**
     * 右侧「浏览器」面板实时画面的单帧字节预算（P0-4，2026-12-27）：默认关，每帧照常交给面板，和 2.4.41 一样。
     * true = 超过 {@link #mirrorFrameByteBudget} 的超大帧最多每 {@link #mirrorByteBudgetIntervalMs} 毫秒交给面板一张，间隔里到的只回执、
     * 不交付（回执照发，Chrome 的推流不会卡住）；没超过预算的帧不受影响。
     */
    public boolean mirrorByteBudgetEnabled = false;
    /** 单帧 JPEG 的字节预算阈值（字节）：配合 {@link #mirrorByteBudgetEnabled}；手改得太小按 65536 生效 */
    public int mirrorFrameByteBudget = 262144;
    /** 超大帧慢刷保底的最小间隔（毫秒）：两张超大帧之间至少隔这么久；手改得太小按 200 生效 */
    public int mirrorByteBudgetIntervalMs = 2000;

    // ==================== 浏览器对标优化 B 组（2026-12-25）：工具面的开关 ====================
    /**
     * new_tab 没显式传 switch 时切不切到新页签：true（默认）= 新页签归本会话用，后面的动作都落在它上面；
     * false = 恢复 2.4.40 的默认不切（显式传的 switch 照旧以参数为准）。
     */
    public boolean newTabSwitchDefault = true;
    /**
     * BrowserAction 不再整次调用占着浏览器会话的大锁（默认 true）：只读快照 / 状态和别的对话的动作可以同时进行，写动作按页互斥。
     * false = 恢复 2.4.40 的行为，每次调用从头到尾占着会话锁，读动作也要排队。
     * 直连页面端点（非扁平）的连接下切页签要断开重连，不论这个开关一律按 false 走。
     */
    public boolean tabMonitorNarrowing = true;
    /** 审计和回执记动作真正执行的那个页签和它当时的地址（默认 true）；false = 恢复 2.4.40 的取法（调用结束后会话当前页面的地址）。
     *  与 {@link #auditActualTargetUrl} 配套：两者 AND 生效，任一显式设 false 都完整回 2.4.40 口径 */
    public boolean actionAuditActualTargetUrl = true;
    /** browser-automation 技能和 browser 子 Agent 提示词带操作纪律（快照是事实源、定位唯一、短超时、不原样重放等；默认 true）；false = 2.4.40 的原文 */
    public boolean disciplinePrompt = true;
    /** 定位 / 点击 / 等待类动作没带 timeoutMs 时默认 3000 毫秒（默认 true）；false = 恢复 10000 毫秒。显式传了 timeoutMs 和站点档案里的默认超时都优先于它。
     *  与 {@link #reliabilityFastTimeout} 配套：两者 AND 生效，任一显式设 false 都回 10000 毫秒 */
    public boolean fastLocatorTimeout = true;
    /** site_save 的 quickNote：只给已有档案追加备注、而且当前页面就在这个站点上时不用确认卡（默认 true）；false = 所有 site_save 一律走确认 */
    public boolean siteQuickNoteEnabled = true;
    /** site_save 默认按 key 合并 paths / selectors、备注带日期追加（默认 true）；false = 恢复 2.4.40 的整项替换（调用时带 mode=replace 也是整项替换） */
    public boolean siteMergeByDefault = true;
    /** 截图默认格式：false（默认）= PNG；true = 没显式传 format、而且 path 不是 .png 结尾时存成 JPEG */
    public boolean screenshotJpegDefault = false;
    /** batch / flow_run 发出第一条命令之前先静态预检每一步（动作合不合法、该带 selector 的带没带、有没有写进批里的副作用动作；默认 true）；false = 只做原有的校验 */
    public boolean macroPrecheck = true;
    /** SkillAdmin 的 update 带 section 时按小节追加、不整篇覆盖（默认 true）；false = 不允许按小节追加（拒绝带 section 参数，不悄悄整篇覆盖） */
    public boolean skillAdminAppendEnabled = true;
    /** 没带 timeoutMs 的动作优先用站点档案里的默认超时（timeouts，默认 true）；false = 忽略档案里的 timeouts */
    public boolean siteTimeoutsEnabled = true;

    // ==================== 浏览器对标优化 A 组（2026-12-25）：内核 / 租约 / 锁 / 接管 / steer ====================
    // 默认值就是新行为；显式置成括号里写的回退值，就完整走回 2.4.40 的旧分支。
    /**
     * 页签租约（浏览器对标优化 P0-1）：true = 登记过会话号的句柄第一次要改页面时拿到这个对话自己的专属页签（登记在租约表里，
     * 别的对话切不过去、关不掉），不再和别的对话共用一个页签；只读调用、以及临时绑着的页签上已经打开过页面时沿用 / 认领原来那个。
     * false = 和 2.4.40 一样，直接绑当时的默认页签。直连模式、不带会话号的句柄（无界面模式）一律按 false 的行为
     */
    public boolean tabLeaseAutoCreate = true;
    /** 工具注册表重建、句柄换成新的之后：true = 这个对话原来登记的租约页签还认，新句柄接着用（false = 不保留，重新建） */
    public boolean preserveLeaseOnRebind = true;
    /** true = switch_tab / close_tab / 显式 targetId 不许动别的对话登记了租约的页签，拒绝时说明归属（false = 不检查） */
    public boolean tabLeaseEnforced = true;
    /**
     * 专属页签的上限（防 Win7 上 renderer 撑爆；1–32）。严格隔离（{@link #tabLeaseEnforced}）开着时名额用完就拒绝：
     * 这次调用不执行、没有落到任何页签上，不去抢别人的租约页，也不退回共用的默认页签、不自动认领用户打开的页面；
     * 关掉对话即释放名额。关掉严格隔离（tabLeaseEnforced=false）才回到旧行为：到上限的新对话沿用共用的默认页签
     */
    public int maxTabLeases = 6;
    /** 浏览器调用在执行守卫里的锁：tabStripe = 读动作不占全局锁、写动作按页签分 16 条带；globalLegacy = 回到全局 BROWSER_LOCK（直连模式一律按它） */
    public String lockMode = "tabStripe";
    /** BrowserSession 内部的会话监视器收窄：true = 每次调用只锁自己页签的那一条带，不同页签并行（false = 保留整段串行；直连模式自动串行） */
    public boolean sessionMonitorNarrowing = true;
    /** false = switch_tab 只改本对话句柄的绑定，不动所有对话共用的 current、不推进全局光标代次（true = 回 2.4.40 改全局 current） */
    public boolean switchTabTouchGlobalCurrent = false;
    /** true = 选择器动作的「观察过期」按文档代次 + 目标元素指纹判，页面别处的无关变化不再算 stale（false = 整串 pageVersion / frameVersion 相等才放行） */
    public boolean scopedPageVersion = true;
    /** true = open 之后探一次落地页（真实地址 / 标题 / readyState / 节点数 / 正文字数），没加载完、疑似空白都如实带回（false = 只查 readyState，超时抛原来的错） */
    public boolean openVerifyContent = true;
    /** Browser 工具的审计记动作页签的真实地址（在调用里面取；false = 调用结束后取共用 current 的地址，旧行为）。
     *  与 {@link #actionAuditActualTargetUrl} 配套：两者 AND 生效，任一显式设 false 都回旧审计取值 */
    public boolean auditActualTargetUrl = true;
    /** 面板「继续」走统一恢复 resumeFromPanel：没接管不报错、登录暂停由人核对后解开、不确定动作选已生效 / 未生效（false = 回旧严格逻辑） */
    public boolean takeoverUnifiedResume = true;
    /** true = 接管超过 15 分钟后拒绝「继续」，要重新点「接管」（2.4.40 的限制）；false = 只在状态里标过期，不拦 */
    public boolean takeoverTtlEnforced = false;
    /** 用户接管的作用域：sessionTabs = 只停被接管那个对话的页签，别的对话照常；browser = 整个浏览器一起停（旧行为） */
    public String userTakeoverScope = "sessionTabs";
    /** 运行中引导打断时对浏览器调用先协作中止（置中止代次、停页面加载），给一段软退出窗口再硬中断（false = 直接 f.cancel(true)） */
    public boolean steerGracefulAbort = true;
    /** 软退出窗口（毫秒，0–5000）；0 = 等价立即硬中断 */
    public int steerAbortGraceMs = 800;
    /** 选择器 click 的回执超时：false = 普通非危险点击按「已执行、回执未核实」返回，不挂暂停；true = 回 2.4.40，超时就暂停等人工 */
    public boolean receiptTimeoutPause = false;
    /** BrowserReliability 内部定位目标元素的默认等待时长：true = 3000 毫秒（定位不到快失败、模型换办法）；false = 10000 毫秒。只管定位——动作发出去之后等回执的缺省时长一直是 10000。
     *  与 {@link #fastLocatorTimeout} 配套：两者 AND 生效，任一显式设 false 都回 10000 毫秒 */
    public boolean reliabilityFastTimeout = true;

    /** P1-1 多会话页签归属与操作审计（默认关）：内存环形 500 条，status 附最近 50 条。 */
    public boolean tabAuditEnabled = false;

    /** P1-2 文件真值回执（默认关）：在 download_wait/download_status/upload 返回里附 fileReceipt。 */
    public boolean fileReceiptEnabled = false;
    public int fileHashLimitMb = 20;
    public int fileStableWindowMs = 300;

    /** P1-3 跨 frame/Shadow TargetPath 与显式 errorCode（默认关）；坐标兜底开关（默认关）。 */
    public boolean targetPathEnabled = false;
    public boolean coordinateFallbackEnabled = false;

    /** P1-4 取消回执统一五级呈现（默认关）。 */
    public boolean cancelReceiptEnabled = false;

    /** P2-1 站点能力包导入（默认关）：true = site_save 认 siteManifestPath，从工作区里带 RSA 签名的 JSON 能力包离线验签后导入站点档案（仍要走确认卡） */
    public boolean siteManifestEnabled = false;
    /** 验证站点能力包签名的 RSA 公钥（X.509 SubjectPublicKeyInfo 的 Base64，可带换行）；空 = 没配，导入一律报 manifest_public_key_missing */
    public String siteManifestPublicKey = "";

    /** A1 虚拟滚动证据化采集（默认关）：true = paginate 带 virtualScroll=true 时按滚动批次按业务键去重采集；滚动会触发额外请求、各站点滚动语义不同，按任务显式开 */
    public boolean virtualScrollHarvest = false;

    /** A2 独立窗口（默认关）：true = new_tab 带 newWindow=true 时才建独立 Chrome 窗口并登记窗口号；页签归谁仍然只看页签租约 */
    public boolean multiWindowEnabled = false;

    /** A2 阻断分类（默认开）：BrowserAction 的动作失败后按页面和报错附一句「是哪一类阻断、下一步怎么办」；false = 回到原来的错误文字 */
    public boolean blockGuideEnabled = true;

    /** 复制一份（GUI 弹窗取消时不污染内存配置） */
    public BrowserConfig copy() {
        BrowserConfig c = new BrowserConfig();
        c.enabled = enabled;
        c.path = path;
        c.port = port;
        c.userDataDir = userDataDir;
        c.headless = headless;
        c.timeoutMs = timeoutMs;
        c.attach = attach;
        c.dialogPolicy = dialogPolicy;
        c.allowedOrigins = allowedOrigins;
        c.deniedOrigins = deniedOrigins;
        c.dangerousPatterns = dangerousPatterns;
        c.evalEnabled = evalEnabled;
        c.auditEnabled = auditEnabled;
        c.siteLockTimeoutMs = siteLockTimeoutMs;
        c.downloadDir = downloadDir;
        c.screencast = screencast;
        c.batchMaxRows = batchMaxRows;
        c.batchRowTimeoutMs = batchRowTimeoutMs;
        c.batchRetries = batchRetries;
        c.agentCursorEnabled = agentCursorEnabled;
        c.postActionReadback = postActionReadback;
        c.truthReceiptEnabled = truthReceiptEnabled;
        c.truthReceiptStrict = truthReceiptStrict;
        c.truthReceiptMaxBodyChars = truthReceiptMaxBodyChars;
        c.closedLoopDiagnostics = closedLoopDiagnostics;
        c.mirrorFollowModel = mirrorFollowModel;
        c.mirrorFallbackFirstTab = mirrorFallbackFirstTab;
        c.takeoverPanelUnifiedResume = takeoverPanelUnifiedResume;
        c.auditUrlRedact = auditUrlRedact;
        c.mirrorReuseConnection = mirrorReuseConnection;
        c.mirrorByteBudgetEnabled = mirrorByteBudgetEnabled;
        c.mirrorFrameByteBudget = mirrorFrameByteBudget;
        c.mirrorByteBudgetIntervalMs = mirrorByteBudgetIntervalMs;
        c.newTabSwitchDefault = newTabSwitchDefault;
        c.tabMonitorNarrowing = tabMonitorNarrowing;
        c.actionAuditActualTargetUrl = actionAuditActualTargetUrl;
        c.disciplinePrompt = disciplinePrompt;
        c.fastLocatorTimeout = fastLocatorTimeout;
        c.siteQuickNoteEnabled = siteQuickNoteEnabled;
        c.siteMergeByDefault = siteMergeByDefault;
        c.screenshotJpegDefault = screenshotJpegDefault;
        c.macroPrecheck = macroPrecheck;
        c.skillAdminAppendEnabled = skillAdminAppendEnabled;
        c.siteTimeoutsEnabled = siteTimeoutsEnabled;
        c.tabLeaseAutoCreate = tabLeaseAutoCreate;
        c.preserveLeaseOnRebind = preserveLeaseOnRebind;
        c.tabLeaseEnforced = tabLeaseEnforced;
        c.maxTabLeases = maxTabLeases;
        c.lockMode = lockMode;
        c.sessionMonitorNarrowing = sessionMonitorNarrowing;
        c.switchTabTouchGlobalCurrent = switchTabTouchGlobalCurrent;
        c.scopedPageVersion = scopedPageVersion;
        c.openVerifyContent = openVerifyContent;
        c.auditActualTargetUrl = auditActualTargetUrl;
        c.takeoverUnifiedResume = takeoverUnifiedResume;
        c.takeoverTtlEnforced = takeoverTtlEnforced;
        c.userTakeoverScope = userTakeoverScope;
        c.steerGracefulAbort = steerGracefulAbort;
        c.steerAbortGraceMs = steerAbortGraceMs;
        c.receiptTimeoutPause = receiptTimeoutPause;
        c.reliabilityFastTimeout = reliabilityFastTimeout;
        c.tabAuditEnabled = tabAuditEnabled;
        c.fileReceiptEnabled = fileReceiptEnabled;
        c.fileHashLimitMb = fileHashLimitMb;
        c.fileStableWindowMs = fileStableWindowMs;
        c.targetPathEnabled = targetPathEnabled;
        c.coordinateFallbackEnabled = coordinateFallbackEnabled;
        c.cancelReceiptEnabled = cancelReceiptEnabled;
        c.siteManifestEnabled = siteManifestEnabled;
        c.siteManifestPublicKey = siteManifestPublicKey;
        c.virtualScrollHarvest = virtualScrollHarvest;
        c.multiWindowEnabled = multiWindowEnabled;
        c.blockGuideEnabled = blockGuideEnabled;
        return c;
    }

    /** 把 other 的字段覆盖到自己（保持对象引用不变，插件/管理器持有的仍是同一个实例） */
    public void copyFrom(BrowserConfig other) {
        if (other == null) return;
        this.enabled = other.enabled;
        this.path = other.path;
        this.port = other.port;
        this.userDataDir = other.userDataDir;
        this.headless = other.headless;
        this.timeoutMs = other.timeoutMs;
        this.attach = other.attach;
        this.dialogPolicy = other.dialogPolicy;
        this.allowedOrigins = other.allowedOrigins;
        this.deniedOrigins = other.deniedOrigins;
        this.dangerousPatterns = other.dangerousPatterns;
        this.evalEnabled = other.evalEnabled;
        this.auditEnabled = other.auditEnabled;
        this.siteLockTimeoutMs = other.siteLockTimeoutMs;
        this.downloadDir = other.downloadDir;
        this.screencast = other.screencast;
        this.batchMaxRows = other.batchMaxRows;
        this.batchRowTimeoutMs = other.batchRowTimeoutMs;
        this.batchRetries = other.batchRetries;
        this.agentCursorEnabled = other.agentCursorEnabled;
        this.postActionReadback = other.postActionReadback;
        this.truthReceiptEnabled = other.truthReceiptEnabled;
        this.truthReceiptStrict = other.truthReceiptStrict;
        this.truthReceiptMaxBodyChars = other.truthReceiptMaxBodyChars;
        this.closedLoopDiagnostics = other.closedLoopDiagnostics;
        this.mirrorFollowModel = other.mirrorFollowModel;
        this.mirrorFallbackFirstTab = other.mirrorFallbackFirstTab;
        this.takeoverPanelUnifiedResume = other.takeoverPanelUnifiedResume;
        this.auditUrlRedact = other.auditUrlRedact;
        this.mirrorReuseConnection = other.mirrorReuseConnection;
        this.mirrorByteBudgetEnabled = other.mirrorByteBudgetEnabled;
        this.mirrorFrameByteBudget = other.mirrorFrameByteBudget;
        this.mirrorByteBudgetIntervalMs = other.mirrorByteBudgetIntervalMs;
        this.newTabSwitchDefault = other.newTabSwitchDefault;
        this.tabMonitorNarrowing = other.tabMonitorNarrowing;
        this.actionAuditActualTargetUrl = other.actionAuditActualTargetUrl;
        this.disciplinePrompt = other.disciplinePrompt;
        this.fastLocatorTimeout = other.fastLocatorTimeout;
        this.siteQuickNoteEnabled = other.siteQuickNoteEnabled;
        this.siteMergeByDefault = other.siteMergeByDefault;
        this.screenshotJpegDefault = other.screenshotJpegDefault;
        this.macroPrecheck = other.macroPrecheck;
        this.skillAdminAppendEnabled = other.skillAdminAppendEnabled;
        this.siteTimeoutsEnabled = other.siteTimeoutsEnabled;
        this.tabLeaseAutoCreate = other.tabLeaseAutoCreate;
        this.preserveLeaseOnRebind = other.preserveLeaseOnRebind;
        this.tabLeaseEnforced = other.tabLeaseEnforced;
        this.maxTabLeases = other.maxTabLeases;
        this.lockMode = other.lockMode;
        this.sessionMonitorNarrowing = other.sessionMonitorNarrowing;
        this.switchTabTouchGlobalCurrent = other.switchTabTouchGlobalCurrent;
        this.scopedPageVersion = other.scopedPageVersion;
        this.openVerifyContent = other.openVerifyContent;
        this.auditActualTargetUrl = other.auditActualTargetUrl;
        this.takeoverUnifiedResume = other.takeoverUnifiedResume;
        this.takeoverTtlEnforced = other.takeoverTtlEnforced;
        this.userTakeoverScope = other.userTakeoverScope;
        this.steerGracefulAbort = other.steerGracefulAbort;
        this.steerAbortGraceMs = other.steerAbortGraceMs;
        this.receiptTimeoutPause = other.receiptTimeoutPause;
        this.reliabilityFastTimeout = other.reliabilityFastTimeout;
        this.tabAuditEnabled = other.tabAuditEnabled;
        this.fileReceiptEnabled = other.fileReceiptEnabled;
        this.fileHashLimitMb = other.fileHashLimitMb;
        this.fileStableWindowMs = other.fileStableWindowMs;
        this.targetPathEnabled = other.targetPathEnabled;
        this.coordinateFallbackEnabled = other.coordinateFallbackEnabled;
        this.cancelReceiptEnabled = other.cancelReceiptEnabled;
        this.siteManifestEnabled = other.siteManifestEnabled;
        this.siteManifestPublicKey = other.siteManifestPublicKey;
        this.virtualScrollHarvest = other.virtualScrollHarvest;
        this.multiWindowEnabled = other.multiWindowEnabled;
        this.blockGuideEnabled = other.blockGuideEnabled;
        this.multiWindowEnabled = other.multiWindowEnabled;
        this.blockGuideEnabled = other.blockGuideEnabled;
        publishGlobals();
    }

    /** 内置技能与子 Agent 提示词读取的静态副本同步 */
    public void publishGlobals() {
        com.minion.core.skills.BuiltinSkills.disciplinePrompt = disciplinePrompt;
        com.minion.core.skills.BuiltinSkills.fastLocatorTimeout = fastLocatorTimeoutEnabled();
        com.minion.core.tools.skills.SkillAdminTool.appendEnabled = skillAdminAppendEnabled;
    }

    /** 定位短超时是否生效：fastLocatorTimeout 与 reliabilityFastTimeout 配套 AND，任一关掉都回 10000 毫秒 */
    public boolean fastLocatorTimeoutEnabled() { return fastLocatorTimeout && reliabilityFastTimeout; }

    /** 审计 / 回执记动作页真实地址是否生效：actionAuditActualTargetUrl 与 auditActualTargetUrl 配套 AND，任一关掉都回 2.4.40 口径 */
    public boolean auditActualTargetUrlEnabled() { return actionAuditActualTargetUrl && auditActualTargetUrl; }

    /** 浏览器调用在执行守卫里怎么上锁：只有显式写 globalLegacy 才回全局锁，别的值（含手改写错的）都按页签分条带 */
    public boolean tabStripeLock() { return !"globalLegacy".equals(lockMode == null ? "" : lockMode.trim()); }
    /** 用户接管的作用域：只有显式写 browser 才停整个浏览器，别的值都只停被接管那个对话的页签 */
    public boolean takeoverStopsWholeBrowser() { return "browser".equals(userTakeoverScope == null ? "" : userTakeoverScope.trim()); }
    /** 专属页签上限，收进 1–32；手改写成 0 或负数按默认 6 */
    public int maxTabLeasesClamped() { return maxTabLeases <= 0 ? 6 : Math.max(1, Math.min(32, maxTabLeases)); }
    /** 软退出窗口（毫秒），收进 0–5000 */
    public int steerAbortGraceClamped() { return Math.max(0, Math.min(5000, steerAbortGraceMs)); }
}
