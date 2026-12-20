package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** Regression coverage for failures that the previous non-null desktop assertions did not catch. */
public class ComputerUseSafetyRegressionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeTool implements Tool {
        private final String name;
        FakeTool(String name) { this.name = name; }
        @Override public String name() { return name; }
        @Override public String description() { return "fake"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
    }

    @Test public void rectDeclaresTheNativeFieldOrderAndActuallyWrites() throws Exception {
        java.lang.reflect.Method method = Win32Gui.RECT.class.getDeclaredMethod("getFieldOrder");
        method.setAccessible(true);
        assertEquals(Arrays.asList("left", "top", "right", "bottom"),
                method.invoke(new Win32Gui.RECT()));
        Win32Gui.RECT rect = new Win32Gui.RECT();
        rect.left = 11; rect.top = 22; rect.right = 303; rect.bottom = 404;
        rect.write();
        assertEquals(11, rect.getPointer().getInt(0));
        assertEquals(22, rect.getPointer().getInt(4));
        assertEquals(303, rect.getPointer().getInt(8));
        assertEquals(404, rect.getPointer().getInt(12));
    }

    @Test public void regionalAndNegativeOriginCoordinatesIncludeTheOrigin() {
        JsonObject args = new JsonObject();
        args.addProperty("x", 100); args.addProperty("y", 50);
        Rectangle region = new Rectangle(-1920, 100, 800, 600);
        int[] point = MouseTool.toScreen(args, "x", "y", 1.5, region);
        assertEquals(-1770, point[0]);
        assertEquals(175, point[1]);
        args.addProperty("x", -100);
        assertEquals("the point is clamped inside the observed region",
                region.x, MouseTool.toScreen(args, "x", "y", 1.5, region)[0]);
    }

    @Test public void observationsAreSingleUseAndSupersededByANewScreenshot() {
        ComputerUseSession session = new ComputerUseSession();
        ComputerUseSession.Observation first = session.observe(new Rectangle(10, 20, 300, 200), 2.0);
        assertSame(first, session.observation(first.id));
        ComputerUseSession.Observation second = session.observe(new Rectangle(0, 0, 500, 400), 1.0);
        assertNull("a newer screenshot invalidates the old id", session.observation(first.id));
        assertSame(second, session.observation(second.id));
        session.consume(second);
        assertNull("a successful action consumes its observation", session.observation(second.id));
        assertNotNull(session.validate(second));
    }

