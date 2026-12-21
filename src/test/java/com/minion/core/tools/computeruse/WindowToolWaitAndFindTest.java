package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** M3：ui_find 祖先路径 / query 多候选，以及 wait_text / wait_enabled / wait_window 声明式等待（假时钟 + 注入 sleeper）。 */
public class WindowToolWaitAndFindTest {
    private static final long HANDLE = 0x1234L;
    private static final Pointer HWND = new Pointer(HANDLE);
    private static final String ROOT = "C\t1\t0\t42.1\t业务系统\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE;
    private static final String PANE = "C\t2\t1\t42.2\t\t50033\tPane\t\tPane\t250\t200\t400\t100\tTrue\tFalse\t\t5670";
    private static final String SAVE = "C\t3\t2\t42.3\t保存\t50000\tButton\tsave\tButton\t250\t320\t160\t80\tTrue\tFalse\tInvoke,\t5671";
    private static final String EXPORT_DISABLED = "C\t4\t2\t42.4\t导出\t50000\tButton\texp\tButton\t250\t420\t160\t80\tFalse\tFalse\tInvoke,\t5672";
    private static final String CONFIRM_DISABLED = "C\t4\t2\t42.4\t确定\t50000\tButton\tok\tButton\t250\t420\t160\t80\tFalse\tFalse\tInvoke,\t5672";
    private static final String CONFIRM_ENABLED = "C\t4\t2\t42.4\t确定\t50000\tButton\tok\tButton\t250\t420\t160\t80\tTrue\tFalse\tInvoke,\t5672";
    private static final String READY = "C\t5\t2\t42.5\t就绪\t50033\tPane\tready\tEdit\t250\t500\t400\t100\tTrue\tFalse\t\t5673";
    private static final String BASE_TREE = ROOT + "\n" + PANE + "\n" + SAVE + "\n" + EXPORT_DISABLED + "\nS\t4\t0\nZ\n";
    private static final String READY_TREE = ROOT + "\n" + PANE + "\n" + SAVE + "\n" + EXPORT_DISABLED + "\n"
            + READY + "\nS\t5\t0\nZ\n";
    private static final String CONFIRM_DISABLED_TREE = ROOT + "\n" + PANE + "\n" + SAVE + "\n" + CONFIRM_DISABLED + "\nS\t4\t0\nZ\n";
    private static final String CONFIRM_ENABLED_TREE = ROOT + "\n" + PANE + "\n" + SAVE + "\n" + CONFIRM_ENABLED + "\nS\t4\t0\nZ\n";

