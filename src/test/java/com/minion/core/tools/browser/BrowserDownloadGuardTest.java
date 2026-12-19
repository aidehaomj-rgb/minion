package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.nio.file.Paths;

import static org.junit.Assert.*;

public class BrowserDownloadGuardTest {
    private static final class RecordingCdp extends CdpClient {
        String method, guid;
        RecordingCdp() { super(100, 100); }
        @Override public boolean notify(String sessionId, String method, JsonObject params) {
            this.method = method; this.guid = params.get("guid").getAsString(); return true;
        }
    }

    @Test public void dangerousSuffixIsCancelledAtWillBegin() {
        RecordingCdp cdp = new RecordingCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("missing", 1, Paths.get("."), false, 100), cdp);
        JsonObject event = new JsonObject(); event.addProperty("guid", "g1"); event.addProperty("suggestedFilename", "update.EXE");
        session.downloadEvent("Browser.downloadWillBegin", event);
        assertEquals("Browser.cancelDownload", cdp.method); assertEquals("g1", cdp.guid);
        assertTrue("没有动作关联的危险下载也进入宿主事实", session.hostFacts().toString().contains("g1"));
        assertTrue(BrowserDownloadGuard.dangerous("a.ps1"));
        assertFalse(BrowserDownloadGuard.dangerous("report.xlsx"));
        assertFalse(BrowserDownloadGuard.dangerous("exe"));
    }

    @Test public void associationSurvivesIndependentOfTheModelAndExpiresAfterTombstoneWindow() {
        RecordingCdp cdp = new RecordingCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("missing", 1, Paths.get("."), false, 100), cdp);
        session.noteDownloadAction("xy_click", "tab-1");
        JsonObject event = new JsonObject(); event.addProperty("guid", "g2"); event.addProperty("suggestedFilename", "a.xlsx"); event.addProperty("frameId", "tab-1");
        session.downloadEvent("Page.downloadWillBegin", event);
        JsonObject association = session.downloadAssociation("g2");
        assertNotNull(association);
        assertEquals("xy_click", association.get("action").getAsString());
        assertEquals("tab-1", association.get("targetId").getAsString());
        assertTrue(session.hostFacts().toString().contains("g2"));
        session.close();
        assertNull("关闭会话后旧浏览器动作不能归属到新会话", session.downloadAssociation("g2"));
        assertTrue(BrowserDownloadGuard.associable(1000, 61000));
        assertFalse(BrowserDownloadGuard.associable(1000, 61001));
        assertFalse(BrowserDownloadGuard.associable(1000, 999));
    }

    @Test public void windowsNamesAreSanitizedWithoutChangingExtension() {
        assertEquals("report.xlsx", BrowserDownloadGuard.safeFilename("report.xlsx"));
        assertEquals("_CON.xlsx", BrowserDownloadGuard.safeFilename("CON.xlsx"));
        assertEquals("a_b_c.txt", BrowserDownloadGuard.safeFilename("a:b/c.txt"));
        assertEquals("download", BrowserDownloadGuard.safeFilename("...  "));
        assertTrue(BrowserDownloadGuard.safeFilename(new String(new char[200]).replace('\0', 'x') + ".xlsx").length() <= 120);
    }

    @Test public void takeoverExpiryNeverMeansAutomaticResume() {
        assertTrue(BrowserSession.takeoverExpired(1000, 1001));
        assertFalse(BrowserSession.takeoverExpired(1000, 1000));
        assertFalse(BrowserSession.takeoverExpired(0, Long.MAX_VALUE));
    }
}
