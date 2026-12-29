package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentRuntime;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 站点档案在本机真实 Chrome 上（内网浏览器方案 BR15）：当前页面属于某个站点时 status / ax_snapshot 带摘要、页面信息里说一句；
 * 档案里的 denyClickText 和 browser.dangerousPatterns 走同一道确认，卡片上写明是哪一份清单；离开这个站点就不再算；
 * site_list / site_get / site_save（存档案一律要用户在确认卡上同意）；browser 子 Agent 派出去那一刻的系统提示词里带当前站点的摘要。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例；档案都存在各用例自己的临时目录里（不碰 {@code <程序目录>/.minion}）。
 * 没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserSiteRealTest {
    private static BrowserFixtureServer fixtures, other;
    private static RealChrome chrome;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        other = BrowserFixtureServer.start("localhost");
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (other != null) other.stop();
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private Path sitesDir;
    private BrowserSiteStore store;
    private Path workspaceDir;
    private BrowserActionTool tool;
    private BrowserTool browser;
    /** 确认卡的替身：记下问过什么 */
    private FakeConfirmUi ui;

    /** 每个用例：自己的档案目录，页面停在 danger.html */
    @Before public void openDangerPage() throws Exception {
        workspaceDir = Files.createTempDirectory("minion-site-ws");
        sitesDir = tmp.getRoot().toPath().resolve("sites");   // 还不存在：只读的路径上不该把它建出来
        store = new BrowserSiteStore(sitesDir);
        use("", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        fixtures.clearReports();
        assertTrue(open(fixtures.url("/danger.html")));
    }

    @After public void closeManager() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (java.util.stream.Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    /** 按危险动作清单建一套工具，档案目录换成自己的；换了清单要重新 open 页面 */
    private void use(String dangerousPatterns, FakeConfirmUi confirmUi) throws Exception {
        if (manager != null) manager.shutdown();
        manager = chrome.manager("", "", dangerousPatterns);
        manager.setSites(store);
        ui = confirmUi;
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), null, gate(confirmUi));
        browser = new BrowserTool(manager);
    }

    private ConfirmGate gate(FakeConfirmUi confirmUi) {
        return new ConfirmGate(Config.load(tmp.getRoot().toPath()), confirmUi).forSession("sess-site");
    }

    private static String origin() { return "http://127.0.0.1:" + fixtures.port(); }

    /** 这个夹具服务器的档案（名字、不要点的字样） */
    private BrowserSite site(String id, String name, String... deny) throws Exception {
        BrowserSite s = BrowserSite.of(id, name, origin());
        for (String word : deny) s.denyClickText.add(word);
        s.notes = "待办在左侧第二个菜单；明细要点开才看得到";
        s.paths.put("待办", "/todo");
        s.selectors.put("用户名", "#user");
        store.save(s);
        return s;
    }

    private boolean open(String url) { return browser.execute(json("action", "open", "url", url)).ok; }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof JsonElement) o.add(String.valueOf(pairs[i]), (JsonElement) value);
            else if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else if (value instanceof Number) o.addProperty(String.valueOf(pairs[i]), (Number) value);
            else if (value instanceof JsonObject) o.add(String.valueOf(pairs[i]), (JsonObject) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private JsonObject status() { return parse(tool.execute(json("action", "status"))); }

    private String statusText(String selector) { return parse(tool.execute(json("action", "status", "selector", selector))).getAsJsonObject("page").get("text").getAsString(); }

    private String pageVersion() { return status().getAsJsonObject("page").get("pageVersion").getAsString(); }

    /** 选择器路径的点击 */
    private ToolResult click(String selector, String receiptText, boolean confirmed) {
        JsonObject a = json("action", "click", "selector", selector, "receiptSelector", "#status", "receiptText", receiptText,
                "expectedVersion", pageVersion(), "timeoutMs", "3000");
        if (confirmed) a.addProperty("userConfirmed", true);
        return tool.execute(a);
    }

    private static void assertRefused(ToolResult r, String... words) {
        assertFalse(r.output, r.ok);
        for (String word : words) assertTrue(r.output, r.output.contains(word));
    }

    private void assertNothingHappened() {
        assertEquals("未操作", statusText("#status"));
        assertTrue("页面没收到点击", fixtures.reports("danger").isEmpty());
    }

    // ===================== 摘要 =====================

    @Test public void statusAndSnapshotCarryTheSummaryAndThePageInfoNamesTheSite() throws Exception {
        BrowserSite oa = site("oa", "办公OA", "保存");
        StringBuilder longNotes = new StringBuilder();
        for (int i = 0; i < 40; i++) longNotes.append("这是一段很长的备注，用来看截断。");   // 远超 600 字
        oa.notes = longNotes.toString();
        store.save(oa);
        JsonObject state = status();
        JsonObject site = state.getAsJsonObject("site");
        assertNotNull(state.toString(), site);
        assertEquals("oa", site.get("id").getAsString());
        assertEquals("办公OA", site.get("name").getAsString());
        assertEquals("长备注截到 600 字再加省略号", 601, site.get("notes").getAsString().length());
        assertTrue(site.get("notes").getAsString().endsWith("…"));
        assertEquals(Arrays.asList("保存"), strings(site.getAsJsonArray("denyClickText")));
        assertEquals("摘要里只有这四样，不带路径和选择器", 4, site.entrySet().size());

        JsonObject snapshot = parse(tool.execute(json("action", "ax_snapshot")));
        assertTrue(snapshot.toString(), snapshot.has("site"));
        assertEquals("oa", snapshot.getAsJsonObject("site").get("id").getAsString());
        assertTrue("快照自己的字段照旧", snapshot.has("tree") && snapshot.has("snapshotVersion"));

        String info = browser.execute(json("action", "status")).output;
        assertTrue(info, info.contains("站点档案: 办公OA（oa）"));
        assertTrue(info, info.contains("不要点: 保存（这个站点的规矩，点了要用户确认）"));

        // 手改文件：不用重启，下一次 status 就是新的
        Path file = sitesDir.resolve("oa.json");
        String body = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        Files.write(file, body.replace("办公OA", "手改过的OA").getBytes(StandardCharsets.UTF_8));
        assertEquals("手改过的OA", status().getAsJsonObject("site").get("name").getAsString());
        assertTrue(browser.execute(json("action", "status")).output.contains("站点档案: 手改过的OA（oa）"));
    }

    @Test public void aPageOutsideEverySiteCarriesNoSummary() throws Exception {
        site("oa", "办公OA", "保存");
        assertTrue(open("about:blank"));
        assertFalse(status().has("site"));
        assertFalse(browser.execute(json("action", "status")).output.contains("站点档案"));
    }

    // ===================== denyClickText 走同一道确认 =====================

    @Test public void theSitesDeniedWordNeedsTheUsersApprovalEvenWithNoConfiguredPatterns() throws Exception {
        site("oa", "办公OA", "保存");
        assertRefused(click("#save", "点了保存", false), "危险动作未执行", "保存", "userConfirmed");
        assertTrue("没带 userConfirmed 就不弹卡", ui.asked.isEmpty());
        assertNothingHappened();
        ToolResult done = click("#save", "点了保存", true);
        assertTrue(done.output, done.ok);
        assertEquals("弹了一张卡，写清是这个站点的规矩", 1, ui.asked.size());
        String card = ui.asked.get(0);
        assertTrue(card, card.contains("站点档案「办公OA（oa）」的 denyClickText") && card.contains("保存") && card.contains(origin()));
        assertFalse("没配 browser.dangerousPatterns 就别提它", card.contains("命中 browser.dangerousPatterns"));
        assertEquals("点了保存", statusText("#status"));
        assertTrue("没在档案里的字样照旧不问", click("#plain", "点了普通按钮", false).ok);
        assertEquals(1, ui.asked.size());
    }

    @Test public void theRefPathChecksSiteWordsTheSameWay() throws Exception {
        site("oa", "办公OA", "保存");
        assertRefused(clickRef("button", "保存", "点了保存", false), "危险动作未执行", "站点档案「办公OA（oa）」的 denyClickText", "userConfirmed");
        assertTrue("没带 userConfirmed 就不弹卡", ui.asked.isEmpty());
        assertNothingHappened();
        assertTrue(clickRef("button", "保存", "点了保存", true).ok);
        assertEquals("点了保存", statusText("#status"));
        assertEquals(1, ui.asked.size());
        assertTrue("没在档案里的字样照旧不问", clickRef("button", "普通按钮", "点了普通按钮", false).ok);
        assertEquals(1, ui.asked.size());
    }

    @Test public void whenTheUserRejectsTheCardTheClickIsNotExecuted() throws Exception {
        site("oa", "办公OA", "保存");
        BrowserActionTool refusing = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), null, gate(new FakeConfirmUi(ConfirmUi.Decision.REJECT)));
        ToolResult r = refusing.execute(json("action", "click", "selector", "#save", "receiptSelector", "#status", "receiptText", "点了保存",
                "expectedVersion", pageVersion(), "userConfirmed", true));
        assertRefused(r, "危险动作被拒绝", "站点档案「办公OA（oa）」的 denyClickText");
        assertNothingHappened();
        // 后台子 Agent 那样的非交互作用域：问都不问直接拒绝
        ToolResult background = ConfirmGate.nonInteractive(() -> click("#save", "点了保存", true));
        assertRefused(background, "危险动作被拒绝", "没有确认通道");
        // 根本没有确认门的工具（不是插件建出来的那种）也一样
        BrowserActionTool bare = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        assertRefused(bare.execute(json("action", "click", "selector", "#save", "receiptSelector", "#status", "receiptText", "点了保存",
                "expectedVersion", pageVersion(), "userConfirmed", true)), "危险动作未执行", "没有用户确认通道");
        assertNothingHappened();
    }

    @Test public void configuredPatternsAndSitePatternsEachNameTheirOwnSource() throws Exception {
        use("删除", new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        site("oa", "办公OA", "保存");
        assertTrue(open(fixtures.url("/danger.html")));
        assertTrue(click("#del", "点了删除", true).ok);
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("命中 browser.dangerousPatterns 的字样「删除」"));
        assertTrue(click("#save", "点了保存", true).ok);
        assertTrue(ui.asked.get(1), ui.asked.get(1).contains("命中 站点档案「办公OA（oa）」的 denyClickText 的字样「保存」"));
        assertEquals("页面上的实际文字", "点了保存", statusText("#status"));
        // 两份清单里都有的字样：算站点档案的（更具体的那一份）
        site("oa", "办公OA", "保存", "删除");
        assertTrue(open(fixtures.url("/danger.html")));
        assertTrue(click("#del", "点了删除", true).ok);
        assertTrue(ui.asked.get(2), ui.asked.get(2).contains("站点档案「办公OA（oa）」的 denyClickText"));
    }

    @Test public void leavingTheSiteDropsItsDeniedWords() throws Exception {
        site("oa", "办公OA", "保存");
        assertTrue("另一个源上的同一张页面", open(other.url("/danger.html")));
        assertFalse("另一个源上的同一张页面不带摘要", status().has("site"));
        assertTrue("不在档案里的站点上点「保存」和以前一样", click("#save", "点了保存", false).ok);
        assertTrue("没弹卡", ui.asked.isEmpty());
    }

    @Test public void paginateRefusesWhenTheNextButtonCarriesTheSitesDeniedWord() throws Exception {
        site("oa", "办公OA", "下一页");
        assertTrue(open(fixtures.url("/table-pagination.html")));
        ToolResult out = tool.execute(json("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "pages", "5"));
        assertRefused(out, "paginate 未执行", "下一页", "站点档案「办公OA（oa）」的 denyClickText");
        assertEquals("翻页之前就拒绝了：还停在第 1 页", "1", statusText("#page"));
    }

    // ===================== site_list / site_get / site_save =====================

    @Test public void siteListAndGetReadTheStore() throws Exception {
        ToolResult empty = tool.execute(json("action", "site_list"));
        assertTrue(empty.output, empty.ok);
        JsonObject list = parse(empty);
        assertEquals(0, list.getAsJsonArray("sites").size());
        assertEquals(sitesDir.toString(), list.get("dir").getAsString());
        assertEquals(0, list.getAsJsonArray("problems").size());
        site("oa", "办公OA", "保存");
        list = parse(tool.execute(json("action", "site_list")));
        assertEquals(1, list.getAsJsonArray("sites").size());
        JsonObject one = list.getAsJsonArray("sites").get(0).getAsJsonObject();
        assertEquals("oa", one.get("id").getAsString());
        assertEquals("办公OA", one.get("name").getAsString());
        assertEquals(1, one.get("denyClickCount").getAsInt());
        assertTrue(list.get("dir").getAsString().equals(sitesDir.toString()));
        Files.write(sitesDir.resolve("broken.json"), "{ 坏的".getBytes(StandardCharsets.UTF_8));
        list = parse(tool.execute(json("action", "site_list")));
        assertEquals("读不出来的文件说清是哪个", 1, list.getAsJsonArray("problems").size());
        assertTrue(list.getAsJsonArray("problems").get(0).getAsString().startsWith("broken.json: "));

        JsonObject got = parse(tool.execute(json("action", "site_get", "siteId", "oa")));
        assertEquals("oa", got.get("id").getAsString());
        assertEquals("/todo", got.getAsJsonObject("paths").get("待办").getAsString());
        assertEquals(sitesDir.resolve("oa.json").toString(), got.get("file").getAsString());
        assertTrue(tool.execute(json("action", "site_get", "siteId", "nope")).output.contains("没有这个站点档案：nope"));
        assertTrue(tool.execute(json("action", "site_get")).output.contains("site_get 需要 siteId"));
    }

    @Test public void aToolWithoutAProfileDirectorySaysSo() throws Exception {
        manager.setSites(null);
        for (String action : new String[]{"site_list", "site_get"})
            assertTrue(tool.execute(json("action", action, "siteId", "oa")).output.contains("没有站点档案目录"));
        assertTrue(tool.execute(json("action", "site_save", "site", json("id", "oa", "name", "OA", "origins", array(origin())), "userConfirmed", true)).output.contains("没有站点档案目录"));
        assertTrue("没弹卡", ui.asked.isEmpty());
    }

    @Test public void siteSaveAlwaysNeedsUserConfirmedAndTheUsersApproval() throws Exception {
        JsonObject profile = json("name", "办公OA", "denyClickText", array("保存", " 保存 ", "作废"), "notes", "待办在左侧第二个菜单",
                "paths", json("待办", "/todo"), "selectors", json("用户名", "#user"), "login", json("mode", "sso"));
        ToolResult refused = tool.execute(json("action", "site_save", "site", profile));
        assertRefused(refused, "站点档案没有保存", "新建", "办公OA", "denyClickText", "userConfirmed");
        assertTrue("没带 userConfirmed 就不弹卡", ui.asked.isEmpty());
        assertTrue("没写文件", store.list().isEmpty());
        assertFalse("连目录都没建", Files.exists(sitesDir));

        ToolResult saved = tool.execute(json("action", "site_save", "site", profile, "userConfirmed", true));
        assertTrue(saved.output, saved.ok);
        assertEquals("弹了一张卡，上面写清源和不要点的字样", 1, ui.asked.size());
        String card = ui.asked.get(0);
        assertTrue(card, card.contains("新建站点档案") && card.contains("办公OA") && card.contains(origin()) && card.contains("不要点的字样：保存、作废"));
        JsonObject out = parse(saved);
        assertTrue(out.get("saved").getAsBoolean());
        assertTrue(out.get("created").getAsBoolean());
        assertEquals("不带 id / origins 就按当前页面取：主机名是 127.0.0.1 → 127-0-0-1，源是当前页面的", "127-0-0-1", out.getAsJsonObject("site").get("id").getAsString());
        assertEquals(Arrays.asList(origin()), strings(out.getAsJsonObject("site").getAsJsonArray("origins")));
        assertEquals("存下去的是规范化之后的", Arrays.asList("保存", "作废"), strings(out.getAsJsonObject("site").getAsJsonArray("denyClickText")));
        assertEquals(sitesDir.resolve("127-0-0-1.json").toString(), out.getAsJsonObject("site").get("file").getAsString());
        assertTrue(Files.isRegularFile(sitesDir.resolve("127-0-0-1.json")));
        assertEquals("存完当前页面就有档案了", "127-0-0-1", status().getAsJsonObject("site").get("id").getAsString());
        // 档案一存，这个站点上的「保存」马上要确认
        assertRefused(click("#save", "点了保存", false), "危险动作未执行", "127-0-0-1");
        assertEquals(1, ui.asked.size());
    }

    @Test public void aNewSitesNameDefaultsToThePageTitleAndTheIdToTheHostName() throws Exception {
        ToolResult saved = tool.execute(json("action", "site_save", "site", new JsonObject(), "userConfirmed", true));
        assertTrue(saved.output, saved.ok);
        JsonObject site = parse(saved).getAsJsonObject("site");
        assertEquals("127-0-0-1", site.get("id").getAsString());
        assertEquals("页面标题", "danger", site.get("name").getAsString());
        assertEquals(Arrays.asList(origin()), strings(site.getAsJsonArray("origins")));
        assertEquals(1, ui.asked.size());
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("新建站点档案「danger（127-0-0-1）」"));

        // 已有档案的站点上再不带 id 存：不悄悄覆盖
        assertRefused(tool.execute(json("action", "site_save", "site", new JsonObject(), "userConfirmed", true)),
                "已经有档案了", "siteId=127-0-0-1");
        assertEquals(1, ui.asked.size());
        assertEquals(1, store.list().size());
        assertEquals("danger", store.get("127-0-0-1").name);
    }

    @Test public void anEmptyPageGivesNoDefaultsSoTheModelHasToSayWhatTheSiteIs() throws Exception {
        assertTrue(open("about:blank"));
        assertRefused(tool.execute(json("action", "site_save", "site", new JsonObject(), "userConfirmed", true)), "新站点要带 id");
        assertRefused(tool.execute(json("action", "site_save", "site", json("id", "blank"), "userConfirmed", true)), "新站点要带 origins");
        assertTrue(ui.asked.isEmpty());
        assertTrue(store.list().isEmpty());
    }

    @Test public void siteSaveWithASiteIdChangesOnlyTheFieldsThatWereSent() throws Exception {
        site("oa", "办公OA", "保存");
        JsonObject patch = json("notes", "改过了的备注");
        // 2026-12-25 对标优化（B 组）：browser.siteMergeByDefault 出厂 true，notes 是带日期追加到旧备注后面（旧的不丢）
        ToolResult saved = tool.execute(json("action", "site_save", "siteId", "oa", "site", patch, "userConfirmed", true));
        assertTrue(saved.output, saved.ok);
        JsonObject out = parse(saved);
        assertFalse(out.get("created").getAsBoolean());
        assertEquals(Arrays.asList("notes"), strings(out.getAsJsonArray("changed")));
        BrowserSite back = store.get("oa");
        assertTrue("旧备注在前，新备注带日期接在后面：" + back.notes,
                back.notes.startsWith("待办在左侧第二个菜单；明细要点开才看得到\n[") && back.notes.endsWith("] 改过了的备注"));
        assertEquals("没带的字段保持原值", "办公OA", back.name);
        assertEquals(Arrays.asList("保存"), back.denyClickText);
        assertEquals("/todo", back.paths.get("待办"));
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("修改站点档案「办公OA（oa）」"));
        // 这一次带 mode=replace：按 2.4.40 的行为整项替换
        saved = tool.execute(json("action", "site_save", "siteId", "oa", "site", patch, "mode", "replace", "userConfirmed", true));
        assertTrue(saved.output, saved.ok);
        assertEquals("改过了的备注", store.get("oa").notes);
        // 带了的整项替换：给一个空的 denyClickText 就是把它清空
        saved = tool.execute(json("action", "site_save", "siteId", "oa", "site", json("denyClickText", new JsonArray()), "userConfirmed", true));
        assertTrue(saved.output, saved.ok);
        assertTrue(store.get("oa").denyClickText.isEmpty());
        assertEquals("备注还在", "改过了的备注", store.get("oa").notes);
        // site 里带了另一个 id：不悄悄改名（档案的 id 就是文件名）
        assertRefused(tool.execute(json("action", "site_save", "siteId", "oa", "site", json("id", "other", "name", "改名"), "userConfirmed", true)),
                "id（other）和 siteId（oa）不一致");
        assertEquals("办公OA", store.get("oa").name);
        assertNull(store.get("other"));
        assertEquals(1, store.list().size());
        // 带了一个新的 siteId = 新建
        saved = tool.execute(json("action", "site_save", "siteId", "hr", "site", json("name", "人事", "origins", array("http://hr:8080/")), "userConfirmed", true));
        assertTrue(saved.output, saved.ok);
        assertTrue(parse(saved).get("created").getAsBoolean());
        assertEquals(2, store.list().size());
    }

    @Test public void anInvalidProfileIsRefusedWithEveryProblemBeforeAnyCardIsShown() throws Exception {
        ToolResult refused = tool.execute(json("action", "site_save", "site",
                json("id", "OA", "origins", array("不是地址"), "paths", json("a", "没有斜杠")), "userConfirmed", true));
        assertRefused(refused, "站点档案不合规，没有保存", "id 只能是小写字母", "origins 第 1 项「不是地址」", "paths「a」的值要以 / 开头");
        assertFalse("名字没带就按页面标题取，所以不报名字", refused.output.contains("name 不能为空"));
        assertTrue("还没到问用户那一步", ui.asked.isEmpty());
        assertTrue(store.list().isEmpty());
        assertRefused(tool.execute(json("action", "site_save")), "site_save 需要 site");
        assertRefused(tool.execute(json("action", "site_save", "site", "办公OA", "userConfirmed", true)), "site_save 需要 site");
        assertRefused(tool.execute(json("action", "site_save", "site", json("origins", "http://oa"), "userConfirmed", true)), "site 里的 origins 要是数组");
        assertRefused(tool.execute(json("action", "site_save", "site", json("paths", "x"), "userConfirmed", true)), "site 里的 paths 要是对象");
        assertRefused(tool.execute(json("action", "site_save", "site", json("name", 42), "userConfirmed", true)), "site 里的 name 要是字符串");
    }

    @Test public void whenTheUserRejectsTheProfileIsNotSaved() throws Exception {
        FakeConfirmUi rejecting = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        BrowserActionTool refusing = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), null, gate(rejecting));
        assertRefused(refusing.execute(json("action", "site_save", "site", json("name", "办公OA"), "userConfirmed", true)), "用户没有确认");
        assertEquals("问过了，用户拒绝", 1, rejecting.asked.size());
        assertTrue(store.list().isEmpty());
        BrowserActionTool bare = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        assertRefused(bare.execute(json("action", "site_save", "site", json("name", "办公OA"), "userConfirmed", true)), "没有用户确认通道");
        ToolResult background = ConfirmGate.nonInteractive(() -> tool.execute(json("action", "site_save", "site", json("name", "办公OA"), "userConfirmed", true)));
        assertRefused(background, "没有确认通道");
        assertTrue(store.list().isEmpty());
    }

    // ===================== browser 子 Agent 的提示词 =====================

    /** 一个主 Agent + browser 子 Agent；5 个浏览器工具带着同一个页签句柄（和插件建工具时一样）。句柄和带句柄的 BrowserActionTool 记在 rigHandle / rigAction 上 */
    private BrowserTabHandle rigHandle;
    private BrowserActionTool rigAction;

    private AgentLoop loopWith(FakeLlmClient child) throws Exception {
        rigHandle = new BrowserTabHandle();
        manager.bindTabHandle("s1", rigHandle);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new BrowserTool(manager, rigHandle));
        rigAction = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), rigHandle, gate(ui));
        registry.register(rigAction);
        registry.register(new BrowserEvalTool(manager, rigHandle));
        registry.register(new BrowserScreenshotTool(manager, new Workspace(workspaceDir.toString()), null, null, null, rigHandle));
        registry.register(new BrowserDebugTool(manager, rigHandle));
        registry.register(new ReadTool(new Workspace(workspaceDir.toString())));
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null),
                gate(new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new AgentUi() { }, null,
                new Workspace(workspaceDir.toString()), Session.create(workspaceDir.toString(), "model"));
        loop.setAgentRuntimeFactory((name, id) -> new AgentRuntime(child, name == null ? "model" : name, 60000, .8, registry, loop.workspace(), true));
        return loop;
    }

    private static void runChild(AgentLoop loop, String type) {
        loop.session().taskState.begin("看一眼", false);
        loop.runSubAgent(JsonParser.parseString("{\"description\":\"看一眼\",\"subagent_type\":\"" + type + "\"}").getAsJsonObject());
    }

    private static String lastSystem(FakeLlmClient child) { return child.requests.get(child.requests.size() - 1).messages.get(0).content; }

    @Test public void theBrowserChildsPromptCarriesTheSitesSummaryAndOnlyWhileOnThatSite() throws Exception {
        site("oa", "办公OA", "保存");
        FakeLlmClient child = new FakeLlmClient();
        AgentLoop loop = loopWith(child);
        try {
            child.addTurn("看完了");
            runChild(loop, "browser");
            String system = lastSystem(child);
            assertTrue(system, system.startsWith("[子代理角色定义 browser]\n"));
            assertTrue(system, system.contains("[当前站点档案"));
            assertTrue(system, system.contains("站点：办公OA（oa）\n") && system.contains("备注：待办在左侧第二个菜单；明细要点开才看得到\n")
                    && system.contains("不要点: 保存（这个站点的规矩，点了要用户确认）\n") && system.contains("常用路径: 待办=/todo\n")
                    && system.contains("常用选择器: 用户名=#user\n"));
            assertTrue("角色要求在前、站点档案紧跟着、通用规则在最后", system.indexOf("没做成的如实写") < system.indexOf("[当前站点档案")
                    && system.indexOf("[当前站点档案") < system.indexOf("[以上角色要求优先"));
            // 不是 browser 的子 Agent：没有这一段
            child.addTurn("看完了");
            runChild(loop, "general-purpose");
            assertEquals(2, child.requests.size());
            assertFalse(lastSystem(child).contains("[当前站点档案"));
            // 空白页不属于任何站点：browser 子 Agent 也没有这一段
            assertTrue(open("about:blank"));
            child.addTurn("看完了");
            runChild(loop, "browser");
            assertEquals(3, child.requests.size());
            assertFalse(lastSystem(child).contains("[当前站点档案"));
            assertTrue("角色提示词本身照旧", lastSystem(child).startsWith("[子代理角色定义 browser]\n"));

            // 严格隔离：带句柄的工具第一次用会另开这个对话自己的专属页签；显式 switch_tab 到 danger.html 那个页签才登记成它的
            // （会话当前就在那一页上：不拿别的页签当这个会话的，也不拿绑定的那个页签硬凑）
            assertTrue(open(fixtures.url("/danger.html")));
            String dangerTab = status().get("tab").getAsString();
            assertTrue("显式切到 danger.html 那个页签", rigAction.execute(json("action", "switch_tab", "targetId", dangerTab)).ok);
            assertTrue(rigHandle.bound());
            assertEquals("绑的就是那一页", dangerTab, rigHandle.targetId());
            child.addTurn("看完了");
            runChild(loop, "browser");
            assertEquals(4, child.requests.size());
            assertTrue("绑的页签就是会话当前页签：有这一段", lastSystem(child).contains("办公OA（oa）"));
            String bound = rigHandle.targetId();
            // 会话当前页签换到同一个站点的另一个页签上（它自己也有档案）：这个会话的工具会落在绑定的那个页签上，所以不拿当前页签的档案来凑
            assertTrue(tool.execute(json("action", "new_tab", "value", fixtures.url("/danger.html"), "switch", true)).ok);
            assertFalse("会话当前页签换成了新页签", bound.equals(status().get("tab").getAsString()));
            assertEquals("新页签上自己是有档案的", "oa", status().getAsJsonObject("site").get("id").getAsString());
            // P2-1 后：currentSite 按工具句柄实际绑定的页（bound，danger.html 属于 oa）取档案，而不是因句柄-less 当前页切到别的页就丢空
            child.addTurn("看完了");
            runChild(loop, "browser");
            assertEquals(5, child.requests.size());
            assertTrue("按句柄绑定的页取站点档案（bound 在 oa 站），不被句柄外的当前页签带偏", lastSystem(child).contains("办公OA（oa）"));
            // 严格隔离：没有会话号的调用切不到租约页；对话结束（租约释放、句柄解绑）之后那一页不再是谁的专属页，会话当前页签才回得去
            manager.releaseTabLease("s1");
            assertFalse("租约释放后句柄解绑", rigHandle.bound());
            assertTrue(tool.execute(json("action", "switch_tab", "targetId", bound)).ok);
            child.addTurn("看完了");
            runChild(loop, "browser");
            assertEquals(6, child.requests.size());
            assertTrue("会话当前回到那一页上又有了", lastSystem(child).contains("办公OA（oa）"));
            // 有定义、但不是 browser 的子 Agent：哪怕此刻所在页面有档案，也没有这一段
            java.nio.file.Path agents = Files.createDirectories(java.nio.file.Paths.get(workspaceDir.toString()).resolve(".minion").resolve("agents"));
            Files.write(agents.resolve("researcher.md"), "---\nname: researcher\ndescription: 只看资料\ntools: Read\n---\n你是资料员，只读文件。\n"
                    .getBytes(StandardCharsets.UTF_8));
            child.addTurn("看完了");
            runChild(loop, "researcher");
            assertEquals(7, child.requests.size());
            assertTrue(lastSystem(child), lastSystem(child).startsWith("[子代理角色定义 researcher]\n"));
            assertFalse(lastSystem(child), lastSystem(child).contains("[当前站点档案"));
        } finally { loop.shutdown(); }
    }

    private static final java.util.regex.Pattern REF_LINE = java.util.regex.Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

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
            java.util.regex.Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals(role) && m.group(3).equals(name)) return m.group(1);
        }
        fail("快照里没有 " + role + " \"" + name + "\": " + snapshot.get("tree").getAsString());
        return "";
    }

    // ==================== 小工具 ====================

    private static JsonArray array(String... items) {
        JsonArray a = new JsonArray();
        for (String item : items) a.add(item);
        return a;
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new java.util.ArrayList<String>();
        for (com.google.gson.JsonElement e : array) out.add(e.getAsString());
        return out;
    }
}
