package com.minion.gui.command;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserSiteStore;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 2.4.44 M8：/sites 站点健康摘要（经公开入口 CommandDispatcher.dispatch 验证；原输出行保持不变）。 */
public class SitesHealthSummaryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static Path newSitesDir(Path root) { return root.resolve(".minion").resolve("browser").resolve("sites"); }

    @Test public void emptyProfilesAppendSummaryWithExactHintAndCreateNoDirectory() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path dir = newSitesDir(root);
        BrowserSiteStore store = new BrowserSiteStore(dir);
        CommandDispatcher dispatcher = new CommandDispatcher().siteStore(() -> store);

        String out = dispatcher.dispatch(null, "/sites");
        String expectedOriginal = "还没有站点档案（目录 " + dir + "）：在站点页面上让 browser 子 Agent 调 BrowserAction site_save 新建";
        assertTrue(out, out.startsWith(expectedOriginal + "\n站点健康摘要"));
        assertTrue(out, out.contains("站点档案总数=0"));
        assertTrue(out, out.contains("浏览器启用="));
        assertTrue(out, out.contains("文件回执(fileReceiptEnabled)="));
        assertTrue(out, out.contains("业务真值回执(truthReceiptEnabled)="));
        assertTrue(out, out.contains("暂无已保存站点档案，可在浏览器打开站点后用 site_save 保存"));
        assertFalse("健康摘要纯只读，绝不顺手建目录", Files.exists(dir));
        assertFalse(dispatcher.dispatch(null, "/sites").contains("读不出来"));
    }

    @Test public void summaryAppendsWithoutAlteringOriginalLinesAndReflectsLiveSwitchConfig() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path dir = newSitesDir(root);
        BrowserSiteStore store = new BrowserSiteStore(dir);
        BrowserSite a = BrowserSite.of("hr", "人事", "http://hr.corp.local");
        BrowserSite b = BrowserSite.of("oa", "办公OA", "http://oa.corp.local:8080");
        b.denyClickText.add("保存");
        store.save(a);
        store.save(b);

        BrowserConfig liveCfg = new BrowserConfig();
        liveCfg.enabled = true;
        liveCfg.fileReceiptEnabled = true;
        liveCfg.truthReceiptEnabled = false;
        CommandDispatcher dispatcher = new CommandDispatcher().siteStore(() -> store).browserConfig(() -> liveCfg);

        String out = dispatcher.dispatch(null, "/sites");
        String summary = out.substring(out.indexOf("站点健康摘要"));
        assertTrue(out, out.contains("\n  hr  人事  http://hr.corp.local\n  oa  办公OA  http://oa.corp.local:8080  不要点: 保存"));
        assertEquals("list 与别名输出一致", out, dispatcher.dispatch(null, "/sites list"));
        assertTrue(summary, summary.contains("站点档案总数=2"));
        assertTrue(summary, summary.contains("浏览器启用=true；文件回执(fileReceiptEnabled)=true；业务真值回执(truthReceiptEnabled)=false"));
        assertTrue(summary, summary.contains("host=hr.corp.local") && summary.contains("host=oa.corp.local:8080"));

        // 开关现读：改内存配置后再执行命令立即反映真实值
        liveCfg.enabled = false;
        liveCfg.truthReceiptEnabled = true;
        String after = dispatcher.dispatch(null, "/sites");
        assertTrue(after, after.contains("浏览器启用=false") && after.contains("业务真值回执(truthReceiptEnabled)=true"));
    }

    @Test public void selectorsPathsNotesTokensAndLoginSecretsNeverLeakIntoSummary() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path dir = newSitesDir(root);
        BrowserSiteStore store = new BrowserSiteStore(dir);
        BrowserSite site = BrowserSite.of("crm", "客户系统", "https://crm.corp.local");
        site.entryUrl = "https://crm.corp.local/login?token=ENTRY_TOKEN_SECRET_999";
        site.paths.put("report", "/r?token=PATH_QUERY_SECRET_888");
        site.selectors.put("submit", "#submit-btn[data-token='SELECTOR_SECRET_777']");
        site.notes = "登录后用 Cookie=COOKIE_VALUE_SECRET_666";
        site.login = new BrowserSite.Login();
        site.login.mode = "form";
        site.login.urlPatterns.add("https://crm.corp.local/login?session=LOGIN_URL_SECRET_555");
        site.login.successHints.add("欢迎,token=WELCOME_TOKEN_SECRET_444");
        store.save(site);

        // 手工往档案 JSON 里加一个 truthUrlContains 键：摘要只报布尔 true，绝不回显键值
        Path file = store.fileOf("crm");
        JsonObject raw = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
        raw.addProperty("truthUrlContains", "TRUTH_URL_SECRET_VALUE_333");
        Files.write(file, raw.toString().getBytes(StandardCharsets.UTF_8));

        CommandDispatcher dispatcher = new CommandDispatcher().siteStore(() -> store);
        String out = dispatcher.dispatch(null, "/sites");
        String summary = out.substring(out.indexOf("站点健康摘要"));

        assertTrue(summary, summary.contains("id=crm name=客户系统"));
        assertTrue(summary, summary.contains("host=crm.corp.local"));
        assertFalse(summary.contains("ENTRY_TOKEN_SECRET_999") || summary.contains("?token=") || summary.contains("PATH_QUERY_SECRET_888"));
        assertFalse(summary.contains("SELECTOR_SECRET_777") || summary.contains("#submit-btn") || summary.contains("report"));
        assertFalse(summary.contains("COOKIE_VALUE_SECRET_666") || summary.contains("LOGIN_URL_SECRET_555") || summary.contains("WELCOME_TOKEN_SECRET_444"));
        assertFalse(summary.contains("Cookie") || summary.toLowerCase(java.util.Locale.ROOT).contains("cookie"));
        assertFalse(summary.toLowerCase(java.util.Locale.ROOT).contains("login"));
        assertTrue(summary, summary.contains("paths=1 selectors=1 已配选择器=true"));
        assertTrue(summary, summary.contains("真值标记(truthUrlContains等)=true"));
        assertFalse(summary.contains("TRUTH_URL_SECRET_VALUE_333"));

        // show 子命令保持原行为（末尾仍是文件路径，不追加摘要段）
        String show = dispatcher.dispatch(null, "/sites show crm");
        assertTrue(show.endsWith("文件: " + file));
        assertFalse(show.contains("站点健康摘要"));
    }

    @Test public void noArchiveDoesNotFabricateSelectorsAndDefaultSelectorFlagsAreFalse() throws Exception {
        Path root = tmp.getRoot().toPath();
        BrowserSiteStore store = new BrowserSiteStore(newSitesDir(root));
        store.save(BrowserSite.of("plain", "纯门户", "https://plain.corp.local"));
        CommandDispatcher dispatcher = new CommandDispatcher().siteStore(() -> store);
        String out = dispatcher.dispatch(null, "/sites");
        String summary = out.substring(out.indexOf("站点健康摘要"));
        assertTrue(summary, summary.contains("paths=0 selectors=0 已配选择器=false 真值标记(truthUrlContains等)=false"));
        assertFalse(summary.contains("H2025") || summary.contains("云享"));
    }

    @Test public void hostOnlyStripsUserinfoPathQueryAndFragment() {
        assertEquals("example.com:8443", SitesHealthSummary.hostOnly("https://user:passw0rd@example.com:8443/a/b?token=abc#frag"));
        assertEquals("intranet.corp.local", SitesHealthSummary.hostOnly("http://intranet.corp.local/app?session=xyz"));
        assertEquals("example.com", SitesHealthSummary.hostOnly("https://example.com?token=abc"));
        assertEquals("", SitesHealthSummary.hostOnly(null));
    }

    @Test public void unwiredStoreStillReturnsTheOriginalNotWiredMessage() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        String r = dispatcher.dispatch(null, "/sites");
        assertTrue(r, r.contains("站点档案没有接线"));
    }
}
