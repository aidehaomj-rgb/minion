package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** M3 单步写操作轻量静置：写后 100ms 截止，遇下一次观察自动补足剩余时间（假时钟 + 注入 sleeper，不靠 sleep 竞态）。 */
public class ComputerUseStepSettleTest {
    private static final long HANDLE = 0x1234L;
    private static final Pointer HWND = new Pointer(HANDLE);
    private static final String TREE = "C\t1\t0\t42.1\t业务系统\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE + "\n"
            + "C\t2\t1\t42.2\t备注\t50004\tEdit\tnote\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678\n"
            + "S\t2\t0\nZ\n";

    private static final class FakeBridge implements UiaClient {
        int runs;
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            runs++;
            if ("tree".equals(request.op)) return UiaBridge.parse(TREE);
            return UiaBridge.parse("R\t" + request.op + ":done\nZ\n");
        }
    }

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    private static WindowTool tool(ComputerUseSession session, FakeBridge bridge) {
        WindowTool tool = new WindowTool(session, bridge, (x, y) -> { });
        final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND, "业务系统 - 记账", 4242, 200, 100, 800, 600);
        tool.windows = title -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
        tool.byHandle = handle -> handle == HANDLE ? target : null;
        tool.foreground = () -> target;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>();
        tool.scale = () -> 1.0;
        tool.isWindow = hwnd -> true;
        tool.isHung = hwnd -> false;
        tool.isIconic = hwnd -> false;
        tool.belongsToRoot = (child, root) -> true;
        tool.windowClass = hwnd -> "Edit";
        tool.windowStyle = hwnd -> 0;
        tool.modalDialogs = w -> new ArrayList<Win32Gui.WindowInfo>();
        tool.text = new WindowTool.ControlText() {
            String stored = "";
            @Override public boolean set(Pointer hwnd, String value) { stored = value; return true; }
            @Override public String get(Pointer hwnd) { return stored; }
        };
        return tool;
    }

    private static void tree(WindowTool tool) {
        JsonObject tree = args("ui_tree");
        tree.addProperty("hwnd", "0x1234");
        ToolResult listed = tool.execute(tree);
        assertTrue(listed.output, listed.ok);
    }

    @Test public void windowWriteThenNextObservationWaitsOnlyTheRemainingTime() {
        final AtomicLong now = new AtomicLong(1000);
        final List<Long> sleeps = new ArrayList<Long>();
        ComputerUseSession session = new ComputerUseSession(now::get);
        session.setForegroundFingerprint(() -> "fg");
        session.setStepSettleSleeper(ms -> { sleeps.add(ms); now.addAndGet(ms); });
        FakeBridge bridge = new FakeBridge();
        WindowTool tool = tool(session, bridge);
        tree(tool);
        JsonObject set = args("ui_set_value");
        set.addProperty("ref", "@c2");
        set.addProperty("observationId", tool.tree().observationId);
        set.addProperty("value", "abc");
        ToolResult updated = tool.execute(set);
        assertTrue(updated.output, updated.ok);
        assertTrue("写动作本身不阻塞等待 100ms", sleeps.isEmpty());

        now.set(1040);   // 下一次观察在 40ms 后到来：补足剩余 60ms
        tree(tool);
        assertEquals(Arrays.asList(60L), sleeps);
        assertEquals(1100, now.get());

        tree(tool);   // 已过截止时刻：不再等待
        assertEquals(Arrays.asList(60L), sleeps);
        assertEquals(3, bridge.runs);   // 三次 ui_tree 各读一次树，setValue 走编辑框 WM_SETTEXT 不调桥
    }

    @Test public void screenCaptureAlsoAwaitsPendingWriteSettle() {
        final AtomicLong now = new AtomicLong(2000);
        final List<Long> sleeps = new ArrayList<Long>();
        ComputerUseSession session = new ComputerUseSession(now::get);
        session.setForegroundFingerprint(() -> "fg");
        session.setStepSettleSleeper(ms -> { sleeps.add(ms); now.addAndGet(ms); });
        session.markWriteAction();
        now.set(2030);
        ScreenTool screen = new ScreenTool(new ComputerUseConfig(), "tesseract", "chi_sim+eng", null, session);
        screen.screenCapturer = new ScreenTool.ScreenCapturer() {
            @Override public BufferedImage capture(Rectangle region) { return new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB); }
        };
        ToolResult shot = screen.execute(args("screenshot"));
        assertTrue(shot.output, shot.ok);
        assertEquals(Arrays.asList(70L), sleeps);
        assertEquals(2100, now.get());
    }

    @Test public void interruptedSettleReturnsPromptlyAndPreservesInterruptFlag() {
        ComputerUseSession session = new ComputerUseSession(() -> 0L);
        session.setStepSettleSleeper(ms -> { throw new InterruptedException("stop"); });
        session.markWriteAction();
        session.ensureSettled();
        assertTrue("中断标志保留", Thread.interrupted());
        session.ensureSettled();   // 没有挂起时直接返回
    }
}