    @Test public void clickWithoutAnObservationIsRejectedBeforeCreatingRobot() {
        JsonObject click = new JsonObject();
        click.addProperty("action", "click"); click.addProperty("x", 1); click.addProperty("y", 1);
        ToolResult result = new MouseTool(new ComputerUseConfig()).execute(click);
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("observationId"));
    }

    @Test public void ambiguousWindowTitlesAreAllReturnedForRejection() {
        List<Win32Gui.WindowInfo> windows = new ArrayList<Win32Gui.WindowInfo>();
        windows.add(new Win32Gui.WindowInfo(null, "业务系统 - 张三", 1, 0, 0, 100, 100));
        windows.add(new Win32Gui.WindowInfo(null, "业务系统 - 李四", 2, 0, 0, 100, 100));
        assertEquals(2, Win32Gui.matchingWindows(windows, "业务系统").size());
        assertEquals(1, Win32Gui.matchingWindows(windows, "李四").size());
        assertTrue(Win32Gui.matchingWindows(windows, "不存在").isEmpty());
    }

    @Test public void actionLimitsAreIsolatedBetweenSessions() throws Exception {
        ComputerUseConfig config = new ComputerUseConfig();
        config.maxActionsPerSession = 1;
        ComputerUseSession first = new ComputerUseSession(), second = new ComputerUseSession();
        ComputerUseAuditor a = new ComputerUseAuditor(new FakeTool("Keyboard"), config, first);
        ComputerUseAuditor b = new ComputerUseAuditor(new FakeTool("Keyboard"), config, second);
        assertTrue(a.execute(args("type")) .ok);
        assertTrue("another session starts with its own budget", b.execute(args("type")).ok);
        assertFalse(a.execute(args("type")).ok);
        assertFalse(b.execute(args("type")).ok);
    }

    @Test public void nonScreenActionsInvalidateTheObservationEvenOnFailure() throws Exception {
        ComputerUseSession session = new ComputerUseSession();
        ComputerUseSession.Observation observation = session.observe(new Rectangle(0, 0, 10, 10), 1.0);
        new ComputerUseAuditor(new FakeTool("Keyboard"), new ComputerUseConfig(), session)
                .execute(args("type"));
        assertNull(session.observation(observation.id));
    }

    @Test public void auditNeverContainsTypedOrClipboardText() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        String secret = "口令-绝密-123456";
        JsonObject args = args("type");
        args.addProperty("text", secret); args.addProperty("x", 7);
        new ComputerUseAuditor(new FakeTool("Keyboard"), new ComputerUseConfig()).execute(args);
        StringBuilder logs = new StringBuilder();
        for (String line : DiagnosticLog.tail(50)) logs.append(line).append('\n');
        assertFalse(logs.toString(), logs.toString().contains(secret));
        assertTrue(logs.toString(), logs.toString().contains("redacted"));
        assertTrue(logs.toString(), logs.toString().contains("\"x\":7"));
    }

    @Test public void windowObservationsBindTheirTargetAndValidateWithoutTheForegroundFingerprint() {
        ComputerUseSession session = new ComputerUseSession();
        ComputerUseSession.Observation bound = session.observeWindow(new Rectangle(0, 0, 100, 100), 1.0, 0x1234L, 55, "后台窗口");
        assertEquals(0x1234L, bound.targetHandle);
        assertEquals(55, bound.targetPid);
        assertEquals("后台窗口", bound.targetTitle);
        assertNull("绑定目标窗口的观察可以直接用于后台静默校验", session.validateBackground(bound, 0x1234L));
        assertTrue("句柄不一致必须拒绝", session.validateBackground(bound, 0x9999L).contains("不一致"));
        assertNotNull("没有目标窗口句柄的截图观察不能用于后台静默", session.validateBackground(
                session.observe(new Rectangle(0, 0, 10, 10), 1.0), 0x1234L));
        ComputerUseSession.Observation second = session.observeWindow(new Rectangle(0, 0, 10, 10), 1.0, 0x2222L, 1, "另一个");
        session.consume(second);
        assertNotNull("已消费的观察必须拒绝", session.validateBackground(second, 0x2222L));
    }

    @Test public void internalOverlaysAreFilteredOutOfWindowLookups() {
        com.sun.jna.Pointer handle = new com.sun.jna.Pointer(0x7a7a);
        Win32Gui.WindowInfo fake = new Win32Gui.WindowInfo(handle, "Minion 操控边框", 7, 0, 0, 10, 10);
        Win32Gui.registerInternalOverlay(handle);
        try {
            assertTrue(Win32Gui.isInternalOverlay(handle));
            java.util.List<Win32Gui.WindowInfo> raw = new java.util.ArrayList<Win32Gui.WindowInfo>();
            raw.add(fake);
            assertTrue("可见窗口清单过滤内部浮窗", Win32Gui.filterInternalOverlays(raw).isEmpty());
            assertNull("topLevelWindow 过滤内部浮窗", Win32Gui.topLevelWindow(handle, ignored -> fake));
            assertNull("foregroundWindow 过滤内部浮窗",
                    Win32Gui.foregroundWindow(handle, ignored -> fake));
        } finally {
            Win32Gui.unregisterInternalOverlay(handle);
        }
        assertFalse(Win32Gui.isInternalOverlay(handle));
        assertEquals(1, Win32Gui.filterInternalOverlays(java.util.Collections.singletonList(fake)).size());
        assertSame(fake, Win32Gui.topLevelWindow(handle, ignored -> fake));
        assertSame(fake, Win32Gui.foregroundWindow(handle, ignored -> fake));
    }

    private static JsonObject args(String action) {
        JsonObject args = new JsonObject(); args.addProperty("action", action); return args;
    }
}
