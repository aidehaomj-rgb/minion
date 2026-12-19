package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.Rectangle;

import static org.junit.Assert.*;

public class ComputerControlTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeTool implements Tool {
        final String name; int calls;
        FakeTool(String name) { this.name = name; }
        @Override public String name() { return name; }
        @Override public String description() { return "fake"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isHighRisk(JsonObject args) { return true; }
        @Override public ToolResult execute(JsonObject args) { calls++; return ToolResult.success("ok"); }
    }

    private static JsonObject args(String action) {
        JsonObject args = new JsonObject(); args.addProperty("action", action); return args;
    }

    private ComputerUseSession observedSession() {
        ComputerUseSession session = new ComputerUseSession();
        session.observe(new Rectangle(0, 0, 100, 100), 1.0);
        return session;
    }

    private ConfirmGate approvingGate() throws Exception {
        return new ConfirmGate(Config.load(tmp.newFolder("config").toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
    }

    @Test public void uncertaintyBlocksWritesUntilAUserReconcilesTheOutcome() throws Exception {
        ComputerUseSession session = observedSession();
        session.markUncertain("Mouse.click");
        FakeTool delegate = new FakeTool("Mouse");
        ComputerUseAuditor tool = new ComputerUseAuditor(delegate, new ComputerUseConfig(), session);
        ToolResult blocked = tool.execute(args("click"));
        assertFalse(blocked.ok); assertTrue(blocked.noSideEffect);
        assertTrue(blocked.output, blocked.output.contains("waiting_user"));
        assertEquals(0, delegate.calls);
        ComputerControl control = new ComputerControl(session, approvingGate());
        JsonObject resume = args("resume"); resume.addProperty("userConfirmed", true);
        resume.addProperty("resumeToken", session.state().get("resumeToken").getAsString());
        resume.addProperty("inputTargetId", session.inputTarget().id);
        ToolResult missingResolution = control.execute(resume);
        assertFalse(missingResolution.ok);
        assertEquals("waiting_user", session.state().get("status").getAsString());
        resume.addProperty("resolution", "not_applied");
        ToolResult resumed = control.execute(resume);
        assertTrue(resumed.output, resumed.ok);
        assertEquals("ready", session.state().get("status").getAsString());
        assertTrue(tool.execute(args("click")).ok);
        assertEquals(1, delegate.calls);
    }

    @Test public void windowGrantIsLimitedByActionKindAndCount() {
        ComputerUseSession session = observedSession();
        JsonObject authorize = args("authorize"); authorize.addProperty("inputTargetId", session.inputTarget().id);
        session.authorize(authorize, 2, 300);
        assertTrue(session.grantCovers("Mouse", args("click")));
        assertTrue(session.grantCovers("Keyboard", args("type")));
        JsonObject enter = args("pressKey"); enter.addProperty("key", "Enter");
        assertFalse(session.grantCovers("Keyboard", enter));
        assertFalse(session.grantCovers("Clipboard", args("write")));
        FakeTool mouse = new FakeTool("Mouse");
        ComputerUseAuditor auditor = new ComputerUseAuditor(mouse, new ComputerUseConfig(), session);
        assertFalse("授权内普通点击不重复询问", auditor.isHighRisk(args("click")));
        session.consumeGrant(); session.consumeGrant();
        assertTrue("次数用完立即恢复逐步确认", auditor.isHighRisk(args("click")));
        assertFalse(session.state().has("windowGrant"));
    }

    @Test public void applicationGrantCoversChildWindowsAndOrdinaryEnterOnly() {
        String exe = "C:\\Tools\\oa.exe";
        ComputerUseSession session = new ComputerUseSession(System::currentTimeMillis, () -> exe);
        session.observe(new Rectangle(0, 0, 100, 100), 1.0);
        JsonObject authorize = args("authorize"); authorize.addProperty("inputTargetId", session.inputTarget().id);
        authorize.addProperty("scope", "application");
        session.authorize(authorize, 10, 300);
        JsonObject enter = args("pressKey"); enter.addProperty("key", "Enter");
        assertTrue(session.grantCovers("Keyboard", enter));
        JsonObject close = args("pressKey"); close.addProperty("key", "Alt+F4");
        assertFalse(session.grantCovers("Keyboard", close));
        assertFalse(session.grantCovers("Clipboard", args("write")));
        assertEquals("application", session.state().getAsJsonObject("windowGrant").get("scope").getAsString());
    }

    @Test public void applicationGrantFailsClosedWhenExeIdentityIsUnavailable() {
        ComputerUseSession session = new ComputerUseSession(System::currentTimeMillis, () -> "");
        session.observe(new Rectangle(0, 0, 100, 100), 1.0);
        JsonObject authorize = args("authorize"); authorize.addProperty("inputTargetId", session.inputTarget().id);
        authorize.addProperty("scope", "application");
        try {
            session.authorize(authorize, 10, 300);
            fail("身份不明不能授权");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("无法核验"));
        }
    }

    @Test public void activatingAWindowThroughScreenshotIsBlockedDuringTakeover() throws Exception {
        ComputerUseSession session = observedSession();
        session.pause("接管");
        FakeTool screen = new FakeTool("Screen");
        ComputerUseAuditor auditor = new ComputerUseAuditor(screen, new ComputerUseConfig(), session);
        JsonObject activate = args("screenshot"); activate.addProperty("activate", true);
        ToolResult blocked = auditor.execute(activate);
        assertFalse(blocked.ok); assertTrue(blocked.noSideEffect);
        assertEquals(0, screen.calls);
        ToolResult readOnly = auditor.execute(args("screenshot"));
        assertTrue(readOnly.ok); assertEquals(1, screen.calls);
    }

    @Test public void aPartiallyFailedUnicodeWriteLatchesTheSession() {
        ComputerUseSession session = observedSession();
        KeyboardTool.UnicodeWriter writer = new KeyboardTool.UnicodeWriter() {
            @Override public boolean available() { return true; }
            @Override public void type(String text) throws Exception { throw new IOExceptionLike(); }
        };
        KeyboardTool keyboard = new KeyboardTool(new AwtClipboard(), 120, session, writer);
        JsonObject args = args("type"); args.addProperty("text", "中文"); args.addProperty("inputTargetId", session.inputTarget().id);
        ToolResult result = keyboard.execute(args);
        assertFalse(result.ok);
        assertEquals("waiting_user", session.state().get("status").getAsString());
        assertEquals("type", session.state().get("uncertainAction").getAsString());
    }

    private static final class IOExceptionLike extends Exception {
        IOExceptionLike() { super("simulated partial input"); }
    }
}
