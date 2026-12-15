package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 危险动作确认在本机真实 Chrome 上（内网浏览器方案 BR8）：{@code danger.html} 上点了「删除」这类按钮，模型要带 userConfirmed=true，
 * 用户要在确认卡上点头，缺一样都不执行；没命中的不受影响。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。确认卡换成 {@link FakeConfirmUi}（记下问过什么、按给定回答）。
 * 没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserDangerConfirmTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private BrowserManager manager;
    private Path workspaceDir;
    private BrowserActionTool tool;
    private BrowserTool browser;
    /** 确认卡的替身：记下问过什么 */
    private FakeConfirmUi ui;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    /** 每个用例：危险清单是「删除」，用户在确认卡上点同意，页面停在 danger.html */
    @Before public void openDangerPage() throws Exception {
        workspaceDir = Files.createTempDirectory("minion-danger-ws");
        use("删除", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        fixtures.clearReports();   // 同一个夹具服务器被所有用例共用：只看本用例里的点击
        ToolResult opened = browser.execute(json("action", "open", "url", fixtures.url("/danger.html")));
        assertTrue(opened.output, opened.ok);
    }

    @After public void closeManager() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (java.util.stream.Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    private ConfirmGate gate(FakeConfirmUi confirmUi) {
        return new ConfirmGate(Config.load(tmp.getRoot().toPath()), confirmUi).forSession("sess-danger");
    }

    /** 按危险动作清单建一套工具（走 BrowserManager 的装配）；换了清单要重新 open 页面 */
    private void use(String dangerousPatterns, FakeConfirmUi confirmUi) throws Exception {
        if (manager != null) manager.shutdown();
        manager = chrome.manager("", "", dangerousPatterns);
        ui = confirmUi;
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), null, gate(confirmUi));
        browser = new BrowserTool(manager);
    }

    /** 键值对（值是字符串 / 布尔 / 数字）拼一个 JSON 对象 */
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

    private String statusText(String selector) { return parse(tool.execute(json("action", "status", "selector", selector))).getAsJsonObject("page").get("text").getAsString(); }

    private String pageVersion() { return parse(tool.execute(json("action", "status"))).getAsJsonObject("page").get("pageVersion").getAsString(); }

    /** 选择器路径的点击 */
    private ToolResult click(String selector, String receiptText, boolean confirmed) {
        JsonObject a = json("action", "click", "selector", selector, "receiptSelector", "#status", "receiptText", receiptText,
                "expectedVersion", pageVersion(), "timeoutMs", "3000");
        if (confirmed) a.addProperty("userConfirmed", true);
        return tool.execute(a);
    }

    /** 引用路径的点击（先取快照，按角色 + 名字找到引用） */
    private ToolResult clickRef(String role, String name, String receiptText, boolean confirmed) {
        JsonObject snapshot = parse(tool.execute(json("action", "ax_snapshot")));
        JsonObject a = json("action", "click", "ref", "@" + ref(snapshot, role, name), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#status", "receiptText", receiptText);
        if (confirmed) a.addProperty("userConfirmed", true);
        return tool.execute(a);
    }

    private static String ref(JsonObject snapshot, String role, String name) {
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals(role) && m.group(3).equals(name)) return m.group(1);
        }
        fail("快照里没有 " + role + " \"" + name + "\": " + snapshot.get("tree").getAsString());
        return "";
    }

    private static void assertRefused(ToolResult r, String... words) {
        assertFalse(r.output, r.ok);
        for (String word : words) assertTrue(r.output, r.output.contains(word));
    }

    private void assertNothingHappened() {
        assertEquals("未操作", statusText("#status"));
        assertTrue("页面没收到点击", fixtures.reports("danger").isEmpty());
    }

    // ===================== 要 userConfirmed，也要用户点头 =====================

    @Test public void aDangerousClickNeedsUserConfirmedAndThenTheUsersApproval() {
        assertRefused(click("#del", "点了删除", false), "危险动作未执行", "删除", "userConfirmed");
        assertTrue("没带 userConfirmed 就不弹卡", ui.asked.isEmpty());
        assertNothingHappened();
        ToolResult done = click("#del", "点了删除", true);
        assertTrue(done.output, done.ok);
        assertEquals("弹了一张卡，上面写清在哪、点什么、命中哪个字样", 1, ui.asked.size());
        String card = ui.asked.get(0);
        assertTrue(card, card.contains("删除") && card.contains("browser.dangerousPatterns") && card.contains("http://127.0.0.1:" + fixtures.port()));
        assertEquals("点了删除", statusText("#status"));
        assertEquals(java.util.Arrays.asList("删除"), fixtures.reports("danger"));
    }

    @Test public void whenTheUserRejectsOnTheCardTheClickIsNotExecuted() {
        FakeConfirmUi rejecting = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        BrowserActionTool refusing = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), null, gate(rejecting));
        JsonObject snapshot = parse(refusing.execute(json("action", "ax_snapshot")));
        ToolResult r = refusing.execute(json("action", "click", "ref", "@" + ref(snapshot, "button", "删除"), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#status", "receiptText", "点了删除", "userConfirmed", true));
        assertRefused(r, "危险动作被拒绝", "删除");
        assertEquals(1, rejecting.asked.size());
        assertNothingHappened();
    }

    @Test public void withoutAConfirmationChannelTheClickIsRefusedEvenWithUserConfirmed() {
        // 后台子 Agent 那样的非交互作用域：确认门问都不问直接拒绝
        ToolResult background = ConfirmGate.nonInteractive(() -> click("#del", "点了删除", true));
        assertRefused(background, "危险动作被拒绝", "没有确认通道");
        // 根本没有确认门的工具（不是插件建出来的那种）也一样
        BrowserActionTool bare = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        ToolResult noGate = bare.execute(json("action", "click", "selector", "#del", "receiptSelector", "#status", "receiptText", "点了删除",
                "expectedVersion", pageVersion(), "userConfirmed", true));
        assertRefused(noGate, "危险动作未执行", "没有用户确认通道");
        assertNothingHappened();
    }

    // ===================== 引用路径同一路口径 =====================

    @Test public void theRefPathChecksTheSameWay() {
        assertRefused(clickRef("button", "删除", "点了删除", false), "危险动作未执行", "userConfirmed");
        assertNothingHappened();
        assertTrue(clickRef("button", "删除订单", "点了删除订单", true).ok);
        assertEquals("点了删除订单", statusText("#status"));
        assertEquals(1, ui.asked.size());
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("删除订单"));
    }

    @Test public void theWordsOnTheButtonAroundTheTargetCountToo() throws Exception {
        // 点的是按钮里的那个小图标：它自己的文字里没有危险字样，按它所属的按钮上的文字算
        use("撤销", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/danger.html"))).ok);
        assertRefused(click("#wrap-icon", "点了撤销", false), "危险动作未执行", "撤销");
        assertNothingHappened();
        assertTrue(click("#wrap-icon", "点了撤销", true).ok);
        assertEquals("点了撤销", statusText("#status"));
    }

    /** 插件建工具时把本会话的确认门交给 BrowserActionTool（内网浏览器方案 BR8）：危险点击真的会走到用户那里 */
    @Test public void toolsMadeByThePluginCarryTheSessionsConfirmGate() throws Exception {
        BrowserConfig config = chrome.config();
        config.dangerousPatterns = "删除";
        BrowserManager byPlugin = new BrowserManager(config);
        FakeConfirmUi pluginUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        try {
            List<Tool> tools = new BrowserPlugin(config, byPlugin, null)
                    .createTools(new ToolContext(new Workspace(workspaceDir.toString()), null, null, gate(pluginUi)));
            // 插件把审计挂在「程序目录」下（测试里就是仓库的 target/）：换成自己的临时目录，不往仓库里写东西
            byPlugin.bindAudit(new BrowserAudit(tmp.getRoot().toPath().resolve("audit.jsonl")));
            BrowserActionTool action = null;
            BrowserTool navigation = null;
            for (Tool t : tools) {
                if (t instanceof BrowserActionTool) action = (BrowserActionTool) t;
                if (t instanceof BrowserTool) navigation = (BrowserTool) t;
            }
            assertNotNull(action);
            assertTrue(navigation.execute(json("action", "open", "url", fixtures.url("/danger.html"))).ok);
            JsonObject snapshot = parse(action.execute(json("action", "ax_snapshot")));
            JsonObject click = json("action", "click", "ref", "@" + ref(snapshot, "button", "删除"), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                    "receiptSelector", "#status", "receiptText", "点了删除", "userConfirmed", true);
            ToolResult done = action.execute(click);
            assertTrue(done.output, done.ok);
            assertEquals("弹了一张卡", 1, pluginUi.asked.size());
        } finally { byPlugin.shutdown(); }
    }

    @Test public void iconButtonsUseTheirLabelInputButtonsTheirValueAndHiddenOnesAreNotMatched() throws Exception {
        // 「删除」也在清单里：不显示的那个按钮（#hidden，文字就是「删除」）正好用来验「不显示的不按文字匹配」
        use("作废, 审批通过, 提交, 删除", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/danger.html"))).ok);
        assertRefused(click("#void", "点了作废", false), "危险动作未执行", "作废");
        assertRefused(click("#approve", "点了审批通过", false), "危险动作未执行", "审批通过");
        assertRefused(click("#submit", "点了提交", false), "危险动作未执行", "提交");
        assertNothingHappened();
        assertTrue(click("#void", "点了作废", true).ok);
        assertEquals("到这里只为 #void 弹过一张卡", 1, ui.asked.size());
        // 不显示的按钮：文字类字样不看它（点击自己会因为不可交互而失败，但那不是危险动作的拒绝，也不弹卡）
        ToolResult hidden = click("#hidden", "x", false);
        assertFalse(hidden.ok);
        assertFalse(hidden.output, hidden.output.contains("危险动作"));
        assertEquals(1, ui.asked.size());
    }

    @Test public void ordinaryClicksAreUntouchedAndWithoutPatternsNothingIsAsked() throws Exception {
        assertTrue(click("#save", "点了保存", false).ok);
        assertTrue("没命中就不弹卡", ui.asked.isEmpty());
        use("", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/danger.html"))).ok);
        assertTrue("没配清单：点「删除」也和以前一样", click("#del", "点了删除", false).ok);
        assertTrue(ui.asked.isEmpty());
    }

    // ===================== 选择器写法 / 配置有误 =====================

    @Test public void cssPatternsMatchOnBothPathsAndLeaveOthersAlone() throws Exception {
        use("css=.danger-zone, css=#submit", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/danger.html"))).ok);
        assertRefused(click("#plain", "点了普通按钮", false), "危险动作未执行", ".danger-zone");
        assertRefused(click("#submit", "点了提交", false), "危险动作未执行", "#submit");
        assertRefused(clickRef("button", "普通按钮", "点了普通按钮", false), "危险动作未执行", ".danger-zone");
        assertTrue("没命中的不拦", click("#del", "点了删除", false).ok);
        assertRefused(clickRef("link", "提交", "点了提交", false), "危险动作未执行", "#submit");
    }

    @Test public void brokenPatternsRefuseClicksWithTheReason() throws Exception {
        use("css=a[", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/danger.html"))).ok);
        assertRefused(click("#save", "点了保存", true), "不合法", "a[");
        use("css=", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/danger.html"))).ok);
        assertRefused(click("#save", "点了保存", true), "配置有误", "css=");
        assertNothingHappened();
    }

    @Test public void paginateRefusesWhenTheNextButtonIsDangerous() throws Exception {
        use("下一页", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/table-pagination.html"))).ok);
        ToolResult out = tool.execute(json("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "pages", "5"));
        assertRefused(out, "paginate 未执行", "下一页");
        assertEquals("翻页之前就拒绝了：还停在第 1 页", "1", statusText("#page"));
    }
}
