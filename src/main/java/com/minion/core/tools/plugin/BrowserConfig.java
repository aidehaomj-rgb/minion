package com.minion.core.tools.plugin;

/**
 * 浏览器插件配置（tools.json 的 browser 段）。
 * 字段名即 JSON 键名；默认值就是 tools.json 首次生成时的内容。
 * 与 config.properties 完全解耦——不读也不写 browser.* 键。
 */
public class BrowserConfig {
    public boolean enabled = false;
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
    }
}
