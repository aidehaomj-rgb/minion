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
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import static org.junit.Assert.assertTrue;

/**
 * 独立窗口在本机真实 Chrome 上，从生产入口 {@code BrowserAction action=new_tab}（{@code newWindow=true}）进（规格 35 的 A2）：
 * 两个窗口的 windowId 不同、窗口里的页签归建它的会话、别的会话知道 windowId 或 targetId 也操作不了；window.open 弹出的页签记下是谁打开的、不自动切过去；
 * 开关关着时写前拒绝；不带 newWindow 的 new_tab 和原来一样。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例（临时 profile），不碰用户自己的 Chrome；工作区是临时目录。
 * 没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserMultiWindowRealTest {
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
    private Path workspaceDir;

    @Before public void setUp() throws Exception { workspaceDir = Files.createTempDirectory("minion-window-ws"); }

    @After public void close() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    /** multiWindowEnabled = tools.json 的 browser.multiWindowEnabled */
    private BrowserActionTool open(boolean multiWindow, String sessionId) {
        BrowserConfig config = chrome.config();
        config.multiWindowEnabled = multiWindow;
        manager = new BrowserManager(config);
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle(sessionId, handle);
        return new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), handle);
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private JsonObject newWindow(BrowserActionTool tool, String path) {
        ToolResult r = tool.execute(json("action", "new_tab", "value", fixtures.url(path), "newWindow", true));
        assertTrue(r.output, r.ok);
        JsonObject out = new JsonParser().parseString(r.output).getAsJsonObject();
        assertFalse(out.get("targetId").getAsString().isEmpty());
        assertFalse("新窗口的回执要带 windowId", out.get("windowId").getAsString().isEmpty());
        return out;
    }

    /** 连着两次读到一样的页签清单才算稳（弹窗是异步出现的） */
    private static String settledTabs(BrowserSession session) throws Exception {
        String last = session.tabs();
        for (int i = 0; i < 50; i++) {
            Thread.sleep(100);
            String now = session.tabs();
            if (now.equals(last)) return now;
            last = now;
        }
        return last;
    }

    private static String tabIds(String tabs) {
        StringBuilder out = new StringBuilder();
        for (String line : tabs.split("\n")) if (!line.endsWith("  about:blank  about:blank")) out.append(line.split("  ")[0]).append('\n');
        return out.toString();
    }

    private static String lineFor(String tabs, String targetId) {
        for (String line : tabs.split("\n")) if (line.startsWith(targetId + " ")) return line;
        return "";
    }

    @Test public void twoAgentWindowsGetDifferentWindowIdsAndStayWithTheOwner() throws Exception {
        BrowserActionTool first = open(true, "sess-A");
        JsonObject one = newWindow(first, "/plain.html");
        BrowserSession session = manager.existingSession();
        String t1 = one.get("targetId").getAsString(), w1 = one.get("windowId").getAsString();
        assertEquals("建它的会话租着第一个窗口里的页签", "sess-A", session.leases().ownerOf(t1));
        JsonObject two = newWindow(first, "/app.html");
        assertNotEquals(one.get("windowId").getAsString(), two.get("windowId").getAsString());
        assertNotEquals(one.get("targetId").getAsString(), two.get("targetId").getAsString());

        String t2 = two.get("targetId").getAsString(), w2 = two.get("windowId").getAsString();
        // 一个会话同一时刻绑一个页签：跟到第二个窗口之后租约在它上面（和普通 new_tab 一样）
        assertNull("跟到新页签之后，旧页签不再租给它", session.leases().ownerOf(t1));
        assertEquals("sess-A", session.leases().ownerOf(t2));
        WindowBinding binding = null;
        for (WindowBinding b : session.windowBindings()) if (t1.equals(b.targetId)) binding = b;
        assertNotNull(binding);
        assertEquals(w1, binding.windowId);
        assertEquals("sess-A", binding.ownerKey);
        assertTrue(binding.agentCreated);
        assertFalse("模型建的窗口不是用户的", binding.userOwned);

        ToolResult tabs = first.execute(json("action", "tabs"));
        assertTrue(tabs.output, tabs.ok);
        assertTrue(tabs.output, lineFor(tabs.output, t1).endsWith("window=" + w1));
        assertTrue(tabs.output, lineFor(tabs.output, t2).endsWith("window=" + w2));
    }

    @Test public void anotherOwnerCannotReachTheWindowEvenKnowingItsWindowId() throws Exception {
        BrowserActionTool mine = open(true, "sess-A");
        JsonObject aWindow = newWindow(mine, "/plain.html");
        String t1 = aWindow.get("targetId").getAsString(), w1 = aWindow.get("windowId").getAsString();
        assertEquals("这个窗口是 A 的", "sess-A", manager.existingSession().leases().ownerOf(t1));

        BrowserTabHandle other = new BrowserTabHandle();
        manager.bindTabHandle("sess-B", other);
        BrowserActionTool theirs = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), other);
        ToolResult byTarget = theirs.execute(json("action", "switch_tab", "targetId", t1));
        assertFalse(byTarget.output, byTarget.ok);
        assertTrue("写前拒绝", byTarget.noSideEffect);
        assertTrue(byTarget.output, byTarget.output.contains("另一个对话的专属页签"));
        theirs.execute(json("action", "switch_tab", "targetId", w1));
        assertEquals("被拒之后 B 没有绑到 A 的窗口上", "", other.targetId());

        // B 自己建的窗口同样只归 B
        JsonObject own = newWindow(theirs, "/app.html");
        assertEquals("sess-B", manager.existingSession().leases().ownerOf(own.get("targetId").getAsString()));
        assertNotEquals(w1, own.get("windowId").getAsString());
        ToolResult back = mine.execute(json("action", "switch_tab", "targetId", own.get("targetId").getAsString()));
        assertFalse(back.output, back.ok);
        assertTrue(back.noSideEffect);
    }

    @Test public void aPopupIsRecordedWithItsOpenerAndNotSwitchedTo() throws Exception {
        BrowserActionTool tool = open(true, "sess-P");
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle("sess-P", handle);
        assertTrue(new BrowserTool(manager, handle).execute(json("action", "open", "url", fixtures.url("/popup.html"))).ok);
        String opener = tool.execute(json("action", "status")).output;   // 只为让句柄稳定绑在打开的页签上
        assertTrue(opener, opener.contains("popup.html"));
        BrowserSession session = manager.existingSession();
        String openerId = new JsonParser().parseString(opener).getAsJsonObject().get("tab").getAsString();

        // 脚本点击开不出弹窗（没有用户手势）：按快照里的 ref 原生点一下那个按钮
        ToolResult snapResult = tool.execute(json("action", "ax_snapshot"));
        assertTrue(snapResult.output, snapResult.ok);
        JsonObject snap = new JsonParser().parseString(snapResult.output).getAsJsonObject();
        String ref = null;
        for (String line : snap.get("tree").getAsString().split("\n")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"").matcher(line);
            if (m.find() && m.group(3).equals("window.open")) ref = m.group(1);
        }
        assertNotNull("快照里有这个按钮", ref);
        ToolResult click = tool.execute(json("action", "click", "ref", "@" + ref, "expectedVersion", snap.get("snapshotVersion").getAsString(),
                "receiptSelector", "#log", "receiptText", "open|opened", "timeoutMs", "4000"));
        assertTrue(click.output, click.ok);
        assertTrue(click.output, click.output.contains("newTab"));

        WindowBinding popup = null;
        for (int i = 0; i < 50 && popup == null; i++) {
            for (WindowBinding b : session.windowBindings())
                if (openerId.equals(b.openerTargetId) && !b.agentCreated) popup = b;
            if (popup == null) Thread.sleep(100);
        }
        assertNotNull("window.open 的页签记着是谁打开的", popup);
        assertFalse("弹出的页签不是用户自己开的窗口", popup.userOwned);
        assertTrue(tool.execute(json("action", "status")).output.contains("popup.html"));
        String line = lineFor(tool.execute(json("action", "tabs")).output, popup.targetId);
        assertTrue(line, line.contains("opener=" + openerId));
    }

    @Test public void theWindowTheUserOpenedIsOnlyRecordedNeverTakenOver() throws Exception {
        BrowserActionTool tool = open(true, "sess-U");
        assertTrue(tool.execute(json("action", "tabs")).ok);
        BrowserSession session = manager.existingSession();
        WindowBinding userWindow = null;
        for (int i = 0; i < 50 && userWindow == null; i++) {
            for (WindowBinding b : session.windowBindings())
                if (b.userOwned) userWindow = b;
            if (userWindow == null) Thread.sleep(100);
        }
        assertNotNull("Chrome 自己带着打开的那个页面算用户的窗口", userWindow);
        String target = userWindow.targetId;
        assertFalse(userWindow.agentCreated);
        assertEquals("", userWindow.openerTargetId);
        assertEquals("", userWindow.ownerKey);
        assertTrue(tool.execute(json("action", "tabs")).ok);
        assertTrue(tool.execute(json("action", "status")).ok);
        WindowBinding after = null;
        for (WindowBinding b : session.windowBindings()) if (target.equals(b.targetId)) after = b;
        assertNotNull(after);
        assertFalse("只读的调用不认领用户的窗口", after.agentCreated);
        assertTrue("只读的调用不把用户的窗口变成模型的", after.userOwned);
        assertEquals("", after.ownerKey);
        assertNull("没有人为它登记租约", session.leases().ownerOf(target));
    }

    @Test public void withoutTheSwitchANewWindowIsRefusedBeforeAnythingHappens() throws Exception {
        BrowserActionTool tool = open(false, "sess-OFF");
        assertTrue(tool.execute(json("action", "tabs")).ok);
        BrowserSession session = manager.existingSession();
        String before = settledTabs(session);   // 前面的用例点出来的弹窗可能刚刚才出现在清单里：等清单不再变
        ToolResult refused = tool.execute(json("action", "new_tab", "value", fixtures.url("/plain.html"), "newWindow", true));
        assertFalse(refused.output, refused.ok);
        assertTrue("写前拒绝", refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("browser.multiWindowEnabled=true"));
        // 这个会话第一次用到页面时会按基线的行为给自己开一个共用的空白页（ensureCurrentTab），和 newWindow 无关：只比非空白页签的 targetId
        assertEquals("没有建出新页签 / 新窗口", tabIds(before), tabIds(settledTabs(session)));
    }

    @Test public void aPlainNewTabIsUnchangedAndCarriesNoWindow() throws Exception {
        BrowserActionTool tool = open(false, "sess-PLAIN");
        ToolResult r = tool.execute(json("action", "new_tab", "value", fixtures.url("/plain.html")));
        assertTrue(r.output, r.ok);
        JsonObject out = new JsonParser().parseString(r.output).getAsJsonObject();
        assertTrue(out.get("created").getAsBoolean());
        assertFalse("不带 newWindow 的回执和原来一样，没有 windowId", out.has("windowId"));
        ToolResult tabs = tool.execute(json("action", "tabs"));
        assertTrue(tabs.ok);
        assertFalse("开关关着时 tabs 的文字和原来一样", tabs.output.contains("window="));
    }
}
