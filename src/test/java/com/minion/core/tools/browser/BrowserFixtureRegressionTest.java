package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.dev.ArtifactVerifier;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 夹具页评测回归集（内网浏览器方案 BR19，2026-12-16）：八个夹具页各一条，都在一个无头的本机 Chrome 实例上、走正式的 Browser / BrowserAction 工具。
 * 给内网实机用的——在那台机器上指到 109 便携版跑这一类，一次把「页面能不能开、动作能不能做、回执对不对」过一遍：
 * <pre>
 *   mvn -o test -Dtest=BrowserFixtureRegressionTest -Dminion.browser.chrome=&lt;chrome.exe 的完整路径&gt;
 * </pre>
 * 没装 Chrome 的机器上整类跳过（{@link RealChrome#start()} 的假设）。每一条只盯这个夹具页「该管用的那条路」，
 * 细枝末节（超时、拒绝、弹窗的各种策略……）在各功能自己的用例里（BR3–BR9 的 RealTest）。页面只来自本机回环上的
 * {@link BrowserFixtureServer}，不引外网资源；Chrome 是无头实例 + 临时用户目录 + 空闲端口，用完结束进程。
 *
 * <p>这台开发机上验过的是 Chrome 159；Win7 + Chrome 109 的实机验收另行进行，这里不代表它通过。</p>
 */
public class BrowserFixtureRegressionTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[((?:f\\d+:)?e\\d+)\\] (\\w+) \"([^\"]*)\"");
    private static final String HOME = "/login-sso.html";

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static Path workspaceDir;
    private BrowserManager manager;
    private BrowserTool browser;
    private BrowserActionTool tool;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
        workspaceDir = Files.createTempDirectory("minion-regression-ws");
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (workspaceDir != null) try (Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
        }
    }

    /** 每条用例自己的管理器：用完只断开自己的调试连接（页签留给 Chrome，进程在类结束时统一结束） */
    @Before public void tools() {
        fixtures.clearReports();
        manager = chrome.manager();
        browser = new BrowserTool(manager);
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
    }

    @After public void closeManager() { if (manager != null) manager.shutdown(); }

    // ===================== 小工具 =====================

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else if (value instanceof Number) o.addProperty(String.valueOf(pairs[i]), (Number) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private static String text(JsonObject o, String key) {
        assertTrue("结果里没有 " + key + ": " + o, o.has(key) && !o.get(key).isJsonNull());
        return o.get(key).getAsString();
    }

    private static void assertRefused(ToolResult r, String... words) {
        assertFalse(r.output, r.ok);
        for (String word : words) assertTrue(r.output, r.output.contains(word));
    }

    private JsonObject snapshot() {
        ToolResult r = tool.execute(json("action", "ax_snapshot"));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    private static String tree(JsonObject snapshot) { return snapshot.get("tree").getAsString(); }

    /** 树里某个「角色 + 名字」的引用（子 frame 里的带着 frame 前缀，比如 f2:e7） */
    private static String ref(JsonObject snapshot, String role, String name) {
        for (String line : tree(snapshot).split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals(role) && m.group(3).equals(name)) return m.group(1);
        }
        fail("快照里没有 " + role + " \"" + name + "\": " + tree(snapshot));
        return "";
    }

    /** 先取一份新快照，再按「角色 + 名字」的 ref 做动作（带上快照版本）；extra 是其余参数 */
    private ToolResult act(String action, String role, String name, Object... extra) {
        JsonObject snapshot = snapshot();
        JsonObject args = json("action", action, "ref", "@" + ref(snapshot, role, name), "expectedVersion", snapshot.get("snapshotVersion").getAsString());
        for (int i = 0; i < extra.length; i += 2) args.add(String.valueOf(extra[i]), json(extra[i], extra[i + 1]).get(String.valueOf(extra[i])));
        return tool.execute(args);
    }

    private ToolResult open(String page) {
        ToolResult opened = browser.execute(json("action", "open", "url", fixtures.url(page)));
        assertTrue(opened.output, opened.ok);
        return opened;
    }

    private JsonObject status() { return parse(tool.execute(json("action", "status"))); }

    private static String pageUrl(JsonObject status) { return status.getAsJsonObject("page").get("url").getAsString(); }

    private String currentTab() { return text(status(), "tab"); }

    private String pageVersion() { return text(status().getAsJsonObject("page"), "pageVersion"); }

    /** 页面上某个元素的文字 / 值（status 带 selector） */
    private JsonObject pageOf(String selector) { return parse(tool.execute(json("action", "status", "selector", selector))).getAsJsonObject("page"); }

    private ToolResult clickSelector(String selector, String receiptText) {
        return tool.execute(json("action", "click", "selector", selector, "receiptSelector", "#status", "receiptText", receiptText, "expectedVersion", pageVersion()));
    }

    /** 用户在浏览器窗口里点一下（不经过 minion 的动作层，不受暂停影响）；元素还没出来就有上限地重试 */
    private void humanClick(final String selector) {
        long end = System.currentTimeMillis() + 10000;
        IOException last = null;
        while (System.currentTimeMillis() < end) {
            try {
                manager.session().inspect("var e=document.querySelector('" + selector + "');if(!e)throw Error('还没有 " + selector + "');e.click();'clicked'");
                return;
            } catch (IOException notThereYet) { last = notThereYet; }
            pause();
        }
        throw new AssertionError("用户没能点到 " + selector + ": " + (last == null ? "" : last.getMessage()));
    }

    /** 有上限地等页面换到某个地址（等不到就带着最后一次的 status 让断言失败） */
    private JsonObject awaitUrl(String part) {
        long end = System.currentTimeMillis() + 10000;
        JsonObject last = json("page", json("url", "(还没连上页面)"));
        while (System.currentTimeMillis() < end) {
            ToolResult r = tool.execute(json("action", "status"));
            if (r.ok) try { last = new JsonParser().parseString(r.output).getAsJsonObject(); } catch (RuntimeException notJson) { /* 导航途中探不出来，下一轮再看 */ }
            if (pageUrl(last).contains(part)) return last;
            pause();
        }
        return last;
    }

    /** 页面的回传要经过 Chrome 再回到夹具服务器：有上限地等到有 n 条 */
    private List<String> awaitReport(String name, int n) {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && fixtures.reports(name).size() < n) pause();
        return fixtures.reports(name);
    }

    private static void pause() {
        try { Thread.sleep(50); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError("等待被中断", interrupted); }
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = BrowserFixtureServer.class.getClassLoader().getResourceAsStream("browser-fixtures/" + name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }

    /** 下载到工作区里的文件：先断言它真的在，再读字节（不在就是断言失败，不是抛异常） */
    private byte[] downloaded(String relative) throws IOException {
        Path file = workspaceDir.resolve(relative);
        assertTrue("没有生成 " + file, Files.isRegularFile(file));
        return Files.readAllBytes(file);
    }

    /** 这次点击被弹窗打断了：返回的不是成功，是 waiting_user + 弹窗内容 */
    private JsonObject interrupted(ToolResult clicked, String type) {
        assertFalse("不该当成成功：" + clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        assertEquals(clicked.output, "waiting_user", out.get("status").getAsString());
        JsonObject dialog = out.getAsJsonObject("dialog");
        assertEquals(clicked.output, type, dialog.get("type").getAsString());
        return dialog;
    }

    // ===================== 多层 iframe 里的表单（oa-form.html） =====================

    @Test public void oaForm_theFormSitsTwoFramesDown_itIsFilledAndSubmittedWithAConfirm_andTheReceiptIsRead() throws Exception {
        open("/oa-form.html");
        String tree = tree(snapshot());
        assertTrue("两层 iframe 都在快照里：" + tree,
                tree.contains("[frame f1 ") && tree.contains("oa-form-frame.html") && tree.contains("[frame f2 ") && tree.contains("oa-form-deep.html"));
        assertTrue("表单控件在最里那一层：" + tree, tree.contains("[f2:e") && tree.contains("button \"提交申请\"")
                && tree.contains("combobox \"请假类型\"") && tree.contains("textbox \"事由\"") && tree.contains("spinbutton \"天数\""));
        ToolResult picked = act("select_option", "combobox", "请假类型", "value", "personal");
        assertTrue(picked.output, picked.ok);
        assertEquals("事假", parse(picked).getAsJsonObject("option").get("text").getAsString());
        ToolResult days = act("type", "spinbutton", "天数", "value", "2");
        assertTrue(days.output, days.ok);
        ToolResult reason = act("type", "textbox", "事由", "value", "家里有事");
        assertTrue(reason.output, reason.ok);
        ToolResult dated = act("type", "Date", "开始日期", "value", "2026-01-12");
        assertTrue("两层 iframe 之下的日期框：" + dated.output, dated.ok);
        // 提交：先弹 confirm，自动化动作被打断；点头之后那一下点击接着做完，回执（在最里那一层里）跟着回来
        JsonObject snapshot = snapshot();
        ToolResult clicked = tool.execute(json("action", "click", "ref", "@" + ref(snapshot, "button", "提交申请"),
                "expectedVersion", snapshot.get("snapshotVersion").getAsString(), "receiptFrame", "f2", "receiptSelector", "#receipt", "receiptText", "已提交", "timeoutMs", "4000"));
        JsonObject dialog = interrupted(clicked, "confirm");
        assertEquals("确认提交请假申请？", dialog.get("message").getAsString());
        assertTrue("取消就没有回执", fixtures.reports("oa-form").isEmpty());
        ToolResult accepted = tool.execute(json("action", "dialog_accept"));
        assertTrue(accepted.output, accepted.ok);
        JsonObject action = parse(accepted).getAsJsonObject("action");
        assertEquals("接着把被打断的点击做完了", "passed", action.get("status").getAsString());
        String receipt = text(action.getAsJsonObject("receipt"), "text");
        assertTrue(receipt, receipt.startsWith("已提交 单号 OA-2026-001；类型 personal；开始 2026-01-12；") && receipt.endsWith("；天数 2；事由 家里有事"));
        assertEquals("页面把提交回传给了夹具服务器", Arrays.asList(receipt), awaitReport("oa-form", 1));
        assertEquals("顶层页面没被动", "未操作", pageOf("#status").get("text").getAsString());
        assertEquals("弹窗处理完，会话又是 ready", "ready", text(status(), "status"));
    }

    // ===================== 上传回执 + 下载（upload-download.html） =====================

    @Test public void uploadDownload_aFileIsUploadedAndTheReceiptIsRead_thenTheCsvExportsAreWaitedForAndMatchByteForByte() throws Exception {
        open("/upload-download.html");
        Path file = workspaceDir.resolve("上传-清单.txt");
        byte[] bytes = "姓名,天数\n张三,2\n李四,1\r\n".getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        ToolResult uploaded = tool.execute(json("action", "upload", "selector", "#file", "path", file.toString()));
        assertTrue(uploaded.output, uploaded.ok);
        JsonObject snapshot = snapshot();
        ToolResult clicked = tool.execute(json("action", "click", "ref", "@" + ref(snapshot, "button", "开始上传"),
                "expectedVersion", snapshot.get("snapshotVersion").getAsString(), "receiptSelector", "#receipt", "receiptText", "上传成功", "timeoutMs", "8000"));
        assertTrue(clicked.output, clicked.ok);
        String sha = ArtifactVerifier.sha256(file);
        String receipt = pageOf("#receipt").get("text").getAsString();
        assertTrue(receipt, receipt.contains("上传成功：上传-清单.txt（" + bytes.length + " 字节，" + sha.substring(0, 12) + "…）"));
        assertEquals("页面把服务器的回传转给了夹具服务器", Arrays.asList("upload|上传-清单.txt|" + bytes.length + "|" + sha), awaitReport("upload-page", 1));
        // 静态文件的下载（带 download 属性的链接）
        assertTrue(tool.execute(json("action", "download_setup", "path", "exports")).ok);
        ToolResult link = act("click", "link", "导出 CSV", "receiptSelector", "#status", "receiptText", "export|static");
        assertTrue(link.output, link.ok);
        JsonObject first = parse(tool.execute(json("action", "download_wait", "path", "exports", "timeoutMs", "15000")));
        assertEquals(first.toString(), "passed", text(first, "status"));
        assertArrayEquals("下载下来的就是夹具服务器发的那份", fixture("report.csv"), downloaded("exports/report.csv"));
        // 页面自己生成的下载（Blob）
        ToolResult dynamic = act("click", "button", "导出动态 CSV", "receiptSelector", "#status", "receiptText", "export|dynamic");
        assertTrue(dynamic.output, dynamic.ok);
        JsonObject second = parse(tool.execute(json("action", "download_wait", "path", "exports", "timeoutMs", "15000")));
        assertEquals(second.toString(), "passed", text(second, "status"));
        assertArrayEquals("月份,记录数\n2026-01,3\n2026-02,5\n".getBytes(StandardCharsets.UTF_8), downloaded("exports/dynamic-report.csv"));
    }

    // ===================== 富表单控件（form-controls.html） =====================

    @Test public void formControls_selectsCheckboxesTheDateAndEditableTextAreSetAndReadBack() throws Exception {
        open("/form-controls.html");
        ToolResult picked = act("select_option", "combobox", "原生下拉", "value", "上海");
        assertTrue(picked.output, picked.ok);
        assertEquals("上海", parse(picked).getAsJsonObject("option").get("text").getAsString());
        assertEquals("sh", pageOf("#native").get("value").getAsString());
        ToolResult custom = tool.execute(json("action", "select_option", "selector", "#ddBtn", "value", "it"));
        assertTrue("自定义下拉：" + custom.output, custom.ok);
        assertTrue(tool.execute(json("action", "check", "selector", "#cb1")).ok);
        assertTrue(tool.execute(json("action", "uncheck", "selector", "#cb2")).ok);
        assertTrue("原来没勾的勾上了", pageOf("#cb1").get("checked").getAsBoolean());
        assertFalse("原来勾着的去掉了", pageOf("#cb2").get("checked").getAsBoolean());
        assertTrue(tool.execute(json("action", "type", "selector", "#date", "value", "2026-01-31")).ok);
        assertEquals("日期按它自己的格式写进去", "2026-01-31", pageOf("#date").get("value").getAsString());
        assertTrue(tool.execute(json("action", "type", "selector", "#ce", "value", "新的可编辑文本")).ok);
        assertEquals("contenteditable 整段替换", "新的可编辑文本", pageOf("#ce").get("text").getAsString());
        assertTrue(tool.execute(json("action", "type", "selector", "#text", "value", "abc")).ok);
        assertEquals("abc", pageOf("#text").get("value").getAsString());
    }

    // ===================== 新窗口（popup.html） =====================

    @Test public void popup_aBlankLinkOpensANewTab_theOpenerStaysPut_andSwitchingLandsInTheNewTab() throws Exception {
        open("/popup.html");
        String opener = currentTab();
        ToolResult clicked = act("click", "link", "新窗口链接", "receiptSelector", "#log", "receiptText", "blank|clicked");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        JsonObject newTab = out.getAsJsonObject("newTab");
        assertNotNull("点击结果要带 newTab：" + clicked.output, newTab);
        assertEquals("新页签记得是谁打开的", opener, newTab.get("openerId").getAsString());
        assertTrue("新页签的地址：" + newTab, newTab.get("url").getAsString().endsWith("/plain.html"));
        assertEquals("默认不跟过去：还在原来的页签", opener, currentTab());
        assertEquals(Arrays.asList("blank|clicked"), awaitReport("popup", 1));
        ToolResult switched = tool.execute(json("action", "switch_tab", "opener", opener));
        assertTrue(switched.output, switched.ok);
        assertEquals("按 opener 找到它并切过去", newTab.get("targetId").getAsString(), currentTab());
        assertTrue("新页签里的内容", tree(snapshot()).contains("plain button"));
        assertTrue(tool.execute(json("action", "close_tab", "targetId", newTab.get("targetId").getAsString())).ok);
        assertTrue("剩下的页签还能用", tool.execute(json("action", "ax_snapshot")).ok);
        assertEquals("关掉之后落在剩下的页签上", opener, currentTab());
    }

    // ===================== 分页表格（table-pagination.html） =====================

    @Test public void tablePagination_threePagesAreMergedIntoOneCsv_byTheKeyColumn_andNextIsDisabledOnTheLastPage() throws Exception {
        open("/table-pagination.html");
        JsonObject out = parse(tool.execute(json("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "format", "csv", "outputPath", "out/人员.csv", "pages", "5", "expectedPages", "3", "expectedRecords", "5")));
        assertEquals(out.toString(), "passed", text(out, "status"));
        assertEquals("三页按主键去重之后 5 条", 5, out.get("uniqueRecords").getAsInt());
        Path csv = workspaceDir.resolve("out/人员.csv");
        assertTrue("没有生成 " + csv, Files.isRegularFile(csv));
        String text = new String(Files.readAllBytes(csv), StandardCharsets.UTF_8);
        assertTrue(text, text.contains("\"工号\",\"姓名\",\"部门\",\"备注\"") && text.contains("\"1004\",\"赵六\",\"人力资源部\",\"新入职\"")
                && text.contains("\"1003\",\"王五\",\"'=SUM(1+1)\""));
        assertEquals("表头加 5 行，重复的没有", 6, text.trim().split("\r\n").length);
        assertEquals("停在最后一页", "3", pageOf("#page").get("text").getAsString());
        assertTrue("末页的「下一页」是禁用的", pageOf("#next").get("disabled").getAsBoolean());
    }

    // ===================== 登录态（login-sso.html） =====================

    @Test public void loginSso_beingTakenToTheLoginPageStopsAutomation_andItResumesAfterTheHumanLogsIn() throws Exception {
        open(HOME);
        manager.session().inspect("localStorage.removeItem('minion-login-user');'ok'");     // 没登录
        assertTrue(clickSelector("#open-app", "点了打开应用").ok);
        // 会话过期：页面把人带到登录页（这里用页面上的按钮模拟用户在窗口里自己跳过去，不经过 minion 的动作层）
        humanClick("#go-login");
        assertTrue(pageUrl(awaitUrl("/login.html")).contains("/login.html"));
        assertRefused(tool.execute(json("action", "ax_snapshot")), "需要登录");
        JsonObject paused = status();
        assertEquals(paused.toString(), "waiting_user", paused.get("status").getAsString());
        assertTrue(paused.toString(), paused.get("loginRequired").getAsBoolean());
        String token = text(paused, "resumeToken");
        assertFalse(token.isEmpty());
        // 用户自己在浏览器窗口里登录：回到首页
        humanClick("#do-login");
        assertTrue(pageUrl(awaitUrl(HOME)).contains(HOME));
        ToolResult resumed = tool.execute(json("action", "resume", "userConfirmed", true, "resumeToken", token, "selector", "#whoami"));
        assertTrue(resumed.output, resumed.ok);
        assertEquals("ready", text(parse(resumed), "status"));
        assertTrue("登录之后接着做原来的事", clickSelector("#open-app", "点了打开应用").ok);
        assertEquals("点了打开应用", pageOf("#status").get("text").getAsString());
    }

    // ===================== SPA（spa.html、delayed.html） =====================

    @Test public void spa_aPushStateRouteChangeIsSeenInTheUrl_andContentRenderedLaterIsWaitedFor() throws Exception {
        open("/spa.html");
        ToolResult clicked = act("click", "link", "去列表", "receiptSelector", "#row", "receiptText", "列表页第 1 行");
        assertTrue(clicked.output, clicked.ok);
        assertTrue("pushState 换了地址、没有整页跳转：" + pageUrl(status()), pageUrl(status()).endsWith("/spa/list"));
        assertEquals("列表页第 1 行", pageOf("#row").get("text").getAsString());
        open("/spa.html?delay=3000");                          // 3 秒之后页面自己换到 /spa/list?page=3
        ToolResult tooEarly = tool.execute(json("action", "wait_url", "value", "/spa/list", "timeoutMs", "200"));
        assertRefused(tooEarly, "超时");
        JsonObject hit = parse(tool.execute(json("action", "wait_url", "value", "/spa/list", "timeoutMs", "15000")));
        assertEquals(hit.toString(), "wait_url", text(hit, "action"));
        assertTrue(text(hit, "url"), text(hit, "url").endsWith("/spa/list?page=3"));
        open("/delayed.html");                                 // 默认 2 秒后才渲染
        JsonObject late = parse(tool.execute(json("action", "wait_selector", "selector", "#lateBtn", "timeoutMs", "15000")));
        assertEquals("等到的是那个迟到的按钮：" + late, "迟到的按钮", text(late, "text"));
        JsonObject done = parse(tool.execute(json("action", "wait_text", "value", "加载完成，共 3 条记录", "timeoutMs", "15000")));
        assertEquals(done.toString(), "wait_text", text(done, "action"));
        assertTrue(text(done, "url"), text(done, "url").endsWith("/delayed.html"));
    }

    // ===================== 页面弹窗（dialog.html） =====================

    @Test public void dialog_alertConfirmAndPromptInterruptTheClick_areHandled_andThePageSeesTheAnswers() throws Exception {
        open("/dialog.html");
        interrupted(act("click", "button", "alert", "receiptSelector", "#out", "receiptText", "alert|"), "alert");
        JsonObject state = status();
        assertEquals("弹窗开着的时候 status 带着它", "alert", state.getAsJsonObject("dialog").get("type").getAsString());
        assertTrue(tool.execute(json("action", "dialog_accept")).ok);
        assertEquals(Arrays.asList("alert|closed"), awaitReport("dialog", 1));
        interrupted(act("click", "button", "confirm", "receiptSelector", "#out", "receiptText", "confirm|"), "confirm");
        assertEquals("确认提交吗？", status().getAsJsonObject("dialog").get("message").getAsString());
        ToolResult dismissed = tool.execute(json("action", "dialog_dismiss"));
        assertTrue(dismissed.output, dismissed.ok);
        assertEquals("dismiss", text(parse(dismissed), "handled"));
        assertEquals("passed", text(parse(dismissed).getAsJsonObject("action"), "status"));
        JsonObject prompt = interrupted(act("click", "button", "prompt", "receiptSelector", "#out", "receiptText", "prompt|"), "prompt");
        assertEquals("默认原因", prompt.get("defaultPrompt").getAsString());
        ToolResult accepted = tool.execute(json("action", "dialog_accept", "promptText", "测试原因"));
        assertTrue(accepted.output, accepted.ok);
        assertEquals(4, parse(accepted).get("promptLength").getAsInt());
        assertEquals("ready", text(status(), "status"));
        assertEquals("页面看到的是输进去的那句话", "prompt|测试原因", pageOf("#out").get("text").getAsString());
        assertEquals("页面把三次结果都回传了", Arrays.asList("alert|closed", "confirm|false", "prompt|测试原因"), awaitReport("dialog", 3));
    }
}
