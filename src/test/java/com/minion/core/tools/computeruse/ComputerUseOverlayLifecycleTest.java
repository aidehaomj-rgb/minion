package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.ComputerUsePlugin;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.sun.jna.Pointer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.Closeable;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * P2-2 生命周期与接入口：6 重幂等销毁（pause/markUncertain/stopExecution、endTurn、插件关闭、应用关闭、进程兜底）、
 * 共享单实例、borderOverlayEnabled=false 恒 NOOP、前后台颜色模式、ScreenTool 全入口截屏短暂隐藏。
 */
public class ComputerUseOverlayLifecycleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class RecordingOverlay implements DesktopOverlay {
        int showCalls, hideCalls, suspendCalls, closeCalls;
        long lastHwnd;
        Rectangle lastBounds;
        boolean lastBackground, visible, suspended;

        @Override public void show(long hwnd, Rectangle bounds, boolean background) {
            showCalls++;
            lastHwnd = hwnd;
            lastBounds = bounds;
            lastBackground = background;
            visible = true;
        }
        @Override public void hide() { hideCalls++; visible = false; }
        @Override public boolean visible() { return visible; }
        @Override public boolean background() { return lastBackground; }
        @Override public boolean captureExcluded() { return true; }
        @Override public Closeable suspendForCapture() {
            suspendCalls++;
            suspended = true;
            return new Closeable() {
                @Override public void close() { closeCalls++; suspended = false; }
            };
        }
    }

    private static final class FakeTool implements Tool {
        final String name;
        final boolean readOnly;
        int calls;
        FakeTool(String name, boolean readOnly) { this.name = name; this.readOnly = readOnly; }
        @Override public String name() { return name; }
        @Override public String description() { return name; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return readOnly; }
        @Override public ToolResult execute(JsonObject args) { calls++; return ToolResult.success("ok"); }
    }

    private static Tool find(List<Tool> tools, String name) {
        for (Tool tool : tools) if (name.equals(tool.name())) return tool;
        fail("工具列表里没有 " + name);
        return null;
    }

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    @Test public void pauseUncertainStopAndEmergencyStopAllHideTheOverlay() {
        ComputerUseSession session = new ComputerUseSession();
        RecordingOverlay overlay = new RecordingOverlay();
        session.setOverlay(overlay);

        overlay.visible = true;
        session.pause("用户接管");
        assertEquals("pause 必须隐藏边框", 1, overlay.hideCalls);
        assertFalse(overlay.visible);

        overlay.visible = true;
        session.markUncertain("Mouse.click");
        assertEquals("markUncertain 必须隐藏边框", 2, overlay.hideCalls);
        assertFalse(overlay.visible);

        overlay.visible = true;
        session.stopExecution();
        assertEquals("stopExecution 必须隐藏边框", 3, overlay.hideCalls);
        assertFalse(overlay.visible);

        overlay.visible = true;
        new ComputerControl(session, null).emergencyStop();
        assertEquals("物理 Esc 急停必须隐藏边框", 4, overlay.hideCalls);
    }

    @Test public void endTurnHidesTheOverlayAndIsIdempotent() {
        ComputerUseSession session = new ComputerUseSession();
        RecordingOverlay overlay = new RecordingOverlay();
        session.setOverlay(overlay);
        ComputerControl control = new ComputerControl(session, null);
        overlay.visible = true;
        control.endTurn();
        control.endTurn();
        assertEquals(2, overlay.hideCalls);
        assertFalse(overlay.visible);
    }

    @Test public void writeActionsShowForegroundAmberOrBackgroundCyanWhileReadOnlyDoesNotShow() throws Exception {
        ComputerUseSession session = new ComputerUseSession();
        RecordingOverlay overlay = new RecordingOverlay();
        session.setOverlay(overlay);
        session.setOverlayForeground(() -> new Win32Gui.WindowInfo(new Pointer(0x2222L), "前台窗口", 7, 10, 20, 300, 200));

        FakeTool mouse = new FakeTool("Mouse", false);
        ToolResult clicked = new ComputerUseAuditor(mouse, new ComputerUseConfig(), session).execute(args("click"));
        assertTrue(clicked.output, clicked.ok);
        assertEquals(1, overlay.showCalls);
        assertEquals(0x2222L, overlay.lastHwnd);
        assertEquals(new Rectangle(10, 20, 300, 200), overlay.lastBounds);
        assertFalse("前台物理操控显示琥珀橙", overlay.lastBackground);

        String obs = session.observeWindow(new Rectangle(0, 0, 10, 10), 1.0, 0x3333L, 8, "后台目标").id;
        session.setOverlayBounds(hwnd -> hwnd == 0x3333L ? new Rectangle(50, 60, 400, 300) : null);
        FakeTool window = new FakeTool("Window", false);
        JsonObject background = args("ui_set_value");
        background.addProperty("ref", "@c2");
        background.addProperty("observationId", obs);
        background.addProperty("background", true);
        background.addProperty("value", "x");
        ToolResult set = new ComputerUseAuditor(window, new ComputerUseConfig(), session).execute(background);
        assertTrue(set.output, set.ok);
        assertEquals(2, overlay.showCalls);
        assertEquals(0x3333L, overlay.lastHwnd);
        assertEquals(new Rectangle(50, 60, 400, 300), overlay.lastBounds);
        assertTrue("后台静默操控显示青蓝", overlay.lastBackground);

        FakeTool screen = new FakeTool("Screen", true);
        ToolResult shot = new ComputerUseAuditor(screen, new ComputerUseConfig(), session).execute(args("screenshot"));
        assertTrue(shot.output, shot.ok);
        assertEquals("只读动作不显示边框", 2, overlay.showCalls);
    }

    @Test public void screenToolWrapsEveryCaptureEntryPointWithSuspendForCapture() {
        ComputerUseSession session = new ComputerUseSession();
        RecordingOverlay overlay = new RecordingOverlay();
        session.setOverlay(overlay);
        ScreenTool screen = new ScreenTool(new ComputerUseConfig(), "tesseract", "chi_sim+eng", null, session);
        final boolean[] capturedWhileSuspended = {true};
        screen.screenCapturer = new ScreenTool.ScreenCapturer() {
            @Override public BufferedImage capture(Rectangle region) {
                if (!overlay.suspended) capturedWhileSuspended[0] = false;
                return new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
            }
        };
        screen.byHandle = handle -> handle == 0x4444L
                ? new Win32Gui.WindowInfo(new Pointer(handle), "窗口", 1, 0, 0, 4, 4) : null;
        screen.windowCapturer = new ScreenTool.WindowCapturer() {
            @Override public BufferedImage capture(Pointer hwnd) { return null; }
        };

        ToolResult full = screen.execute(args("screenshot"));
        assertTrue(full.output, full.ok);
        assertEquals(1, overlay.suspendCalls);
        assertEquals(1, overlay.closeCalls);

        JsonObject regionsArgs = args("screenshot");
        JsonArray regions = new JsonArray();
        for (int i = 0; i < 2; i++) {
            JsonObject region = new JsonObject();
            region.addProperty("x", 0); region.addProperty("y", 0);
            region.addProperty("w", 4); region.addProperty("h", 4);
            regions.add(region);
        }
        regionsArgs.add("regions", regions);
        ToolResult multi = screen.execute(regionsArgs);
        assertTrue(multi.output, multi.ok);
        assertEquals(3, overlay.suspendCalls);
        assertEquals(3, overlay.closeCalls);

        screen.rememberBaseline(new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB));
        ToolResult diff = screen.execute(args("diff"));
        assertTrue(diff.output, diff.ok);
        assertEquals(4, overlay.suspendCalls);
        assertEquals(4, overlay.closeCalls);

        JsonObject byHwnd = args("screenshot");
        byHwnd.addProperty("hwnd", "0x4444");
        ToolResult fallback = screen.execute(byHwnd);
        assertTrue(fallback.output, fallback.ok);
        assertEquals("窗口 PrintWindow 黑帧 / 失败回退屏幕截图同样包裹", 5, overlay.suspendCalls);
        assertEquals(5, overlay.closeCalls);
        assertTrue("每次真实截屏都发生在 suspendForCapture 返回的包围内", capturedWhileSuspended[0]);
        assertFalse("截屏完成后已恢复", overlay.suspended);
    }

    @Test public void pluginSharesOneOverlayAndHonorsBorderOverlayEnabledFalse() {
        assertEquals("borderOverlayEnabled 出厂默认 true", true, new ComputerUseConfig().borderOverlayEnabled);
        final RecordingOverlay recording = new RecordingOverlay();
        final AtomicInteger factoryCalls = new AtomicInteger();
        ComputerUseConfig enabled = new ComputerUseConfig();
        enabled.enabled = true;
        ComputerUsePlugin plugin = new ComputerUsePlugin(enabled, () -> { },
                () -> { factoryCalls.incrementAndGet(); return recording; });
        List<Tool> first = plugin.createTools(new ToolContext(null, null, null, null));
        List<Tool> second = plugin.createTools(new ToolContext(null, null, null, null));
        ComputerControl control1 = (ComputerControl) find(first, "ComputerControl");
        ComputerControl control2 = (ComputerControl) find(second, "ComputerControl");
        assertSame("多会话共享同一个门控代理", plugin.overlay(), control1.overlay());
        assertSame("多会话共享同一个门控代理", plugin.overlay(), control2.overlay());
        assertEquals("未 show 前不创建底层真实边框", 0, factoryCalls.get());

        plugin.overlay().show(1L, new Rectangle(0, 0, 10, 10), false);
        assertEquals("开启时首次 show 懒创建底层实例", 1, factoryCalls.get());
        assertEquals(1, recording.showCalls);
        assertTrue(recording.visible);
        assertTrue(plugin.overlay().visible());

        // 运行时关闭 borderOverlayEnabled：立即隐藏，之后 show 直接 no-op 不复活
        enabled.borderOverlayEnabled = false;
        plugin.onConfigChanged();
        assertTrue("关闭开关隐藏边框", recording.hideCalls >= 1);
        assertFalse(recording.visible);
        plugin.overlay().show(1L, new Rectangle(0, 0, 10, 10), false);
        assertEquals("关闭时 show 不得复活底层边框", 1, recording.showCalls);
        assertFalse(recording.visible);
        assertEquals("关闭状态不会重复创建底层实例", 1, factoryCalls.get());

        // 运行时重新开启：下一次 show 复懒创建机制（仍同一个底层实例）
        enabled.borderOverlayEnabled = true;
        plugin.onConfigChanged();
        plugin.overlay().show(1L, new Rectangle(0, 0, 10, 10), true);
        assertEquals(2, recording.showCalls);
        assertTrue(recording.visible);
        assertTrue(recording.lastBackground);
        assertEquals(1, factoryCalls.get());

        // 插件 enabled=false 同样门控 show no-op；重新启用后恢复
        plugin.setEnabled(false);
        assertTrue("插件关闭隐藏边框", recording.hideCalls >= 2);
        assertFalse(recording.visible);
        plugin.overlay().show(1L, new Rectangle(0, 0, 10, 10), false);
        assertEquals("enabled=false 时 show no-op", 2, recording.showCalls);
        plugin.setEnabled(true);
        plugin.onConfigChanged();
        plugin.overlay().show(1L, new Rectangle(0, 0, 10, 10), false);
        assertEquals(3, recording.showCalls);
        assertTrue(recording.visible);
        plugin.shutdown();
        assertTrue("插件关闭 / 应用关闭路径隐藏边框", recording.hideCalls >= 3);
        assertFalse(recording.visible);

        final RecordingOverlay ignored = new RecordingOverlay();
        final AtomicInteger disabledFactoryCalls = new AtomicInteger();
        ComputerUseConfig disabled = new ComputerUseConfig();
        disabled.enabled = true;
        disabled.borderOverlayEnabled = false;
        ComputerUsePlugin off = new ComputerUsePlugin(disabled, () -> { },
                () -> { disabledFactoryCalls.incrementAndGet(); return ignored; });
        List<Tool> offTools = off.createTools(new ToolContext(null, null, null, null));
        assertSame("会话与插件拿到同一个门控代理",
                off.overlay(), ((ComputerControl) find(offTools, "ComputerControl")).overlay());
        off.overlay().show(1L, new Rectangle(0, 0, 10, 10), false);
        assertFalse(ignored.visible);
        assertEquals("关闭时不创建真实边框", 0, disabledFactoryCalls.get());
        disabled.borderOverlayEnabled = true;
        off.onConfigChanged();
        off.overlay().show(1L, new Rectangle(0, 0, 10, 10), false);
        assertEquals("运行时打开开关后懒创建", 1, disabledFactoryCalls.get());
        assertTrue(ignored.visible);
    }

    @Test public void toolPluginManagerShutdownHidesTheSharedOverlay() throws Exception {
        Path dir = tmp.newFolder("plugins-shutdown").toPath();
        ToolPluginManager manager = new ToolPluginManager(ToolStore.load(dir));
        RecordingOverlay overlay = new RecordingOverlay();
        java.lang.reflect.Field shared = ComputerUsePlugin.class.getDeclaredField("sharedOverlay");
        shared.setAccessible(true);
        shared.set(manager.computerUsePlugin(), overlay);
        overlay.show(1L, new Rectangle(0, 0, 10, 10), false);
        manager.shutdown();
        assertEquals("应用关闭统一走 ToolPluginManager.shutdown", 1, overlay.hideCalls);
        assertFalse(overlay.visible);
    }
}
