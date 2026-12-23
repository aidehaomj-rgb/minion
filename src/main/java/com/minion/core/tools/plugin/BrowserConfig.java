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
    }
}
