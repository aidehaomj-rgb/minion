package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chrome 进程管理:优先复用已在调试端口监听的实例,否则拉起新进程(有头/无头)。
 * 就绪判定:轮询 http://127.0.0.1:port/json 直至返回页面端点。
 * 附着模式(attachOnly)只复用、绝不启动:用户用自己的 Chrome 登完 UKey/SSO 后由 minion 接管。
 * 「启动浏览器」按钮是个例外,而且是用户亲手点的:{@link #launchAttach()} 起一个有界面、可附着的实例给用户登录用(内网浏览器方案 BR9,2026-12-15)。
 *
 * <p>探测与版本（内网浏览器方案 BR1，2026-12-15）：{@link #detect()} 找 Chrome 并读出版本——路径依次看系统属性
 * {@code minion.browser.chrome}（测试时指向别的版本）、注册表 App Paths（HKCU、HKLM 与它的 32 位视图）、常见安装位置；
 * 版本依次看注册表 BLBeacon、chrome.exe 旁边的版本文件夹，连上之后以 {@code /json/version} 里 Chrome 自己报的为准
 * （{@link #reportedVersion()}）。内网基线是 Chrome 109：比它老的只给警告（{@link Detection#outdated()}），
 * 不自动下载、不升级。</p>
 */
public class ChromeLauncher {

    private final String chromePath;   // 空 = 自动探测
    private final int port;
    private final Path userDataDir;
    private final boolean headless;
    private final int readyTimeoutMs;
    private final boolean attachOnly;
    private Process process;
    /** minion 自己启动 Chrome 之后要做的事（主窗口把它的窗口放到自己后面）；null = 没人关心 */
    private volatile Consumer<Process> afterLaunch;
    /** 连上之后 Chrome 自己报的版本（/json/version 的 Browser 字段，如 109.0.5414.120）；没连过为 null */
    private volatile String reportedVersion;

    /**
     * 让页面在窗口被别的窗口完全挡住、或者在后台时照常出画面：Chrome 默认把这种窗口当成「看不见」，停掉画面、定时器降速，
     * 右侧「浏览器」面板就只剩一句截图超时（2026-12-18）。三条启动路径（minion 自己启动、「启动浏览器」、给用户复制的那一行）都带上；
     * 和 Puppeteer / Playwright 启动有界面的 Chrome 时的默认参数是同一组，无头模式带上也无妨。
     * 最小化的窗口不受它影响：Chrome 不给最小化的窗口出画面，只能把窗口还原（面板上的「显示窗口」）。
     */
    static final List<String> KEEP_RENDERING_FLAGS = Collections.unmodifiableList(Arrays.asList(
            "--disable-backgrounding-occluded-windows", "--disable-renderer-backgrounding",
            "--disable-background-timer-throttling", "--disable-features=CalculateNativeWinOcclusion"));
    /** 与常见 CDP 客户端保持同一启动形态；不承诺绕过门户、SSO 或风控。 */
    public static final String AUTOMATION_COMPAT_FLAG = "--disable-blink-features=AutomationControlled";
    private static List<String> chromeFlags() {
        List<String> flags = new ArrayList<String>(KEEP_RENDERING_FLAGS);
        flags.add(AUTOMATION_COMPAT_FLAG);
        return flags;
    }

    public ChromeLauncher(String chromePath, int port, Path userDataDir,
                          boolean headless, int readyTimeoutMs) {
        this(chromePath, port, userDataDir, headless, readyTimeoutMs, false);
    }

    public ChromeLauncher(String chromePath, int port, Path userDataDir,
                          boolean headless, int readyTimeoutMs, boolean attachOnly) {
        this.chromePath = chromePath;
        this.port = port;
        this.userDataDir = userDataDir;
        this.headless = headless;
        this.readyTimeoutMs = readyTimeoutMs;
        this.attachOnly = attachOnly;
    }

    /** 附着模式:端口上没有可附着的实例时直接报错,不启动新进程(新进程也没有用户的登录态) */
    public boolean attachOnly() { return attachOnly; }

    /** Chrome 在 /json/version 里自己报的版本；这次运行还没有连过 Chrome 时是 null（不是探测出来的那个版本） */
    public String reportedVersion() { return reportedVersion; }

    /**
     * 确保 Chrome 就绪并返回页面调试端点 ws://.../devtools/page/<id>;失败抛 IOException
     * (保留给直连单个页面的老路径;新代码优先用 {@link #browserEndpoint()})
     */
    public String pageEndpoint() throws Exception {
        // 1. 端口已有调试服务?直接复用(避免重复拉起进程)
        String json = fetchJsonList();
        if (json != null) {
            String ep = pageEndpoint(json);
            if (ep != null) return ep;
        }
        if (attachOnly) throw new IOException(noAttachableInstance());
        // 2. 启动新实例
        startChrome();
        // 3. 轮询就绪
        long deadline = System.currentTimeMillis() + readyTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
            String j = fetchJsonList();
            if (j != null) {
                String ep = pageEndpoint(j);
                if (ep != null) return ep;
            }
        }
        throw new IOException("Chrome 启动超时(端口 " + port + "),请检查 设置 → 插件与工具 → 浏览器操作 → 配置 中的浏览器路径");
    }

    /**
     * 端口上已经有 Chrome 在监听时返回浏览器级调试端点；没有返回 null。只查询，绝不启动 Chrome
     * （内网浏览器方案 BR13：镜像面板靠它知道「Chrome 起来了没有」，不能因为打开面板就把浏览器拉起来）。
     */
    public String browserEndpointIfRunning() {
        String json = fetchJson("json/version");
        if (json == null) return null;
        noteReportedVersion(json);   // 面板的状态行要显示「Chrome 109 · 已连接」：查到端口上有 Chrome 就顺手记下它报的版本
        return browserEndpoint(json);
    }

    /**
     * 浏览器级调试端点 ws://.../devtools/browser/<id>:一条连接上用 Target.attachToTarget 扁平化附着多个页签。
     * 端口上已有实例(用户手工起的或 minion 早先起的)直接复用;附着模式下没有就报错;否则启动后轮询。
     */
    public String browserEndpoint() throws Exception {
        String json = fetchJson("json/version");
        noteReportedVersion(json);
        String endpoint = browserEndpoint(json);
        if (endpoint != null) return endpoint;
        if (attachOnly) throw new IOException(noAttachableInstance());
        startChrome();
        long deadline = System.currentTimeMillis() + readyTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
            json = fetchJson("json/version");
            noteReportedVersion(json);
            endpoint = browserEndpoint(json);
            if (endpoint != null) return endpoint;
        }
        throw new IOException("Chrome 启动超时(端口 " + port + "),请检查 设置 → 插件与工具 → 浏览器操作 → 配置 中的浏览器路径");
    }

    private void startChrome() throws IOException {
        String chrome = chromePath != null && !chromePath.isEmpty() ? chromePath : findChrome();
        if (chrome == null) {
            throw new IOException("未找到 Chrome,请在 设置 → 插件与工具 → 浏览器操作 → 配置 中填写浏览器路径");
        }
        final Process started = spawner.start(buildCommand(chrome));
        process = started;
        drainOutput(started);
        // 告诉一声「minion 自己起了一个 Chrome」：主窗口把它的窗口放到自己后面，页面在右侧面板里看（2026-12-18 用户要求）。
        // 「启动浏览器」不走这里——那个窗口本来就是给人登录用的
        Consumer<Process> hook = afterLaunch;
        if (hook != null) try { hook.accept(started); } catch (RuntimeException ignored) { /* 窗口管不了不影响用浏览器 */ }
    }

    /** 登记「minion 自己启动 Chrome 之后」要做的事，给了刚起出来的进程（{@link #launchAttach()} 不算）；链式写法 */
    public ChromeLauncher afterLaunch(Consumer<Process> hook) { this.afterLaunch = hook; return this; }

    /** Chrome 命令行(包内可见,测试用) */
    List<String> buildCommand(String chrome) {
        List<String> cmd = new ArrayList<String>();
        cmd.add(chrome);
        cmd.add("--remote-debugging-port=" + port);
        cmd.add("--user-data-dir=" + userDataDir.toAbsolutePath());
        cmd.add("--no-first-run");
        cmd.add("--no-default-browser-check");
        cmd.addAll(chromeFlags());
        if (headless) cmd.add("--headless=new"); // 109 的 new headless 模式(旧模式在 109 已弃用)
        return cmd;
    }

    /**
     * 给用户看的「自己启动一个可附着的 Chrome」命令行(配置弹窗里的快捷指引)。
     * 独立用户数据目录:与日常 Chrome 实例互不干扰,登录态(UKey/SSO Cookie)留在该目录里可复用。
     */
    public static String attachCommand(String chrome, int port, String userDataDir) {
        String dir = userDataDir == null || userDataDir.trim().isEmpty() ? "./.minion/browser-profile" : userDataDir.trim();
        return "\"" + chrome + "\" --remote-debugging-port=" + port + " --user-data-dir=\"" + dir + "\" " + String.join(" ", chromeFlags());
    }

    /** 真正去起进程的那一下（测试换成不真起进程的替身）；默认就是 ProcessBuilder */
    interface Spawner { Process start(List<String> command) throws IOException; }
    private Spawner spawner = command -> new ProcessBuilder(command).redirectErrorStream(true).start();
    /** 换掉起进程的那一下（测试用） */
    ChromeLauncher withSpawner(Spawner replacement) { spawner = replacement; return this; }
    /** 路径栏空着时自己找 Chrome（测试可以换成固定答案） */
    String detectChrome() { return findChrome(); }

    /**
     * 启动一个给人用的、可附着的 Chrome（内网浏览器方案 BR9）：有界面（要在里面手工登录 UKey / SSO）、带调试端口和独立用户数据目录
     * （和 {@link #attachCommand} 给的那一行一样），等到 /json/version 就绪。端口上已经有实例就不启动，回 false。
     * 只由用户在配置弹窗里点「启动浏览器」才调——附着模式下 minion 自己永不启动浏览器（{@link #browserEndpoint()} 遇到空端口只报错）。
     * 启动出来的就是用户自己的浏览器：配置弹窗用完不要调 {@link #stop()}（它会结束这个进程）。
     *
     * @return true = 这次启动了新进程；false = 端口上本来就有，没启动
     */
    public boolean launchAttach() throws Exception { return launchAttach(false); }

    /** 同上；{@code headless} 只给测试用（不弹真窗口） */
    boolean launchAttach(boolean headless) throws Exception {
        String json = fetchJson("json/version");
        noteReportedVersion(json);
        if (browserEndpoint(json) != null) return false;
        String chrome = chromePath != null && !chromePath.isEmpty() ? chromePath : detectChrome();
        if (chrome == null) {
            throw new IOException("未找到 Chrome,请在 设置 → 插件与工具 → 浏览器操作 → 配置 中填写浏览器路径");
        }
        final Process started = spawner.start(attachCommand(chrome, headless));
        process = started;
        drainOutput(started);
        long deadline = System.currentTimeMillis() + readyTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
            if (!started.isAlive()) {
                process = null;
                throw new IOException("Chrome 启动后马上退出了（退出码 " + exitCode(started) + "）；请检查浏览器路径，"
                        + "以及用户数据目录是不是正被另一个 Chrome 用着（关掉它，或者换一个目录）");
            }
            json = fetchJson("json/version");
            noteReportedVersion(json);
            if (browserEndpoint(json) != null) return true;
        }
        throw new IOException("Chrome 已启动，但 " + readyTimeoutMs + " ms 内调试端口 " + port + " 没有就绪；稍后点「测试连接」再看");
    }

    /** 给人用的那个实例的命令行：有界面、调试端口、独立用户数据目录（配置弹窗显示、测试核对都用它） */
    public List<String> attachCommand(String chrome) { return attachCommand(chrome, false); }

    /** 同上；{@code headless} 只给测试用（不弹真窗口），包内可见 */
    List<String> attachCommand(String chrome, boolean headless) {
        List<String> cmd = new ArrayList<String>();
        cmd.add(chrome);
        cmd.add("--remote-debugging-port=" + port);
        cmd.add("--user-data-dir=" + (userDataDir == null ? Paths.get("./.minion/browser-profile") : userDataDir).toAbsolutePath());
        cmd.add("--no-first-run");
        cmd.add("--no-default-browser-check");
        cmd.addAll(chromeFlags());
        if (headless) cmd.add("--headless=new");
        return cmd;
    }

    /** 没人读的管道写满了会把 Chrome 卡住：起一个守护线程把它的输出读掉丢掉（不落盘） */
    private static void drainOutput(final Process started) {
        Thread drain = new Thread(() -> {
            try (InputStream in = started.getInputStream()) {
                byte[] buffer = new byte[4096];
                while (in.read(buffer) >= 0) { }
            } catch (IOException closed) { }
        }, "minion-browser-chrome-output");
        drain.setDaemon(true);
        drain.start();
    }

    private static String exitCode(Process finished) {
        try { return String.valueOf(finished.exitValue()); }
        catch (IllegalThreadStateException stillRunning) { return "未知"; }
    }

    private String noAttachableInstance() {
        String chrome = chromePath != null && !chromePath.isEmpty() ? chromePath : findChrome();
        String command = chrome == null ? "<chrome.exe 路径>"
                : attachCommand(chrome, port, userDataDir == null ? null : userDataDir.toAbsolutePath().toString());
        return "端口 " + port + " 上没有可附着的 Chrome。请先手工启动带调试端口的 Chrome(登录态留在这个用户数据目录里):\n"
                + command + "\n启动后在 设置 → 插件与工具 → 浏览器操作 → 配置 里点「连接测试」;minion 不会替你启动(附着模式)";
    }

    /** 从 /json/version 响应取浏览器级 webSocketDebuggerUrl;没有/解析失败返回 null */
    static String browserEndpoint(String json) {
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            if (o.has("webSocketDebuggerUrl") && !o.get("webSocketDebuggerUrl").isJsonNull()) {
                String url = o.get("webSocketDebuggerUrl").getAsString();
                return url.startsWith("ws") ? url : null;
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** /json/version 响应里 Chrome 自己报的版本（Browser 字段形如 Chrome/109.0.5414.120、HeadlessChrome/109.…）；没有返回 null */
    static String reportedVersionOf(String json) {
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            if (!o.has("Browser") || o.get("Browser").isJsonNull()) return null;
            String browser = o.get("Browser").getAsString();
            int slash = browser.lastIndexOf('/');
            return slash < 0 || slash == browser.length() - 1 ? null : browser.substring(slash + 1);
        } catch (Exception notJson) { return null; }
    }

    private void noteReportedVersion(String json) {
        String version = json == null ? null : reportedVersionOf(json);
        if (version != null) reportedVersion = version;
    }

    /** 从 /json 列表响应取第一个 type=page 的 webSocketDebuggerUrl;无 page/解析失败返回 null */
    static String pageEndpoint(String json) {
        try {
            JsonArray arr = JsonParser.parseString(json).getAsJsonArray();
            for (JsonElement e : arr) {
                JsonObject o = e.getAsJsonObject();
                if ("page".equals(o.get("type").getAsString())
                        && o.has("webSocketDebuggerUrl")) {
                    return o.get("webSocketDebuggerUrl").getAsString();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** 查询调试端口 /json 列表;未监听/连接失败返回 null */
    String fetchJsonList() {
        return fetchJson("json");
    }

    /** 查询调试端点的 HTTP 接口;未监听/连接失败返回 null */
    String fetchJson(String path) {
        try {
            OkHttpClient client = new OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .build();
            Response r = client.newCall(new Request.Builder()
                    .url("http://127.0.0.1:" + port + "/" + path).build()).execute();
            return r.body() != null ? r.body().string() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** 当前 Chrome 的标签页 JSON；BrowserSession 用于标签页管理。 */
    String pagesJson() throws IOException {
        String json = fetchJsonList();
        if (json == null) throw new IOException("Chrome 调试端口不可用");
        return json;
    }

    // ==================== 探测与版本（内网浏览器方案 BR1，2026-12-15） ====================

    /** 内网基线：Chrome 109（Win7 上能装的最后一个正式版）。比它老的只给警告，不拦 */
    static final int BASELINE_MAJOR = 109;
    /** 测试时指向别的 Chrome（比如 109 便携版）：chrome.exe 的完整路径；文件不存在就当没设 */
    static final String CHROME_PROPERTY = "minion.browser.chrome";
    private static final String APP_PATHS = "\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\chrome.exe";
    private static final String BEACON = "\\SOFTWARE\\Google\\Chrome\\BLBeacon";
    /** 没找到 Chrome 时顺带看一眼的 Edge（Chromium 内核、同一套 CDP）：只在提示里告诉用户它在哪，不自动选它 */
    private static final String EDGE_PATHS = "\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\msedge.exe";
    private static final Pattern VERSION = Pattern.compile("\\d+(\\.\\d+){0,3}");
    private static final Pattern REGISTRY_LINE = Pattern.compile("^(.*?)\\s+(REG_[A-Z_]+)\\s+(.*)$");
    /** 注册表查询的结果（没有的记成空串）：一次进程里注册表不会变，不必每次都去问 reg.exe */
    private static final ConcurrentMap<String, String> REGISTRY = new ConcurrentHashMap<String, String>();

    /** 一次探测的结果：找到了哪个 Chrome、版本是多少、各自从哪来的 */
    public static final class Detection {
        /** chrome.exe 的完整路径；没找到 = null */
        public final String path;
        /** 探测出来的版本；不知道 = null */
        public final String version;
        public final String pathSource;
        public final String versionSource;
        /** 没找到 Chrome 时：本机的 Edge 在哪（只给提示，minion 不会自动用它）；没有 = null */
        public final String alternative;

        Detection(String path, String version, String pathSource, String versionSource, String alternative) {
            this.path = path;
            this.version = version;
            this.pathSource = pathSource;
            this.versionSource = versionSource;
            this.alternative = alternative;
        }

        /** 已经知道路径和版本时拼给人看的那一句（配置弹窗、状态栏用；不探测） */
        public static Detection known(String path, String version) { return new Detection(path, version, "", "", null); }

        /** 什么都没探到（或者根本没有去探）：给「调用方没给结果」的场合当返回值，免得传 null */
        public static final Detection NONE = new Detection(null, null, "", "", null);

        public boolean found() { return path != null; }
        /** 比 109 还老。版本不知道的不算老——不乱警告 */
        public boolean outdated() { return version != null && olderThan(version, BASELINE_MAJOR); }
        /** 给人看的一句 */
        public String summary() {
            if (path == null) return "未找到 Chrome（点「浏览…」选择 chrome.exe）";
            String name = version == null ? "Chrome（版本未知）" : "Chrome " + version;
            return name + (outdated() ? "，低于内网基线 109，部分能力可能缺" : "") + "：" + path;
        }
        @Override public String toString() { return summary(); }
    }

    /** 探测时要看的「外面」：正式版看文件系统、环境变量、系统属性和注册表；测试换成假的 */
    public interface Probes {
        boolean isFile(String path);
        String env(String name);
        String property(String name);
        /** 注册表里的一个值；key 形如 {@code HKLM\SOFTWARE\…}，value 为空串 = 默认值；没有（或不是 Windows）= null */
        String registry(String key, String value);
        /** 一个目录下的子目录名（不递归）；目录不存在 = 空表 */
        List<String> directories(String dir);
    }

    static final Probes SYSTEM = new Probes() {
        @Override public boolean isFile(String path) { return new File(path).isFile(); }
        @Override public String env(String name) { return System.getenv(name); }
        @Override public String property(String name) { return System.getProperty(name); }
        @Override public String registry(String key, String value) { return registryValue(key, value); }
        @Override public List<String> directories(String dir) {
            String[] names = new File(dir).isDirectory() ? new File(dir).list() : null;
            return names == null ? Collections.<String>emptyList() : Arrays.asList(names);
        }
    };

    /** 探测这台机器上的 Chrome 与它的版本（每次都重新看文件；注册表的结果有缓存，调多少次都不贵） */
    public static Detection detect() { return detect(SYSTEM); }

    /** 换一组「外面」来探测：正式版用 {@link #detect()}；给测试替身和「只说有没有 Edge」的提示用 */
    public static Detection detect(Probes probes) {
        // ---- 路径：系统属性 → HKCU App Paths → 用户目录里的常见位置 → HKLM App Paths（64 位与 32 位视图）→ Program Files
        String path = null, source = null;
        String override = trimToNull(probes.property(CHROME_PROPERTY));
        if (override != null) {
            if (probes.isFile(override)) { path = override; source = "系统属性 " + CHROME_PROPERTY; }
            else com.minion.core.diagnostics.DiagnosticLog.warn("browser",
                    "系统属性 " + CHROME_PROPERTY + " 指向的文件不存在，按自动探测处理: " + override);
        }
        String userDir = probes.env("LOCALAPPDATA");
        List<String[]> candidates = new ArrayList<String[]>();
        candidates.add(new String[]{"HKCU" + APP_PATHS, "注册表 App Paths（当前用户）"});
        if (userDir != null && !userDir.trim().isEmpty())
            candidates.add(new String[]{userDir + "\\Google\\Chrome\\Application\\chrome.exe", "常见安装位置（当前用户）"});
        candidates.add(new String[]{"HKLM" + APP_PATHS, "注册表 App Paths（本机）"});
        candidates.add(new String[]{"HKLM\\SOFTWARE\\WOW6432Node" + APP_PATHS, "注册表 App Paths（32 位视图）"});
        candidates.add(new String[]{"C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe", "常见安装位置"});
        candidates.add(new String[]{"C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe", "常见安装位置"});
        for (String[] candidate : candidates) {
            if (path != null) break;
            String found = candidate[0].startsWith("HK") ? probes.registry(candidate[0], "") : candidate[0];
            // 注册表里的记录可能是旧的：文件不在就不认
            if (found != null && !found.trim().isEmpty() && probes.isFile(found.trim())) { path = found.trim(); source = candidate[1]; }
        }
        if (path == null) return notFound(probes);

        // ---- 版本：注册表 BLBeacon → chrome.exe 旁边的版本文件夹
        String version = null, versionSource = "";
        String beacon = firstNonNull(probes.registry("HKCU" + BEACON, "version"), probes.registry("HKLM" + BEACON, "version"));
        if (beacon != null && VERSION.matcher(beacon.trim()).matches()) { version = beacon.trim(); versionSource = "注册表 BLBeacon"; }
        if (version == null) {
            File exe = new File(path);
            File parent = exe.getParentFile();
            if (parent != null) {
                version = newestVersionFolder(probes.directories(parent.getAbsolutePath()));
                if (version != null) versionSource = "安装目录里的版本文件夹";
            }
        }
        String line = "探测到 " + (version == null ? "Chrome（版本未知）" : "Chrome " + version) + "：" + path
                + "（路径来自" + source + (versionSource.isEmpty() ? "" : "；版本来自" + versionSource) + "）";
        // detect() 会被反复调（配置弹窗每敲一个字都重算启动命令）：结果没变就不再记一遍
        if (!line.equals(loggedDetection)) { loggedDetection = line; com.minion.core.diagnostics.DiagnosticLog.info("browser", line); }
        return new Detection(path, version, source, versionSource, null);
    }

    private static volatile String loggedDetection = "";
    /** 「没找到」在 loggedDetection 里的记号（和「还没记过」的空串区分开） */
    private static final String NONE = "(none)";

    /** 没找到 Chrome 时也记一次（同样只在变化时记）；顺带看一眼本机有没有 Edge，给提示用 */
    private static Detection notFound(Probes probes) {
        if (!NONE.equals(loggedDetection)) { loggedDetection = NONE; com.minion.core.diagnostics.DiagnosticLog.info("browser", "没有探测到 Chrome"); }
        return new Detection(null, null, "", "", otherChromium(probes));
    }

    /** 没找到 Chrome 时：本机的 Edge 在哪（注册表 App Paths，再看 32 位程序目录）；只给提示，不自动选它。没有 = null */
    static String otherChromium(Probes probes) {
        for (String[] key : new String[][]{{"HKCU" + EDGE_PATHS}, {"HKLM" + EDGE_PATHS}, {"HKLM\\SOFTWARE\\WOW6432Node" + EDGE_PATHS}}) {
            String found = probes.registry(key[0], "");
            if (found != null && !found.trim().isEmpty() && probes.isFile(found.trim())) return found.trim();
        }
        String usual = "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe";
        return probes.isFile(usual) ? usual : null;
    }

    /** 自动探测 Chrome；找不到返回 null（配置弹窗的启动指引也用它） */
    public static String findChrome() { return detect().path; }

    /** 一组目录名里版本号最大的那个（只认 N.N.N.N 这样的目录名）；没有返回 null */
    static String newestVersionFolder(List<String> names) {
        String newest = null;
        for (String name : names)
            if (VERSION.matcher(name).matches() && (newest == null || olderThan(newest, name))) newest = name;
        return newest;
    }

    /** a 比 b 老：逐段比数字，缺的段按 0；任何一边不是版本号 = 不比（返回 false） */
    static boolean olderThan(String a, String b) {
        if (a == null || b == null || !VERSION.matcher(a.trim()).matches() || !VERSION.matcher(b.trim()).matches()) return false;
        String[] left = a.trim().split("\\."), right = b.trim().split("\\.");
        for (int i = 0; i < 4; i++) {
            long x = i < left.length ? Long.parseLong(left[i]) : 0, y = i < right.length ? Long.parseLong(right[i]) : 0;
            if (x != y) return x < y;
        }
        return false;
    }

    static boolean olderThan(String version, int major) {
        return version != null && olderThan(version.trim(), major + ".0.0.0");
    }

    private static String firstNonNull(String first, String second) { return first != null ? first : second; }

    private static String trimToNull(String text) { return text == null || text.trim().isEmpty() ? null : text.trim(); }

    /** 注册表里的一个字符串值；没有、查不了（不是 Windows、reg 不可用、超时）都是 null。同一个键一次进程里只查一次 */
    static String registryValue(String key, String value) {
        String cacheKey = key + "|" + (value == null ? "" : value);
        String cached = REGISTRY.get(cacheKey);
        if (cached != null) return cached.isEmpty() ? null : cached;
        String found = queryRegistry(key, value);
        REGISTRY.putIfAbsent(cacheKey, found == null ? "" : found);
        return found;
    }

    private static String queryRegistry(String key, String value) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) return null;
        Process process = null;
        try {
            List<String> command = new ArrayList<String>();
            command.add("reg");
            command.add("query");
            command.add(key);
            boolean defaultValue = value == null || value.isEmpty();
            command.add(defaultValue ? "/ve" : "/v");
            if (!defaultValue) command.add(value);
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            final Process running = process;
            final AtomicReference<byte[]> output = new AtomicReference<byte[]>();
            // 先把输出读完再等退出：管道写满了 reg 会卡住不退
            Thread reader = new Thread(() -> {
                try (InputStream in = running.getInputStream()) {
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) > 0 && buffer.size() < 65536) buffer.write(chunk, 0, n);
                    output.set(buffer.toByteArray());
                } catch (IOException | RuntimeException ignored) { }
            }, "minion-chrome-reg-query");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) return null;
            reader.join(1000);
            byte[] bytes = output.get();
            // reg.exe 按控制台代码页输出（中文 Windows 是 GBK）：按平台默认字符集解，路径里的中文才对得上
            return bytes == null ? null : parseRegistryValue(new String(bytes, Charset.defaultCharset()), value);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException noRegistry) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    /**
     * 从 {@code reg query} 的输出里取值。一行形如
     * {@code     (默认)    REG_SZ    C:\Program Files\Google\Chrome\Application\chrome.exe}（英文系统是 {@code (Default)}）。
     * 没有值行返回 null。
     */
    static String parseRegistryValue(String output, String value) {
        if (output == null) return null;
        boolean named = value != null && !value.isEmpty();
        for (String line : output.split("\\r?\\n")) {
            String trimmed = line.trim();
            Matcher matcher = REGISTRY_LINE.matcher(trimmed);
            if (!matcher.matches()) continue;
            if (named && !trimmed.startsWith(value)) continue;
            String data = expandEnvironment(matcher.group(3).trim());
            return data.isEmpty() ? null : data;
        }
        return null;
    }

    /** REG_EXPAND_SZ 的值里 %NAME% 换成环境变量；换不出来的原样留着 */
    private static String expandEnvironment(String text) {
        Matcher percent = Pattern.compile("%([A-Za-z0-9_]+)%").matcher(text);
        StringBuffer out = new StringBuffer();
        while (percent.find()) {
            String env = System.getenv(percent.group(1));
            percent.appendReplacement(out, Matcher.quoteReplacement(env == null ? percent.group(0) : env));
        }
        percent.appendTail(out);
        return out.toString();
    }

    /** 退出时停止自启进程(minion 退出钩子调用;复用外部实例时 process 为 null,无操作) */
    public void stop() {
        if (process != null) {
            process.destroy();
            process = null;
        }
    }
}
