package com.minion.core.tools.plugin;

import com.minion.core.tools.browser.BrowserAudit;
import com.minion.core.tools.browser.BrowserPolicy;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.SiteLockManager;

import java.nio.file.Paths;

/**
 * 浏览器运行期句柄：持有当前 BrowserSession（懒建，构造对象不拉 Chrome 进程，
 * 真正启动发生在首次 CDP 调用 ChromeLauncher.pageEndpoint()）。
 * 工具对象持有本类引用而非 BrowserSession —— 配置改动 reconfigure 重建后，
 * 各会话 registry 里的浏览器工具无需替换，下一次调用自动用新 session。
 */
public class BrowserManager {

    /** 未就绪（未配置 path）时 4 个浏览器工具共用的指引文案 */
    public static final String NOT_READY =
            "浏览器未就绪：请在 设置 → 插件与工具 → 浏览器操作 → 配置 中填写浏览器路径";

    private BrowserConfig config;
    private ChromeLauncher launcher;
    private BrowserSession session;
    /** 浏览器动作审计（内网浏览器方案 BR8）：BrowserPlugin 建工具时绑上；没绑就不记 */
    private volatile BrowserAudit audit;
    /** ofSession 构造的固定注入模式（测试用）：reconfigure/shutdown 无操作 */
    private final boolean fixed;

    public BrowserManager(BrowserConfig config) {
        this.config = config == null ? new BrowserConfig() : config;
        this.fixed = false;
    }

    private BrowserManager(BrowserSession fixedSession) {
        this.config = new BrowserConfig();
        this.session = fixedSession;
        this.fixed = true;
    }

    /** 固定 session 注入（测试用）：session() 恒返回它 */
    public static BrowserManager ofSession(BrowserSession s) { return new BrowserManager(s); }

    /** 当前配置（GUI 弹窗预填、SessionManager 判断是否装配用） */
    public BrowserConfig config() { return config; }

    /** 绑上审计（BrowserPlugin 建工具时调；测试里指向临时目录）。只记一个引用，不建目录、不建文件 */
    public void bindAudit(BrowserAudit audit) { this.audit = audit; }

    /** 现在该往哪记：没绑、或者 tools.json 里 browser.auditEnabled=false = null（不记）。开关每次都现看，改了配置不用重建工具 */
    public BrowserAudit audit() { return config.auditEnabled ? audit : null; }

    /** 绑着的那个审计，不管开关（BrowserDebug audit 看最近记录用：关掉开关之后之前的记录还看得到） */
    public BrowserAudit boundAudit() { return audit; }

    /** Chrome 在 /json/version 里自己报的版本（如 109.0.5414.120）；这次运行还没有连过 Chrome、或这里是固定注入时为 null。
     *  只读内存里的一个字段，界面线程上调也不卡（探测—— {@code ChromeLauncher.detect()}——要问注册表，别在界面线程上调） */
    public synchronized String reportedVersion() { return launcher == null ? null : launcher.reportedVersion(); }

    /** 当前会话；没配置（既不是附着模式、path 又为空）返回 null，工具据此回 NOT_READY */
    public synchronized BrowserSession session() {
        if (fixed) return session;
        String path = config.path == null ? "" : config.path.trim();
        if (path.isEmpty() && !config.attach) return null;
        if (session == null) {
            launcher = new ChromeLauncher(path, config.port, Paths.get(config.userDataDir),
                    config.headless, config.timeoutMs, config.attach);
            session = new BrowserSession(launcher, new CdpClient(10000, config.timeoutMs));
            session.setDialogPolicy(config.dialogPolicy);   // 页面弹窗：停下来问，还是替用户点确定 / 取消
            session.setPolicy(BrowserPolicy.parse(config.allowedOrigins, config.deniedOrigins, config.dangerousPatterns));   // 站点策略 / 危险动作（BR8）
            // 站点并发锁（内网浏览器方案 BR10）：整个 JVM 共用的那一份，各会话都挂在它上面；等多久按 tools.json（0 = 不加锁）
            session.setSiteLock(SiteLockManager.shared(), config.siteLockTimeoutMs);
            // 下载动作不带 path 时的目录（内网浏览器方案 BR11）：tools.json 的 browser.downloadDir，空 = 工作区下的 browser-downloads
            session.setDefaultDownloadDir(config.downloadDir);
        }
        return session;
    }

    /**
     * 配置变更：关掉 minion 自启的 Chrome（当前已打开页面会丢失），下次 session() 按新配置懒建。
     * 复用外部 Chrome 实例时 launcher.stop() 是空操作（process 为 null），只断开自己的调试连接。
     */
    public synchronized void reconfigure(BrowserConfig next) {
        if (fixed) return;
        if (next != null) config.copyFrom(next);
        stopLauncher();
        dropSession();
    }

    /** 退出钩子调用 */
    public synchronized void shutdown() {
        if (fixed) return;
        stopLauncher();
        dropSession();
    }

    private void dropSession() {
        if (session != null) {
            try { session.close(); } catch (RuntimeException ignored) { }
            session = null;
        }
    }

    private void stopLauncher() {
        if (launcher != null) {
            launcher.stop();
            launcher = null;
        }
    }
}
