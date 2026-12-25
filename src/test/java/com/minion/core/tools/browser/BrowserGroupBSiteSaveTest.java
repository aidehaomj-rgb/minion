package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P1-2 / P2-3：site_save 按 key 合并、备注带日期追加；quickNote 免确认的窄口子（只许追加备注、而且当前页面就在这个档案的站点上）；
 * 档案里的默认超时 timeouts。档案目录是测试自己的临时目录（BrowserSession.setSites），不连 Chrome：会话是替身，只报「当前页面的地址」。
 */
public class BrowserGroupBSiteSaveTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String DAY = "[" + java.time.LocalDate.now() + "] ";

    /** 会话替身：只报当前页面的地址 / 页签，和（扁平连接下）页签清单里绑定的那个页签的地址 */
    private static class SiteSession extends BrowserSession {
        volatile String pageUrl = "http://oa/todo", currentTab = "T-1";
        volatile boolean flatten = true;
        volatile String listedUrl;
        SiteSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public String currentPageUrl() { return pageUrl; }
        @Override public String currentTabId() { return currentTab; }
        @Override public boolean isFlatten() { return flatten; }
        @Override public List<String[]> tabSummaries() {
            List<String[]> out = new ArrayList<String[]>();
            out.add(new String[]{"T-1", "待办", listedUrl == null ? pageUrl : listedUrl});
            out.add(new String[]{"T-OTHER", "别的对话的页签", "http://hr/leave"});
            return out;
        }
        @Override public <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException { return call.run(); }
    }

    private static class SiteManager extends BrowserManager {
        final SiteSession stub;
        SiteManager(BrowserConfig config, SiteSession stub) { super(config); this.stub = stub; }
        @Override public BrowserSession session() { return stub; }
    }

    private Path sitesDir;
    private BrowserSiteStore store;
    private SiteSession session;
    private BrowserConfig config;
    private SiteManager manager;
    private Workspace workspace;

    @Before public void setUp() throws Exception {
        sitesDir = tmp.getRoot().toPath().resolve("sites");   // 还不存在：没存过东西之前不该把它建出来
        store = new BrowserSiteStore(sitesDir);
        session = new SiteSession();
        session.setSites(store);
        config = new BrowserConfig();
        manager = new SiteManager(config, session);
        workspace = new Workspace(tmp.newFolder("ws").toString());
    }

    /** 办公 OA 的档案：两条路径、两个选择器、一句备注、一个不要点的字样 */
    private BrowserSite oa() throws Exception {
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa");
        site.notes = "待办在左侧第二个菜单";
        site.denyClickText.add("删除");
        site.paths.put("待办", "/todo");
        site.selectors.put("用户名", "#user");
        site.selectors.put("密码", "#pass");
        store.save(site);
        return site;
    }

    private Path file() { return sitesDir.resolve("oa.json"); }
    private byte[] bytes() throws Exception { return Files.readAllBytes(file()); }

    private BrowserActionTool bare() { return new BrowserActionTool(manager, workspace); }
    private BrowserActionTool gated(FakeConfirmUi ui) throws IOException {
        return new BrowserActionTool(manager, workspace, null, new ConfirmGate(Config.load(tmp.newFolder().toPath()), ui).forSession("sess-b"));
    }
    private BrowserActionTool bound(String targetId, ConfirmGate gate) {
        BrowserTabHandle handle = new BrowserTabHandle(); handle.bind(targetId);
        return new BrowserActionTool(manager, workspace, handle, gate);
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.add(String.valueOf(pairs[i]), element(pairs[i + 1]));
        return o;
    }

    private static com.google.gson.JsonElement element(Object value) {
        if (value instanceof com.google.gson.JsonElement) return (com.google.gson.JsonElement) value;
        if (value instanceof Boolean) return new com.google.gson.JsonPrimitive((Boolean) value);
        return new com.google.gson.JsonPrimitive(String.valueOf(value));
    }

    /** site_save 的参数：siteId=oa + site 里的字段（JSON 文本）+ 其余参数 */
    private static JsonObject save(String siteJson, Object... pairs) {
        JsonObject o = json("action", "site_save", "siteId", "oa");
        o.add("site", new JsonParser().parseString(siteJson).getAsJsonObject());
        for (int i = 0; i < pairs.length; i += 2) {
            o.add(String.valueOf(pairs[i]), element(pairs[i + 1]));
        }
        return o;
    }

    private static JsonObject ok(ToolResult r) {
        assertTrue("应当成功: " + r.output, r.ok);
        return new JsonParser().parseString(r.output).getAsJsonObject();
    }

    private static void assertRefused(ToolResult r, String... words) {
        assertFalse(r.output, r.ok);
        for (String word : words) assertTrue(r.output, r.output.contains(word));
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < array.size(); i++) out.add(array.get(i).getAsString());
        return out;
    }

    // ==================== 合并 / 追加（browser.siteMergeByDefault） ====================

    /** 出厂：paths / selectors 按 key 合并（同名的新值覆盖、没提的旧 key 留着），备注带日期追加、旧备注不丢 */
    @Test public void mergeKeepsOldKeysAndAppendsDatedNotes() throws Exception {
        BrowserSite site = oa();
        JsonObject out = ok(gated(new FakeConfirmUi(ConfirmUi.Decision.APPROVE)).execute(save(
                "{\"notes\":\"SQL 查询要等 20 秒\",\"paths\":{\"新建画布\":\"/canvas/new\"},\"selectors\":{\"用户名\":\"#user-new\",\"查询按钮\":\"#search\"}}",
                "userConfirmed", true)));
        assertFalse(out.get("created").getAsBoolean());
        assertEquals(Arrays.asList("notes", "paths", "selectors"), strings(out.getAsJsonArray("changed")));
        BrowserSite back = store.get("oa");
        assertEquals("同名的新值覆盖", "#user-new", back.selectors.get("用户名"));
        assertEquals("新的 key 加进去", "#search", back.selectors.get("查询按钮"));
        assertEquals("没提的旧 key 留着", "#pass", back.selectors.get("密码"));
        assertEquals("/canvas/new", back.paths.get("新建画布"));
        assertEquals("没提的旧路径也留着", "/todo", back.paths.get("待办"));
        assertEquals("旧备注在前，新备注带日期接在后面", site.notes + "\n" + DAY + "SQL 查询要等 20 秒", back.notes);
        assertEquals("安全字段没让动就不动", Arrays.asList("删除"), back.denyClickText);
        assertEquals("存下去的和回执里的是同一份", back.notes, out.getAsJsonObject("site").get("notes").getAsString());
    }

    /** 带 mode=replace、或者 browser.siteMergeByDefault=false：按 2.4.40 的行为整项替换 */
    @Test public void replaceModeAndTheSwitchRestoreWholeFieldReplacement() throws Exception {
        oa();
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ok(gated(ui).execute(save("{\"notes\":\"整段换掉\",\"selectors\":{\"查询按钮\":\"#search\"}}", "mode", "replace", "userConfirmed", true)));
        BrowserSite back = store.get("oa");
        assertEquals("整段换掉", back.notes);
        assertEquals("selectors 整项替换：旧的两个没了", Arrays.asList("查询按钮"), new ArrayList<String>(back.selectors.keySet()));
        assertEquals("没带的字段照旧保持原值", Arrays.asList("待办"), new ArrayList<String>(back.paths.keySet()));
        // 开关关着：不带 mode 也整项替换
        config.siteMergeByDefault = false;
        ok(gated(ui).execute(save("{\"notes\":\"又换一次\",\"selectors\":{\"用户名\":\"#u2\"}}", "userConfirmed", true)));
        back = store.get("oa");
        assertEquals("又换一次", back.notes);
        assertEquals(Arrays.asList("用户名"), new ArrayList<String>(back.selectors.keySet()));
        // 开关关着时显式 mode=append 仍是合并 + 追加
        ok(gated(ui).execute(save("{\"notes\":\"追加的\",\"selectors\":{\"其它\":\"#x\"}}", "mode", "append", "userConfirmed", true)));
        back = store.get("oa");
        assertEquals("又换一次\n" + DAY + "追加的", back.notes);
        assertEquals(Arrays.asList("用户名", "其它"), new ArrayList<String>(back.selectors.keySet()));
    }

    /** 顶层的 appendNote：追加一条带日期的备注；同一句重复提交不堆叠；空白的不加 */
    @Test public void appendNoteAddsOneDatedLineAndDoesNotStackDuplicates() throws Exception {
        BrowserSite site = oa();
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        JsonObject out = ok(gated(ui).execute(save("{}", "appendNote", "  入口在左侧第二项  ", "userConfirmed", true)));
        assertEquals(Arrays.asList("notes"), strings(out.getAsJsonArray("changed")));
        String once = site.notes + "\n" + DAY + "入口在左侧第二项";
        assertEquals(once, store.get("oa").notes);
        ok(gated(ui).execute(save("{}", "appendNote", "入口在左侧第二项", "userConfirmed", true)));
        assertEquals("同一句不堆叠", once, store.get("oa").notes);
        ok(gated(ui).execute(save("{}", "appendNote", "   ", "userConfirmed", true)));
        assertEquals("空白的不加", once, store.get("oa").notes);
    }

    // ==================== quickNote：免确认的窄口子 ====================

    /** 只追加备注、而且当前页面就在这个档案的站点上：不用确认卡直接存——没有确认门的后台子 Agent 也能存；另留一行写明来源会话 */
    @Test public void quickNoteAppendsWithoutAConfirmGateWhenThePageIsOnTheSite() throws Exception {
        BrowserSite site = oa();
        byte[] before = bytes();
        ToolResult saved = bare().execute(json("action", "site_save", "siteId", "oa", "appendNote", "慢 SQL 要 wait_text 等 30 秒", "quickNote", true));
        JsonObject out = ok(saved);
        assertTrue(out.get("saved").getAsBoolean());
        assertFalse(out.get("created").getAsBoolean());
        assertTrue(out.get("quickNote").getAsBoolean());
        assertFalse("没有走确认", out.get("confirmed").getAsBoolean());
        assertEquals("没接会话号的时候用默认的那个", "browser-flow", out.get("sourceSession").getAsString());
        assertEquals(site.notes + "\n" + DAY + "慢 SQL 要 wait_text 等 30 秒", store.get("oa").notes);
        assertFalse("文件确实换了", Arrays.equals(before, bytes()));
        assertTrue("site.notes 追加也一样免确认", ok(bare().execute(json("action", "site_save", "siteId", "oa", "site", json("notes", "第二条"), "quickNote", true))).get("quickNote").getAsBoolean());
        assertTrue(store.get("oa").notes.endsWith("\n" + DAY + "第二条"));
        // 带确认门的工具也不弹卡
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);   // 弹了卡就会被拒
        ok(bound("T-1", new ConfirmGate(Config.load(tmp.newFolder().toPath()), ui).forSession("sess-g"))
                .execute(json("action", "site_save", "siteId", "oa", "appendNote", "第三条", "quickNote", true)));
        assertTrue("免确认，没有弹卡", ui.asked.isEmpty());
        assertTrue(store.get("oa").notes.endsWith("\n" + DAY + "第三条"));
        // 绑了句柄的会话：按页签清单里那个页签的地址认——会话的「当前页签」是别的对话的也算在站点上
        session.currentTab = "T-OTHER";
        session.listedUrl = "http://oa/list";
        ok(bound("T-1", null).execute(json("action", "site_save", "siteId", "oa", "appendNote", "第四条", "quickNote", true)));
        assertTrue(store.get("oa").notes.endsWith("\n" + DAY + "第四条"));
        // 审计：没有确认门的那次除了照常的一行，另有一行写明是哪个会话写的（地址只记源）
        manager.bindAudit(new BrowserAudit(tmp.getRoot().toPath().resolve("audit.jsonl")));
        BrowserActionTool sourced = bound("T-1", null);
        sourced.bindBatchP2(null, "sess-9f", 1L, null);
        ok(sourced.execute(json("action", "site_save", "siteId", "oa", "appendNote", "第五条", "quickNote", true)));
        List<String> tail = manager.boundAudit().tail(10);
        boolean provenance = false;
        for (String line : tail) {
            JsonObject entry = new JsonParser().parseString(line).getAsJsonObject();
            if (!"BrowserAction.siteNote".equals(entry.get("tool").getAsString())) continue;
            provenance = true;
            assertEquals("sess-9f", entry.get("session").getAsString());
            assertEquals("http://oa", entry.get("origin").getAsString());
            assertEquals("site_save", entry.get("action").getAsString());
            assertTrue(entry.getAsJsonObject("args").get("quickNote").getAsBoolean());
            assertEquals("记下是在哪个页签上写的", "T-1", entry.getAsJsonObject("args").get("targetId").getAsString());
            assertFalse("备注正文不进审计", line.contains("第五条"));
        }
        assertTrue("没有确认门的免确认写入另留了一行来源: " + tail, provenance);
    }

    /** P2-1：句柄绑在专属页 T-OTHER 而共享 current 在 T-1 时，currentSite() 与 site_save 默认 id/origins/name 都按句柄那一页推导 */
    @Test public void siteDefaultsAndCurrentSiteFollowTheBoundTabRatherThanSharedCurrent() throws Exception {
        store.save(BrowserSite.of("hr-portal", "人事门户", "http://hr"));
        session.currentTab = "T-1";
        session.pageUrl = "http://oa/todo";
        BrowserActionTool tool = bound("T-OTHER", new ConfirmGate(Config.load(tmp.newFolder().toPath()),
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE)).forSession("sess-1"));
        BrowserSite current = tool.currentSite();
        assertNotNull("句柄所在页 T-OTHER（http://hr/leave）能认出自己的站点档案，不再因共享 current 在 T-1 而丢空", current);
        assertEquals("hr-portal", current.id);
        ToolResult saved = tool.execute(json("action", "site_save", "site", new JsonObject(), "userConfirmed", true));
        assertTrue(saved.output, saved.ok);
        BrowserSite created = store.get("hr");
        assertNotNull("按句柄页 origin 推出新档案 id=hr 并保存", created);
        assertEquals(Collections.singletonList("http://hr"), created.origins);
    }

    /** quickNote 只放行备注：夹带安全字段或任何别的字段都直接拒绝、不写盘——不悄悄忽略夹带的字段再存 */
    @Test public void quickNoteRefusesToCarryAnyOtherFieldAndLeavesTheFileAlone() throws Exception {
        oa();
        byte[] before = bytes();
        String[][] carried = {{"denyClickText", "[\"删除\",\"作废\"]", "安全字段"}, {"origins", "[\"http://evil\"]", "安全字段"},
                {"entryUrl", "\"http://evil/x\"", "安全字段"}, {"name", "\"改名\"", ""}, {"paths", "{\"a\":\"/a\"}", ""},
                {"selectors", "{\"a\":\"#a\"}", ""}, {"login", "{\"mode\":\"sso\"}", ""}, {"timeouts", "{\"wait_text\":5000}", ""},
                {"谁也不认识的字段", "1", ""}};
        for (String[] one : carried) {
            ToolResult refused = bare().execute(save("{\"" + one[0] + "\":" + one[1] + ",\"notes\":\"顺带改一点\"}", "quickNote", true, "userConfirmed", true));
            assertRefused(refused, "站点档案没有保存", "quickNote 只能追加备注", "「" + one[0] + "」", "没有保存，也没有忽略它", "带 userConfirmed=true 走确认");
            assertTrue("明确未执行", refused.noSideEffect);
            if (!one[2].isEmpty()) assertTrue(refused.output, refused.output.contains("安全字段"));
            assertArrayEquals("原文件一个字节没变：" + one[0], before, bytes());
        }
        // 只带 appendNote、夹带的是安全字段：一样拒绝（带了 userConfirmed 也不行——这一次调用声明的是 quickNote）
        assertRefused(bare().execute(save("{\"denyClickText\":[]}", "appendNote", "一句话", "quickNote", true, "userConfirmed", true)),
                "quickNote 只能追加备注", "「denyClickText」", "安全字段");
        assertArrayEquals(before, bytes());
        assertEquals("要改安全字段：去掉 quickNote 走确认就能存", Arrays.asList("删除"), store.get("oa").denyClickText);
    }

    /** 当前页面不在档案的站点上（或者认不出页面）：quickNote 不算免确认，照旧走确认；没有确认门就失败、不写 */
    @Test public void quickNoteOffSiteStillNeedsTheConfirmGate() throws Exception {
        oa();
        byte[] before = bytes();
        JsonObject args = json("action", "site_save", "siteId", "oa", "appendNote", "别的站点的经验", "quickNote", true);
        // 没带句柄：按会话当前页面的地址认
        session.pageUrl = "http://hr/leave";
        assertRefused(bare().execute(args), "站点档案没有保存", "userConfirmed", "现在的页面不是（http://hr/leave）");
        assertRefused(bare().execute(json("action", "site_save", "siteId", "oa", "appendNote", "别的站点的经验", "quickNote", true, "userConfirmed", true)),
                "没有用户确认通道");
        // 绑了句柄、直连连接（问不到页签清单）、会话正落在别的页签上：认不出当前页面
        session.flatten = false;
        session.currentTab = "T-OTHER";
        assertRefused(bound("T-1", null).execute(args), "站点档案没有保存", "现在的页面不是（认不出当前页面）");
        assertArrayEquals("一步都没写", before, bytes());
        // 用户在确认卡上同意了才存（这次是确认过的）
        session.pageUrl = "http://oa/todo";
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        JsonObject out = ok(bound("T-1", new ConfirmGate(Config.load(tmp.newFolder().toPath()), ui).forSession("sess-g"))
                .execute(json("action", "site_save", "siteId", "oa", "appendNote", "确认过的", "quickNote", true, "userConfirmed", true)));
        assertEquals(1, ui.asked.size());
        assertTrue("回执里写明这次是确认过的", out.get("quickNote").getAsBoolean() && out.get("confirmed").getAsBoolean());
        assertTrue(store.get("oa").notes.endsWith(DAY + "确认过的"));
    }

    /** denyClickText / origins 永远走确认：不带 quickNote 时照旧要 userConfirmed + 确认卡；关掉 siteQuickNoteEnabled 之后连只追加备注也要确认 */
    @Test public void denyClickTextAndOriginsAlwaysNeedConfirmation() throws Exception {
        oa();
        byte[] before = bytes();
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        assertRefused(gated(ui).execute(save("{\"denyClickText\":[\"删除\",\"新增\"]}")), "站点档案没有保存", "userConfirmed", "denyClickText");
        assertRefused(gated(ui).execute(save("{\"origins\":[\"http://oa\",\"http://oa2\"]}")), "站点档案没有保存", "userConfirmed");
        assertTrue("没带 userConfirmed 就不弹卡", ui.asked.isEmpty());
        assertArrayEquals(before, bytes());
        ok(gated(ui).execute(save("{\"denyClickText\":[\"删除\",\"新增\"]}", "userConfirmed", true)));
        assertEquals("弹了一张卡", 1, ui.asked.size());
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("不要点的字样：删除、新增"));
        assertEquals(Arrays.asList("删除", "新增"), store.get("oa").denyClickText);
        FakeConfirmUi rejecting = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        assertRefused(gated(rejecting).execute(save("{\"origins\":[\"http://oa\",\"http://oa2\"]}", "userConfirmed", true)), "用户没有确认");
        assertEquals(Arrays.asList("http://oa"), store.get("oa").origins);
        // 关掉 quickNote：只追加备注也不再免确认
        config.siteQuickNoteEnabled = false;
        byte[] kept = bytes();
        assertRefused(bare().execute(json("action", "site_save", "siteId", "oa", "appendNote", "关掉之后", "quickNote", true)),
                "站点档案没有保存", "userConfirmed");
        assertArrayEquals(kept, bytes());
        JsonObject viaCard = ok(gated(ui).execute(json("action", "site_save", "siteId", "oa", "appendNote", "关掉之后", "quickNote", true, "userConfirmed", true)));
        assertFalse("这次就是普通的确认保存", viaCard.has("quickNote"));
        assertEquals(2, ui.asked.size());
        assertTrue(store.get("oa").notes.endsWith(DAY + "关掉之后"));
    }

    /** quickNote 只能给已有的档案追加：新建档案、什么都不追加，都直接拒绝 */
    @Test public void quickNoteCannotCreateAProfileAndNeedsSomethingToAppend() throws Exception {
        assertRefused(bare().execute(json("action", "site_save", "site", json("id", "new", "name", "新站"), "appendNote", "一句话", "quickNote", true)),
                "站点档案没有保存", "quickNote 只能给已有的档案追加备注", "新建档案要用户在确认卡上同意");
        assertTrue(store.list().isEmpty());
        assertFalse("连目录都没建", Files.exists(sitesDir));
        oa();
        byte[] before = bytes();
        assertRefused(bare().execute(json("action", "site_save", "siteId", "oa", "quickNote", true)), "站点档案没有保存", "quickNote 要带 appendNote");
        assertArrayEquals(before, bytes());
    }

    /** 存完当下这一轮就读得到：会话自己的 siteSummary（status / ax_snapshot 带的就是它）和 browser 子 Agent 的「当前站点档案」里都有新备注 */
    @Test public void theSummaryReadsTheNewNotesRightAway() throws Exception {
        oa();
        ok(bare().execute(json("action", "site_save", "siteId", "oa", "appendNote", "画布入口在「数据开发」菜单下", "quickNote", true)));
        JsonObject summary = session.siteSummary();
        assertEquals("oa", summary.get("id").getAsString());
        assertTrue(summary.get("notes").getAsString(), summary.get("notes").getAsString().contains(DAY + "画布入口在「数据开发」菜单下"));
        assertTrue(bare().currentSiteNotice(), bare().currentSiteNotice().contains("画布入口在「数据开发」菜单下"));
        JsonObject got = ok(bare().execute(json("action", "site_get", "siteId", "oa")));
        assertTrue(got.get("notes").getAsString().endsWith(DAY + "画布入口在「数据开发」菜单下"));
    }

    // ==================== timeouts：站点档案里的默认超时 ====================

    /** timeouts 的合法范围 1000–120000 毫秒：越界、不是整数、名字是空的、太多，都不让存；拷贝带着它；按「动作名 → defaultLocatorMs」取 */
    @Test public void timeoutsAreValidatedAndLookedUpByActionThenDefaultLocator() throws Exception {
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa");
        assertTrue(BrowserSite.problems(site).isEmpty());
        site.timeouts.put("wait_text", 1000L);
        site.timeouts.put("paginate", 120000L);
        assertTrue("边界值合法", BrowserSite.problems(site).isEmpty());
        site.timeouts.put("wait_url", 999L);
        assertTrue(has(site, "timeouts「wait_url」的值得在 1000–120000 之间（毫秒，现在是 999）"));
        site.timeouts.put("wait_url", 120001L);
        assertTrue(has(site, "timeouts「wait_url」的值得在 1000–120000 之间（毫秒，现在是 120001）"));
        site.timeouts.remove("wait_url");
        site.timeouts.put("", 3000L);
        assertTrue(has(site, "timeouts 第 3 项的名字是空的"));
        site.timeouts.remove("");
        site.timeouts.put("空值", null);
        assertTrue(has(site, "timeouts「空值」的值是空的"));
        site.timeouts.remove("空值");
        for (int i = 0; i < 21; i++) site.timeouts.put("k" + i, 3000L);
        assertTrue(has(site, "timeouts 最多 20 项"));
        try { store.save(site); fail("越界的默认超时不该存进去"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().startsWith("站点档案不合规")); }
        assertFalse("没写文件，也没建目录", Files.exists(sitesDir));
        // 合法的存得下、读得回来；拷贝是深拷贝；取值先找动作名，再找 defaultLocatorMs
        BrowserSite good = BrowserSite.of("oa", "办公OA", "http://oa");
        good.timeouts.put("defaultLocatorMs", 5000L);
        good.timeouts.put("wait_text", 30000L);
        store.save(good);
        BrowserSite back = store.get("oa");
        assertEquals(Long.valueOf(30000L), back.timeouts.get("wait_text"));
        assertEquals(Long.valueOf(5000L), back.timeouts.get("defaultLocatorMs"));
        assertEquals(30000L, back.timeoutMs("wait_text"));
        assertEquals("没给动作名单独记的用 defaultLocatorMs", 5000L, back.timeoutMs("click"));
        assertEquals("没给动作名单独记的也用 defaultLocatorMs", 5000L, back.timeoutMs("paginate"));
        assertEquals("什么都没记 = 0", 0L, BrowserSite.of("x", "x", "http://x").timeoutMs("paginate"));
        BrowserSite copy = back.copy();
        copy.timeouts.put("wait_text", 1L);
        assertEquals("拷贝是深拷贝", Long.valueOf(30000L), back.timeouts.get("wait_text"));
    }

    private static boolean has(BrowserSite site, String problem) {
        for (String p : BrowserSite.problems(site)) if (p.contains(problem)) return true;
        return false;
    }

    /** site_save 里带 timeouts：不合法的不存；合法的按 key 合并存下，site_get 里看得见 */
    @Test public void timeoutsCanBeSavedThroughSiteSaveAndBadOnesAreRefused() throws Exception {
        oa();
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        assertRefused(gated(ui).execute(save("{\"timeouts\":{\"wait_text\":500}}", "userConfirmed", true)),
                "站点档案不合规，没有保存", "timeouts「wait_text」的值得在 1000–120000");
        assertRefused(gated(ui).execute(save("{\"timeouts\":{\"paginate\":\"x\"}}", "userConfirmed", true)), "site 里的 timeouts 的「paginate」要是整数毫秒");
        assertRefused(gated(ui).execute(save("{\"timeouts\":{\"paginate\":3000.5}}", "userConfirmed", true)), "site 里的 timeouts 的「paginate」要是整数毫秒");
        assertRefused(gated(ui).execute(save("{\"timeouts\":\"x\"}", "userConfirmed", true)), "site 里的 timeouts 要是对象");
        assertTrue("timeouts 不在 ignored 里", ok(gated(ui).execute(save("{\"timeouts\":{\"wait_text\":30000}}", "userConfirmed", true)))
                .getAsJsonArray("ignored").size() == 0);
        ok(gated(ui).execute(save("{\"timeouts\":{\"paginate\":45000}}", "userConfirmed", true)));
        assertEquals(Long.valueOf(30000L), store.get("oa").timeouts.get("wait_text"));
        assertEquals(Long.valueOf(45000L), store.get("oa").timeouts.get("paginate"));
        JsonObject got = ok(bare().execute(json("action", "site_get", "siteId", "oa")));
        assertEquals(30000, got.getAsJsonObject("timeouts").get("wait_text").getAsInt());
    }

    /** 新档案带着不合法的 timeouts 也存不进去 */
    @Test public void aNewProfileWithBadTimeoutsIsRefusedBeforeAnyCardIsShown() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        JsonObject args = json("action", "site_save", "userConfirmed", true);
        args.add("site", new JsonParser().parseString("{\"id\":\"oa\",\"name\":\"办公OA\",\"timeouts\":{\"click\":10}}").getAsJsonObject());
        assertRefused(gated(ui).execute(args), "站点档案不合规，没有保存", "timeouts「click」的值得在 1000–120000");
        assertTrue("还没到问用户那一步", ui.asked.isEmpty());
        assertTrue(store.list().isEmpty());
    }
}
