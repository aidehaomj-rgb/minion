package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentDefinitions;
import com.minion.core.skills.BuiltinSkills;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P0-1 / P0-2（工具侧）：new_tab 默认切到新页签并回 JSON；内核拒绝切换时如实带回、不误报成功；
 * 并发说明和实际的锁一致；tabMonitorNarrowing 开着时 BrowserAction 不再整次调用占着会话的监视器。
 * 不连 Chrome：会话是只会记下「新建 / 切换 / 关闭了哪个页签」的替身。
 */
public class BrowserGroupBNewTabTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 什么都没连的会话替身：只记下新建 / 切换 / 关闭了哪个页签；可以让切换被内核拒绝 */
    private static class StubSession extends BrowserSession {
        volatile String created, switchedTo, closed;
        /** 新页签的 targetId；空串 = 直连的老路径拿不到 id */
        volatile String createId = "T-NEW";
        volatile boolean flatten = true;
        /** 设了：switchTab 抛这个 IOException（内核按页签归属拒绝切换） */
        volatile String refuseSwitch;
        StubSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public synchronized String createTab(String url, String latchTab) { created = url; return createId; }
        @Override public synchronized String switchTab(String targetId, String latchTab) throws IOException {
            if (refuseSwitch != null) throw new IOException(refuseSwitch);
            switchedTo = targetId;
            return "已切换标签页: " + targetId + "  http://oa/todo";
        }
        @Override public synchronized String closeTab(String targetId, String latchTab) { closed = targetId; return "已关闭标签页: " + targetId; }
        @Override public String currentPageUrl() { return "http://oa/current"; }
        @Override public String currentTabId() { return "T-CURRENT"; }
        @Override public boolean isFlatten() { return flatten; }
        /** 这几项不占会话的监视器：用例里别的线程正占着它 */
        @Override public String tabs() { return "没有标签页"; }
        @Override public <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException { return call.run(); }
    }

    /** 把替身会话交给工具的管理器；记下哪些句柄被告知「打开过页面」 */
    private static class StubManager extends BrowserManager {
        final StubSession stub;
        final List<BrowserTabHandle> opened = new ArrayList<BrowserTabHandle>();
        StubManager(BrowserConfig config, StubSession stub) { super(config); this.stub = stub; }
        @Override public BrowserSession session() { return stub; }
        @Override public void pageOpened(BrowserTabHandle handle) { opened.add(handle); }
    }

    private StubSession session;
    private BrowserConfig config;
    private StubManager manager;
    private Workspace workspace;

    @Before public void setUp() throws Exception {
        session = new StubSession();
        config = new BrowserConfig();
        manager = new StubManager(config, session);
        workspace = new Workspace(tmp.newFolder("ws").toString());
    }

    private BrowserActionTool tool(BrowserTabHandle handle) { return new BrowserActionTool(manager, workspace, handle, null); }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        return new JsonParser().parseString(r.output).getAsJsonObject();
    }

    private static JsonObject okJson(ToolResult r) {
        assertTrue("应当成功: " + r.output, r.ok);
        return parse(r);
    }

    private static BrowserTabHandle bound(String id) { BrowserTabHandle handle = new BrowserTabHandle(); handle.bind(id); return handle; }

    /** 出厂：没显式传 switch，新页签归本会话用——句柄切过去，回执是带 targetId 的 JSON */
    @Test public void newTabSwitchesTheHandleToTheNewTabByDefaultAndAnswersInJson() {
        BrowserTabHandle handle = bound("T-OLD");
        JsonObject out = okJson(tool(handle).execute(json("action", "new_tab", "value", "http://oa/todo")));
        assertEquals("新页签的 targetId", "T-NEW", out.get("targetId").getAsString());
        assertTrue(out.get("created").getAsBoolean());
        assertTrue(out.get("switched").getAsBoolean());
        assertTrue(out.get("bound").getAsBoolean());
        assertEquals("T-NEW", session.switchedTo);
        assertEquals("http://oa/todo", session.created);
        assertEquals("句柄跟着切到新页签", "T-NEW", handle.targetId());
        String message = out.get("message").getAsString();
        assertTrue(message, message.contains("已创建标签页: T-NEW") && message.contains("已切换标签页: T-NEW"));
        assertTrue("界面被告知这个句柄打开过页面", manager.opened.contains(handle));
    }

    /** 显式传 switch=false：尊重调用方，句柄留在原来的页签上，回执明说没切过去 */
    @Test public void anExplicitSwitchFalseKeepsTheHandleAndSaysSo() {
        BrowserTabHandle handle = bound("T-OLD");
        JsonObject out = okJson(tool(handle).execute(json("action", "new_tab", "value", "http://oa/todo", "switch", false)));
        assertEquals("T-NEW", out.get("targetId").getAsString());
        assertTrue(out.get("created").getAsBoolean());
        assertFalse(out.get("switched").getAsBoolean());
        assertFalse(out.get("bound").getAsBoolean());
        assertNull("没有切", session.switchedTo);
        assertEquals("T-OLD", handle.targetId());
        String hint = out.get("hint").getAsString();
        assertTrue(hint, hint.contains("switch=false") && hint.contains("没有切过去") && hint.contains("原来的页签")
                && hint.contains("switch_tab（targetId=T-NEW）"));
        assertFalse("没切过去就不说切了", out.get("message").getAsString().contains("已切换"));
    }

    /** 没显式传时听 browser.newTabSwitchDefault 的；显式传了永远以参数为准 */
    @Test public void theDefaultFollowsTheSwitchWhenTheCallerSaidNothing() {
        config.newTabSwitchDefault = false;
        BrowserTabHandle handle = bound("T-OLD");
        JsonObject out = okJson(tool(handle).execute(json("action", "new_tab", "value", "http://oa/todo")));
        assertFalse(out.get("switched").getAsBoolean());
        assertEquals("T-OLD", handle.targetId());
        assertTrue(out.get("hint").getAsString(), out.get("hint").getAsString().contains("browser.newTabSwitchDefault=false"));
        assertNull(session.switchedTo);
        // 开关关着，显式 switch=true 照样切
        out = okJson(tool(handle).execute(json("action", "new_tab", "value", "http://oa/todo", "switch", true)));
        assertTrue(out.get("switched").getAsBoolean());
        assertEquals("T-NEW", handle.targetId());
        // 开关开着，显式 switch=false 照样不切
        config.newTabSwitchDefault = true;
        session.switchedTo = null;
        BrowserTabHandle other = bound("T-2");
        out = okJson(tool(other).execute(json("action", "new_tab", "value", "http://oa/todo", "switch", false)));
        assertFalse(out.get("switched").getAsBoolean());
        assertNull(session.switchedTo);
        // 直连的老路径拿不到新页签的 id：如实说没切过去
        session.createId = "";
        JsonObject noId = okJson(tool(other).execute(json("action", "new_tab", "value", "http://oa/todo")));
        assertFalse(noId.get("created").getAsBoolean());
        assertFalse(noId.get("switched").getAsBoolean());
        assertTrue(noId.get("message").getAsString(), noId.get("message").getAsString().contains("拿不到新页签的 targetId"));
    }

    /** 内核按页签归属拒绝切换：new_tab 的页签已经建出来了，但没切过去——说清绑定还在哪、带回内核的原因，不报成成功 */
    @Test public void aRefusedSwitchIsReportedAsNotSwitchedWithTheKernelsOwnReason() {
        session.refuseSwitch = "目标页签属于另一个会话（TAB_OWNED_BY_OTHER_SESSION）；请用 new_tab 建立自己的页签";
        BrowserTabHandle handle = bound("T-OLD");
        ToolResult created = tool(handle).execute(json("action", "new_tab", "value", "http://oa/todo"));
        assertFalse("没切过去不算成功", created.ok);
        assertFalse("新页签确实建出来了：不能标成「没有副作用」", created.noSideEffect);
        JsonObject out = parse(created);
        assertEquals("T-NEW", out.get("targetId").getAsString());
        assertTrue(out.get("created").getAsBoolean());
        assertFalse(out.get("switched").getAsBoolean());
        assertFalse(out.get("bound").getAsBoolean());
        String message = out.get("message").getAsString();
        assertTrue(message, message.contains("新页签已创建（T-NEW），但没有切换过去") && message.contains("TAB_OWNED_BY_OTHER_SESSION"));
        assertTrue(out.get("hint").getAsString(), out.get("hint").getAsString().contains("本会话的页签绑定没有变（仍是 T-OLD）"));
        assertFalse(message, message.contains("已切换标签页"));
        assertEquals("绑定没动", "T-OLD", handle.targetId());

        // switch_tab 被拒：报错原样带回，绑定不动，不误报成功
        ToolResult switched = tool(handle).execute(json("action", "switch_tab", "targetId", "T-NEW"));
        assertFalse(switched.ok);
        assertTrue(switched.output, switched.output.contains("TAB_OWNED_BY_OTHER_SESSION"));
        assertFalse(switched.output, switched.output.contains("已切换标签页"));
        assertEquals("T-OLD", handle.targetId());
        // close_tab：内核照常执行时回执原样带回
        session.refuseSwitch = null;
        ToolResult closed = tool(handle).execute(json("action", "close_tab", "targetId", "T-9"));
        assertTrue(closed.output, closed.ok);
        assertEquals("T-9", session.closed);
        assertTrue(closed.output, closed.output.contains("已关闭标签页: T-9"));
        assertFalse("关的不是自己绑定的页签，不用提醒", closed.output.contains("这是本会话绑定的页签"));
        ToolResult own = tool(handle).execute(json("action", "close_tab", "targetId", "T-OLD"));
        assertTrue(own.output, own.output.contains("已关闭标签页: T-OLD"));
        assertTrue("关的是自己绑定的页签：说清下一次动作会找不到它", own.output.contains("这是本会话绑定的页签") && own.output.contains("new_tab 或 switch_tab"));
    }

    /** 并发那一段：开着时说「只读默认不占全局写锁、写按页互斥、目标页忙稍后重试、不要停止其他会话」；关着时按实际（读也要排队）说；两边都不再写「读动作不排队」 */
    @Test public void lockHelpMatchesTheActualLockingAndNeverUrgesStoppingOtherSessions() {
        String on = BrowserActionTool.LOCK_HELP, off = BrowserActionTool.LOCK_HELP_LEGACY;
        for (String must : new String[]{"只读快照 / 状态", "默认不占用全局写锁", "按目标页互斥", "稍后重试", "不要停止其他会话",
                "siteLockTimeoutMs", "写动作", "排队", "没有执行", "不要换别的办法绕", "读动作"})
            assertTrue("tabMonitorNarrowing 开着的说明缺少 " + must + "：" + on, on.contains(must));
        assertFalse("不再写绝对化的「读动作不排队」", on.contains("读动作不排队"));
        assertFalse("关着的那一支也不写", off.contains("读动作不排队"));
        for (String actual : new String[]{"排成一队", "也要等前面的调用做完", "不要停止其他会话", "siteLockTimeoutMs", "写动作", "排队", "没有执行", "不要换别的办法绕", "读动作"})
            assertTrue("tabMonitorNarrowing 关着的说明缺少 " + actual + "：" + off, off.contains(actual));
        // help 按开关取那一段；all 里是开着的那一支
        BrowserTabHandle handle = bound("T-1");
        assertTrue(BrowserActionTool.helpText("all").contains(on));
        assertFalse(BrowserActionTool.helpText("all").contains(off));
        assertTrue(BrowserActionTool.helpText("lock", false).equals(off));
        assertTrue(tool(handle).execute(json("action", "help", "topic", "lock")).output.contains("默认不占用全局写锁"));
        config.tabMonitorNarrowing = false;
        ToolResult legacy = tool(handle).execute(json("action", "help", "topic", "lock"));
        assertTrue(legacy.output, legacy.output.contains("排成一队") && legacy.output.contains("不要停止其他会话"));
        config.tabMonitorNarrowing = true;
        // 谁都不怂恿模型去停掉另一个会话
        String discipline = BrowserActionTool.disciplineHelp(true);
        String prompt = AgentDefinitions.browser().systemPrompt;
        String legacyPrompt = AgentDefinitions.browser(false).systemPrompt;
        StringBuilder skill = new StringBuilder();
        for (Skill s : BuiltinSkills.all()) if ("browser-automation".equals(s.name)) skill.append(s.instructions);
        for (String text : new String[]{on, off, discipline, BrowserActionTool.SITE_HELP, BrowserActionTool.HELP_OVERVIEW,
                new BrowserActionTool((BrowserSession) null).description(), prompt, legacyPrompt, skill.toString()}) {
            assertFalse(text, text.contains("停止占用浏览器的会话") || text.contains("先停止") || text.contains("停止另一"));
        }
    }

    // ==================== 外层会话锁（tabMonitorNarrowing） ====================

    private Thread holdSessionMonitor(CountDownLatch release) throws Exception {
        final CountDownLatch holding = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (session) {
                holding.countDown();
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }, "b-group-monitor-holder");
        holder.setDaemon(true);
        holder.start();
        assertTrue("持有者没拿到会话的监视器", holding.await(10, TimeUnit.SECONDS));
        return holder;
    }

    private Future<ToolResult> callAsync(BrowserActionTool tool, JsonObject args) {
        FutureTask<ToolResult> task = new FutureTask<ToolResult>(() -> tool.execute(args));
        Thread thread = new Thread(task, "b-group-browser-call");
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    /** 开关开着、扁平连接：别的线程正占着会话的监视器，这一次调用照样做完（工具不再整次调用占着它） */
    @Test public void withTheSwitchOnAFlattenSessionIsNotHeldForTheWholeCall() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdSessionMonitor(release);
        Future<ToolResult> call = null;
        try {
            call = callAsync(tool(bound("T-1")), json("action", "tabs"));
            ToolResult out = call.get(15, TimeUnit.SECONDS);
            assertTrue(out.output, out.ok);
            assertEquals("没有标签页", out.output);
        } finally { release.countDown(); holder.join(15000); }
    }

    /** 开关关着：退回 2.4.40 的行为，整次调用占着会话的监视器——别人占着时这次调用要等 */
    @Test public void withTheSwitchOffTheCallWaitsForTheSessionMonitorLikeBefore() throws Exception {
        config.tabMonitorNarrowing = false;
        assertTheCallWaitsForTheMonitor();
    }

    /** 直连页面端点的连接（切页签要断开重连）：开关开着也照旧整次调用占着会话的监视器 */
    @Test public void onADirectPageConnectionTheOuterLockStaysEvenWhenTheSwitchIsOn() throws Exception {
        session.flatten = false;
        assertTheCallWaitsForTheMonitor();
    }

    private void assertTheCallWaitsForTheMonitor() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdSessionMonitor(release);
        Future<ToolResult> call = callAsync(tool(bound("T-1")), json("action", "tabs"));
        try {
            call.get(1500, TimeUnit.MILLISECONDS);
            fail("这次调用应该等会话监视器的持有者放开");
        } catch (TimeoutException waiting) {
            // 预期：监视器被别人占着，调用停在 synchronized(session) 上
        } finally { release.countDown(); }
        holder.join(15000);
        ToolResult out = call.get(15, TimeUnit.SECONDS);
        assertTrue(out.output, out.ok);
    }
}
