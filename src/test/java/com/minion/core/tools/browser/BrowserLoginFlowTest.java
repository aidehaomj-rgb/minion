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

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 登录态与人工接管在本机真实 Chrome 上（内网浏览器方案 BR9）：登录页上的动作自动暂停、ensure_login、用户手工登录之后 resume 接着做。
 * 「用户」由测试扮演：绕过工具层，直接在页面上点（人是在浏览器窗口里点的，不经过 minion 的动作，所以也不受暂停影响）。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserLoginFlowTest {
    private static final String HOME = "/login-sso.html";
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");
    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private Path workspaceDir;
    private BrowserManager manager;
    private BrowserTool browser;
    private BrowserActionTool tool;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    @Before public void tools() throws Exception {
        workspaceDir = Files.createTempDirectory("minion-login-ws");
        manager = chrome.manager();
        browser = new BrowserTool(manager);
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
    }

    @After public void closeManager() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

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

    private static void assertRefused(ToolResult r, String... words) {
        assertFalse(r.output, r.ok);
        for (String word : words) assertTrue(r.output, r.output.contains(word));
    }

    /** 轮询之间等一小会儿（有上限地等，不是按时间蒙） */
    private static void nap() {
        try { ArtifactVerifier.pause(100); } catch (IOException interrupted) { throw new AssertionError("等待被中断", interrupted); }
    }

    private ToolResult open(String page) { return browser.execute(json("action", "open", "url", fixtures.url(page))); }
    private JsonObject status() { return parse(tool.execute(json("action", "status"))); }
    private static String pageUrl(JsonObject status) { return status.getAsJsonObject("page").get("url").getAsString(); }
    private JsonObject ensureLogin(String anchor) {
        JsonObject a = json("action", "ensure_login");
        if (anchor != null) a.addProperty("selector", anchor);
        return parse(tool.execute(a));
    }
    private String pageVersion() { return status().getAsJsonObject("page").get("pageVersion").getAsString(); }
    private String statusText(String selector) { return parse(tool.execute(json("action", "status", "selector", selector))).getAsJsonObject("page").get("text").getAsString(); }
    private ToolResult click(String selector, String receiptText) {
        return tool.execute(json("action", "click", "selector", selector, "receiptSelector", "#status", "receiptText", receiptText, "expectedVersion", pageVersion()));
    }

    /** 用户在浏览器窗口里点一下（不经过 minion 的动作层，不受暂停影响）；页面还没到 / 元素还没出来就有上限地重试 */
    private void humanClick(final String selector) throws Exception {
        long end = System.currentTimeMillis() + 10000;
        IOException last = null;
        while (System.currentTimeMillis() < end) {
            try {
                manager.session().inspect("var e=document.querySelector('" + selector + "');if(!e)throw Error('还没有 " + selector + "');e.click();'clicked'");
                return;
            } catch (IOException notThereYet) { last = notThereYet; }
            nap();
        }
        throw new AssertionError("用户没能点到 " + selector + ": " + (last == null ? "" : last.getMessage()));
    }

    /** 有上限地等页面换到某个地址（等不到就带着最后一次的 status 让断言失败） */
    private JsonObject awaitUrl(String part) {
        long end = System.currentTimeMillis() + 10000;
        JsonObject last = new JsonObject();
        last.add("page", json("url", "(还没连上页面)"));
        while (System.currentTimeMillis() < end) {
            ToolResult r = tool.execute(json("action", "status"));
            if (r.ok) try { last = new JsonParser().parseString(r.output).getAsJsonObject(); } catch (RuntimeException notJson) { /* 导航途中探不出来，下一轮再看 */ }
            if (pageUrl(last).contains(part)) return last;
            nap();
        }
        return last;
    }

    /** 用户已经登录过（localStorage 里留着用户名；同一个 Chrome 实例的用户数据目录，等于上一次登录留下的登录态） */
    private void loggedInAlready() throws Exception {
        ToolResult opened = open(HOME);
        assertTrue(opened.output, opened.ok);
        manager.session().inspect("localStorage.setItem('minion-login-user','张三');'ok'");
    }

    /** 用户没登录 */
    private void loggedOut() throws Exception {
        ToolResult opened = open(HOME);
        assertTrue(opened.output, opened.ok);
        manager.session().inspect("localStorage.removeItem('minion-login-user');'ok'");
    }

    // ===================== 登录页上自动停下 =====================

    @Test public void openingAPasswordLoginPagePausesRightAwayAndOnlyStatusStillWorks() throws Exception {
        loggedOut();
        // 打开来就是登录页：这次 open 的结果就是暂停状态（带 resumeToken），不等下一个动作才发现
        ToolResult opened = open("/login.html");
        JsonObject state = parse(opened);
        assertFalse(opened.ok);
        assertEquals(state.toString(), "waiting_user", state.get("status").getAsString());
        String reason = state.get("reason").getAsString();
        assertTrue(reason, reason.contains("需要登录") && reason.contains("路径里有一段是 login") && reason.contains("手工登录") && reason.contains("resumeToken"));
        String token = state.get("resumeToken").getAsString();
        assertFalse(token.isEmpty());
        // status 不受影响，并说明是没登录（地址和可见的密码框两条都命中）
        JsonObject s = status();
        assertEquals(s.toString(), "waiting_user", s.get("status").getAsString());
        assertTrue(s.toString(), s.get("loginRequired").getAsBoolean());
        assertEquals("当前在登录页（路径里有一段是 login），页面有可见的登录 / 验证码控件", s.get("loginProblem").getAsString());
        assertEquals(token, s.get("resumeToken").getAsString());
        assertTrue(browser.execute(json("action", "status")).output.contains("需要登录：当前在登录页"));
        // 页面动作、BrowserEval 都不做，而且说清为什么
        assertRefused(tool.execute(json("action", "ax_snapshot")), "waiting_user", "需要登录");
        assertRefused(new BrowserEvalTool(manager).execute(json("expression", "1")), "需要登录");
        assertRefused(browser.execute(json("action", "refresh")), "需要登录");
        // 登录页上也有元素（#do-login）：拿它当锚点 resume 也不行——页面还有可见的密码框（这条在前）
        assertRefused(tool.execute(json("action", "resume", "userConfirmed", true, "resumeToken", token, "selector", "#do-login")),
                "人工核对未完成", "仍有登录/验证码");
        // 不带锚点的 ensure_login：凭页面上可见的密码框也知道没登录（地址不像登录页的业务页面被登录框盖住时靠这一条）
        JsonObject byControls = ensureLogin(null);
        assertFalse(byControls.toString(), byControls.get("loggedIn").getAsBoolean());
        assertEquals("当前在登录页（路径里有一段是 login），页面有可见的登录 / 验证码控件", byControls.get("loginProblem").getAsString());
    }

    @Test public void aRedirectToAnSsoPageIsCaughtByItsAddressEvenWithoutAPasswordField() throws Exception {
        loggedOut();
        // 服务器 302 到登录页（单点登录跳转的样子）：open 的结果就是暂停状态——落地地址是跟着导航事件记下来的
        String target = URLEncoder.encode(fixtures.url("/sso.html"), "UTF-8");
        ToolResult opened = browser.execute(json("action", "open", "url", fixtures.url("/__redirect?to=" + target)));
        assertFalse(opened.output, opened.ok);
        JsonObject s = status();
        assertTrue(s.toString(), pageUrl(s).contains("/sso.html"));
        assertEquals("waiting_user", s.get("status").getAsString());
        // 没有「可见的登录控件」那一条，只凭地址
        assertEquals("当前在登录页（路径里有一段是 sso）", s.get("loginProblem").getAsString());
        assertRefused(click("#do-login", "点了登录"), "需要登录");
    }

    @Test public void aBusinessPageWhoseAddressMerelyContainsTheWordsIsNotTreatedAsALoginPage() throws Exception {
        loggedOut();
        ToolResult opened = open("/login-log.html");
        assertTrue(opened.output, opened.ok);
        assertTrue(click("#export", "点了导出").ok);
        JsonObject s = status();
        assertEquals(s.toString(), "ready", s.get("status").getAsString());
        assertFalse(s.toString(), s.get("loginRequired").getAsBoolean());
        assertFalse(browser.execute(json("action", "status")).output.contains("需要登录"));
    }

    @Test public void whenTheTabEndsUpOnALoginPageWithoutOpenTheNextActionStopsThere() throws Exception {
        loggedOut();
        assertTrue(open(HOME).ok);
        assertTrue(click("#open-app", "点了打开应用").ok);
        // 不是 open 来到登录页的：页面脚本 / 用户在窗口里自己跳过去（这里用页面上的按钮模拟，不经过 minion 的动作层）——只能靠动作之前的闸口接住
        humanClick("#go-sso");
        assertTrue(pageUrl(awaitUrl("/sso.html")).contains("/sso.html"));
        // 下一个动作还没做就停：地址是登录页（这一页没有密码框，只凭地址认出来），带回 resumeToken
        assertRefused(click("#do-login", "点了登录"), "需要登录", "路径里有一段是 sso");
        JsonObject s = status();
        assertEquals(s.toString(), "waiting_user", s.get("status").getAsString());
        assertTrue(s.toString(), s.get("loginRequired").getAsBoolean());
        assertEquals("当前在登录页（路径里有一段是 sso）", s.get("loginProblem").getAsString());
        assertFalse(s.toString(), s.get("resumeToken").getAsString().isEmpty());
        assertRefused(tool.execute(json("action", "ax_snapshot")), "需要登录");
    }

    @Test public void aClickThatBouncesToTheLoginPageSaysSoInsteadOfWaitingForTheReceipt() throws Exception {
        loggedOut();
        assertTrue(open(HOME).ok);
        // 点在业务页上的按钮，页面被带到登录页（会话过期、服务器 302 到 SSO 的样子）：不等回执超时，直接说清跳到了登录页；
        // 这一下到底做没做成不猜——结果按「不确定」处理，要人工核对
        ToolResult bounced = click("#go-sso", "去单点登录");
        assertRefused(bounced, "动作结果不确定", "跳到了登录页", "路径里有一段是 sso", "禁止重试");
        assertFalse(bounced.output, bounced.output.contains("回执等待超时"));
        JsonObject s = status();
        assertEquals(s.toString(), "waiting_user", s.get("status").getAsString());
        assertTrue(s.toString(), s.get("loginRequired").getAsBoolean());
        assertFalse(s.toString(), s.get("resumeToken").getAsString().isEmpty());
    }

    @Test public void aRefClickThatBouncesToTheLoginPageSaysSoToo() throws Exception {
        loggedInAlready();
        assertTrue(open(HOME).ok);
        // 引用路径（click + ref）同样：按「角色 + 名字」从快照里找到那个按钮
        ToolResult snapshot = tool.execute(json("action", "ax_snapshot"));
        assertTrue(snapshot.output, snapshot.ok);
        JsonObject out = parse(snapshot);
        String ref = "";
        for (String line : out.get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals("button") && m.group(3).equals("去单点登录")) ref = m.group(1);
        }
        assertFalse("快照里没有「去单点登录」: " + out.get("tree"), ref.isEmpty());
        ToolResult bounced = tool.execute(json("action", "click", "ref", "@" + ref, "expectedVersion", out.get("snapshotVersion").getAsString(),
                "receiptSelector", "#status", "receiptText", "去单点登录"));
        assertRefused(bounced, "AX ref 动作结果不确定", "跳到了登录页", "路径里有一段是 sso");
        assertFalse(bounced.output, bounced.output.contains("回执等待超时"));
        assertEquals("waiting_user", status().get("status").getAsString());
    }

    // ===================== ensure_login / resume =====================

    @Test public void ensureLoginWithAnAnchorPausesAndResumesAfterTheHumanLogsIn() throws Exception {
        loggedOut();
        // 不带锚点：首页的地址不像登录页、页面上也没有登录控件——通用规则只能认为「看着是登录了」，并把这句话说清楚
        JsonObject guess = ensureLogin(null);
        assertTrue(guess.toString(), guess.get("loggedIn").getAsBoolean());
        assertTrue(guess.toString(), guess.get("basis").getAsString().contains("通用规则"));
        assertEquals("ready", status().get("status").getAsString());
        // 带了锚点（登录成功后才有的用户名）：没登录就暂停，带回原因、resumeToken 和接管的提示
        JsonObject paused = ensureLogin("#whoami");
        assertFalse(paused.toString(), paused.get("loggedIn").getAsBoolean());
        assertEquals("waiting_user", paused.get("status").getAsString());
        assertTrue(paused.toString(), paused.get("loginProblem").getAsString().contains("锚点「#whoami」不可见"));
        assertTrue(paused.toString(), paused.get("manualTakeover").getAsString().contains("resume"));
        String token = paused.get("resumeToken").getAsString();
        assertFalse(token.isEmpty());
        // 人还没登录就 resume：不行（不带 selector 就用 ensure_login 给过的锚点）
        assertRefused(tool.execute(json("action", "resume", "userConfirmed", true, "resumeToken", token)), "人工核对未完成", "锚点不可见");
        // 没有用户确认、令牌不对也不行（和原来的 resume 一样）
        assertRefused(tool.execute(json("action", "resume", "resumeToken", token)), "需要用户确认");
        // 用户在浏览器窗口里自己登录：去登录页 → 点登录 → 回到首页
        humanClick("#go-login");
        JsonObject atLogin = awaitUrl("/login.html");
        assertTrue(atLogin.toString(), pageUrl(atLogin).contains("/login.html"));
        humanClick("#do-login");
        assertTrue(pageUrl(awaitUrl(HOME)).contains(HOME));
        // 登录之后 resume：会话恢复，接着做原来的事
        ToolResult resumed = tool.execute(json("action", "resume", "userConfirmed", true, "resumeToken", token));
        assertTrue(resumed.output, resumed.ok);
        assertEquals("ready", parse(resumed).get("status").getAsString());
        assertTrue(click("#open-app", "点了打开应用").ok);
        assertEquals("点了打开应用", statusText("#status"));
        JsonObject now = ensureLogin("#whoami");
        assertTrue(now.toString(), now.get("loggedIn").getAsBoolean());
        assertEquals("登录锚点可见", now.get("basis").getAsString());
    }

    @Test public void resumeRefusesWhileTheHumanIsStillOnTheLoginPage() throws Exception {
        loggedOut();
        // 没有密码框的登录页（SSO 那一页，只凭地址认出来）：登录页上也有元素（#do-login），锚点可见，但人还停在登录页上，不算登录完成
        String token = parse(open("/sso.html")).get("resumeToken").getAsString();
        JsonObject still = ensureLogin("#do-login");
        assertFalse(still.toString(), still.get("loggedIn").getAsBoolean());
        assertTrue(still.toString(), still.get("loginProblem").getAsString().contains("仍在登录页"));
        assertRefused(tool.execute(json("action", "resume", "userConfirmed", true, "resumeToken", token, "selector", "#do-login")),
                "人工核对未完成", "仍在登录页");
        assertEquals("waiting_user", status().get("status").getAsString());
        // 暂停着的时候 open 也做不了（和别的暂停一样）：想走也得用户在浏览器里自己走，或者先 resume
        assertRefused(open("/login-log.html"), "waiting_user", "需要登录");
    }

    @Test public void anExpiredSessionIsCaughtWhenThePageRedirectsToTheLoginPage() throws Exception {
        loggedOut();
        // 打开业务页，页面脚本在加载时就跳到登录页（登录过期的样子）：落地地址跟着导航事件记下来，这次 open 的结果就是暂停状态，之后的动作都停
        ToolResult opened = browser.execute(json("action", "open", "url", fixtures.url("/app.html")));
        JsonObject landed = awaitUrl("/login.html");
        assertTrue(landed.toString(), pageUrl(landed).contains("/login.html"));
        assertRefused(opened, "需要登录", "路径里有一段是 login");
        assertRefused(click("#save", "点了保存"), "需要登录");
        JsonObject s = status();
        assertEquals(s.toString(), "waiting_user", s.get("status").getAsString());
        assertTrue(s.toString(), s.get("loginRequired").getAsBoolean());
        String token = s.get("resumeToken").getAsString();
        // 用户登录之后回到原来的页面，resume 接着做
        humanClick("#do-login");
        assertTrue(pageUrl(awaitUrl("/app.html")).contains("/app.html"));
        ToolResult resumed = tool.execute(json("action", "resume", "userConfirmed", true, "resumeToken", token, "selector", "#whoami"));
        assertTrue(resumed.output, resumed.ok);
        assertTrue(click("#save", "点了保存").ok);
        assertEquals("点了保存", statusText("#status"));
    }

    @Test public void theLoginStateIsStillThereForANewSessionOnTheSameBrowser() throws Exception {
        loggedInAlready();
        // 另一个会话（新的管理器，等于重启 minion 之后附着到同一个 Chrome）：登录态在用户数据目录里，不用再登录
        BrowserManager second = chrome.manager();
        try {
            BrowserTool b2 = new BrowserTool(second);
            BrowserActionTool t2 = new BrowserActionTool(second, new Workspace(workspaceDir.toString()));
            assertTrue(b2.execute(json("action", "open", "url", fixtures.url(HOME))).ok);
            JsonObject state = parse(t2.execute(json("action", "ensure_login", "selector", "#whoami")));
            assertTrue(state.toString(), state.get("loggedIn").getAsBoolean());
            assertEquals("登录锚点可见", state.get("basis").getAsString());
        } finally { second.shutdown(); }
    }

    @Test public void ensureLoginBeforeAnyPageIsOpenSaysSoWithoutPausing() throws Exception {
        JsonObject state = ensureLogin("#whoami");
        assertFalse(state.toString(), state.get("loggedIn").getAsBoolean());
        assertTrue(state.toString(), state.get("loginProblem").getAsString().contains("先 Browser open"));
        assertEquals("没有页面就暂停的话，后面的 open 都做不了", "ready", status().get("status").getAsString());
        assertTrue(open(HOME).ok);
    }
}
