package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * P3 收尾加固 P3-1：site_save 新建站点带了 origins、没带 name、页面标题又是空串的时候，名字的回退不能数组越界。
 * 全部经 {@code BrowserActionTool.execute} 的 site_save 生产入口；档案目录是测试自己的临时目录（BrowserSession.setSites），
 * 会话是替身（只报当前页面的地址 / 标题），不连 Chrome、不弹窗口。
 */
public class SiteSaveDefaultsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 会话替身：默认停在 http://oa/todo 上，标题取不到（空串）——浏览器没连上时的样子 */
    private static class SiteSession extends BrowserSession {
        volatile String pageUrl = "http://oa/todo", pageTitle = "";
        SiteSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public String currentPageUrl() { return pageUrl; }
        @Override public String currentPageTitle() { return pageTitle; }
        @Override public boolean isFlatten() { return true; }
    }

    private static class SiteManager extends BrowserManager {
        final SiteSession stub;
        SiteManager(BrowserConfig config, SiteSession stub) { super(config); this.stub = stub; }
        @Override public BrowserSession session() { return stub; }
    }

    private Path sitesDir;
    private BrowserSiteStore store;
    private SiteSession session;
    private FakeConfirmUi ui;

    @Before public void setUp() throws Exception {
        sitesDir = tmp.getRoot().toPath().resolve("sites");
        store = new BrowserSiteStore(sitesDir);
        session = new SiteSession();
        session.setSites(store);
        ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
    }

    private BrowserActionTool tool() throws IOException {
        return new BrowserActionTool(new SiteManager(new BrowserConfig(), session), new Workspace(tmp.newFolder().toString()),
                null, new ConfirmGate(Config.load(tmp.newFolder().toPath()), ui).forSession("sess-p3"));
    }

    /** site_save 的参数：site（JSON 文本）+ 其余参数；值是 Boolean 就按布尔给，别的都按字符串给 */
    private static JsonObject save(String siteJson, Object... pairs) {
        JsonObject o = new JsonObject();
        o.addProperty("action", "site_save");
        o.add("site", new JsonParser().parseString(siteJson).getAsJsonObject());
        for (int i = 0; i < pairs.length; i += 2)
            o.add(String.valueOf(pairs[i]), pairs[i + 1] instanceof Boolean ? new JsonPrimitive((Boolean) pairs[i + 1]) : new JsonPrimitive(String.valueOf(pairs[i + 1])));
        return o;
    }

    private static JsonObject ok(ToolResult r) {
        assertTrue("应当成功: " + r.output, r.ok);
        return new JsonParser().parseString(r.output).getAsJsonObject();
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<String>();
        for (JsonElement e : array) out.add(e.getAsString());
        return out;
    }

    private static int count(List<String> list, String item) {
        int n = 0;
        for (String one : list) if (one.equals(item)) n++;
        return n;
    }

    /** 带了 origins、没带 name、标题取不到：新建成功，名字是 origins 第一项的主机标签（不带端口、不取第二项） */
    @Test public void newSiteWithOriginsAndNoNameTakesTheHostOfTheFirstOriginWhenTheTitleIsEmpty() throws Exception {
        JsonObject out = ok(tool().execute(save("{\"origins\":[\"https://portal.corp.local:8443/app?x=1\",\"http://other.corp\"]}", "siteId", "portal", "userConfirmed", true)));
        assertTrue(out.get("saved").getAsBoolean());
        assertTrue(out.get("created").getAsBoolean());
        assertEquals("portal", store.get("portal").name);
        assertEquals("存下去的是归一之后的源", Arrays.asList("https://portal.corp.local:8443", "http://other.corp"), store.get("portal").origins);
        assertEquals("portal", out.getAsJsonObject("site").get("name").getAsString());
        assertEquals("默认取的 name 和补丁里的 origins 都记在 changed 里，origins 恰好一次，顺序和以前一样（name 在前）",
                Arrays.asList("name", "origins"), strings(out.getAsJsonArray("changed")));
        assertEquals(1, count(strings(out.getAsJsonArray("changed")), "origins"));
        assertEquals("弹过一次确认卡", 1, ui.asked.size());
    }

    /** 没带 origins 而当前页面有地址：照旧取当前页面的源，名字照样回退到它的主机标签 */
    @Test public void newSiteWithoutOriginsStillTakesTheCurrentPageOrigin() throws Exception {
        JsonObject out = ok(tool().execute(save("{\"notes\":\"待办在左侧第二个菜单\"}", "siteId", "intranet", "userConfirmed", true)));
        assertTrue(out.get("created").getAsBoolean());
        assertEquals(Arrays.asList("http://oa"), store.get("intranet").origins);
        assertEquals("oa", store.get("intranet").name);
        assertEquals(Arrays.asList("origins", "name", "notes"), strings(out.getAsJsonArray("changed")));
        assertEquals(1, count(strings(out.getAsJsonArray("changed")), "origins"));
    }

    /** origins 是空数组、标题也取不到：按档案校验报错（名字空、origins 一个都没有），不是越界，档案目录不动 */
    @Test public void emptyOriginsArrayIsAValidationErrorNotAnIndexOutOfBounds() throws Exception {
        ToolResult r = tool().execute(save("{\"origins\":[]}", "siteId", "portal", "userConfirmed", true));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("站点档案不合规"));
        assertTrue(r.output, r.output.contains("origins"));
        assertTrue(r.output, r.output.contains("name 不能为空"));
        assertFalse("不能是越界的异常文本: " + r.output, r.output.contains("IndexOutOfBounds"));
        assertNull(store.get("portal"));
        assertTrue("没有落盘", Files.notExists(sitesDir.resolve("portal.json")));
        assertTrue("校验没过就不弹确认卡", ui.asked.isEmpty());
    }

    /** origins 不是数组（空串）、或者数组里只有空串：都是说清楚的校验错误，不是越界，档案目录不动 */
    @Test public void blankOriginsAreValidationErrorsNotAnIndexOutOfBounds() throws Exception {
        for (String site : new String[]{"{\"origins\":\"\"}", "{\"origins\":[\"\",\"\"]}"}) {
            ToolResult r = tool().execute(save(site, "siteId", "portal", "userConfirmed", true));
            assertFalse(site, r.ok);
            assertTrue(site + " -> " + r.output, r.output.contains("origins"));
            assertFalse("不能是越界的异常文本: " + r.output, r.output.contains("IndexOutOfBounds"));
            assertNull(store.get("portal"));
        }
        assertTrue("没有落盘", Files.notExists(sitesDir.resolve("portal.json")));
        assertTrue("没过校验就不弹确认卡", ui.asked.isEmpty());
    }

    /** origins 是空数组、页面有标题：名字取标题，origins 也不偷偷换成当前页面的源——照旧按校验报错 */
    @Test public void emptyOriginsArrayIsNotReplacedByTheCurrentPageOrigin() throws Exception {
        session.pageTitle = "待办 - 办公OA";
        ToolResult r = tool().execute(save("{\"origins\":[]}", "siteId", "portal", "userConfirmed", true));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("origins 至少要有一个"));
        assertFalse(r.output, r.output.contains("name 不能为空"));
        assertNull(store.get("portal"));
    }

    /** 补丁里写了 name：不拿 origins 的主机标签去盖它 */
    @Test public void anExplicitNameIsKept() throws Exception {
        session.pageTitle = "待办 - 办公OA";
        JsonObject out = ok(tool().execute(save("{\"name\":\"门户\",\"origins\":[\"https://portal.corp.local\"]}", "siteId", "portal", "userConfirmed", true)));
        assertEquals("门户", store.get("portal").name);
        assertEquals(Arrays.asList("name", "origins"), strings(out.getAsJsonArray("changed")));
    }

    /** 修改已有档案时带了 origins：changed 里 origins 恰好一次，确认卡上「改的字段」的顺序不变（记账那一句还在原位） */
    @Test public void originsOnAnExistingSiteAreListedOnceInChanged() throws Exception {
        store.save(BrowserSite.of("oa", "办公OA", "http://oa"));
        JsonObject out = ok(tool().execute(save("{\"origins\":[\"http://oa\",\"http://oa2\"],\"notes\":\"第二句\"}", "siteId", "oa", "userConfirmed", true)));
        assertFalse(out.get("created").getAsBoolean());
        assertEquals(Arrays.asList("http://oa", "http://oa2"), store.get("oa").origins);
        assertEquals("办公OA", store.get("oa").name);
        assertEquals(Arrays.asList("notes", "origins"), strings(out.getAsJsonArray("changed")));
        assertEquals(1, count(strings(out.getAsJsonArray("changed")), "origins"));
        assertEquals(1, ui.asked.size());
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("；改的字段：notes、origins。存在 "));
    }
}
