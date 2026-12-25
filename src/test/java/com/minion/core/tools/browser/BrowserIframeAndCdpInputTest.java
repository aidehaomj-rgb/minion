package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 本机真实 Chrome 上的 W11 验收：本地静态页面含「同源 iframe → 嵌套 iframe」与「跨进程 iframe（OOPIF）」，
 * 每层都有表单、文件上传和 isTrusted 记录脚本。验证跨 iframe ax_snapshot、CDP 原生鼠标点击 isTrusted=true、
 * 原生文本输入、跨 iframe 上传，以及页签隔离与附着模式。
 *
 * <p>只访问本机的 MockWebServer；Chrome 用无头模式 + 临时用户目录 + 关闭后台联网的参数，测试结束即结束进程。
 * 没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 的实机验收另行进行，这里不代表它通过。</p>
 */
public class BrowserIframeAndCdpInputTest {
    private static final Pattern FRAME_HEADER = Pattern.compile("^\\[frame (f\\d+) (\\S*)\\]$");
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[((?:f\\d+:)?e\\d+)\\] (\\w+) \"([^\"]*)\"");

    private static MockWebServer site;
    private static Process chrome;
    private static Path profile;
    private static String chromePath;
    private static int port;
    private static Path workspaceDir;
    private static Path uploadFile;
    private static final List<BrowserManager> managers = new ArrayList<BrowserManager>();

    @BeforeClass public static void startChrome() throws Exception {
        chromePath = ChromeLauncher.findChrome();
        Assume.assumeTrue("本机没有安装 Chrome，跳过真实浏览器用例", chromePath != null);
        site = new MockWebServer();
        site.setDispatcher(new Pages());
        site.start();
        profile = Files.createTempDirectory("minion-w11-profile");
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        List<String> cmd = new ArrayList<String>();
        cmd.add(chromePath); cmd.add("--headless=new"); cmd.add("--remote-debugging-port=" + port);
        cmd.add("--user-data-dir=" + profile.toAbsolutePath()); cmd.add("--no-first-run"); cmd.add("--no-default-browser-check");
        cmd.add("--disable-background-networking"); cmd.add("--disable-component-update"); cmd.add("--disable-sync"); cmd.add("--disable-default-apps");
        cmd.add("--metrics-recording-only"); cmd.add("--disable-extensions"); cmd.add("--mute-audio"); cmd.add("--window-size=1200,800");
        cmd.add("about:blank");
        chrome = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(profile.resolve("chrome-output.log").toFile())).start();
        // 等调试端口就绪：用附着模式的 launcher 探测，它绝不会替我们再起一个 Chrome
        ChromeLauncher probe = new ChromeLauncher(chromePath, port, profile, true, 30000, true);
        long end = System.currentTimeMillis() + 30000;
        boolean ready = false;
        while (System.currentTimeMillis() < end && !ready) {
            try { ready = probe.browserEndpoint() != null; }
            catch (IOException notListeningYet) { ready = false; }
            if (!ready) Thread.sleep(100);
        }
        Assume.assumeTrue("Chrome 没能在 30 秒内打开调试端口", ready);
        workspaceDir = Files.createTempDirectory("minion-w11-ws");
        uploadFile = workspaceDir.resolve("上传.txt");
        Files.write(uploadFile, "hello".getBytes(StandardCharsets.UTF_8));
    }

    @AfterClass public static void stopChrome() throws Exception {
        for (BrowserManager m : managers) try { m.shutdown(); } catch (RuntimeException ignored) { }
        managers.clear();
        if (chrome != null) { chrome.destroy(); chrome.waitFor(); chrome = null; }
        if (site != null) site.shutdown();
        for (Path dir : new Path[]{profile, workspaceDir}) if (dir != null) deleteQuietly(dir);
    }

    private static void deleteQuietly(Path dir) {
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }

    /** 页面：/top.html 两层 iframe；/frame.html?who=… 是通用表单页（child 里再嵌一层 grand） */
    private static final class Pages extends Dispatcher {
        @Override public MockResponse dispatch(RecordedRequest request) {
            String path = request.getPath();
            String body;
            if (path.startsWith("/top.html")) body = "<!doctype html><html><head><title>top</title></head><body style='margin:0'>"
                    + "<h1>TOP</h1><div id='topLog'>init</div>"
                    + "<iframe id='f_same' src='/frame.html?who=child' style='width:420px;height:260px;border:4px solid red'></iframe>"
                    + "<iframe id='f_oop' src='http://localhost:" + site.getPort() + "/frame.html?who=oop' style='width:420px;height:260px;border:4px solid blue'></iframe>"
                    + "</body></html>";
            else if (path.startsWith("/plain.html")) body = "<!doctype html><html><head><title>plain</title></head><body><button id='b'>plain button</button><div id='log'>init</div></body></html>";
            // 跨进程 iframe（localhost）里面再嵌：nest 是同源的进程内 iframe，deep 是再嵌一层的跨进程 iframe（回到 127.0.0.1）
            else if (path.startsWith("/nest.html")) body = "<!doctype html><html><head><title>nest</title></head><body style='margin:0'>"
                    + "<iframe id='f_oop' src='http://localhost:" + site.getPort() + "/frame.html?nested=same&who=oop' style='width:420px;height:260px'></iframe></body></html>";
            else if (path.startsWith("/deep.html")) body = "<!doctype html><html><head><title>deep</title></head><body style='margin:0'>"
                    + "<iframe id='f_oop' src='http://localhost:" + site.getPort() + "/frame.html?nested=cross&who=oop' style='width:420px;height:260px'></iframe></body></html>";
            // 很长的页面，跨进程 iframe 在下半截：主页面滚动时它会被滚出视口
            else if (path.startsWith("/scroll.html")) body = "<!doctype html><html><head><title>scroll</title></head><body style='margin:0'>"
                    + "<div style='height:1600px'>spacer-top</div>"
                    + "<iframe id='f_oop' src='http://localhost:" + site.getPort() + "/frame.html?who=oop' style='width:420px;height:260px'></iframe>"
                    + "<div style='height:1600px'>spacer-bottom</div></body></html>";
            else if (path.startsWith("/inner.html")) body = "<!doctype html><html><head><title>inner</title></head><body style='margin:0'>"
                    + "<button id='btn'>里层保存</button><div id='log'>init</div>"
                    + "<script>(function(){document.getElementById('btn').addEventListener('click',function(e){"
                    + "document.getElementById('log').textContent='click|'+e.isTrusted+'|'+e.target.id+'|';});})();</script></body></html>";
            else if (path.startsWith("/frame.html")) body = frame(path);
            else return new MockResponse().setResponseCode(404);
            return new MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody(body);
        }
        private String frame(String path) {
            boolean nested = path.contains("who=child");
            String child = "";
            if (nested) child = "<iframe id='f_grand' src='/frame.html?who=grand' style='width:320px;height:130px'></iframe>";
            else if (path.contains("nested=same")) child = "<iframe id='f_inner' src='/inner.html?who=inner' style='width:300px;height:120px'></iframe>";
            else if (path.contains("nested=cross")) child = "<iframe id='f_deep' src='" + url("/inner.html?who=deep") + "' style='width:300px;height:120px'></iframe>";
            return "<!doctype html><html><head><title>frame</title></head><body style='margin:0'>"
                    + "<label for='name'>姓名</label><input id='name' value='OLD'><button id='btn'>保存</button>"
                    + "<input type='file' id='file'><div id='log'>init</div>" + child
                    + "<script>(function(){var log=document.getElementById('log');"
                    + "function rec(kind,e){log.textContent=kind+'|'+e.isTrusted+'|'+(e.target&&e.target.id)+'|'+document.getElementById('name').value;}"
                    + "document.getElementById('btn').addEventListener('click',rec.bind(null,'click'));"
                    + "document.getElementById('name').addEventListener('input',rec.bind(null,'input'));"
                    + "document.getElementById('file').addEventListener('change',function(e){log.textContent='files|'+e.isTrusted+'|'+e.target.files.length;});})();</script>"
                    + "</body></html>";
        }
    }

    private static String url(String path) { return site.url(path).newBuilder().host("127.0.0.1").build().toString(); }

    private static BrowserManager manager(boolean attach) {
        BrowserConfig c = new BrowserConfig();
        c.path = attach ? "" : chromePath;      // 附着模式不填路径也必须可用
        c.port = port; c.headless = true; c.timeoutMs = 20000; c.attach = attach;
        BrowserManager m = new BrowserManager(c);
        managers.add(m);
        return m;
    }

    private static BrowserActionTool tool(BrowserManager m) { return new BrowserActionTool(m, new Workspace(workspaceDir.toString())); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) { return new JsonParser().parseString(r.output).getAsJsonObject(); }

    /** 打开顶层页面并取一份含三层 frame 的快照（跨进程 iframe 挂上来要一点时间，最多重试几次） */
    private JsonObject openAndSnapshot(BrowserManager m) throws Exception {
        return openAndSnapshot(m, "/top.html", 3);
    }

    private JsonObject openAndSnapshot(BrowserManager m, String page, int framesWanted) throws Exception {
        ToolResult opened = new BrowserTool(m).execute(json("action", "open", "url", url(page)));
        assertTrue(opened.output, opened.ok);
        JsonObject snapshot = null;
        for (int attempt = 0; attempt < 12; attempt++) {
            ToolResult r = tool(m).execute(json("action", "ax_snapshot"));
            assertTrue(r.output, r.ok);
            snapshot = parse(r);
            if (snapshot.get("frames").getAsInt() >= framesWanted) return snapshot;
            Thread.sleep(250);
        }
        fail("快照里没有凑齐 " + framesWanted + " 层 iframe: " + snapshot.get("tree").getAsString());
        return snapshot;
    }

    /** 引用表：键是「who|role|name」，值是 ref（子 frame 的带 f 前缀） */
    private static Map<String, String> refs(JsonObject snapshot) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        String who = "top";
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            Matcher header = FRAME_HEADER.matcher(line);
            if (header.matches()) { who = whoOf(header.group(2)); continue; }
            Matcher ref = REF_LINE.matcher(line);
            // 文件框那行名字后面还有 value="…"，所以只匹配行首
            if (ref.find()) out.put(who + "|" + ref.group(2) + "|" + ref.group(3), ref.group(1));
        }
        return out;
    }

    /** frame 编号（f1…）按它在快照里的地址找 */
    private static String frameLabel(JsonObject snapshot, String who) {
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            Matcher header = FRAME_HEADER.matcher(line);
            if (header.matches() && who.equals(whoOf(header.group(2)))) return header.group(1);
        }
        fail("快照里没有这个 frame: " + who);
        return "";
    }

    private static String whoOf(String frameUrl) {
        int at = frameUrl.indexOf("who=");
        return at < 0 ? "top" : frameUrl.substring(at + 4);
    }

    /** 某个 frame 里那个「保存」按钮（文件框在 AX 里也是一个 button，按名字排掉它） */
    private static String buttonRef(Map<String, String> refs, String who) {
        for (Map.Entry<String, String> e : refs.entrySet())
            if (e.getKey().startsWith(who + "|button|") && e.getKey().endsWith("|保存")) return e.getValue();
        fail("没有找到 " + who + " 的保存按钮: " + refs.keySet());
        return "";
    }

    private static String fileRef(Map<String, String> refs, String who) {
        for (Map.Entry<String, String> e : refs.entrySet())
            if (e.getKey().startsWith(who + "|button|") && !e.getKey().endsWith("|保存")) return e.getValue();
        fail("没有找到 " + who + " 的文件框: " + refs.keySet());
        return "";
    }

    @Test public void snapshotCoversSameOriginNestedAndOutOfProcessFrames() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m);
        Map<String, String> refs = refs(snapshot);
        String tree = snapshot.get("tree").getAsString();
        // 三层 iframe 的引用各带自己的 frame 编号，frame 段落头写明地址
        assertTrue(refs.toString() + "\n" + tree, refs.containsKey("child|textbox|姓名") && refs.get("child|textbox|姓名").startsWith("f"));
        assertTrue(refs.toString(), refs.containsKey("grand|button|保存") && refs.get("grand|button|保存").startsWith("f"));
        assertTrue(refs.toString(), refs.containsKey("oop|textbox|姓名") && refs.get("oop|textbox|姓名").startsWith("f"));
        assertEquals(3, new java.util.HashSet<String>(java.util.Arrays.asList(frameLabel(snapshot, "child"),
                frameLabel(snapshot, "grand"), frameLabel(snapshot, "oop"))).size());
        assertTrue(tree, tree.contains("[frame " + frameLabel(snapshot, "child") + " " + url("/frame.html?who=child") + "]"));
        assertTrue(tree, tree.contains("[frame " + frameLabel(snapshot, "oop") + " http://localhost:" + site.getPort() + "/frame.html?who=oop]"));
        assertTrue("这条连接挂在浏览器级端点上", m.session().isFlatten());
    }

    @Test public void nativeClickInsideEveryKindOfIframeIsTrusted() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m);
        Map<String, String> refs = refs(snapshot);
        String version = snapshot.get("snapshotVersion").getAsString();
        BrowserActionTool tool = tool(m);
        for (String who : new String[]{"child", "grand", "oop"}) {
            ToolResult r = tool.execute(json("action", "click", "ref", "@" + buttonRef(refs, who), "expectedVersion", version,
                    "receiptSelector", "#log", "receiptText", "click|true|btn|", "receiptFrame", frameLabel(snapshot, who), "timeoutMs", "8000"));
            assertTrue(who + ": " + r.output, r.ok);
            assertEquals(who, "native", parse(r).get("input").getAsString());
            assertEquals(who, frameLabel(snapshot, who), parse(r).get("frame").getAsString());
            // 记录脚本写的是 isTrusted：脚本 click() 会是 false，只有 CDP 鼠标事件是 true
            assertTrue(who + ": " + r.output, parse(r).getAsJsonObject("receipt").get("text").getAsString().startsWith("click|true|btn|"));
        }
    }

    @Test public void typingReplacesTheOldValueWithNativeInsertText() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m);
        Map<String, String> refs = refs(snapshot);
        String version = snapshot.get("snapshotVersion").getAsString();
        BrowserActionTool tool = tool(m);
        for (String who : new String[]{"child", "oop"}) {
            ToolResult r = tool.execute(json("action", "type", "ref", refs.get(who + "|textbox|姓名"), "value", "中文abc", "expectedVersion", version,
                    "receiptSelector", "#log", "receiptText", "input|true|name|中文abc", "receiptFrame", frameLabel(snapshot, who), "timeoutMs", "8000"));
            assertTrue(who + ": " + r.output, r.ok);
            assertEquals(who, "native", parse(r).get("input").getAsString());
            // 旧值 OLD 被替换而不是拼接在后面
            assertTrue(who + ": " + r.output, parse(r).getAsJsonObject("executedNode").get("value").getAsString().equals("中文abc"));
        }
    }

    @Test public void uploadReachesFileInputsInsideIframes() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m);
        Map<String, String> refs = refs(snapshot);
        String version = snapshot.get("snapshotVersion").getAsString();
        BrowserActionTool tool = tool(m);
        for (String who : new String[]{"child", "oop"}) {
            ToolResult r = tool.execute(json("action", "upload", "ref", fileRef(refs, who), "path", uploadFile.toString(), "expectedVersion", version,
                    "receiptSelector", "#log", "receiptText", "files|true|1", "receiptFrame", frameLabel(snapshot, who), "timeoutMs", "8000"));
            assertTrue(who + ": " + r.output, r.ok);
            assertEquals(who, "passed", parse(r).get("status").getAsString());
        }
        // 同源 iframe 里的 selector 写法（frameSelector 指明 iframe 元素）也要能上传
        ToolResult bySelector = tool.execute(json("action", "upload", "selector", "#file", "frameSelector", "#f_same", "path", uploadFile.toString()));
        assertTrue(bySelector.output, bySelector.ok);
        assertTrue(bySelector.output, bySelector.output.contains("已选择 1 个文件"));
    }

    @Test public void changedFrameContentRejectsTheRefActionBeforeAnythingIsDispatched() throws Exception {
        BrowserManager m = manager(false);
        // 这一条守的是 2.4.40 的口径（browser.scopedPageVersion=false）：目标所在的 frame 里任何变化都算快照过期。
        // 默认口径（2026-12-25 浏览器对标优化 P0-3）下，同一个 frame 里别处变了、目标节点自己没变，不再按过期拦——那一条另见 BrowserScopedPageVersionTest
        m.config().scopedPageVersion = false;   // 直接改管理器那份配置：会话每次取用都按它算
        JsonObject snapshot = openAndSnapshot(m);
        Map<String, String> refs = refs(snapshot);
        String version = snapshot.get("snapshotVersion").getAsString();
        BrowserActionTool tool = tool(m);
        String child = frameLabel(snapshot, "child");
        // 先在 child 里点一下：它的文档变了，快照对这个 frame 来说已经过期
        ToolResult click = tool.execute(json("action", "click", "ref", "@" + buttonRef(refs, "child"), "expectedVersion", version,
                "receiptSelector", "#log", "receiptText", "click|true|btn|", "receiptFrame", child));
        assertTrue(click.output, click.ok);
        ToolResult stale = tool.execute(json("action", "type", "ref", refs.get("child|textbox|姓名"), "value", "不该输进去", "expectedVersion", version,
                "receiptSelector", "#log", "receiptText", "input|true|name|不该输进去", "receiptFrame", child, "timeoutMs", "1500"));
        assertFalse(stale.output, stale.ok);
        assertTrue(stale.output, stale.output.contains("stale_page"));
        assertEquals("明确没执行，不能留在等人工的状态", "ready", m.session().automationState().get("status").getAsString());
        // 换一份快照后日志仍然是点击那条：没有发生输入
        JsonObject fresh = parse(tool.execute(json("action", "snapshot", "selector", "#log", "frameSelector", "#f_same")));
        assertTrue(fresh.toString(), fresh.get("text").getAsString().startsWith("click|true|btn|OLD"));
    }

    /**
     * 默认口径（browser.scopedPageVersion=true，2026-12-25 浏览器对标优化 P0-3）：同一个 frame 里别处变了（这里是日志多了一行）、
     * 目标节点自己没变（按 CDP 的无障碍节点比角色和名字，真实 Chrome 上认得），不再按过期拦——门户 / 云擎这类页面里时钟、角标一直在变，
     * 以前每做一步都要重新 ax_snapshot
     */
    @Test public void anUnrelatedChangeInTheFramesDocumentNoLongerStalesARefActionOnAnUnchangedTarget() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m);
        Map<String, String> refs = refs(snapshot);
        String version = snapshot.get("snapshotVersion").getAsString();
        BrowserActionTool tool = tool(m);
        String child = frameLabel(snapshot, "child");
        ToolResult click = tool.execute(json("action", "click", "ref", "@" + buttonRef(refs, "child"), "expectedVersion", version,
                "receiptSelector", "#log", "receiptText", "click|true|btn|", "receiptFrame", child));
        assertTrue(click.output, click.ok);
        ToolResult typed = tool.execute(json("action", "type", "ref", refs.get("child|textbox|姓名"), "value", "新口径下输进去了", "expectedVersion", version,
                "receiptSelector", "#log", "receiptText", "input|true|name|新口径下输进去了", "receiptFrame", child, "timeoutMs", "1500"));
        assertTrue("frame 里别处变了、目标没变：同一条旧引用照常可用：" + typed.output, typed.ok);
        assertEquals("ready", m.session().automationState().get("status").getAsString());
    }

    /** 同一个默认口径下：目标节点自己被换成了一个新的（长得一样的输入框），仍然按过期拦下，而且明确没执行 */
    @Test public void aReplacedTargetIsStillRejectedBeforeAnythingIsTyped() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m);
        Map<String, String> refs = refs(snapshot);
        String version = snapshot.get("snapshotVersion").getAsString();
        assertEquals("\"replaced\"", m.session().evaluate("(function(){var d=document.getElementById('f_same').contentDocument;"
                + "var e=d.getElementById('name');var n=e.cloneNode(true);e.parentNode.replaceChild(n,e);return 'replaced';})()"));   // evaluate 回的是 JSON 文本
        ToolResult stale = tool(m).execute(json("action", "type", "ref", refs.get("child|textbox|姓名"), "value", "不该输进去", "expectedVersion", version,
                "receiptSelector", "#log", "receiptText", "input|true|name|不该输进去", "receiptFrame", frameLabel(snapshot, "child"), "timeoutMs", "1500"));
        assertFalse(stale.output, stale.ok);
        assertTrue(stale.output, stale.output.contains("stale_page"));
        assertTrue("明确没执行（不是「结果不确定」）", stale.noSideEffect);
        assertEquals("\"OLD\"", m.session().evaluate("document.getElementById('f_same').contentDocument.getElementById('name').value"));
        assertEquals("ready", m.session().automationState().get("status").getAsString());
    }


    /** 某个 frame 自己文档里的 #log 文字 */
    private static String logOf(BrowserManager m, String frame) throws IOException {
        synchronized (m.session()) { return m.session().receiptProbe(json("receiptFrame", frame), "#log", false).get("text").getAsString(); }
    }

    /** 引用表里指定的那一项（键是「who|role|name」） */
    private static String refOf(Map<String, String> refs, String key) {
        assertTrue("没有找到 " + key + ": " + refs.keySet(), refs.containsKey(key));
        return refs.get(key);
    }

    /**
     * 审计 P1 #22：跨进程 iframe 里再嵌的同源 iframe 是一个自己的文档。取 AX 树要带 frameId（以前抓到的是外层根文档的整棵树），
     * 回执也要到它自己的文档里核对（以前跑进了外层根文档，点击其实成功了却报回执超时）。
     */
    @Test public void aSameOriginIframeNestedInsideAnOutOfProcessIframeHasItsOwnTreeAndClicksNatively() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m, "/nest.html", 2);
        Map<String, String> refs = refs(snapshot);
        String tree = snapshot.get("tree").getAsString();
        assertTrue(refs.toString() + "\n" + tree, refs.containsKey("oop|button|保存"));
        assertTrue("里层 frame 的树必须是它自己的: " + refs + "\n" + tree, refs.containsKey("inner|button|里层保存"));
        String inner = frameLabel(snapshot, "inner"), oop = frameLabel(snapshot, "oop");
        assertTrue(tree, tree.contains("[frame " + inner + " http://localhost:" + site.getPort() + "/inner.html?who=inner]"));
        ToolResult r = tool(m).execute(json("action", "click", "ref", "@" + refOf(refs, "inner|button|里层保存"), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#log", "receiptText", "click|true|btn|", "receiptFrame", inner, "timeoutMs", "8000"));
        assertTrue(r.output, r.ok);
        assertEquals("native", parse(r).get("input").getAsString());
        assertEquals(inner, parse(r).get("frame").getAsString());
        assertEquals("回执是在里层自己的文档里核对的", "http://localhost:" + site.getPort() + "/inner.html?who=inner",
                parse(r).getAsJsonObject("receipt").get("url").getAsString());
        assertEquals("外层根文档里的「保存」没被点到", "init", logOf(m, oop));
    }

    /** 审计 P1 #22：三层都是跨进程 iframe。页签那次的自动挂接不会传到里面，最里层整层不在快照里（实测）。 */
    @Test public void anOutOfProcessIframeNestedInsideAnotherOneIsInTheSnapshotAndClicksNatively() throws Exception {
        BrowserManager m = manager(false);
        JsonObject snapshot = openAndSnapshot(m, "/deep.html", 2);
        Map<String, String> refs = refs(snapshot);
        assertTrue(refs.toString() + "\n" + snapshot.get("tree").getAsString(), refs.containsKey("deep|button|里层保存"));
        String deep = frameLabel(snapshot, "deep");
        ToolResult r = tool(m).execute(json("action", "click", "ref", "@" + refOf(refs, "deep|button|里层保存"), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#log", "receiptText", "click|true|btn|", "receiptFrame", deep, "timeoutMs", "8000"));
        assertTrue(r.output, r.ok);
        assertEquals("native", parse(r).get("input").getAsString());
        assertEquals(url("/inner.html?who=deep"), parse(r).getAsJsonObject("receipt").get("url").getAsString());
    }

    /**
     * 审计 P1 #22：跨进程 iframe 被主页面滚到视口上方之后，点它里面的按钮。动作里的 scrollIntoView 会把主页面滚回来，
     * 但浏览器要再过一会儿才把鼠标事件路由进这个 iframe；紧跟着发的点击落不到按钮上，回执超时后整个会话被锁成「结果不确定」。
     * 本机实测修之前 8 次里失败 7 次，所以连点几次。
     */
    @Test public void aClickOnAnOutOfProcessIframeScrolledAboveTheViewportLandsOnTheButton() throws Exception {
        for (int trial = 0; trial < 6; trial++) {
            BrowserManager m = manager(false);
            JsonObject snapshot = openAndSnapshot(m, "/scroll.html", 1);
            String oop = frameLabel(snapshot, "oop");
            ToolResult scrolled = new BrowserEvalTool(m).execute(json("expression",
                    "(function(){window.scrollTo(0,document.body.scrollHeight);return document.getElementById('f_oop').getBoundingClientRect().bottom<0;})()"));
            assertTrue("跨进程 iframe 应当已经滚到视口上方: " + scrolled.output, scrolled.output.contains("true"));
            ToolResult r = tool(m).execute(json("action", "click", "ref", "@" + buttonRef(refs(snapshot), "oop"), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                    "receiptSelector", "#log", "receiptText", "click|true|btn|", "receiptFrame", oop, "timeoutMs", "6000"));
            assertTrue("第 " + (trial + 1) + " 次点击: " + r.output, r.ok);
            assertEquals("native", parse(r).get("input").getAsString());
        }
    }

    @Test public void handlesKeepTheirOwnTabWhenAnotherSessionSwitches() throws Exception {
        BrowserManager m = manager(false);
        BrowserTabHandle a = new BrowserTabHandle(), b = new BrowserTabHandle();
        Workspace ws = new Workspace(workspaceDir.toString());
        assertTrue(new BrowserTool(m, a).execute(json("action", "open", "url", url("/top.html"))).ok);
        ToolResult switched = new BrowserActionTool(m, ws, b).execute(json("action", "new_tab", "value", url("/plain.html"), "switch", "true"));
        assertTrue(switched.output, switched.ok);
        assertTrue("B 用的是新页签", new BrowserTool(m, b).execute(json("action", "status")).output.contains("plain.html"));
        assertTrue("A 还在自己的页签上", new BrowserTool(m, a).execute(json("action", "status")).output.contains("top.html"));
        assertTrue(new BrowserEvalTool(m, a).execute(json("expression", "document.title")).output.contains("top"));
        assertTrue(new BrowserEvalTool(m, b).execute(json("expression", "document.title")).output.contains("plain"));
        // B 的两次快照不挤掉 A 的快照：A 拿旧版本号对自己的节点操作仍然有效（e1 是顶层页面的标题）
        JsonObject first = parse(new BrowserActionTool(m, ws, a).execute(json("action", "ax_snapshot")));
        new BrowserActionTool(m, ws, b).execute(json("action", "ax_snapshot"));
        new BrowserActionTool(m, ws, b).execute(json("action", "ax_snapshot"));
        ToolResult click = new BrowserActionTool(m, ws, a).execute(json("action", "hover", "ref", "@e1", "expectedVersion", first.get("snapshotVersion").getAsString()));
        assertTrue(click.output, click.ok);
        assertFalse(click.output, click.output.contains("stale"));
        assertTrue(new BrowserTool(m, a).execute(json("action", "status")).output.contains("top.html"));
    }

    @Test public void attachModeOpensItsOwnTabAndLeavesExistingTabsAlone() throws Exception {
        // 先用启动模式的会话开一个「用户自己的」页签
        BrowserManager owner = manager(false);
        assertTrue(new BrowserTool(owner).execute(json("action", "open", "url", url("/plain.html"))).ok);
        Workspace ws = new Workspace(workspaceDir.toString());
        String before = new BrowserActionTool(owner, ws).execute(json("action", "tabs")).output;
        BrowserManager attached = manager(true);
        assertNotNull("附着模式不填路径也要有会话", attached.session());
        assertTrue(new BrowserTool(attached).execute(json("action", "open", "url", url("/top.html"))).ok);
        assertTrue(new BrowserTool(attached).execute(json("action", "status")).output.contains("top.html"));
        // 不依赖「哪个页签排在第一个」：原来的页签一个不少、地址一个没变，总数恰好多一个
        String after = new BrowserActionTool(attached, ws).execute(json("action", "tabs")).output;
        assertEquals("应当恰好多出一个页签\n之前=\n" + before + "之后=\n" + after,
                before.split("\n").length + 1, after.split("\n").length);
        for (String line : before.split("\n"))
            assertTrue("原来的页签被动过了：".concat(line) + "\n之后=\n" + after, after.contains(line));
        assertTrue("原来的页签还在原处", new BrowserTool(owner).execute(json("action", "status")).output.contains("plain.html"));
        assertFalse("附着模式不启动新进程，关会话只断开自己的连接", attached.session() == owner.session());
    }
}
