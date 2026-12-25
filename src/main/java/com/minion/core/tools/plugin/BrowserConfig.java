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
    /** 审计和回执记动作真正执行的那个页签和它当时的地址（默认 true）；false = 恢复 2.4.40 的取法（调用结束后会话当前页面的地址） */
    public boolean actionAuditActualTargetUrl = true;
    /** browser-automation 技能和 browser 子 Agent 提示词带操作纪律（快照是事实源、定位唯一、短超时、不原样重放等；默认 true）；false = 2.4.40 的原文 */
    public boolean disciplinePromptV2 = true;
    /** 定位 / 点击 / 等待类动作没带 timeoutMs 时默认 3000 毫秒（默认 true）；false = 恢复 10000 毫秒。显式传了 timeoutMs 和站点档案里的默认超时都优先于它 */
    public boolean fastLocatorTimeout = true;
    /** site_save 的 quickNote：只给已有档案追加备注、而且当前页面就在这个站点上时不用确认卡（默认 true）；false = 所有 site_save 一律走确认 */
    public boolean siteQuickNoteEnabled = true;
    /** site_save 默认按 key 合并 paths / selectors、备注带日期追加（默认 true）；false = 恢复 2.4.40 的整项替换（调用时带 mode=replace 也是整项替换） */
    public boolean siteMergeByDefault = true;
    /** 截图默认格式：false（默认）= PNG；true = 没显式传 format、而且 path 不是 .png 结尾时存成 JPEG */
    public boolean screenshotJpegDefault = false;
    /** batch / flow_run 发出第一条命令之前先静态预检每一步（动作合不合法、该带 selector 的带没带、有没有写进批里的副作用动作；默认 true）；false = 只做原有的校验 */
    public boolean macroPrecheckV2 = true;
    /** SkillAdmin 的 update 带 section 时按小节追加、不整篇覆盖（默认 true）；false = 按小节追加不启用，带了 section 直接拒绝 */
    public boolean skillAdminAppendEnabled = true;
    /** 没带 timeoutMs 的动作优先用站点档案里的默认超时（timeouts，默认 true）；false = 忽略档案里的 timeouts */
    public boolean siteTimeoutsEnabled = true;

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
        c.postActionReadback = postActionReadback;
        c.closedLoopDiagnostics = closedLoopDiagnostics;
        c.agentCursorEnabled = agentCursorEnabled;
        c.newTabSwitchDefault = newTabSwitchDefault;
        c.tabMonitorNarrowing = tabMonitorNarrowing;
        c.actionAuditActualTargetUrl = actionAuditActualTargetUrl;
        c.disciplinePromptV2 = disciplinePromptV2;
        c.fastLocatorTimeout = fastLocatorTimeout;
        c.siteQuickNoteEnabled = siteQuickNoteEnabled;
        c.siteMergeByDefault = siteMergeByDefault;
        c.screenshotJpegDefault = screenshotJpegDefault;
        c.macroPrecheckV2 = macroPrecheckV2;
        c.skillAdminAppendEnabled = skillAdminAppendEnabled;
        c.siteTimeoutsEnabled = siteTimeoutsEnabled;
        c.mirrorFollowModel = mirrorFollowModel;
        c.mirrorFallbackFirstTab = mirrorFallbackFirstTab;
        c.takeoverPanelUnifiedResume = takeoverPanelUnifiedResume;
        c.auditUrlRedact = auditUrlRedact;
        c.mirrorReuseConnection = mirrorReuseConnection;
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
        this.postActionReadback = other.postActionReadback;
        this.closedLoopDiagnostics = other.closedLoopDiagnostics;
        this.agentCursorEnabled = other.agentCursorEnabled;
        this.newTabSwitchDefault = other.newTabSwitchDefault;
        this.tabMonitorNarrowing = other.tabMonitorNarrowing;
        this.actionAuditActualTargetUrl = other.actionAuditActualTargetUrl;
        this.disciplinePromptV2 = other.disciplinePromptV2;
        this.fastLocatorTimeout = other.fastLocatorTimeout;
        this.siteQuickNoteEnabled = other.siteQuickNoteEnabled;
        this.siteMergeByDefault = other.siteMergeByDefault;
        this.screenshotJpegDefault = other.screenshotJpegDefault;
        this.macroPrecheckV2 = other.macroPrecheckV2;
        this.skillAdminAppendEnabled = other.skillAdminAppendEnabled;
        this.siteTimeoutsEnabled = other.siteTimeoutsEnabled;
        publishGlobals();
    }
    /**
     * 内置技能 browser-automation、browser 子 Agent 提示词和 SkillAdmin 拿不到配置实例，读的是各自类里的静态副本：
     * 设置页保存（{@link #copyFrom}）和带管理器的 BrowserActionTool 建出来的时候各同步一次。
     */
    public void publishGlobals() {
        com.minion.core.skills.BuiltinSkills.disciplinePromptV2 = disciplinePromptV2;
        com.minion.core.skills.BuiltinSkills.fastLocatorTimeout = fastLocatorTimeout;
        com.minion.core.tools.skills.SkillAdminTool.appendEnabled = skillAdminAppendEnabled;
        this.mirrorFollowModel = other.mirrorFollowModel;
        this.mirrorFallbackFirstTab = other.mirrorFallbackFirstTab;
        this.takeoverPanelUnifiedResume = other.takeoverPanelUnifiedResume;
        this.auditUrlRedact = other.auditUrlRedact;
        this.mirrorReuseConnection = other.mirrorReuseConnection;
    }
}
