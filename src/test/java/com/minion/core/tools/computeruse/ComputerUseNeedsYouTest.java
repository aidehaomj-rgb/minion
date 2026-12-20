package com.minion.core.tools.computeruse;

import org.junit.Test;

import static org.junit.Assert.*;

/** M4-B：桌面接管 / 不确定动作只向 Needs You 提供安全标签，不泄露原因正文与动作名。 */
public class ComputerUseNeedsYouTest {
    @Test public void pauseAndUncertainExposeSafeNeedsYouLabels() {
        ComputerUseSession session = new ComputerUseSession();
        ComputerControl control = new ComputerControl(session, null);
        assertFalse(session.needsYou());
        assertNull(session.needsYouLabel());

        session.pause("用户正在处理：密码是 secret-123");
        assertTrue(session.needsYou());
        assertEquals("桌面等待人工接管", session.needsYouLabel());
        assertEquals("桌面等待人工接管", control.needsYouLabel());
        assertFalse(session.needsYouLabel().contains("secret-123"));
        assertFalse(session.needsYouLabel().contains("密码"));

        ComputerUseSession uncertain = new ComputerUseSession();
        uncertain.markUncertain("Mouse.click");
        assertTrue(uncertain.needsYou());
        assertEquals("桌面动作结果不确定，等待人工核对", uncertain.needsYouLabel());
        assertFalse(uncertain.needsYouLabel().contains("Mouse.click"));
    }
}
