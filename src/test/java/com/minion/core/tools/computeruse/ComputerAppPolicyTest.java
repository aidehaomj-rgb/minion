package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class ComputerAppPolicyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void emptyListsKeepLegacyBehavior() {
        ComputerAppPolicy policy = new ComputerAppPolicy(Collections.<String>emptyList(), Collections.<String>emptyList(), () -> "");
        assertFalse(policy.restricted()); assertNull(policy.problem());
    }

    @Test public void enabledPolicyFailsClosedAndUsesCanonicalExeIdentity() throws Exception {
        String exe = tmp.newFile("Tool.EXE").getAbsolutePath();
        ComputerAppPolicy allowed = new ComputerAppPolicy(Arrays.asList(exe), Collections.<String>emptyList(), () -> exe);
        assertNull(allowed.problem());
        ComputerAppPolicy wrong = new ComputerAppPolicy(Arrays.asList(exe), Collections.<String>emptyList(), () -> "C:\\other\\bad.exe");
        assertTrue(wrong.problem().contains("approvedApps"));
        ComputerAppPolicy unknown = new ComputerAppPolicy(Arrays.asList(exe), Collections.<String>emptyList(), () -> "");
        assertTrue(unknown.problem().contains("无法核验"));
        ComputerAppPolicy denied = new ComputerAppPolicy(Collections.<String>emptyList(), Arrays.asList(exe), () -> exe);
        assertTrue(denied.problem().contains("deniedApps"));
    }

    @Test public void runtimeConfigReplacementIsReadOnTheNextAction() throws Exception {
        String exe = tmp.newFile("dynamic.exe").getAbsolutePath();
        ComputerUseConfig config = new ComputerUseConfig(); config.approvedApps = Arrays.asList(exe);
        ComputerAppPolicy policy = new ComputerAppPolicy(config, () -> exe);
        assertNull(policy.problem());
        config.approvedApps = Collections.emptyList(); config.deniedApps = Arrays.asList(exe);
        assertTrue(policy.problem().contains("deniedApps"));
    }

    @Test public void launchChecksTheTargetInsteadOfRequiringMinionItselfToBeApproved() throws Exception {
        String exe = tmp.newFile("target.exe").getAbsolutePath();
        ComputerUseConfig config = new ComputerUseConfig(); config.approvedApps = Arrays.asList(exe);
        LaunchAppTool launch = new LaunchAppTool(config, new ComputerUseSession());
        ComputerUseAuditor audited = new ComputerUseAuditor(launch, config);
        JsonObject args = new JsonObject(); args.addProperty("action", "launch"); args.addProperty("path", exe);
        assertNotEquals(com.minion.core.tools.PermissionCheck.Outcome.DENY, audited.checkPermissions(args, null).outcome);
    }

    @Test public void launchRequiresExplicitApprovalBeforeStartingAnything() throws Exception {
        String exe = tmp.newFile("unapproved.exe").getAbsolutePath();
        ComputerUseConfig config = new ComputerUseConfig();
        LaunchAppTool tool = new LaunchAppTool(config, new ComputerUseSession());
        JsonObject args = new JsonObject(); args.addProperty("action", "launch"); args.addProperty("path", exe);
        ToolResult result = tool.execute(args);
        assertFalse(result.ok); assertTrue(result.noSideEffect);
        assertTrue(result.output.contains("approvedApps"));
    }

    @Test public void backgroundPolicyChecksTheTargetProcessAndFailsClosedOnEmptyIdentity() throws Exception {
        String good = tmp.newFile("good.exe").getAbsolutePath();
        String bad = tmp.newFile("bad.exe").getAbsolutePath();
        ComputerAppPolicy allowGood = new ComputerAppPolicy(Arrays.asList(good), Collections.<String>emptyList(),
                () -> bad, hwnd -> hwnd == 77L ? good : "");
        assertNull("目标窗口进程在白名单里：允许", allowGood.problemForWindow(77L));
        assertTrue("目标窗口进程查不到：拒绝", allowGood.problemForWindow(78L).contains("无法核验"));
        assertTrue("空句柄：拒绝", allowGood.problemForWindow(0L).contains("无法核验"));
        assertTrue("前台不在白名单：照旧拒绝", allowGood.problem().contains("approvedApps"));

        ComputerAppPolicy denyBad = new ComputerAppPolicy(Collections.<String>emptyList(), Arrays.asList(bad),
                () -> good, hwnd -> bad);
        assertTrue(denyBad.problemForWindow(1L).contains("deniedApps"));
        assertTrue(denyBad.problemForPath("").contains("无法核验"));

        ComputerAppPolicy unrestricted = new ComputerAppPolicy(Collections.<String>emptyList(),
                Collections.<String>emptyList(), () -> "", hwnd -> "");
        assertNull("空名单不限制", unrestricted.problemForWindow(123L));
        assertNull("空名单不限制", unrestricted.problemForPath(""));
    }
}
