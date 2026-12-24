package com.minion.core.tools.browser.cursor;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 开关 {@code browser.agentCursorEnabled}（tools.json 的 browser 段，2026-12-23）：出厂开、复制 / 合并 / 存盘都带着，
 * hub 每次订阅、发射都现看它——设置页改了之后不用重建会话。
 */
public class BrowserAgentCursorSwitchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final BrowserAgentActionListener NOOP = new BrowserAgentActionListener() {
        @Override public void onAgentAction(BrowserAgentActionEvent event) { }
    };

    @Test public void theSwitchShipsOnAndSurvivesCopyMergeAndTheToolsJsonRoundTrip() throws Exception {
        BrowserConfig config = new BrowserConfig();
        assertTrue("出厂开", config.agentCursorEnabled);
        config.agentCursorEnabled = false;
        assertFalse("copy 带着它", config.copy().agentCursorEnabled);
        BrowserConfig merged = new BrowserConfig();
        merged.copyFrom(config);
        assertFalse("copyFrom 带着它", merged.agentCursorEnabled);

        Path dir = tmp.newFolder("tools").toPath();
        ToolStore store = ToolStore.load(dir);
        assertTrue("首次生成的 tools.json 按默认开", store.browserConfig().agentCursorEnabled);
        String json = new String(Files.readAllBytes(dir.resolve("tools.json")), StandardCharsets.UTF_8);
        assertTrue(json, json.matches("(?s).*\"agentCursorEnabled\"\\s*:\\s*true.*"));
        assertEquals("别的默认值不受影响：默认开着的开关还是只有浏览器启用那一个", 1,
                json.split("\"enabled\"\\s*:\\s*true", -1).length - 1);
        store.browserConfig().agentCursorEnabled = false;
        store.save();
        BrowserConfig reloaded = ToolStore.load(dir).browserConfig();
        assertFalse("存盘再读回来还是关", reloaded.agentCursorEnabled);
        assertFalse(reloaded.copy().agentCursorEnabled);

        Path old = tmp.newFolder("old").toPath();
        Files.write(old.resolve("tools.json"), "{\"browser\":{\"enabled\":true,\"path\":\"C:/chrome/chrome.exe\"}}".getBytes(StandardCharsets.UTF_8));
        assertTrue("旧版本的 tools.json 里没有这个键：读进来按默认开", ToolStore.load(old).browserConfig().agentCursorEnabled);
    }

    @Test public void theHubReadsTheSwitchLiveSoAChangedConfigTakesEffectWithoutANewSession() throws Exception {
        BrowserConfig config = new BrowserConfig();
        config.attach = true;   // 附着模式、路径留空：取会话不会去探测 / 启动 Chrome
        config.userDataDir = new File(tmp.getRoot(), "profile").getAbsolutePath();
        BrowserManager manager = new BrowserManager(config);
        try {
            BrowserSession first = manager.session();
            assertNotNull(first);
            assertTrue("开着：订阅登记得上", first.agentActions().isEnabled());
            BrowserAgentActionHub.Subscription subscription = first.agentActions().subscribe(NOOP);
            assertTrue(subscription.isOpen());

            // 设置页改的就是 plugin.config() 这同一个实例（BrowserConfigDialog 拿 plugin.config() 原地改字段）
            config.agentCursorEnabled = false;
            assertFalse("同一个会话上立刻按新值：不用等下一次取会话，更不用重建", first.agentActions().isEnabled());
            assertEquals("集成方从 manager.config() 读到的，和 hub 用的是同一个值", false, manager.config().agentCursorEnabled);
            assertFalse("关着：订阅登记不上", first.agentActions().subscribe(NOOP).isOpen());
            assertTrue("关着：发射器不启动", first.agentActions().begin("点击", BrowserAgentActionEvent.PHASE_CLICKING).isNone());
            assertTrue("开关来源自己变的时候不注销已有订阅：发射被挡住，它们本来就收不到事件", subscription.isOpen());

            // 设置页保存之后走的是 reconfigure：它丢掉旧会话，下一次取会话按新配置重建
            manager.reconfigure(config);
            assertFalse("旧会话上的订阅随会话一起收掉", subscription.isOpen());
            BrowserSession second = manager.session();
            assertNotSame(first, second);
            assertFalse("重建出来的会话也是关的", second.agentActions().isEnabled());
            assertFalse(second.agentActions().subscribe(NOOP).isOpen());

            config.agentCursorEnabled = true;
            assertTrue("再打开：同一个会话上立刻生效", second.agentActions().isEnabled());
            assertTrue(second.agentActions().subscribe(NOOP).isOpen());
        } finally {
            manager.shutdown();
        }
    }

    @Test public void managerWiresAgentCursorIdempotentlyEvenWhenSessionAlreadyExists() {
        BrowserConfig config = new BrowserConfig();
        config.attach = true;
        config.userDataDir = new File(tmp.getRoot(), "profile-wire").getAbsolutePath();
        BrowserManager manager = new BrowserManager(config);
        try {
            BrowserSession s = manager.session();
            assertNotNull(s);
            assertTrue(s.agentActions().isEnabled());
            // 模拟 session 字段早已非空、但 hub 开关来源被旁路覆盖的场景
            s.setAgentCursorEnabledBy(() -> false);
            assertFalse(s.agentActions().isEnabled());
            assertSame(s, manager.existingSession());
            assertTrue("existingSession 也幂等补齐 wireAgentCursor", s.agentActions().isEnabled());

            config.agentCursorEnabled = false;
            assertFalse(s.agentActions().isEnabled());
            assertFalse("开关关闭：Hub 不登记订阅", s.agentActions().subscribe(NOOP).isOpen());
            assertTrue("开关关闭：Hub 不发射动作事件", s.agentActions().begin("点击", "clicking").isNone());

            config.agentCursorEnabled = true;
            assertTrue(manager.session().agentActions().isEnabled());
            BrowserAgentActionHub.Subscription sub = s.agentActions().subscribe(NOOP);
            assertTrue("重新打开开关后恢复订阅", sub.isOpen());
            sub.close();
        } finally {
            manager.shutdown();
        }
    }

    @Test public void aBrokenSwitchSourceCountsAsOff() {
        BrowserAgentActionHub hub = new BrowserAgentActionHub();
        hub.setEnabledBy(new java.util.function.BooleanSupplier() {
            @Override public boolean getAsBoolean() { throw new IllegalStateException("配置读不了"); }
        });
        assertFalse("取不到开关的值：按关掉算，宁可少画", hub.isEnabled());
        assertFalse(hub.subscribe(NOOP).isOpen());
        assertTrue(hub.begin("点击", BrowserAgentActionEvent.PHASE_CLICKING).isNone());
        hub.setEnabledBy(null);
        assertTrue("null = 恒开", hub.isEnabled());
        hub.close();
    }
}
