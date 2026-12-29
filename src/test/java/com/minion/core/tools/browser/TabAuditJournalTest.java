package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** P1-1 页签归属审计（默认关）：无头真实 Chrome + 回环夹具，驱动真实 BrowserSession 与 BrowserActionTool.execute。 */
public class TabAuditJournalTest {
    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private BrowserManager manager;
    private BrowserConfig cfg;
    private Workspace workspace;
    private ConfirmGate gate;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    @Before public void setUp() throws Exception {
        manager = chrome.manager(tmp.newFolder("aud").toPath());
        cfg = manager.config();
        cfg.tabLeaseAutoCreate = false;
        workspace = new Workspace(tmp.newFolder("ws").toPath().toString());
        gate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), new FakeConfirmUi(com.minion.core.tools.confirm.ConfirmUi.Decision.APPROVE));
        TabAuditJournal.shared().clear();
    }

    @After public void tearDown() throws Exception {
        TabAuditJournal.shared().clear();
        if (manager != null) {
            try { manager.shutdown(); } catch (Exception ignored) { }
        }
    }

    private static JsonObject json(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) o.addProperty(kv[i], kv[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        assertTrue("应为 JSON: " + r.output, r.output != null && r.output.trim().startsWith("{"));
        return JsonParser.parseString(r.output).getAsJsonObject();
    }

    private BrowserSession session() {
        BrowserSession s = manager.session();
        s.adoptConfig(cfg);
        return s;
    }

    private BrowserActionTool tool(BrowserTabHandle h) {
        return new BrowserActionTool(manager, workspace, h, gate);
    }

    private BrowserTabHandle newBoundHandle(String owner, String pagePath) throws Exception {
        BrowserTabHandle h = new BrowserTabHandle();
        h.own(owner);
        String tid = session().createTab(fixtures.url(pagePath == null ? "/danger.html" : pagePath));
        assertFalse(tid.isEmpty());
        session().bindHandleAndLease(h, tid);   // 严格隔离：绕过租约表直接 h.bind 的页签，下一次调用会被挡回去；显式认领走这里
        return h;
    }

    private JsonObject status(BrowserActionTool tool) throws Exception {
        ToolResult r = tool.execute(json("action", "status"));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    private ToolResult clickSave(BrowserActionTool tool, String targetId) throws Exception {
        JsonObject st = status(tool);
        String version = st.getAsJsonObject("page").get("pageVersion").getAsString();
        JsonObject args = json("action", "click", "selector", "#save", "targetId", targetId,
                "receiptSelector", "#status", "receiptText", "点了保存", "expectedVersion", version, "timeoutMs", "3000");
        return tool.execute(args);
    }

    @Test public void twoSessionsStatusAuditSeparatedOwnersAndTargets() throws Exception {
        cfg.tabAuditEnabled = true;
        BrowserTabHandle a = newBoundHandle("sess-A", "/danger.html?who=A");
        BrowserTabHandle b = newBoundHandle("sess-B", "/danger.html?who=B");
        BrowserActionTool ta = tool(a), tb = tool(b);
        ToolResult ra = clickSave(ta, a.targetId());
        assertTrue(ra.output, ra.ok);
        ToolResult rb = clickSave(tb, b.targetId());
        assertTrue(rb.output, rb.ok);

        JsonObject stA = status(ta);
        assertTrue(stA.has("tabAudit"));
        assertTrue(stA.get("tabAuditTotal").getAsLong() >= 2);
        assertTrue(stA.getAsJsonArray("tabAudit").size() >= 2 && stA.getAsJsonArray("tabAudit").size() <= 50);

        boolean aWriteOnA = false, aWriteOnB = false, bWriteOnB = false;
        for (TabAuditJournal.Entry e : TabAuditJournal.shared().snapshot()) {
            if ("write_action".equals(e.eventType)) {
                if ("sess-A".equals(e.ownerKey) && a.targetId().equals(e.targetId)) aWriteOnA = true;
                if ("sess-A".equals(e.ownerKey) && b.targetId().equals(e.targetId)) aWriteOnB = true;
                if ("sess-B".equals(e.ownerKey) && b.targetId().equals(e.targetId)) bWriteOnB = true;
            }
        }
        assertTrue(aWriteOnA);
        assertFalse("会话 A 的写动作不得记在 B 页签名下", aWriteOnB);
        assertTrue(bWriteOnB);
    }

    @Test public void releaseReasonsTimeoutSteerCompletedRecordedExactly() throws Exception {
        cfg.tabAuditEnabled = true;
        BrowserTabHandle h = newBoundHandle("owner-reason", "/danger.html");
        String[] reasons = {"timeout", "steer", "completed", "manual"};
        for (String reason : reasons) {
            session().bindHandleAndLease(h, h.targetId());   // 严格隔离：放掉之后要再登记上，句柄才继续算数
            assertTrue(session().releaseOwnedLease("owner-reason", reason));
        }
        session().bindHandleAndLease(h, h.targetId());   // 句柄指回自己名下的页签，再取 status
        JsonObject st = status(tool(h));
        assertTrue(st.has("tabAudit"));
        List<String> recorded = new ArrayList<String>();
        com.google.gson.JsonArray arr = st.getAsJsonArray("tabAudit");
        for (int i = 0; i < arr.size(); i++) {
            JsonObject e = arr.get(i).getAsJsonObject();
            if ("release".equals(e.get("eventType").getAsString())) recorded.add(e.get("releaseReason").getAsString());
        }
        for (String reason : reasons) assertTrue("缺少 releaseReason=" + reason, recorded.contains(reason));
    }

    @Test public void urlMaskedAndSensitiveInputTextNeverRecorded() throws Exception {
        cfg.tabAuditEnabled = true;
        BrowserTabHandle h = newBoundHandle("sess-secret", "/danger.html");
        JsonObject st = status(tool(h));
        String version = st.getAsJsonObject("page").get("pageVersion").getAsString();
        JsonObject click = json("action", "click", "selector", "#save", "targetId", h.targetId(),
                "receiptSelector", "#status", "receiptText", "点了保存", "expectedVersion", version, "timeoutMs", "3000",
                "url", "http://127.0.0.1:8080/submit?token=superSecretToken12345", "text", "绝密正文不要进审计XYZ789");
        ToolResult r = tool(h).execute(click);
        assertTrue(r.output, r.ok);
        String all = TabAuditJournal.shared().recentJson(200).toString();
        assertFalse("不得记录输入正文", all.contains("绝密正文不要进审计XYZ789"));
        assertFalse("URL query 中的敏感 token 必须脱敏", all.contains("superSecretToken12345"));
    }

    @Test public void ringCapacityBoundedWhileCumulativeTotalKeepsGrowing() throws Exception {
        TabAuditJournal j = new TabAuditJournal(500);
        for (int i = 0; i < 620; i++) j.record("write_action", "o" + (i % 4), "s", "P" + (i % 3), "click", "", "d" + i, null);
        assertEquals(500, j.size());
        assertEquals(500, j.snapshot().size());
        assertEquals(620, j.totalCount());
        assertEquals(50, j.recentJson(50).size());
        assertEquals(121, j.snapshot().get(0).seq);
        assertEquals(620, j.snapshot().get(j.snapshot().size() - 1).seq);
    }

    @Test public void defaultSwitchOffWritesNothingAndStatusByteIdenticalBaseline() throws Exception {
        assertFalse(cfg.tabAuditEnabled);
        BrowserTabHandle h = newBoundHandle("sess-off", "/danger.html");
        ToolResult r1 = tool(h).execute(json("action", "status"));
        assertTrue(r1.output, r1.ok);
        assertFalse(r1.output.contains("tabAudit"));
        assertEquals(0, TabAuditJournal.shared().size());
        assertEquals(0, TabAuditJournal.shared().totalCount());
        ToolResult r2 = tool(h).execute(json("action", "status"));
        assertEquals(r1.output, r2.output);
        assertTrue("放租约（句柄随之作废）", session().releaseOwnedLease("sess-off", "manual"));
        assertEquals("审计关着：放租约也不写事件", 0, TabAuditJournal.shared().size());
        assertEquals(0, TabAuditJournal.shared().totalCount());
    }

    @Test public void concurrentRecordingKeepsEntriesWholeAndSeqOrdered() throws Exception {
        cfg.tabAuditEnabled = true;
        int threads = 4, per = 60;
        CountDownLatch start = new CountDownLatch(1);
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int idx = t;
            ts[t] = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        start.await(2, TimeUnit.SECONDS);
                        for (int i = 0; i < per; i++) {
                            TabAuditJournal.shared().record("write_action", "sess-C" + idx, "sess-C" + idx, "P" + (idx % 2), "click", "", "n=" + i, null);
                        }
                    } catch (Exception ignored) { }
                }
            });
            ts[t].start();
        }
        start.countDown();
        for (Thread th : ts) th.join(5000);
        assertTrue(TabAuditJournal.shared().size() <= 500);
        assertEquals(threads * per, TabAuditJournal.shared().totalCount());
        List<TabAuditJournal.Entry> list = TabAuditJournal.shared().snapshot();
        for (int i = 1; i < list.size(); i++) assertTrue(list.get(i).seq > list.get(i - 1).seq);
        for (TabAuditJournal.Entry e : list) assertTrue(e.detail, e.detail.startsWith("n="));
    }

    @Test public void manualTakeoverPauseAndResumeProduceEventsViaProductionAction() throws Exception {
        cfg.tabAuditEnabled = true;
        BrowserTabHandle h = newBoundHandle("sess-A", "/danger.html");
        BrowserSession s = session();
        s.asToolOwner("sess-A", () -> s.switchTab(h.targetId(), null));   // 严格隔离：不带会话号的调用碰不到租约页
        JsonObject pause = s.pauseForUserTakeover("sess-A", h.targetId());
        assertNotNull(pause);
        JsonObject resume = s.resumeFromUserTakeover();
        assertTrue(resume.toString(), resume.has("userTakeoverDone") || resume.toString().contains("ready"));
        List<String> types = new ArrayList<String>();
        for (TabAuditJournal.Entry e : TabAuditJournal.shared().snapshot()) {
            if ("takeover_pause".equals(e.eventType)) types.add(e.eventType + ":" + e.ownerKey);
            if ("takeover_resume".equals(e.eventType)) types.add(e.eventType);
        }
        assertTrue("接管暂停应写 takeover_pause 且带 owner: " + types, types.contains("takeover_pause:sess-A"));
        assertTrue("接管恢复应写 takeover_resume: " + types, types.contains("takeover_resume"));
    }

    @Test public void configCopyCopyFromAndSchemaStayCompatible() throws Exception {
        BrowserConfig c = new BrowserConfig();
        assertFalse(c.tabAuditEnabled);
        c.tabAuditEnabled = true;
        assertTrue(c.copy().tabAuditEnabled);
        BrowserConfig copy = new BrowserConfig();
        copy.copyFrom(c);
        assertTrue(copy.tabAuditEnabled);
        String schema = tool(new BrowserTabHandle()).schema().toString();
        assertFalse(schema.contains("tabAudit"));
    }
}
