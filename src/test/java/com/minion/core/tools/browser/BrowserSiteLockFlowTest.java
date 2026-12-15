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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 站点并发锁在本机真实 Chrome 上（内网浏览器方案 BR10）：别的会话正拿着这个站点的锁时，写动作等到上限就明确报错（页面没被动），
 * 读动作照常；做完之后照常；没开（0）的时候什么都不等；按 tools.json 建出来的两个会话用的是同一份锁。
 * 「另一个会话」由别的线程扮演：拿着同一个 SiteLockManager 上这个站点的锁，直到测试放开。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserSiteLockFlowTest {
    private static final String HOME = "/login-sso.html";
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
        workspaceDir = Files.createTempDirectory("minion-sitelock-ws");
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

    private ToolResult open(String page) { return browser.execute(json("action", "open", "url", fixtures.url(page))); }
    private JsonObject status() { return parse(tool.execute(json("action", "status"))); }
    private String pageVersion() { return status().getAsJsonObject("page").get("pageVersion").getAsString(); }
    private String statusText(String selector) { return parse(tool.execute(json("action", "status", "selector", selector))).getAsJsonObject("page").get("text").getAsString(); }
    private ToolResult click(String selector, String receiptText) {
        return tool.execute(json("action", "click", "selector", selector, "receiptSelector", "#status", "receiptText", receiptText, "expectedVersion", pageVersion()));
    }

    /** 另一个会话（别的线程）拿着 site 的锁，直到 release；held 数到 0 = 拿上了 */
    private static Thread anotherSessionOn(final SiteLockManager locks, final String site, final CountDownLatch held, final CountDownLatch release) {
        Thread other = new Thread(() -> {
            try {
                locks.run(site, 10000, () -> {
                    held.countDown();
                    try { release.await(); } catch (InterruptedException e) { throw new IOException(e); }
                    return "done";
                });
            } catch (IOException e) { throw new AssertionError("拿锁的那一个出错了", e); }
        }, "test-site-lock-other-session");
        other.setDaemon(true);
        other.start();
        return other;
    }

    private static String site() { return SiteLockManager.site(fixtures.url(HOME)); }

    @Test public void aWriteActionWaitsForAnotherSessionOnTheSameSiteWhileReadsGoThrough() throws Exception {
        ToolResult opened = open(HOME);
        assertTrue(opened.output, opened.ok);
        SiteLockManager locks = SiteLockManager.create();
        manager.session().setSiteLock(locks, 400);
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread other = anotherSessionOn(locks, site(), held, release);
        assertTrue("另一个会话没拿上锁", held.await(10, TimeUnit.SECONDS));
        // 读动作照常；status 里看得到站点、等多久、有没有别的会话在操作
        JsonObject s = status();
        assertEquals(s.toString(), "ready", s.get("status").getAsString());
        assertTrue("status 里要有 siteLock: " + s, s.has("siteLock"));
        JsonObject lock = s.getAsJsonObject("siteLock");
        assertEquals(lock.toString(), 400, lock.get("timeoutMs").getAsInt());
        assertEquals(site(), lock.get("site").getAsString());
        assertTrue(lock.toString(), lock.get("heldByAnother").getAsBoolean());
        ToolResult snapshot0 = tool.execute(json("action", "ax_snapshot"));
        assertTrue(snapshot0.output, snapshot0.ok);
        assertTrue(tool.execute(json("action", "wait_selector", "selector", "#open-app", "state", "visible")).ok);
        // 写动作：等到上限还没轮到就明确报错（说清站点、等了多久、没有执行），页面没被动，会话也没有被暂停
        ToolResult refused = click("#open-app", "点了打开应用");
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("另一个会话正在操作") && refused.output.contains(site())
                && refused.output.contains("400 ms") && refused.output.contains("未执行") && refused.output.contains("status"));
        assertEquals("未操作", statusText("#status"));
        assertEquals("排队超时不是暂停、不是不确定", "ready", status().get("status").getAsString());
        // 引用路径的点击同样排队（同一条路）
        ToolResult snapshot = tool.execute(json("action", "ax_snapshot"));
        assertTrue(snapshot.output, snapshot.ok);
        JsonObject out = parse(snapshot);
        String ref = "";
        for (String line : out.get("tree").getAsString().split("\n")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"").matcher(line);
            if (m.find() && m.group(2).equals("button") && m.group(3).equals("打开应用")) ref = m.group(1);
        }
        assertFalse("快照里没有「打开应用」: " + out.get("tree"), ref.isEmpty());
        ToolResult refusedRef = tool.execute(json("action", "click", "ref", "@" + ref, "expectedVersion", out.get("snapshotVersion").getAsString(),
                "receiptSelector", "#status", "receiptText", "点了打开应用"));
        assertFalse(refusedRef.output, refusedRef.ok);
        assertTrue(refusedRef.output, refusedRef.output.contains("另一个会话正在操作"));
        assertEquals("未操作", statusText("#status"));
        // 另一个会话做完：锁空了，两条路径都照常
        release.countDown();
        other.join(10000);
        JsonObject after = status();
        assertTrue(after.toString(), after.has("siteLock") && !after.getAsJsonObject("siteLock").get("heldByAnother").getAsBoolean());
        ToolResult clicked = click("#open-app", "点了打开应用");
        assertTrue(clicked.output, clicked.ok);
        assertEquals("点了打开应用", statusText("#status"));
    }

    @Test public void withTheLockOffNothingWaitsEvenWhenAnotherSessionHoldsTheSite() throws Exception {
        ToolResult opened = open(HOME);
        assertTrue(opened.output, opened.ok);
        SiteLockManager locks = SiteLockManager.create();
        manager.session().setSiteLock(locks, 0);
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread other = anotherSessionOn(locks, site(), held, release);
        assertTrue(held.await(10, TimeUnit.SECONDS));
        JsonObject off = status();
        assertTrue("没开也要有 siteLock（只报开没开）: " + off, off.has("siteLock"));
        JsonObject lock = off.getAsJsonObject("siteLock");
        assertEquals(lock.toString(), 0, lock.get("timeoutMs").getAsInt());
        assertFalse("没开就不报站点", lock.has("site"));
        ToolResult clicked = click("#open-app", "点了打开应用");
        assertTrue(clicked.output, clicked.ok);
        assertEquals("点了打开应用", statusText("#status"));
        release.countDown();
        other.join(10000);
    }

    /** 按 tools.json 建出来的会话（两个管理器 = 两个会话 / 子 Agent）：用的是同一份锁，等的时长就是配置里的那个 */
    @Test public void sessionsBuiltFromToolsJsonShareOneLockWithTheConfiguredTimeout() throws Exception {
        BrowserConfig c = chrome.config();
        c.siteLockTimeoutMs = 400;
        BrowserManager first = new BrowserManager(c), second = new BrowserManager(c);
        try {
            BrowserSession a = first.session(), b = second.session();
            assertEquals(400, a.siteLockTimeoutMs());
            assertSame(SiteLockManager.shared(), a.siteLocks());
            assertSame(SiteLockManager.shared(), b.siteLocks());
            assertTrue(new BrowserTool(second).execute(json("action", "open", "url", fixtures.url(HOME))).ok);
            // 会话 A 正在这个站点上写（别的线程替它拿着锁）：会话 B 的写动作等到上限就报错
            CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
            Thread other = anotherSessionOn(a.siteLocks(), site(), held, release);
            assertTrue(held.await(10, TimeUnit.SECONDS));
            BrowserActionTool toolB = new BrowserActionTool(second, new Workspace(workspaceDir.toString()));
            ToolResult refused = toolB.execute(json("action", "type", "selector", "#whoami", "value", "x"));
            assertFalse(refused.output, refused.ok);
            assertTrue(refused.output, refused.output.contains("另一个会话正在操作") && refused.output.contains("400 ms"));
            release.countDown();
            other.join(10000);
            // 默认（没开）：新会话的锁是关着的
            assertEquals("默认 0 = 不加锁", 0, chrome.manager().session().siteLockTimeoutMs());
        } finally {
            first.shutdown();
            second.shutdown();
        }
    }
}
