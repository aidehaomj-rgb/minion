package com.minion.core.tools.computeruse;

import org.junit.Test;

import static org.junit.Assert.*;

/** UIPI / 完整性分类纯逻辑测试：只喂假 peer，绝不开真实管理员窗口、不查真实令牌。 */
public class DesktopIntegrityClassifierTest {
    private static final class FakePeer implements DesktopIntegrityClassifier.IntegrityPeer {
        DesktopIntegrityClassifier.TokenState target = DesktopIntegrityClassifier.TokenState.NOT_ELEVATED;
        DesktopIntegrityClassifier.TokenState self = DesktopIntegrityClassifier.TokenState.NOT_ELEVATED;
        boolean hung, iconic, locked, throwRuntime;
        @Override public DesktopIntegrityClassifier.TokenState targetElevation(int pid) {
            if (throwRuntime) throw new IllegalStateException("simulated failure");
            return target;
        }
        @Override public DesktopIntegrityClassifier.TokenState selfElevation() { return self; }
        @Override public boolean isHung(long hwnd) { return hung; }
        @Override public boolean isIconic(long hwnd) { return iconic; }
        @Override public boolean isSessionLocked() { return locked; }
    }

    private static DesktopIntegrityClassifier.Result classify(FakePeer p, boolean bg) {
        return DesktopIntegrityClassifier.classify(0x1234L, 1234, bg, p);
    }

    @Test public void sameIntegrityNormalDesktopIsAllowed() {
        FakePeer p = new FakePeer();
        DesktopIntegrityClassifier.Result r = classify(p, false);
        assertEquals("SAME_INTEGRITY_OK", r.code);
        assertFalse(r.block);
        assertEquals(DesktopIntegrityClassifier.TokenState.NOT_ELEVATED, r.targetToken);
    }

    @Test public void bothElevatedSameLevelIsAllowedWhileTargetElevatedBlocks() {
        FakePeer p = new FakePeer();
        p.target = DesktopIntegrityClassifier.TokenState.ELEVATED;
        DesktopIntegrityClassifier.Result unelevated = classify(p, false);
        assertEquals("UIPI_TARGET_ELEVATED", unelevated.code);
        assertTrue(unelevated.block);
        assertTrue(unelevated.advice.contains("人工接管"));

        p.self = DesktopIntegrityClassifier.TokenState.ELEVATED;
        DesktopIntegrityClassifier.Result bothAdmin = classify(p, false);
        assertEquals("SAME_INTEGRITY_OK", bothAdmin.code);
        assertFalse(bothAdmin.block);
    }

    @Test public void accessDeniedAndUnknownTokenHaveDistinctBlockingPolicy() {
        FakePeer p = new FakePeer();
        p.target = DesktopIntegrityClassifier.TokenState.ACCESS_DENIED;
        DesktopIntegrityClassifier.Result denied = classify(p, false);
        assertEquals("INTEGRITY_UNKNOWN_ACCESS_DENIED", denied.code);
        assertTrue(denied.block);

        p.target = DesktopIntegrityClassifier.TokenState.UNKNOWN;
        assertFalse(DesktopIntegrityClassifier.classify(0x1234L, 1234, false, p, false).block);
        assertTrue(DesktopIntegrityClassifier.classify(0x1234L, 1234, false, p, true).block);
        assertEquals("INTEGRITY_UNKNOWN_ACCESS_DENIED",
                DesktopIntegrityClassifier.classify(0x1234L, 1234, false, p, false).code);
    }

    @Test public void hungMinimizedAndSessionLockAreSeparated() {
        FakePeer p = new FakePeer();
        p.hung = true;
        p.iconic = true;
        DesktopIntegrityClassifier.Result hung = classify(p, true);
        assertEquals("WINDOW_HUNG", hung.code);
        assertTrue(hung.block);

        p.hung = false;
        assertEquals("WINDOW_MINIMIZED_BACKGROUND_UNSUPPORTED", classify(p, true).code);
        assertTrue(classify(p, true).block);
        assertEquals("SAME_INTEGRITY_OK", classify(p, false).code);

        p.iconic = false;
        p.locked = true;
        assertEquals("SESSION_LOCKED_OR_RDP", classify(p, false).code);
        assertTrue(classify(p, false).block);
    }

    @Test public void peerRuntimeExceptionsNeverEscapeClassifier() {
        FakePeer p = new FakePeer();
        p.throwRuntime = true;
        DesktopIntegrityClassifier.Result r = classify(p, false);
        assertNotNull(r.code);
        assertEquals("INTEGRITY_UNKNOWN_ACCESS_DENIED", r.code);
        assertEquals("INTEGRITY_UNKNOWN_ACCESS_DENIED", DesktopIntegrityClassifier.classify(0, 0, false, new FakePeer(), false).code);
    }
}
