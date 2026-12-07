package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Chrome 进程管理:优先复用已在调试端口监听的实例,否则拉起新进程(有头/无头)。
 * 就绪判定:轮询 http://127.0.0.1:port/json 直至返回页面端点。
 * 附着模式(attachOnly)只复用、绝不启动:用户用自己的 Chrome 登完 UKey/SSO 后由 minion 接管。
 */
public class ChromeLauncher {

    private final String chromePath;   // 空 = 自动探测
    private final int port;
    private final Path userDataDir;
    private final boolean headless;
    private final int readyTimeoutMs;
    private final boolean attachOnly;
    private Process process;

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
     * 浏览器级调试端点 ws://.../devtools/browser/<id>:一条连接上用 Target.attachToTarget 扁平化附着多个页签。
     * 端口上已有实例(用户手工起的或 minion 早先起的)直接复用;附着模式下没有就报错;否则启动后轮询。
     */
    public String browserEndpoint() throws Exception {
        String endpoint = browserEndpoint(fetchJson("json/version"));
        if (endpoint != null) return endpoint;
        if (attachOnly) throw new IOException(noAttachableInstance());
        startChrome();
        long deadline = System.currentTimeMillis() + readyTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
            endpoint = browserEndpoint(fetchJson("json/version"));
            if (endpoint != null) return endpoint;
        }
        throw new IOException("Chrome 启动超时(端口 " + port + "),请检查 设置 → 插件与工具 → 浏览器操作 → 配置 中的浏览器路径");
    }

    private void startChrome() throws IOException {
        String chrome = chromePath != null && !chromePath.isEmpty() ? chromePath : findChrome();
        if (chrome == null) {
            throw new IOException("未找到 Chrome,请在 设置 → 插件与工具 → 浏览器操作 → 配置 中填写浏览器路径");
        }
        process = new ProcessBuilder(buildCommand(chrome))
                .redirectErrorStream(true).start();
    }

    /** Chrome 命令行(包内可见,测试用) */
    List<String> buildCommand(String chrome) {
        List<String> cmd = new ArrayList<String>();
        cmd.add(chrome);
        cmd.add("--remote-debugging-port=" + port);
        cmd.add("--user-data-dir=" + userDataDir.toAbsolutePath());
        cmd.add("--no-first-run");
        cmd.add("--no-default-browser-check");
        if (headless) cmd.add("--headless=new"); // 109 的 new headless 模式(旧模式在 109 已弃用)
        return cmd;
    }

    /**
     * 给用户看的「自己启动一个可附着的 Chrome」命令行(配置弹窗里的快捷指引)。
     * 独立用户数据目录:与日常 Chrome 实例互不干扰,登录态(UKey/SSO Cookie)留在该目录里可复用。
     */
    public static String attachCommand(String chrome, int port, String userDataDir) {
        String dir = userDataDir == null || userDataDir.trim().isEmpty() ? "./.minion/browser-profile" : userDataDir.trim();
        return "\"" + chrome + "\" --remote-debugging-port=" + port + " --user-data-dir=\"" + dir + "\"";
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

    /** 查询调试端口的 HTTP 接口;未监听/连接失败返回 null */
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

    /** 自动探测 Chrome 常见安装位置;找不到返回 null（配置弹窗的启动指引也用它） */
    public static String findChrome() {
        String[] candidates = {
                envOrNull("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe"};
        for (String c : candidates) {
            if (c != null && new File(c).isFile()) return c;
        }
        return null;
    }

    private static String envOrNull(String name) {
        String v = System.getenv(name);
        return v == null ? "" : v;
    }

    /** 退出时停止自启进程(minion 退出钩子调用;复用外部实例时 process 为 null,无操作) */
    public void stop() {
        if (process != null) {
            process.destroy();
            process = null;
        }
    }
}
