package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 阻断分类在本机真实 Chrome 上，从生产入口 {@code BrowserAction} 的失败结果进（规格 35 的 A2）：夹具页 {@code blocked.html} 是频控 / 人工验证 / 没权限的提示页，
 * 上面的等待会失败。断言失败结果里带着类别和下一步、频控 / 验证码 / 权限页停住等人（再发同一个动作被 waiting_user 挡回，不停重试）、
 * 人工处理后走原来的 resume 恢复；登录页仍走原来的人工恢复；普通超时不归类；开关关着时错误文字和原来一样。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例（临时 profile），不碰用户自己的 Chrome；工作区是临时目录。
 * 没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserActionBlockGuideRealTest {
    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    private BrowserManager manager;
    private BrowserActionTool tool;
    private Path workspaceDir;

    @After public void close() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    /** 每个用例自己的一套工具和工作区；blockGuide = tools.json 的 browser.blockGuideEnabled */
    private ToolResult open(String path, boolean blockGuide) throws Exception {
        workspaceDir = Files.createTempDirectory("minion-block-ws");
        BrowserConfig config = chrome.config();
        config.blockGuideEnabled = blockGuide;
        manager = new BrowserManager(config);
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle("sess-BG", handle);
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), handle);
        // 打开页面走生产的 BrowserTool.open；之后失败的那个动作走 BrowserAction，分类附在它的失败结果上
        return new BrowserTool(manager, handle).execute(json("action", "open", "url", fixtures.url(path)));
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

    /** 夹具页上一直不会出现的元素：等它就是一次会失败的动作 */
    private ToolResult waitForDone() {
        return tool.execute(json("action", "wait", "selector", "#done", "timeoutMs", 500));
    }

    private JsonObject status() {
        ToolResult r = tool.execute(json("action", "status"));
        assertTrue(r.output, r.ok);
        return new JsonParser().parseString(r.output).getAsJsonObject();
    }

    /** 绕过工具层直接在停住的那个页签上跑一段测试脚本：工具正停着等人，页面上发生的事（人工点了按钮）不经工具 */
    private String onPage(String tabId, String script) throws Exception {
        BrowserSession session = manager.existingSession();
        return session.onTab(tabId, () -> session.inspect(script));
    }

    private ToolResult resume(String token, boolean confirmed) {
        return tool.execute(json("action", "resume", "selector", "#done", "resumeToken", token, "userConfirmed", confirmed));
    }

    private void assertBlocked(String kind, String code, boolean mustPause) throws Exception {
        assertTrue(open("/blocked.html?kind=" + kind, true).ok);
        ToolResult failed = waitForDone();
        assertFalse(failed.output, failed.ok);
        assertTrue(failed.output, failed.output.contains("【阻断分类 code=" + code + "】"));
        assertTrue(failed.output, failed.output.contains("automaticRetryAllowed=false"));
        JsonObject state = status();
        if (!mustPause) return;
        assertEquals("waiting_user", state.get("status").getAsString());
        assertEquals(code, state.get("blockCode").getAsString());
        assertEquals("浏览器等待人工处理（" + code + "）", manager.existingNeedsYou("sess-BG"));
        String tab = state.get("tab").getAsString();

        // 再发同一个动作、或者换个动作：都是写前挡回，不到页面上再试一次
        for (JsonObject again : new JsonObject[]{json("action", "wait", "selector", "#done", "timeoutMs", 500),
                json("action", "click", "selector", "#solve")}) {
            ToolResult refused = tool.execute(again);
            assertFalse(refused.output, refused.ok);
            assertTrue("写前拒绝", refused.noSideEffect);
            assertTrue(refused.output, refused.output.contains("waiting_user"));
        }
        assertEquals("页面上人工还没处理（inspect 回的是 JSON 文本）", "\"none\"", onPage(tab,
                "var e=document.getElementById('done');e?getComputedStyle(e).display:'missing'"));

        // 人工恢复仍走原来的 resume：要用户确认 + 当前 token；没确认不行
        String token = state.get("resumeToken").getAsString();
        assertFalse(resume(token, false).ok);
        assertFalse("页面上还没处理完时，确认了也不算恢复", resume(token, true).ok);
        assertEquals("\"ok\"", onPage(tab, "var e=document.getElementById('solve');if(!e)throw Error('no solve');e.click();'ok'"));
        ToolResult resumed = resume(token, true);
        assertTrue(resumed.output, resumed.ok);
        assertEquals("ready", status().get("status").getAsString());
        assertNull(manager.existingNeedsYou("sess-BG"));
        assertTrue("恢复之后同一个动作可以继续做", waitForDone().ok);
    }

    @Test public void aRateLimitedPageStopsTheSessionUntilAHumanResumesIt() throws Exception {
        assertBlocked("rate", BrowserBlockGuide.RATE_LIMITED, true);
    }

    @Test public void aCaptchaPageIsAHumanCheckNotSomethingToRetry() throws Exception {
        assertBlocked("captcha", BrowserBlockGuide.CAPTCHA, true);
    }

    @Test public void aPermissionPagePointsAtTheSiteListAndDoesNotGoAround() throws Exception {
        assertTrue(open("/blocked.html?kind=denied", true).ok);
        ToolResult failed = waitForDone();
        assertFalse(failed.ok);
        assertTrue(failed.output, failed.output.contains("【阻断分类 code=" + BrowserBlockGuide.PERMISSION_DENIED + "】"));
        assertTrue(failed.output, failed.output.contains("站点清单") && failed.output.contains("不要换路径绕过"));
        ToolResult again = waitForDone();
        assertFalse(again.output, again.ok);
        assertTrue(again.output, again.noSideEffect && again.output.contains("waiting_user"));
        assertEquals(BrowserBlockGuide.PERMISSION_DENIED, status().get("blockCode").getAsString());
    }

    @Test public void aLoginPageStillGoesThroughTheExistingHumanRecovery() throws Exception {
        // 导航到登录页时原来的登录检测已经把会话停住（BrowserTool 的结果，和基线一样）
        ToolResult opened = open("/login.html", true);
        assertFalse(opened.output, opened.ok);
        assertTrue(opened.output, opened.output.contains("需要登录"));
        JsonObject before = status();
        assertEquals("waiting_user", before.get("status").getAsString());
        String originalReason = before.get("reason").getAsString();
        assertFalse("原来的暂停原因里没有分类", originalReason.contains(BrowserBlockGuide.MARK));
        assertEquals("浏览器等待人工处理", manager.existingNeedsYou("sess-BG"));

        // 之后被挡回的动作带着类别；暂停原因不被改写，NeedsYou 标签补上类别
        ToolResult refused = waitForDone();
        assertFalse(refused.output, refused.ok);
        assertTrue("写前拒绝", refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("waiting_user")
                && refused.output.contains("【阻断分类 code=" + BrowserBlockGuide.LOGIN_REQUIRED + "】"));
        JsonObject state = status();
        assertEquals("waiting_user", state.get("status").getAsString());
        assertEquals("暂停原因还是原来那一句", originalReason, state.get("reason").getAsString());
        assertEquals(BrowserBlockGuide.LOGIN_REQUIRED, state.get("blockCode").getAsString());
        assertEquals("浏览器等待人工处理（login_required）", manager.existingNeedsYou("sess-BG"));
    }

    @Test public void anOrdinaryTimeoutIsNotClassifiedAndDoesNotStopTheSession() throws Exception {
        assertTrue(open("/plain.html", true).ok);
        ToolResult failed = waitForDone();
        assertFalse(failed.output, failed.ok);
        assertFalse(failed.output, failed.output.contains(BrowserBlockGuide.MARK));
        assertEquals("ready", status().get("status").getAsString());
        assertNull(manager.existingNeedsYou("sess-BG"));
        assertTrue("没停：别的动作照常", tool.execute(json("action", "wait", "selector", "body", "timeoutMs", 500)).ok);
    }

    @Test public void withTheSwitchOffTheFailureTextIsTheOldOne() throws Exception {
        assertTrue(open("/blocked.html?kind=rate", false).ok);
        ToolResult failed = waitForDone();
        assertFalse(failed.output, failed.ok);
        assertFalse(failed.output, failed.output.contains(BrowserBlockGuide.MARK));
        assertFalse(failed.output, failed.output.contains("automaticRetryAllowed"));
        assertEquals("开关关着时不因为分类停下", "ready", status().get("status").getAsString());
        assertNull(manager.existingNeedsYou("sess-BG"));
    }
}
