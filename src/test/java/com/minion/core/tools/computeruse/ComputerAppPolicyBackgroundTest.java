package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.Rectangle;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * P2-1 安全边界：后台静默控件写动作按【目标窗口进程】核对应用策略（不能只看前台）；
 * 审计行追加 background=true | targetHwnd=0x...；waiting_user / uncertain / 物理 Esc 急停 100% 阻断。
 */
public class ComputerAppPolicyBackgroundTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final long TARGET = 0x5555L;

    private static final class FakeWindow implements Tool {
        int calls;
        @Override public String name() { return "Window"; }
        @Override public String description() { return "fake window"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isHighRisk(JsonObject args) { return true; }
        @Override public ToolResult execute(JsonObject args) { calls++; return ToolResult.success("executed"); }
    }

    private static JsonObject backgroundSet(String observationId) {
        JsonObject args = new JsonObject();
        args.addProperty("action", "ui_set_value");
        args.addProperty("ref", "@c2");
        args.addProperty("observationId", observationId);
        args.addProperty("value", "绝密正文123");
        args.addProperty("background", true);
        return args;
    }

    private static String observed(ComputerUseSession session, long handle) {
        return session.observeWindow(new Rectangle(0, 0, 10, 10), 1.0, handle, 4242, "后台目标").id;
    }

    @Test public void backgroundWriteChecksTheTargetWindowProcessNotTheForeground() throws Exception {
        String good = tmp.newFile("good.exe").getAbsolutePath();
        String bad = tmp.newFile("bad.exe").getAbsolutePath();
        ComputerUseSession session = new ComputerUseSession();
        String obs = observed(session, TARGET);
        // 前台是黑名单进程、目标窗口是白名单进程：后台静默只按目标窗口核对，应当放行
        ComputerAppPolicy policy = new ComputerAppPolicy(Arrays.asList(good), Arrays.asList(bad),
                () -> bad, hwnd -> hwnd == TARGET ? good : "");
        FakeWindow delegate = new FakeWindow();
        ComputerUseAuditor auditor = new ComputerUseAuditor(delegate, new ComputerUseConfig(), session, policy);
        ToolResult result = auditor.execute(backgroundSet(obs));
        assertTrue("目标窗口在白名单里，后台静默应放行：" + result.output, result.ok);
        assertEquals(1, delegate.calls);

        // 反过来：前台白名单、目标窗口黑名单 / 身份读不到：必须拒绝且不触达底层工具
        ComputerUseSession blockedSession = new ComputerUseSession();
        String blockedObs = observed(blockedSession, TARGET);
        ComputerAppPolicy targetBad = new ComputerAppPolicy(Arrays.asList(good), Arrays.asList(bad),
                () -> good, hwnd -> bad);
        FakeWindow deniedDelegate = new FakeWindow();
        ComputerUseAuditor denied = new ComputerUseAuditor(deniedDelegate, new ComputerUseConfig(), blockedSession, targetBad);
        ToolResult deniedResult = denied.execute(backgroundSet(blockedObs));
        assertFalse(deniedResult.ok);
        assertTrue(deniedResult.noSideEffect);
        assertTrue(deniedResult.output, deniedResult.output.contains("deniedApps"));
        assertEquals("拒绝时不得执行底层工具", 0, deniedDelegate.calls);

        ComputerUseSession unknownSession = new ComputerUseSession();
        String unknownObs = observed(unknownSession, TARGET);
        ComputerAppPolicy unknownPath = new ComputerAppPolicy(Arrays.asList(good), Collections.<String>emptyList(),
                () -> good, hwnd -> "");
        FakeWindow unknownDelegate = new FakeWindow();
        ToolResult unknown = new ComputerUseAuditor(unknownDelegate, new ComputerUseConfig(), unknownSession, unknownPath)
                .execute(backgroundSet(unknownObs));
        assertFalse(unknown.ok);
        assertTrue(unknown.noSideEffect);
        assertTrue(unknown.output, unknown.output.contains("无法核验"));
        assertEquals(0, unknownDelegate.calls);
    }

    @Test public void backgroundPauseUncertainAndEmergencyStopBlockWithoutTouchingTheDelegate() throws Exception {
        String good = tmp.newFile("allowed.exe").getAbsolutePath();
        ComputerUseConfig config = new ComputerUseConfig();
        ComputerAppPolicy unrestricted = new ComputerAppPolicy(Collections.<String>emptyList(),
                Collections.<String>emptyList(), () -> good, hwnd -> good);

        ComputerUseSession pausedSession = new ComputerUseSession();
        String pausedObs = observed(pausedSession, TARGET);
        pausedSession.pause("用户接管");
        FakeWindow pausedDelegate = new FakeWindow();
        ToolResult paused = new ComputerUseAuditor(pausedDelegate, config, pausedSession, unrestricted)
                .execute(backgroundSet(pausedObs));
        assertFalse(paused.ok);
        assertTrue(paused.noSideEffect);
        assertTrue(paused.output, paused.output.contains("waiting_user"));
        assertEquals(0, pausedDelegate.calls);

        ComputerUseSession uncertainSession = new ComputerUseSession();
        String uncertainObs = observed(uncertainSession, TARGET);
        uncertainSession.markUncertain("Mouse.click");
        FakeWindow uncertainDelegate = new FakeWindow();
        ToolResult uncertain = new ComputerUseAuditor(uncertainDelegate, config, uncertainSession, unrestricted)
                .execute(backgroundSet(uncertainObs));
        assertFalse(uncertain.ok);
        assertTrue(uncertain.noSideEffect);
        assertTrue(uncertain.output, uncertain.output.contains("waiting_user"));
        assertEquals(0, uncertainDelegate.calls);

        ComputerUseSession escSession = new ComputerUseSession();
        String escObs = observed(escSession, TARGET);
        ComputerControl control = new ComputerControl(escSession, null);
        control.emergencyStop();   // 物理 Esc 急停路径：撤销授权、作废旧观察
        FakeWindow escDelegate = new FakeWindow();
        ToolResult stopped = new ComputerUseAuditor(escDelegate, config, escSession, unrestricted)
                .execute(backgroundSet(escObs));
        assertFalse("物理 Esc 急停后后台静默写动作必须阻断", stopped.ok);
        assertTrue(stopped.noSideEffect);
        assertTrue(stopped.output, stopped.output.contains("失效") || stopped.output.contains("急停"));
        assertEquals(0, escDelegate.calls);
    }

    @Test public void backgroundAuditLineCarriesFlagAndTargetHandleWithoutLeakingText() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        String good = tmp.newFile("audit.exe").getAbsolutePath();
        ComputerUseSession session = new ComputerUseSession();
        String obs = observed(session, TARGET);
        ComputerAppPolicy policy = new ComputerAppPolicy(Arrays.asList(good), Collections.<String>emptyList(),
                () -> good, hwnd -> hwnd == TARGET ? good : "");
        new ComputerUseAuditor(new FakeWindow(), new ComputerUseConfig(), session, policy)
                .execute(backgroundSet(obs));
        List<String> tail = DiagnosticLog.tail(50);
        boolean found = false;
        for (String line : tail) {
            if (line.contains("Window") && line.contains("action=ui_set_value")
                    && line.contains("前台=") && line.contains("background=true")
                    && line.contains("targetHwnd=0x5555")) { found = true; break; }
        }
        assertTrue("审计行应保留 前台= 并追加 background=true | targetHwnd=0x...：" + tail, found);
        StringBuilder logs = new StringBuilder();
        for (String line : tail) logs.append(line).append('\n');
        assertFalse("审计不得出现输入正文", logs.toString().contains("绝密正文123"));
        assertTrue(logs.toString(), logs.toString().contains("redacted"));
    }
}
