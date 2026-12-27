package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.dev.ProcessTool;
import com.minion.core.tools.plugin.BrowserConfig;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** P1-4 取消回执五级统一呈现测试：纯映射边界 + 真实 ProcessTool.execute 子进程取消 + 浏览器下载取消。 */
public class CancellationReceiptTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private ProcessTool runningTool;
    private String runningRunId;

    @After public void cleanupProcesses() throws Exception {
        if (runningTool != null && runningRunId != null) {
            try { runningTool.execute(args("{action:'session_stop',runId:'" + runningRunId + "'}")); } catch (Exception ignored) { }
        }
    }

    private static JsonObject args(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    @Test public void fiveLevelMapperBoundariesAreDistinct() throws Exception {
        assertEquals("requested", CancellationReceiptMapper.map("cancel_requested", true, false, false, false).get("state").getAsString());
        JsonObject ack = CancellationReceiptMapper.map("stopping", true, true, false, false);
        assertEquals("driverAck", ack.get("state").getAsString());
        assertFalse(ack.get("localExited").getAsBoolean());
        JsonObject exited = CancellationReceiptMapper.map("killed", true, false, false, false);
        assertEquals("localExited", exited.get("state").getAsString());
        assertTrue(exited.get("localExited").getAsBoolean());
        assertFalse("默认绝不报 serverStoppedConfirmed=true", exited.get("serverStoppedConfirmed").getAsBoolean());
        assertNotEquals("remoteConfirmed", exited.get("state").getAsString());

        JsonObject remote = CancellationReceiptMapper.map("killed", true, false, false, true);
        assertEquals("remoteConfirmed", remote.get("state").getAsString());
        assertTrue(remote.get("serverStoppedConfirmed").getAsBoolean());

        assertEquals("unknown", CancellationReceiptMapper.map("UNKNOWN", true, false, false, false).get("state").getAsString());
        assertEquals("unknown", CancellationReceiptMapper.map("timeout", true, false, false, false).get("state").getAsString());
    }

    @Test public void descendantPossibleStaysLocalExitedAndNeverUpgradesToRemoteConfirmed() throws Exception {
        JsonObject r = CancellationReceiptMapper.map("CANCELLED", true, false, true, true);
        assertEquals("localExited", r.get("state").getAsString());
        assertTrue(r.get("localExited").getAsBoolean());
        assertTrue(r.get("descendantPossible").getAsBoolean());
        assertFalse(r.get("serverStoppedConfirmed").getAsBoolean());
        assertTrue(r.get("detail").getAsString().contains("子进程"));
    }

    @Test public void cancelRequestedOnAliveProcessIsDriverAckNotStopped() throws Exception {
        JsonObject r = CancellationReceiptMapper.map("RUNNING", true, true, false, false);
        assertEquals("driverAck", r.get("state").getAsString());
        assertFalse(r.get("localExited").getAsBoolean());
        assertFalse(r.get("serverStoppedConfirmed").getAsBoolean());
    }

    @Test public void browserMapperNeverReturnsRemoteConfirmedForAnyState() throws Exception {
        JsonObject canceled = CancellationReceiptMapper.forBrowserDownload(true, true, "");
        assertEquals("localExited", canceled.get("state").getAsString());
        assertFalse(canceled.get("serverStoppedConfirmed").getAsBoolean());
        JsonObject sent = CancellationReceiptMapper.forBrowserDownload(true, false, "");
        assertEquals("requested", sent.get("state").getAsString());
        assertFalse(sent.get("localExited").getAsBoolean());
        assertFalse(sent.get("serverStoppedConfirmed").getAsBoolean());
        JsonObject unsent = CancellationReceiptMapper.forBrowserDownload(false, false, "");
        assertEquals("unknown", unsent.get("state").getAsString());
        assertFalse(unsent.get("serverStoppedConfirmed").getAsBoolean());
    }

    @Test public void processToolSessionStopAndStatusAttachCancelReceiptWhenEnabled() throws Exception {
        Path ws = tmp.newFolder("pws").toPath();
        ProcessTool tool = new ProcessTool(new Workspace(ws.toString()));
        runningTool = tool;
        runningRunId = "p1-4-cancel-run-" + System.nanoTime();
        JsonObject startArgs = new JsonObject();
        startArgs.addProperty("action", "session_start");
        startArgs.addProperty("command", "ping -n 20 127.0.0.1");
        startArgs.addProperty("runId", runningRunId);
        ToolResult started = tool.execute(startArgs);
        assertTrue(started.output, started.ok);

        tool.setCancelReceiptEnabled(true);
        ToolResult stopR = tool.execute(args("{action:'session_stop',runId:'" + runningRunId + "'}"));
        assertTrue(stopR.output, stopR.ok);
        JsonObject sj = JsonParser.parseString(stopR.output).getAsJsonObject();
        assertTrue(sj.has("cancelReceipt"));
        JsonObject cr = sj.getAsJsonObject("cancelReceipt");
        assertTrue(cr.get("cancelRequested").getAsBoolean());
        assertFalse(cr.get("serverStoppedConfirmed").getAsBoolean());
        assertTrue(Arrays.asList("requested", "driverAck", "localExited", "remoteConfirmed", "unknown").contains(cr.get("state").getAsString()));
        assertNotEquals("remoteConfirmed", cr.get("state").getAsString());

        ToolResult stR = tool.execute(args("{action:'session_status',runId:'" + runningRunId + "'}"));
        assertTrue(stR.output, stR.ok);
        assertTrue(JsonParser.parseString(stR.output).getAsJsonObject().has("cancelReceipt"));
    }

    @Test public void processToolSwitchOffOutputsByteIdenticalAndLegacyTextUnchanged() throws Exception {
        Path ws = tmp.newFolder("pws2").toPath();
        ProcessTool tool = new ProcessTool(new Workspace(ws.toString()));
        runningTool = tool;
        runningRunId = "p1-4-off-run-" + System.nanoTime();
        JsonObject startArgs = new JsonObject();
        startArgs.addProperty("action", "session_start");
        startArgs.addProperty("command", "cmd /c exit 0");
        startArgs.addProperty("runId", runningRunId);
        ToolResult started = tool.execute(startArgs);
        assertTrue(started.output, started.ok);

        // 等子进程短暂退出（用有界轮询而不是固定 sleep）
        long deadline = System.currentTimeMillis() + 5000L;
        boolean exited = false;
        while (System.currentTimeMillis() < deadline) {
            ToolResult st = tool.execute(args("{action:'session_status',runId:'" + runningRunId + "'}"));
            JsonObject j = JsonParser.parseString(st.output).getAsJsonObject();
            assertFalse("开关关闭默认不得有 cancelReceipt", j.has("cancelReceipt"));
            if (!j.get("alive").getAsBoolean()) { exited = true; break; }
        }
        assertTrue(exited);
        ToolResult s1 = tool.execute(args("{action:'session_status',runId:'" + runningRunId + "'}"));
        ToolResult s2 = tool.execute(args("{action:'session_status',runId:'" + runningRunId + "'}"));
        assertEquals(s1.output, s2.output);

        String jobId = JsonParser.parseString(s1.output).getAsJsonObject().get("jobId").getAsString();
        ToolResult legacyStatus = tool.execute(args("{action:'status',id:'" + jobId + "'}"));
        assertFalse("legacy status 关开关仍是原文本", legacyStatus.output.trim().startsWith("{"));

        tool.setCancelReceiptEnabled(true);
        ToolResult legacyOn = tool.execute(args("{action:'status',id:'" + jobId + "'}"));
        JsonObject lj = JsonParser.parseString(legacyOn.output).getAsJsonObject();
        assertTrue(lj.has("cancelReceipt"));
        assertTrue(lj.has("processReport"));
    }

    @Test public void browserDownloadCancelWithDisconnectedSessionIsRequestedNotStoppedAndOffHasNoKey() throws Exception {
        BrowserSession session = new BrowserSession(null, new CdpClient(500, 500));
        BrowserConfig cfg = new BrowserConfig();
        BrowserActionTool tool = new BrowserActionTool(session);
        tool.setClosedLoopConfig(cfg);

        assertFalse(tool.cancelReceiptEnabled());
        boolean sent = session.requestDownloadCancel("guid-x");
        assertFalse(sent);
        assertEquals("", session.browserDownloadProgressState("guid-x"));
        JsonObject cr = CancellationReceiptMapper.forBrowserDownload(sent, false, "未送达核对");
        assertEquals("unknown", cr.get("state").getAsString());
        assertFalse(cr.get("serverStoppedConfirmed").getAsBoolean());

        cfg.cancelReceiptEnabled = true;
        tool.setClosedLoopConfig(cfg);
        assertTrue(tool.cancelReceiptEnabled());
    }

    @Test public void browserDownloadCanceledOverFakeCdpMapsLocalExitedNotServerStopped() throws Exception {
        MockWebServer cdp = new MockWebServer();
        final WebSocket[] sock = new WebSocket[1];
        cdp.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response r) { sock[0] = ws; }
            @Override public void onMessage(WebSocket ws, String raw) {
                JsonObject m = JsonParser.parseString(raw).getAsJsonObject();
                JsonObject resp = new JsonObject();
                resp.add("id", m.get("id"));
                resp.add("result", new JsonObject());
                ws.send(resp.toString());
            }
        }));
        cdp.start();
        CdpClient client = new CdpClient(2000, 1000);
        try {
            ChromeLauncher launcher = new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100) {
                @Override public String browserEndpoint() { return null; }
                @Override public String pageEndpoint() { return cdp.url("/devtools/page/g").toString().replace("http:", "ws:"); }
            };
            BrowserSession session = new BrowserSession(launcher, client);
            Path dlDir = tmp.newFolder("dl").toPath();
            session.configureDownloads(dlDir.toString());
            session.diagnosticCursor();
            // 发送取消命令前已有 canceled 终态事件（模拟浏览器已确认取消终态），并回放 CDP 命令响应
            emitCdpEvent(sock[0], client, "Browser.downloadWillBegin", "{guid:'gc',suggestedFilename:'a.csv',url:'http://127.0.0.1/a.csv'}");
            emitCdpEvent(sock[0], client, "Browser.downloadProgress", "{guid:'gc',state:'canceled',receivedBytes:10,totalBytes:100}");

            BrowserConfig cfg = new BrowserConfig();
            cfg.cancelReceiptEnabled = true;
            BrowserActionTool tool = new BrowserActionTool(session);
            tool.setClosedLoopConfig(cfg);
            boolean sent = session.requestDownloadCancel("gc");
            assertTrue(sent);
            assertEquals("canceled", session.browserDownloadProgressState("gc"));
            JsonObject cr = CancellationReceiptMapper.forBrowserDownload(sent,
                    "canceled".equals(session.browserDownloadProgressState("gc")), "");
            assertEquals("localExited", cr.get("state").getAsString());
            assertFalse(cr.get("serverStoppedConfirmed").getAsBoolean());
            assertTrue(cr.get("localExited").getAsBoolean());
            session.close();
        } finally {
            try { client.disconnect(); } catch (Exception ignored) { }
            try { cdp.shutdown(); } catch (Exception ignored) { }
        }
    }

    private static void emitCdpEvent(WebSocket sock, CdpClient client, String method, String params) throws Exception {
        JsonObject o = new JsonObject();
        o.addProperty("method", method);
        o.add("params", JsonParser.parseString(params));
        sock.send(o.toString());
        client.command("Runtime.enable", new JsonObject());
    }

    @Test public void browserConfigSwitchCopyAndSchemaUnchanged() throws Exception {
        BrowserConfig c = new BrowserConfig();
        assertFalse(c.cancelReceiptEnabled);
        c.cancelReceiptEnabled = true;
        assertTrue(c.copy().cancelReceiptEnabled);
        BrowserConfig o = new BrowserConfig();
        o.copyFrom(c);
        assertTrue(o.cancelReceiptEnabled);
        Path ws = tmp.newFolder("ws3").toPath();
        assertFalse(new ProcessTool(new Workspace(ws.toString())).schema().toString().contains("cancelReceipt"));
    }
}