    private static final class ScriptedBridge implements UiaClient {
        final List<String> trees = new ArrayList<String>();
        int runs;
        ScriptedBridge(String... trees) { this.trees.addAll(Arrays.asList(trees)); }
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            runs++;
            if (!"tree".equals(request.op)) return UiaBridge.parse("R\t" + request.op + ":done\nZ\n");
            String tree = trees.get(Math.min(runs - 1, trees.size() - 1));
            return UiaBridge.parse(tree);
        }
    }

    private final AtomicLong now = new AtomicLong(0);
    private final List<Long> sleeps = new ArrayList<Long>();
    private final ComputerUseSession session = new ComputerUseSession(now::get);
    private WindowTool tool;

    private WindowTool tool(UiaClient bridge) {
        session.setForegroundFingerprint(() -> "fg");
        session.setStepSettleSleeper(ms -> { sleeps.add(ms); now.addAndGet(ms); });
        tool = new WindowTool(session, bridge, (x, y) -> { });
        final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND, "业务系统 - 记账", 4242, 200, 100, 800, 600);
        tool.windows = title -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
        tool.byHandle = handle -> handle == HANDLE ? target : null;
        tool.foreground = () -> target;
        tool.visibleWindows = () -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>();
        tool.scale = () -> 1.0;
        tool.isWindow = hwnd -> true;
        tool.isHung = hwnd -> false;
        tool.isIconic = hwnd -> false;
        tool.modalDialogs = w -> new ArrayList<Win32Gui.WindowInfo>();
        tool.clock = now::get;
        tool.sleeper = ms -> { sleeps.add(ms); now.addAndGet(ms); };
        return tool;
    }

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    private static JsonObject withValue(JsonObject o, String value) {
        o.addProperty("value", value);
        return o;
    }

    @Test public void uiFindAncestorsPreservesPrunedAncestorPathAndQuerySupportsAlternatives() {
        ScriptedBridge bridge = new ScriptedBridge(BASE_TREE);
        tool(bridge);
        JsonObject find = args("ui_find");
        find.addProperty("value", "保存");
        find.addProperty("hwnd", "0x1234");
        find.addProperty("prune", true);
        find.addProperty("withAncestors", true);
        ToolResult result = tool.execute(find);
        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("@c3 Button 「保存」"));
        assertTrue("prune=true 被剪掉的父节点也要出现在祖先路径里：" + result.output,
                result.output.contains("祖先路径：@c1 Window 「业务系统」 > @c2 Pane 「」"));

        JsonObject plain = args("ui_find");
        plain.addProperty("value", "保存");
        plain.addProperty("hwnd", "0x1234");
        plain.addProperty("prune", true);
        ToolResult noAncestors = tool.execute(plain);
        assertTrue(noAncestors.output, noAncestors.ok);
        assertFalse("默认不附祖先路径，保持现有输出", noAncestors.output.contains("祖先路径："));

        JsonObject query = args("ui_find");
        query.addProperty("query", "保存|导出");
        query.addProperty("hwnd", "0x1234");
        ToolResult multi = tool.execute(query);
        assertTrue(multi.output, multi.ok);
        assertTrue(multi.output, multi.output.contains("命中 2 个"));
        assertTrue(multi.output, multi.output.contains("「保存」") && multi.output.contains("「导出」"));

        JsonObject schema = tool.schema();
        assertTrue(schema.getAsJsonObject("properties").has("withAncestors"));
        assertTrue(schema.getAsJsonObject("properties").has("query"));
        assertTrue(tool.isReadOnly(args("wait_text")));
        assertFalse(tool.isHighRisk(args("wait_text")));
    }

    @Test public void waitTextPollsWithFakeClockUntilTextAppears() {
        ScriptedBridge bridge = new ScriptedBridge(BASE_TREE, READY_TREE);
        tool(bridge);
        JsonObject wait = args("wait_text");
        wait.addProperty("title", "业务系统");
        wait.addProperty("value", "就绪");
        wait.addProperty("timeoutMs", 1000);
        wait.addProperty("pollMs", 250);
        ToolResult result = tool.execute(wait);
        assertTrue(result.output, result.ok);
        assertEquals(2, bridge.runs);
        assertEquals(Arrays.asList(250L), sleeps);
        assertTrue(result.output, result.output.contains("等待命中 wait_text"));
        assertTrue(result.output, result.output.contains("elapsedMs=250"));
        assertTrue(result.output, result.output.contains("@c5 Pane 「就绪」"));
        assertTrue("wait_text 命中只展示局部子树，必须标 partialView 让下一次 diff 回退完整树", tool.tree().partialView);
        assertTrue("命中后带回 observationId 与 ref", result.output.contains("observationId=obs-")
                && result.output.contains("inputTargetId=input-"));
    }

    @Test public void waitEnabledWaitsUntilMatchingControlBecomesEnabled() {
        ScriptedBridge bridge = new ScriptedBridge(CONFIRM_DISABLED_TREE, CONFIRM_ENABLED_TREE);
        tool(bridge);
        JsonObject wait = args("wait_enabled");
        wait.addProperty("hwnd", "0x1234");
        wait.addProperty("value", "确定");
        wait.addProperty("timeoutMs", 1000);
        wait.addProperty("pollMs", 100);
        ToolResult result = tool.execute(wait);
        assertTrue(result.output, result.ok);
        assertEquals(2, bridge.runs);
        assertEquals(Arrays.asList(100L), sleeps);
        assertTrue(result.output, result.output.contains("等待命中 wait_enabled"));
        assertTrue(result.output, result.output.contains("elapsedMs=100"));
        assertTrue(result.output, result.output.contains("@c4 Button 「确定」"));
        assertTrue("wait_enabled 命中同样不能冒充完整已见基线", tool.tree().partialView);
    }

    @Test public void waitTimeoutsReportLastObservationAndInterruptCancelsPromptly() {
        ScriptedBridge bridge = new ScriptedBridge(BASE_TREE);
        tool(bridge);
        JsonObject wait = args("wait_text");
        wait.addProperty("hwnd", "0x1234");
        wait.addProperty("value", "永不出现");
        wait.addProperty("timeoutMs", 500);
        wait.addProperty("pollMs", 250);
        ToolResult timedOut = tool.execute(wait);
        assertFalse(timedOut.ok);
        assertTrue(timedOut.output, timedOut.output.contains("等待超时"));
        assertTrue(timedOut.output, timedOut.output.contains("elapsedMs=500"));
        assertTrue(timedOut.output, timedOut.output.contains("UIA 控件 4 个"));
        assertEquals(Arrays.asList(250L, 250L), sleeps);
        assertEquals(3, bridge.runs);

        waitsDisabledTimeout(bridge);
        Thread.currentThread().interrupt();
        try {
            ToolResult cancelled = tool.execute(wait);
            assertFalse(cancelled.ok);
            assertTrue(cancelled.output, cancelled.output.contains("等待已取消"));
        } finally {
            assertTrue(Thread.interrupted());
        }
        JsonObject missing = args("wait_text");
        missing.addProperty("hwnd", "0x1234");
        ToolResult noValue = tool.execute(missing);
        assertFalse(noValue.ok);
        assertTrue(noValue.noSideEffect);
        assertTrue(noValue.output, noValue.output.contains("需要 value"));

        tool.isHung = hwnd -> true;
        JsonObject hungWait = args("wait_text");
        hungWait.addProperty("hwnd", "0x1234");
        hungWait.addProperty("value", "x");
        ToolResult hung = tool.execute(hungWait);
        assertFalse(hung.ok);
        assertTrue(hung.noSideEffect);
        assertTrue(hung.output, hung.output.contains("假死"));
    }

    private void waitsDisabledTimeout(ScriptedBridge bridge) {
        sleeps.clear();
        now.set(0);
        bridge.runs = 0;
        bridge.trees.clear();
        bridge.trees.add(CONFIRM_DISABLED_TREE);
        JsonObject wait = args("wait_enabled");
        wait.addProperty("hwnd", "0x1234");
        wait.addProperty("value", "确定");
        wait.addProperty("timeoutMs", 250);
        wait.addProperty("pollMs", 250);
        ToolResult disabled = tool.execute(wait);
        assertFalse(disabled.ok);
        assertTrue(disabled.output, disabled.output.contains("等待超时"));
        assertTrue(disabled.output, disabled.output.contains("但均被禁用"));
    }

    @Test public void waitWindowPollsVisibleWindowsAndTimesOutWithLastObservation() {
        final AtomicBoolean available = new AtomicBoolean(false);
        final List<Long> windowSleeps = new ArrayList<Long>();
        final AtomicLong windowClock = new AtomicLong(0);
        ScriptedBridge bridge = new ScriptedBridge(BASE_TREE);
        tool(bridge);
        tool.windows = needle -> {
            List<Win32Gui.WindowInfo> out = new ArrayList<Win32Gui.WindowInfo>();
            if (available.get() && needle.contains("登录对话框"))
                out.add(new Win32Gui.WindowInfo(new Pointer(0x5555L), "登录对话框", 77, 10, 20, 300, 200));
            return out;
        };
        tool.visibleWindows = () -> new ArrayList<Win32Gui.WindowInfo>(
                Arrays.asList(new Win32Gui.WindowInfo(HWND, "业务系统 - 记账", 4242, 200, 100, 800, 600)));
        tool.clock = windowClock::get;
        tool.sleeper = ms -> { windowSleeps.add(ms); windowClock.addAndGet(ms); available.set(true); };
        JsonObject wait = args("wait_window");
        wait.addProperty("value", "登录对话框");
        wait.addProperty("timeoutMs", 1000);
        wait.addProperty("pollMs", 250);
        ToolResult hit = tool.execute(wait);
        assertTrue(hit.output, hit.ok);
        assertEquals(Arrays.asList(250L), windowSleeps);
        assertTrue(hit.output, hit.output.contains("等待命中 wait_window"));
        assertTrue(hit.output, hit.output.contains("elapsedMs=250"));
        assertTrue(hit.output, hit.output.contains("登录对话框"));
        assertTrue(hit.output, hit.output.contains("hwnd=0x5555"));
        assertTrue(hit.output, hit.output.contains("pid=77"));

        // 超时分支：每 250ms 轮询，最后一次观察带可见窗口摘要
        AtomicLong timeoutClock = new AtomicLong(0);
        List<Long> timeoutSleeps = new ArrayList<Long>();
        tool.windows = needle -> new ArrayList<Win32Gui.WindowInfo>();
        tool.clock = timeoutClock::get;
        tool.sleeper = ms -> { timeoutSleeps.add(ms); timeoutClock.addAndGet(ms); };
        JsonObject timeout = args("wait_window");
        timeout.addProperty("value", "不会出现的窗口");
        timeout.addProperty("timeoutMs", 500);
        timeout.addProperty("pollMs", 250);
        ToolResult missed = tool.execute(timeout);
        assertFalse(missed.ok);
        assertTrue(missed.output, missed.output.contains("等待超时"));
        assertTrue(missed.output, missed.output.contains("elapsedMs=500"));
        assertTrue(missed.output, missed.output.contains("可见窗口 1 个"));
        assertTrue(missed.output, missed.output.contains("业务系统 - 记账"));
        assertEquals(Arrays.asList(250L, 250L), timeoutSleeps);
    }

    @Test public void waitActionsAreAllowedWhilePausedAndKeepTheirObservation() throws Exception {
        ScriptedBridge bridge = new ScriptedBridge(READY_TREE);
        tool(bridge);
        session.markUncertain("Mouse.click");
        ComputerUseAuditor auditor = new ComputerUseAuditor(tool, new ComputerUseConfig(), session);
        JsonObject wait = args("wait_text");
        wait.addProperty("hwnd", "0x1234");
        wait.addProperty("value", "就绪");
        ToolResult result = auditor.execute(wait);
        assertTrue("只读等待在不确定/暂停下仍可用：" + result.output, result.ok);
        assertTrue(result.output, result.output.contains("等待命中"));
        assertTrue(result.output, result.output.contains("@c5 Pane 「就绪」"));
        assertFalse("等待命中后的观察不能立刻被审计包装作废", session.latestObservationId().isEmpty());
        assertTrue(tool.isReadOnly(wait));
        assertFalse(tool.isHighRisk(wait));
    }
}
