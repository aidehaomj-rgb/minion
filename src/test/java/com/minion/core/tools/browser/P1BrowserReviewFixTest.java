package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** P1 总审返工测试（browser 侧）：坐标单次确认/无人值守/越界、targetPath 页签隔离、审计新标签、help 可发现性。 */
public class P1BrowserReviewFixTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static RealChrome chrome;
    private BrowserManager chromeManager;

    @BeforeClass public static void startChrome() throws Exception {
        chrome = RealChrome.start();
    }

    @AfterClass public static void stopChrome() {
        if (chrome != null) chrome.close();
    }

    @org.junit.After public void stopManagerIfAny() {
        if (chromeManager != null) try { chromeManager.shutdown(); } catch (Exception ignored) { }
    }

    private static JsonObject args(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    private static class CoordSimSession extends BrowserSession {
        BrowserConfig config = new BrowserConfig();
        int visualCalls;
        int[] bounds = new int[]{800, 600};
        boolean dangerous;
        boolean visualTargetThrows;

        CoordSimSession() { super(null, new CdpClient(100, 100)); }
        @Override public void adoptConfig(BrowserConfig c) { super.adoptConfig(c); if (c != null) this.config = c; }

        @Override public String currentTabId() { return "coord-tab"; }

        @Override public int[] visualImageBounds() { return bounds; }

        @Override public JsonObject visualTarget(JsonObject a) throws IOException {
            if (visualTargetThrows) throw new IOException("视觉动作参数 x 超出观察范围；未执行");
            JsonObject t = new JsonObject();
            t.addProperty("x", a.get("x").getAsDouble());
            t.addProperty("y", a.get("y").getAsDouble());
            t.addProperty("observationId", "obs-1");
            t.addProperty("pageVersion", "v1");
            return t;
        }

        @Override public JsonObject dangerProbeAt(double x, double y) {
            JsonObject p = new JsonObject();
            p.addProperty("executed", true);
            if (dangerous) { p.addProperty("hitText", "删除"); p.addProperty("hitSelector", ""); p.addProperty("text", "删除记录"); }
            return p;
        }

        @Override public JsonObject visualAction(String action, JsonObject a) {
            visualCalls++;
            JsonObject o = new JsonObject();
            o.addProperty("status", "passed");
            o.addProperty("action", action);
            return o;
        }
    }

    private BrowserActionTool coordTool(CoordSimSession s, ConfirmGate gate) {
        BrowserManager mgr = BrowserManager.ofSession(s);
        BrowserConfig cfg = s.config != null ? s.config : new BrowserConfig();
        cfg.coordinateFallbackEnabled = true;
        s.adoptConfig(cfg);
        BrowserActionTool t = new BrowserActionTool(mgr, null, null, gate);
        t.setClosedLoopConfig(cfg);
        return t;
    }

    private static JsonObject coordArgs(String extra) {
        return args("{action:'click',allowCoordinate:true,x:40,y:60,userConfirmed:true" + (extra == null ? "" : extra) + "}");
    }

    @Test public void coordinateFallbackInteractiveConfirmsExactlyOnceAndSendsOneClick() throws Exception {
        Path gdir = tmp.newFolder("cf-g").toPath();

        // 普通坐标目标：恰好一次确认卡
        CoordSimSession s1 = new CoordSimSession();
        FakeConfirmUi ui1 = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        BrowserActionTool t1 = coordTool(s1, new ConfirmGate(Config.load(gdir.resolve("c1")), ui1));
        ToolResult r1 = t1.execute(coordArgs(""));
        assertTrue(r1.output, r1.ok);
        assertEquals("普通坐标兜底必须恰好询问一次", 1, ui1.asked.size());
        assertEquals(1, s1.visualCalls);
        assertTrue(JsonParser.parseString(r1.output).getAsJsonObject().has("coordinateEvidence"));

        // 命中危险字样的坐标目标：仍然只有一张卡（合并了原先危险卡前的那张重复卡）
        CoordSimSession s2 = new CoordSimSession();
        s2.dangerous = true;
        FakeConfirmUi ui2 = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        BrowserActionTool t2 = coordTool(s2, new ConfirmGate(Config.load(gdir.resolve("c2")), ui2));
        ToolResult r2 = t2.execute(coordArgs(""));
        assertTrue(r2.output, r2.ok);
        assertEquals("危险坐标兜底同样只弹一张确认卡，不得双弹", 1, ui2.asked.size());
        assertEquals(1, s2.visualCalls);

        // 用户拒绝：一次询问、零派发、noSideEffect=true
        CoordSimSession s3 = new CoordSimSession();
        FakeConfirmUi ui3 = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        BrowserActionTool t3 = coordTool(s3, new ConfirmGate(Config.load(gdir.resolve("c3")), ui3));
        ToolResult r3 = t3.execute(coordArgs(""));
        assertFalse(r3.ok);
        assertEquals(1, ui3.asked.size());
        assertEquals(0, s3.visualCalls);
        assertTrue(r3.noSideEffect);
    }

    @Test public void coordinateFallbackUnattendedNeverShowsGuiCardAndNeverClicks() throws Exception {
        Config interactiveCfg = Config.load(tmp.newFolder("unatt-cfg").toPath());
        assertFalse("默认应为非自动批准交互模式", "full".equals(interactiveCfg.permissionMode()) || interactiveCfg.confirmSkip());
        CoordSimSession s = new CoordSimSession();
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        BrowserActionTool tool = coordTool(s, new ConfirmGate(interactiveCfg, ui));

        ToolResult unattendedConfirmed = BrowserUnattended.within(() -> tool.execute(coordArgs("")));
        assertFalse(unattendedConfirmed.ok);
        assertEquals("无人值守非自动批准作用域绝不弹 GUI 确认卡", 0, ui.asked.size());
        assertEquals(0, s.visualCalls);
        assertTrue(unattendedConfirmed.noSideEffect);

        ToolResult unattendedNoFlag = BrowserUnattended.within(() ->
                tool.execute(args("{action:'click',allowCoordinate:true,x:40,y:60}")));
        assertFalse(unattendedNoFlag.ok);
        assertEquals(0, ui.asked.size());
        assertEquals(0, s.visualCalls);
        assertTrue(unattendedNoFlag.noSideEffect);
    }

    @Test public void coordinateFallbackOutOfRangeAndInvalidCoordinatesAreNoSideEffect() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        CoordSimSession s = new CoordSimSession();
        BrowserActionTool tool = coordTool(s, new ConfirmGate(Config.load(tmp.newFolder("oob-cfg").toPath()), ui));

        int[] badCoords = {-1, 801, 900};
        for (int x : badCoords) {
            ToolResult r = tool.execute(args("{action:'click',allowCoordinate:true,x:" + x + ",y:20,userConfirmed:true}"));
            assertFalse(r.ok);
            assertTrue("越界坐标必须 noSideEffect=true: " + r.output, r.noSideEffect);
            assertEquals("invalid_coordinate", JsonParser.parseString(r.output).getAsJsonObject().get("errorCode").getAsString());
            assertEquals(0, s.visualCalls);
        }
        // 非整数与负 y
        assertTrue(tool.execute(args("{action:'click',allowCoordinate:true,x:40.5,y:60,userConfirmed:true}")).noSideEffect);
        assertTrue(tool.execute(args("{action:'click',allowCoordinate:true,x:40,y:-2,userConfirmed:true}")).noSideEffect);
        assertEquals(0, s.visualCalls);
        assertEquals("坐标预检失败发生在确认卡之前", 0, ui.asked.size());

        // visualTarget 自身抛 visualInt 越界 IOException 时也归为 noSideEffect=true（pre-dispatch 捕获）
        s.bounds = null;
        s.visualTargetThrows = true;
        ToolResult vtFail = tool.execute(args("{action:'click',allowCoordinate:true,x:40,y:60,userConfirmed:true}"));
        assertFalse(vtFail.ok);
        assertTrue(vtFail.noSideEffect);
        assertEquals("invalid_coordinate", JsonParser.parseString(vtFail.output).getAsJsonObject().get("errorCode").getAsString());
        assertEquals(0, s.visualCalls);
    }

    private static class TwoTabSimSession extends BrowserSession {
        BrowserConfig config = new BrowserConfig();
        String sharedDefaultTab = "tab-S";
        String probeScopeTab;
        String lastProbeTargetId;
        boolean inOuterCall;

        TwoTabSimSession() { super(null, new CdpClient(100, 100)); }
        @Override public void adoptConfig(BrowserConfig c) { super.adoptConfig(c); if (c != null) this.config = c; }

        @Override public String currentTabId() {
            return probeScopeTab != null ? probeScopeTab : (inOuterCall ? "tab-T" : sharedDefaultTab);
        }

        @Override public <T> T asToolOwner(String ownerKey, java.util.concurrent.Callable<T> call) throws IOException {
            boolean prev = inOuterCall;
            inOuterCall = true;
            try { return super.asToolOwner(ownerKey, call); }
            finally { inOuterCall = prev; }
        }

        @Override public <T> T callOnTargetTab(String targetId, String ownerKey, TabCall<T> call) throws IOException {
            String prevProbe = probeScopeTab;
            String prevDefault = sharedDefaultTab;
            probeScopeTab = targetId;
            lastProbeTargetId = targetId;
            try { return call.run(); }
            finally {
                probeScopeTab = prevProbe;
                sharedDefaultTab = prevDefault;
            }
        }

        @Override synchronized String inspect(String expression) throws IOException {
            String active = currentTabId();
            if (expression.contains("openShadowChain")) {
                JsonObject o = new JsonObject();
                if ("tab-T".equals(active)) {
                    o.addProperty("matches", 1);
                    o.add("openShadowChain", new com.google.gson.JsonArray());
                    o.getAsJsonArray("openShadowChain").add("div#host-T");
                } else {
                    o.addProperty("matches", 1);
                    o.add("openShadowChain", new com.google.gson.JsonArray());
                    o.getAsJsonArray("openShadowChain").add("div#host-S");
                }
                return o.toString();
            }
            if (expression.contains("e.click();")) {
                JsonObject okClick = new JsonObject(); okClick.addProperty("executed", true); return okClick.toString();
            }
            JsonObject o = new JsonObject();
            o.addProperty("pageVersion", "v1");
            o.addProperty("visible", true);
            o.addProperty("interactive", true);
            o.addProperty("matches", 1);
            o.addProperty("disabled", false);
            o.addProperty("authRequired", false);
            o.addProperty("text", "anchor");
            o.addProperty("url", "http://127.0.0.1/" + active);
            return o.toString();
        }
    }

    @Test public void targetPathProbesActualDedicatedTabTNotSharedDefaultSAndRestoresCur() throws Exception {
        TwoTabSimSession s = new TwoTabSimSession();
        s.config.targetPathEnabled = true;
        s.adoptConfig(s.config);
        BrowserActionTool tool = new BrowserActionTool(s);
        tool.setClosedLoopConfig(s.config);

        ToolResult r = tool.execute(args("{action:'click',selector:'#item',targetId:'tab-T',expectedVersion:'v1',receiptSelector:'#done',timeoutMs:500}"));
        assertTrue(r.output, r.ok);
        JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
        assertTrue(j.has("targetPath"));
        JsonObject tp = j.getAsJsonObject("targetPath");
        assertEquals("targetPath.targetId 必须来自实际执行页 T 而不是共享默认页 S", "tab-T", tp.get("targetId").getAsString());
        assertEquals("tab-T", s.lastProbeTargetId);
        String chain = tp.getAsJsonArray("openShadowChain").toString();
        assertTrue(chain.contains("div#host-T"));
        assertFalse("不得探测共享页 S 的 DOM", chain.contains("div#host-S"));
        assertEquals("探测结束后当前默认页状态不被污染", "tab-S", s.currentTabId());

        // 无 selector 且无 ref 的坐标兜底动作：不拿空 selector 探测乱塞 targetPath
        CoordSimSession cs = new CoordSimSession();
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        BrowserActionTool ct = coordTool(cs, new ConfirmGate(Config.load(tmp.newFolder("tp-none-cfg").toPath()), ui));
        cs.config.targetPathEnabled = true;
        ct.setClosedLoopConfig(cs.config);
        ToolResult cr = ct.execute(coordArgs(""));
        assertTrue(cr.output, cr.ok);
        assertFalse("无 selector/ref 动作不得附加空探测 targetPath", JsonParser.parseString(cr.output).getAsJsonObject().has("targetPath"));
    }

    @Test public void helpTopicsExposeCoordinateFallbackAndNewReceiptSemantics() throws Exception {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        ToolResult help = tool.execute(args("{action:'help',topic:'all'}"));
        assertTrue(help.ok);
        String all = JsonParser.parseString(help.output).getAsJsonObject().get("help").getAsString();
        String[] must = {"allowCoordinate", "coordinateFallbackEnabled", "imageWidth", "imageHeight", "userConfirmed=true",
                "invalid_coordinate", "targetPath", "openShadowChain", "errorCode", "ambiguousTarget", "crossOriginFrame",
                "not_found", "stale", "fileReceipt", "terminalState", "sizeStable", "hashSkipped", "size_limit",
                "see_files_array", "hashFileCount", "page_receipt_not_server_content_hash", "tabAudit", "global_recent",
                "rebind", "destroyed", "cancelReceipt", "requested", "driverAck", "localExited", "remoteConfirmed",
                "unknown", "descendantPossible", "serverStoppedConfirmed"};
        for (String key : must) assertTrue("help all 缺少说明词: " + key, all.contains(key));

        // ProcessTool help 与开启回执 hint 也可发现五档说明
        Path wsDir = tmp.newFolder("proc-help-ws").toPath();
        com.minion.core.tools.dev.ProcessTool pt = new com.minion.core.tools.dev.ProcessTool(new Workspace(wsDir.toString()));
        ToolResult ph = pt.execute(args("{action:'help'}"));
        assertTrue(ph.output, ph.ok);
        assertTrue(ph.output.contains("cancelReceipt"));
        assertTrue(ph.output.contains("descendantPossible"));
        assertTrue(ph.output.contains("localExited"));
        assertFalse("ProcessTool schema 不得新增 cancelReceipt 属性", pt.schema().toString().contains("\"cancelReceipt\""));
    }

    @Test public void auditLabelsRebindSwitchToSharedAndDestroyedExternalCloseAndScopeField() throws Exception {
        Path wsPath = tmp.newFolder("audit-lbl-ws").toPath();
        chromeManager = chrome.manager(tmp.newFolder("audit-lbl-mgr").toPath());
        BrowserConfig cfg = chromeManager.config();
        cfg.tabAuditEnabled = true;
        cfg.tabLeaseAutoCreate = true;
        BrowserSession s = chromeManager.session();
        s.adoptConfig(cfg);
        TabAuditJournal.shared().clear();

        // 确保共享默认页 current 非空
        String t1 = s.createTab("about:blank");
        String sharedId = s.sharedDefaultTabId();
        assertNotNull(sharedId);
        assertFalse(sharedId.isEmpty());

        // 严格隔离（默认）：显式绑到共用默认页 = 显式认领，租约跟到那一页，旧页让出并记 releaseReason=rebind
        String owner = "audit-owner-rebind";
        s.leases().bind(owner, t1);
        BrowserTabHandle h = new BrowserTabHandle();
        h.own(owner);
        h.bind(t1);
        s.bindHandleAndLease(h, sharedId);
        assertEquals("认领后租约在共用默认页上", owner, s.leases().ownerOf(sharedId));
        assertNull("旧页租约让出", s.leases().ownerOf(t1));

        // followLease 分支也走一次（独占私有方法，反射触发）：严格隔离下别人的租约页挡回去；回退开关下切共用默认页记 rebind
        String t3 = s.createTab("about:blank");
        String owner2 = "audit-owner-followlease";
        s.leases().bind(owner2, t3);
        BrowserTabHandle h2 = new BrowserTabHandle();
        h2.own(owner2);
        h2.bind(sharedId);
        Method fl = BrowserSession.class.getDeclaredMethod("followLease", BrowserTabHandle.class);
        fl.setAccessible(true);
        try {
            fl.invoke(s, h2);
            fail("严格隔离：followLease 不能跟到别的对话的租约页上");
        } catch (java.lang.reflect.InvocationTargetException refused) {
            assertTrue(String.valueOf(refused.getCause()), refused.getCause() instanceof BrowserSession.LeaseRefusal);
        }
        assertEquals("被挡回去之后 owner2 的租约没动", owner2, s.leases().ownerOf(t3));
        assertEquals("owner 的租约没被动", owner, s.leases().ownerOf(sharedId));

        cfg.tabLeaseEnforced = false;   // 回退开关：老口径——共用默认页不登记成个人租约，原来的租约记 rebind 放开
        h2.bind(s.sharedDefaultTabId());
        fl.invoke(s, h2);
        cfg.tabLeaseEnforced = true;

        boolean rebindBindHandle = false, rebindFollowLease = false;
        for (TabAuditJournal.Entry e : TabAuditJournal.shared().snapshot()) {
            if ("release".equals(e.eventType) && "rebind".equals(e.releaseReason)) {
                if (owner.equals(e.ownerKey) && t1.equals(e.targetId)) rebindBindHandle = true;
                if (owner2.equals(e.ownerKey) && t3.equals(e.targetId)) rebindFollowLease = true;
            }
        }
        assertTrue("bindHandleAndLease 认领共用默认页、旧页让出必须记 releaseReason=rebind", rebindBindHandle);
        assertTrue("followLease 切共享默认页必须记 releaseReason=rebind", rebindFollowLease);

        // 租约指向的页签在浏览器中已被外部关闭销毁（非 closeTab 手动释放），liveLeasedTab 应释放并记 destroyed
        String t2 = "external-destroyed-target-" + System.nanoTime();
        String owner3 = "audit-owner-destroyed";
        s.leases().bind(owner3, t2);
        Method live = BrowserSession.class.getDeclaredMethod("liveLeasedTab", String.class);
        live.setAccessible(true);
        Object leased = live.invoke(s, owner3);
        assertNull("不存在的租约页应清理租约返回 null", leased);
        boolean destroyedRecorded = false;
        for (TabAuditJournal.Entry e : TabAuditJournal.shared().snapshot()) {
            if ("release".equals(e.eventType) && t2.equals(e.targetId) && "destroyed".equals(e.releaseReason)) destroyedRecorded = true;
        }
        assertTrue("页签外部销毁释放原因必须记为 destroyed: " + TabAuditJournal.shared().recentJson(20), destroyedRecorded);

        BrowserActionTool tool = new BrowserActionTool(chromeManager, new Workspace(wsPath.toString()), h, null);
        ToolResult st = tool.execute(args("{action:'status'}"));
        assertTrue(st.output, st.ok);
        JsonObject sj = JsonParser.parseString(st.output).getAsJsonObject();
        assertEquals("global_recent", sj.get("tabAuditScope").getAsString());
        assertTrue(sj.has("tabAudit"));
    }
}
