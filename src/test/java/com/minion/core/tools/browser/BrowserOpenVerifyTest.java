package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 打开页面之后的回执（浏览器对标优化 P0-4，2026-12-25）：如实说落在哪、加载完没有、是不是空白，
 * 不再把 about:blank / 空壳页说成「已打开」，也不因为在限时内没加载完就报「未确认导航完成」（模型会当成没打开再去刷新一遍）；
 * Browser 工具的审计记动作页签的真实地址。开关关掉回到 2.4.40。内存里的假浏览器，不连网络、不弹窗口。
 */
public class BrowserOpenVerifyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeBrowserCdp fake;
    private FakeBrowserCdp.Page page;
    private BrowserSession session;
    private BrowserManager manager;

    @Before public void setUp() {
        fake = new FakeBrowserCdp("P1");
        page = fake.pages.get("P1");
        session = fake.session();
        session.navigationWaitMs = 600;
        manager = FakeBrowserCdp.manager(session);
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private static ToolResult open(BrowserManager m, String url) { return new BrowserTool(m).execute(json("action", "open", "url", url)); }

    /** 回执的第一行（给人看的那句） */
    private static String headline(ToolResult r) { return r.output.split("\n")[0]; }

    /** 回执的最后一行：结构化的落地信息 */
    private static JsonObject lastLine(String out) {
        String[] lines = out.split("\n");
        return JsonParser.parseString(lines[lines.length - 1]).getAsJsonObject();
    }

    private static JsonObject receipt(ToolResult r) { return lastLine(r.output); }

    private static String text(JsonObject o, String key) { return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : ""; }

    private static BrowserConfig legacy() {
        BrowserConfig config = new BrowserConfig();
        config.openVerifyContent = false;
        return config;
    }

    @Test public void aBlankPageIsReportedAsBlankNotAsFullyOpen() {
        page.url = "about:blank";
        ToolResult r = open(manager, "about:blank");
        assertTrue(r.output, r.ok);
        assertFalse("空白页不说「已打开」：" + r.output, r.output.contains("已打开"));
        assertTrue(r.output, headline(r).contains("内容是空的"));
        JsonObject receipt = receipt(r);
        assertEquals("opened_blank_or_loading", text(receipt, "status"));
        assertTrue(receipt.get("blankSuspected").getAsBoolean());
        assertFalse(receipt.get("nonBlank").getAsBoolean());
        assertEquals("落在哪个页签上写明", "P1", text(receipt, "targetId"));
        assertEquals("about:blank", text(receipt, "url"));
        assertTrue(text(receipt, "hint").contains("不要重复 open"));
    }

    @Test public void anEmptyShellOnARealAddressIsReportedAsBlankToo() {
        page.domNodes = 2;
        page.bodyText = "   ";
        ToolResult r = open(manager, "http://oa.corp/empty");
        assertTrue(r.output, r.ok);
        assertEquals("opened_blank_or_loading", text(receipt(r), "status"));
        assertTrue(receipt(r).get("blankSuspected").getAsBoolean());
        assertEquals(2, receipt(r).get("domNodes").getAsInt());
        assertEquals(0, receipt(r).get("bodyTextChars").getAsInt());
    }

    @Test public void aPageWithContentIsReportedAsOpenWithTheAddressItReallyLandedOn() {
        page.landsOn = "http://oa.corp/home?from=portal";
        page.title = "云擎";
        page.domNodes = 420;
        page.bodyText = "  云擎大数据平台，云擎大数据平台，云擎大数据平台，云擎大数据平台，云擎大数据平台，  ";
        ToolResult r = open(manager, "http://oa.corp/");
        assertTrue(r.output, r.ok);
        assertEquals("第一行还是原来那句，地址是真正落地的那个", "已打开: http://oa.corp/home?from=portal", headline(r));
        JsonObject receipt = receipt(r);
        assertEquals("opened", text(receipt, "status"));
        assertEquals("http://oa.corp/home?from=portal", text(receipt, "url"));
        assertEquals("http://oa.corp/", text(receipt, "requestedUrl"));
        assertEquals("云擎", text(receipt, "title"));
        assertEquals("complete", text(receipt, "readyState"));
        assertEquals(420, receipt(r).get("domNodes").getAsInt());
        assertEquals(40, receipt.get("bodyTextChars").getAsInt());
        assertTrue(receipt.get("nonBlank").getAsBoolean());
        assertFalse(receipt.get("blankSuspected").getAsBoolean());
        assertEquals("P1", text(receipt, "targetId"));
        assertFalse("内容正常的页面不多嘴", receipt.has("hint"));
    }

    @Test public void aPageThatIsStillLoadingIsReportedWithItsRealStateInsteadOfFailing() {
        page.readyState = "loading";
        ToolResult r = open(manager, "http://oa.corp/slow-sql");
        assertTrue(r.output, r.ok);
        assertFalse("不报「未确认导航完成」：" + r.output, r.output.contains("未确认导航完成"));
        assertTrue(r.output, headline(r).contains("还没加载完"));
        JsonObject receipt = receipt(r);
        assertEquals("opened_loading", text(receipt, "status"));
        assertEquals("loading", text(receipt, "readyState"));
        assertFalse(receipt.get("complete").getAsBoolean());
        assertEquals("http://oa.corp/slow-sql", text(receipt, "url"));
        assertTrue(text(receipt, "hint").contains("不要重复 open"));
    }

    @Test public void aShellWithManyNodesButNoTextIsFlaggedAsMaybeStillRendering() {
        page.domNodes = 200;
        page.bodyText = "";
        ToolResult r = open(manager, "http://oa.corp/spa");
        assertEquals("opened", text(receipt(r), "status"));
        assertTrue(receipt(r).get("spaShellOnly").getAsBoolean());
        assertTrue(text(receipt(r), "hint").contains("单页应用"));
    }

    @Test public void theBrowsersOwnErrorPageIsReportedAsAFailedNavigation() {
        page.landsOn = "chrome-error://chromewebdata/";
        ToolResult r = open(manager, "http://oa.corp/unreachable");
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("导航失败") && r.output.contains("错误页"));
    }

    @Test public void backAndRefreshKeepTheirOldHeadlineAndCarryTheLandingInfo() throws Exception {
        assertTrue(open(manager, "http://oa.corp/one").ok);
        page.landsOn = null;
        page.domNodes = 60;
        page.bodyText = "第二页";
        ToolResult again = open(manager, "http://oa.corp/two");
        assertTrue(again.ok);
        String back = session.back();
        assertEquals("已后退", back.split("\n")[0]);
        assertEquals("back", text(lastLine(back), "action"));
        assertEquals("opened", text(lastLine(back), "status"));
        String refresh = session.refresh();
        assertEquals("已刷新", refresh.split("\n")[0]);
        assertEquals("refresh", text(lastLine(refresh), "action"));
        assertEquals("P1", text(lastLine(refresh), "targetId"));
    }

    @Test public void withTheSwitchOffTheOldBehaviourIsBack() throws Exception {
        session.adoptConfig(legacy());
        assertEquals("只查 readyState，回原来的那一句", "已打开: http://oa.corp/x", session.open("http://oa.corp/x"));
        assertEquals("后退、刷新还是原来那一句话", "已后退", session.back());
        assertEquals("已刷新", session.refresh());
        page.readyState = "loading";
        try { session.open("http://oa.corp/slow"); fail("旧口径：到点没加载完就抛原来的错"); }
        catch (IOException old) { assertTrue(old.getMessage(), old.getMessage().contains("等待页面readyState=complete超时，未确认导航完成")); }
    }

    private static String lastAuditOrigin(Path auditFile) throws Exception {
        List<String> lines = Files.readAllLines(auditFile, StandardCharsets.UTF_8);
        String last = null;
        for (String line : lines) if (!line.trim().isEmpty()) last = line;
        assertNotNull("审计里至少有一行", last);
        return JsonParser.parseString(last).getAsJsonObject().get("origin").getAsString();
    }

    @Test public void theAuditRecordsTheAddressOfTheTabTheActionReallyRanOn() throws Exception {
        Path auditFile = tmp.getRoot().toPath().resolve("audit").resolve("audit.jsonl");
        manager.bindAudit(new BrowserAudit(auditFile));
        BrowserTabHandle a = new BrowserTabHandle();
        manager.bindTabHandle("sess-A", a);
        assertTrue(new BrowserTool(manager, a).execute(json("action", "open", "url", "http://oa.corp:1111/list")).ok);
        assertNotEquals("A 用的是自己的页签，不是共用的默认页签", "P1", a.targetId());
        ToolResult status = new BrowserTool(manager, a).execute(json("action", "status"));
        assertTrue(status.output, status.ok);
        assertEquals("审计记的是动作页签的真实地址（在调用里面取的）", "http://oa.corp:1111", lastAuditOrigin(auditFile));
        manager.config().auditActualTargetUrl = false;
        assertTrue(new BrowserTool(manager, a).execute(json("action", "status")).ok);
        // 旧口径：调用结束后取共用当前页签的地址——各对话各用各的页签之后，共用的那个是空白页，记下来就是空的
        assertEquals("旧口径：调用结束后取共用当前页签的地址", "", lastAuditOrigin(auditFile));
    }

    /** P2-6：actionTarget 在 withHandle 回调后抛 RuntimeException 逃逸时也在外层 finally 清掉，下一次预检失败不记上一次残留 URL */
    @Test public void auditActionTargetThreadLocalIsClearedOnRuntimeEscape() throws Exception {
        Path auditFile = tmp.getRoot().toPath().resolve("audit-p26").resolve("audit.jsonl");
        final java.util.concurrent.atomic.AtomicInteger withHandleCalls = new java.util.concurrent.atomic.AtomicInteger();
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        BrowserSession stubborn = new BrowserSession(new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
            @Override public String currentTabId() { return "T-CURRENT"; }
            @Override public String currentPageUrl() { return "http://second.example/current"; }
            @Override public synchronized <T> T withHandle(BrowserTabHandle h, BrowserSession.TabCall<T> call) throws IOException {
                if (withHandleCalls.incrementAndGet() == 1) {
                    T out = call.run();
                    throw new IllegalStateException("模拟回调写进 actionTarget 后 RuntimeException 逃逸");
                }
                throw new IOException("预检失败：没进回调（标签页不存在）");
            }
            @Override public String open(String url) { return "已打开: " + url; }
        };
        BrowserManager m = new BrowserManager(new BrowserConfig()) {
            @Override public BrowserSession session() { return stubborn; }
            @Override public BrowserSession existingSession() { return stubborn; }
        };
        m.bindAudit(new BrowserAudit(auditFile));
        BrowserTool tool = new BrowserTool(m, null);
        try {
            tool.execute(json("action", "open", "url", "http://first.example/page"));
            fail("第一次回调后的 RuntimeException 应当原样抛给调用方");
        } catch (IllegalStateException expected) { assertTrue(expected.getMessage().contains("RuntimeException")); }
        ToolResult second = tool.execute(json("action", "status"));
        assertFalse(second.ok);
        assertEquals("池化线程/同一线程上第二次审计只记当次的当前页地址，不串第一次残留 URL", "http://second.example", lastAuditOrigin(auditFile));
        assertEquals(1, m.boundAudit().tail(10).size());
    }
}
