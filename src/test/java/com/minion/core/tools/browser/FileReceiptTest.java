package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.dev.ArtifactVerifier;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/** P1-2 FileReceipt 测试（默认关）：下载经 MockWebServer CDP 回放驱动真实 BrowserActionTool.execute，上传走无头 Chrome。 */
public class FileReceiptTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private MockWebServer cdp;
    private CdpClient client;
    private BrowserSession session;
    private WebSocket serverSocket;
    private BrowserConfig cfg;
    private Path wsRoot, downloadDir;

    @Before public void setUp() throws Exception {
        cdp = new MockWebServer();
        cdp.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response r) { serverSocket = ws; }
            @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
            @Override public void onMessage(WebSocket ws, String raw) {
                JsonObject m = JsonParser.parseString(raw).getAsJsonObject();
                JsonObject response = new JsonObject();
                response.add("id", m.get("id"));
                response.add("result", new JsonObject());
                ws.send(response.toString());
            }
        }));
        cdp.start();
        client = new CdpClient(2000, 1000);
        ChromeLauncher launcher = new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100) {
            @Override public String browserEndpoint() { return null; }
            @Override public String pageEndpoint() { return cdp.url("/devtools/page/g").toString().replace("http:", "ws:"); }
        };
        session = new BrowserSession(launcher, client);
        session.diagnosticCursor();
        wsRoot = tmp.newFolder("ws").toPath();
        downloadDir = wsRoot.resolve("downloads");
        Files.createDirectories(downloadDir);
        session.configureDownloads(downloadDir.toString());
        cfg = new BrowserConfig();
        cfg.tabLeaseAutoCreate = false;
        session.adoptConfig(cfg);
    }

    @After public void tearDown() throws Exception {
        try { session.close(); } catch (Exception ignored) { }
        try { client.disconnect(); } catch (Exception ignored) { }
        try { cdp.shutdown(); } catch (Exception ignored) { }
    }

    private static JsonObject json(String s) { return JsonParser.parseString(s).getAsJsonObject(); }
    private static JsonObject kv(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private void emit(String method, String params) throws Exception {
        JsonObject o = new JsonObject();
        o.addProperty("method", method);
        o.add("params", json(params));
        serverSocket.send(o.toString());
        client.command("Runtime.enable", new JsonObject());
    }

    private void begin(String guid, String name) throws Exception {
        emit("Browser.downloadWillBegin", "{guid:'" + guid + "',suggestedFilename:'" + name + "',url:'http://127.0.0.1/" + name + "'}");
    }

    private void progress(String guid, String state, long received, long total, Path filePath) throws Exception {
        String extra = filePath == null ? "" : ",filePath:'" + filePath.toAbsolutePath().normalize().toString().replace('\\', '/') + "'";
        emit("Browser.downloadProgress", "{guid:'" + guid + "',state:'" + state + "',receivedBytes:" + received + ",totalBytes:" + total + extra + "}");
    }

    private BrowserActionTool downloadTool() {
        BrowserActionTool t = new BrowserActionTool(session, new Workspace(wsRoot.toString()));
        t.setClosedLoopConfig(cfg);
        return t;
    }

    private String relDownloadDir() { return wsRoot.relativize(downloadDir).toString().replace('\\', '/'); }

    @Test public void completedStableDownloadReturnsCompletedReceiptWithCorrectHash() throws Exception {
        cfg.fileReceiptEnabled = true;
        begin("g1", "a.bin");
        progress("g1", "inProgress", 5, 10, null);
        Path file = downloadDir.resolve("a.bin");
        byte[] bytes = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        Files.write(file, bytes);
        progress("g1", "completed", 10, 10, null);

        ToolResult r = downloadTool().execute(kv("action", "download_wait", "guid", "g1", "path", relDownloadDir(), "timeoutMs", "5000"));
        assertTrue(r.output, r.ok);
        JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
        assertTrue(j.has("fileReceipt"));
        JsonObject fr = j.getAsJsonObject("fileReceipt");
        assertEquals("completed", fr.get("terminalState").getAsString());
        assertTrue(fr.get("sizeStable").getAsBoolean());
        assertEquals(bytes.length, fr.get("size").getAsLong());
        assertEquals(ArtifactVerifier.sha256(file), fr.get("sha256").getAsString());
        assertEquals("download_terminal_and_file", fr.get("scope").getAsString());
        assertEquals("g1", fr.get("guid").getAsString());
        assertFalse(fr.get("path").getAsString().contains("\\"));
    }

    @Test public void knownSha256VectorSizeLimitAndPathBoundary() throws Exception {
        Path dir = tmp.newFolder("hashdir").toPath();
        Path abc = dir.resolve("abc.txt");
        Files.write(abc, "abc".getBytes(StandardCharsets.UTF_8));
        JsonObject r1 = FileReceiptSupport.downloadReceipt(abc, "completed", "g", dir, 20, 0, p -> true);
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", r1.get("sha256").getAsString());
        assertEquals("completed", r1.get("terminalState").getAsString());

        Path big = dir.resolve("sparse.bin");
        try (RandomAccessFile raf = new RandomAccessFile(big.toFile(), "rw")) { raf.setLength(2L * 1024L * 1024L); }
        JsonObject r2 = FileReceiptSupport.downloadReceipt(big, "completed", "g2", dir, 1, 0, p -> true);
        assertTrue(r2.get("hashSkipped").getAsBoolean());
        assertEquals("", r2.get("sha256").getAsString());
        assertEquals("size_limit", r2.get("reason").getAsString());
        assertTrue(r2.get("size").getAsLong() > 1024L * 1024L);

        JsonObject denied = FileReceiptSupport.downloadReceipt(abc, "completed", "g3", dir, 20, 0, p -> false);
        assertEquals("path_not_allowed", denied.get("reason").getAsString());
        assertEquals("", denied.get("sha256").getAsString());
    }

    @Test public void crdownloadResidualBrowserNotCompletedAndChangingSizeNeverCompleted() throws Exception {
        Path dir = tmp.newFolder("partialdir").toPath();
        Path f = dir.resolve("dl.zip");
        Files.write(f, new byte[128]);
        Files.write(dir.resolve("dl.zip.crdownload"), new byte[16]);
        JsonObject cr = FileReceiptSupport.downloadReceipt(f, "completed", "g", dir, 20, 0, p -> true);
        assertNotEquals("completed", cr.get("terminalState").getAsString());
        assertEquals(false, cr.get("sizeStable").getAsBoolean());
        assertTrue("crdownload_partial".equals(cr.get("reason").getAsString()) || "crdownload_present".equals(cr.get("reason").getAsString())
                || "crdownload".equals(cr.get("reason").getAsString()) || cr.get("reason").getAsString().contains("crdownload") || "partial".equals(cr.get("terminalState").getAsString()));

        Files.delete(dir.resolve("dl.zip.crdownload"));
        JsonObject inProg = FileReceiptSupport.downloadReceipt(f, "inProgress", "g", dir, 20, 0, p -> true);
        assertEquals("in_progress", inProg.get("terminalState").getAsString());
        assertNotEquals("completed", inProg.get("terminalState").getAsString());

        final long[] seq = {100L, 200L};
        FileReceiptSupport.SizeSampler growing = new FileReceiptSupport.SizeSampler() {
            int idx = 0;
            @Override public long size(Path p) { return seq[Math.min(idx++, seq.length - 1)]; }
            @Override public void pause(long ms) { }
        };
        JsonObject changing = FileReceiptSupport.downloadReceipt(f, "completed", "g", dir, 20, 100, p -> true, growing);
        assertFalse(changing.get("sizeStable").getAsBoolean());
        assertNotEquals("completed", changing.get("terminalState").getAsString());

        JsonObject canceled = FileReceiptSupport.downloadReceipt(f, "canceled", "g", dir, 20, 0, p -> true);
        assertEquals("canceled", canceled.get("terminalState").getAsString());
        JsonObject failed = FileReceiptSupport.downloadReceipt(f, "failed", "g", dir, 20, 0, p -> true);
        assertEquals("failed", failed.get("terminalState").getAsString());
    }

    @Test public void twoGuidsWithSameFilenameBindOwnPathsAndHashes() throws Exception {
        cfg.fileReceiptEnabled = true;
        Path sub1 = downloadDir.resolve("sub1"), sub2 = downloadDir.resolve("sub2");
        Files.createDirectories(sub1); Files.createDirectories(sub2);
        byte[] b1 = "OLD-GUID-ONE".getBytes(StandardCharsets.UTF_8), b2 = "NEW-GUID-TWO-XX".getBytes(StandardCharsets.UTF_8);

        begin("gA", "a.bin");
        Path fA = sub1.resolve("a.bin");
        Files.write(fA, b1);
        progress("gA", "completed", b1.length, b1.length, fA);

        begin("gB", "a.bin");
        Path fB = sub2.resolve("a.bin");
        Files.write(fB, b2);
        progress("gB", "completed", b2.length, b2.length, fB);

        BrowserActionTool t = downloadTool();
        ToolResult rA = t.execute(kv("action", "download_status", "guid", "gA", "path", wsRoot.relativize(fA).toString().replace('\\', '/'), "timeoutMs", "5000"));
        ToolResult rB = t.execute(kv("action", "download_status", "guid", "gB", "path", wsRoot.relativize(fB).toString().replace('\\', '/'), "timeoutMs", "5000"));
        assertTrue(rA.output, rA.ok);
        assertTrue(rB.output, rB.ok);
        JsonObject frA = JsonParser.parseString(rA.output).getAsJsonObject().getAsJsonObject("fileReceipt");
        JsonObject frB = JsonParser.parseString(rB.output).getAsJsonObject().getAsJsonObject("fileReceipt");
        assertEquals("gA", frA.get("guid").getAsString());
        assertEquals("gB", frB.get("guid").getAsString());
        assertEquals(ArtifactVerifier.sha256(fA), frA.get("sha256").getAsString());
        assertEquals(ArtifactVerifier.sha256(fB), frB.get("sha256").getAsString());
        assertNotEquals(frA.get("sha256").getAsString(), frB.get("sha256").getAsString());
        assertEquals(b1.length, frA.get("size").getAsLong());
        assertEquals(b2.length, frB.get("size").getAsLong());
    }

    @Test public void missingFileReturnsFileMissingWithoutThrowing() throws Exception {
        Path missing = tmp.getRoot().toPath().resolve("no-such-file.bin");
        JsonObject r = FileReceiptSupport.downloadReceipt(missing, "completed", "gX", tmp.getRoot().toPath(), 20, 0, p -> true);
        assertNotEquals("completed", r.get("terminalState").getAsString());
        assertEquals("file_missing", r.get("reason").getAsString());
        assertEquals("", r.get("sha256").getAsString());
    }

    @Test public void interruptedThreadMarksHashInterruptedWithoutThrowing() throws Exception {
        Path dir = tmp.newFolder("intdir").toPath();
        Path f = dir.resolve("f.bin");
        Files.write(f, new byte[16384]);
        boolean interruptedFlag = true;
        try {
            Thread.currentThread().interrupt();
            JsonObject r = FileReceiptSupport.downloadReceipt(f, "completed", "g", dir, 20, 0, p -> true);
            assertEquals("hashInterrupted", r.get("reason").getAsString());
            assertTrue(r.get("hashInterrupted").getAsBoolean());
            assertEquals("", r.get("sha256").getAsString());
        } finally {
            Thread.interrupted();
        }
        assertFalse(interruptedFlag && Thread.currentThread().isInterrupted());
    }

    private BrowserManager chromeManager;
    private RealChrome sharedChrome;

    private void startRealChrome() throws Exception {
        sharedChrome = RealChrome.start();
        chromeManager = sharedChrome.manager(tmp.newFolder("upload-audit").toPath());
        chromeManager.config().tabLeaseAutoCreate = false;
    }

    @After public void stopChromeIfStarted() throws Exception {
        if (chromeManager != null) try { chromeManager.shutdown(); } catch (Exception ignored) { }
        if (sharedChrome != null) try { sharedChrome.close(); } catch (Exception ignored) { }
    }

    private static final class UploadChromeHolder {
        static BrowserFixtureServer fixtures;
    }

    private Path uploadFile(Path ws) throws Exception {
        Path p = ws.resolve("upload-清单.txt");
        Files.write(p, "上传内容-123456".getBytes(StandardCharsets.UTF_8));
        return p;
    }

    @Test public void uploadWithReceiptIncludesFileReceiptAndAccurateScope() throws Exception {
        startRealChrome();
        BrowserFixtureServer fixtures = BrowserFixtureServer.start();
        try {
            BrowserSession s = chromeManager.session();
            BrowserConfig c = chromeManager.config();
            c.tabLeaseAutoCreate = false;
            c.fileReceiptEnabled = true;
            s.adoptConfig(c);
            Path ws = tmp.newFolder("upload-ws").toPath();
            Path file = uploadFile(ws);
            String tid = s.createTab(fixtures.url("/file-receipt-upload.html"));
            BrowserTabHandle h = new BrowserTabHandle();
            h.bind(tid);
            BrowserActionTool t = new BrowserActionTool(chromeManager, new Workspace(ws.toString()), h, null);
            ToolResult r = t.execute(kv("action", "upload", "selector", "#file", "targetId", tid,
                    "path", file.toString(), "receiptSelector", "#receipt", "receiptText", "上传成功", "timeoutMs", "8000"));
            assertTrue(r.output, r.ok);
            JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
            assertEquals("page_upload_receipt_not_server_content_hash", j.get("scope").getAsString());
            assertTrue(j.has("fileReceipt"));
            JsonObject fr = j.getAsJsonObject("fileReceipt");
            assertEquals("page_receipt_not_server_content_hash", fr.get("scope").getAsString());
            assertEquals(ArtifactVerifier.sha256(file), fr.get("sha256").getAsString());
            assertEquals(Files.size(file), fr.get("size").getAsLong());
        } finally {
            fixtures.stop();
        }
    }

    @Test public void defaultSwitchOffDownloadAndUploadOutputsUnchanged() throws Exception {
        assertFalse(new BrowserConfig().fileReceiptEnabled);
        assertEquals(20, new BrowserConfig().fileHashLimitMb);
        assertEquals(300, new BrowserConfig().fileStableWindowMs);

        // 下载：开关关闭时输出无 fileReceipt，且与直接调 session.downloadWait 的 JSON 键集一致
        Path file = downloadDir.resolve("plain.bin");
        byte[] bytes = new byte[32];
        begin("gOff", "plain.bin");
        Files.write(file, bytes);
        progress("gOff", "completed", 32, 32, null);
        JsonObject baseline = session.downloadWait("gOff", downloadDir, 5000, p -> true, null);
        ToolResult toolOut = downloadTool().execute(kv("action", "download_wait", "guid", "gOff", "path", relDownloadDir(), "timeoutMs", "5000"));
        assertTrue(toolOut.output, toolOut.ok);
        JsonObject toolJson = JsonParser.parseString(toolOut.output).getAsJsonObject();
        assertFalse(toolJson.has("fileReceipt"));
        Set<String> baselineKeys = new HashSet<String>();
        for (String k : baseline.keySet()) if (!"waitedMs".equals(k)) baselineKeys.add(k);
        Set<String> toolKeys = new HashSet<String>();
        for (String k : toolJson.keySet()) if (!"waitedMs".equals(k)) toolKeys.add(k);
        assertEquals(baselineKeys, toolKeys);

        // 上传：开关关闭时带页面回执成功路径输出无 fileReceipt
        startRealChrome();
        BrowserFixtureServer fixtures = BrowserFixtureServer.start();
        try {
            BrowserSession s = chromeManager.session();
            BrowserConfig c = chromeManager.config();
            c.tabLeaseAutoCreate = false; c.fileReceiptEnabled = false;
            s.adoptConfig(c);
            Path ws = tmp.newFolder("upload-ws-off").toPath();
            Path f = uploadFile(ws);
            String tid = s.createTab(fixtures.url("/file-receipt-upload.html"));
            BrowserTabHandle h = new BrowserTabHandle(); h.bind(tid);
            BrowserActionTool t = new BrowserActionTool(chromeManager, new Workspace(ws.toString()), h, null);
            ToolResult r = t.execute(kv("action", "upload", "selector", "#file", "targetId", tid,
                    "path", f.toString(), "receiptSelector", "#receipt", "receiptText", "上传成功", "timeoutMs", "8000"));
            assertTrue(r.output, r.ok);
            JsonObject uj = JsonParser.parseString(r.output).getAsJsonObject();
            assertFalse(uj.has("fileReceipt"));
            assertEquals("page_upload_receipt_not_server_content_hash", uj.get("scope").getAsString());
        } finally {
            fixtures.stop();
        }
    }

    @Test public void configCopyAndCopyFromCarryFileReceiptFields() throws Exception {
        BrowserConfig c = new BrowserConfig();
        c.fileReceiptEnabled = true; c.fileHashLimitMb = 55; c.fileStableWindowMs = 450;
        BrowserConfig copy = c.copy();
        assertTrue(copy.fileReceiptEnabled); assertEquals(55, copy.fileHashLimitMb); assertEquals(450, copy.fileStableWindowMs);
        BrowserConfig other = new BrowserConfig();
        other.copyFrom(c);
        assertTrue(other.fileReceiptEnabled); assertEquals(55, other.fileHashLimitMb); assertEquals(450, other.fileStableWindowMs);
    }
}
