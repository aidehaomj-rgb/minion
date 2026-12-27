package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.script.ScriptEngine;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** P1-3 TargetPath / errorCode / 坐标兜底测试：Nashorn DOM + 模拟会话驱动真实 BrowserActionTool.execute。 */
public class TargetPathTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private ScriptEngine engine;

    private static class PathSimSession extends BrowserSession {
        BrowserConfig config = new BrowserConfig();
        String version = "v1";
        boolean clicked;
        int clickActions;
        int visualCalls;
        boolean ambiguous;
        boolean frameThrows;
        ScriptEngine nashorn;
        String pageName = "one";

        String currentTab = "sim-tab-1";

        PathSimSession() { super(null, new CdpClient(100, 100)); }
        @Override public void adoptConfig(BrowserConfig c) { super.adoptConfig(c); if (c != null) this.config = c; }

        @Override public String currentTabId() { return currentTab; }

        @Override public <T> T callOnTargetTab(String targetId, String ownerKey, TabCall<T> call) throws IOException {
            return call.run();
        }

        @Override synchronized String inspect(String expression) throws IOException {
            if (frameThrows) throw new IOException("JS 异常: 跨域或未就绪frame，禁止回退顶层");
            if (expression.contains("openShadowChain") && nashorn != null) {
                try { return String.valueOf(nashorn.eval("JSON.stringify(" + expression + ")")); }
                catch (Exception e) { throw new IOException("nashorn error", e); }
            }
            if (expression.contains("e.click();") || expression.contains("pd.set")) {
                clickActions++; clicked = true; return "{\"executed\":true}";
            }
            boolean done = expression.contains("\"#done\"");
            boolean visible = !done || clicked;
            int matches = done ? (clicked ? 1 : 0) : (ambiguous ? 2 : 1);
            JsonObject o = new JsonObject();
            o.addProperty("pageVersion", version);
            o.addProperty("visible", visible && matches == 1);
            o.addProperty("interactive", visible && matches == 1);
            o.addProperty("matches", matches);
            o.addProperty("disabled", false);
            o.addProperty("authRequired", false);
            o.addProperty("text", done ? (clicked ? "saved" : "") : "anchor");
            o.addProperty("url", "http://127.0.0.1/" + pageName);
            return o.toString();
        }

        @Override public JsonObject visualTarget(JsonObject args) {
            JsonObject t = new JsonObject();
            t.addProperty("x", args.get("x").getAsDouble());
            t.addProperty("y", args.get("y").getAsDouble());
            t.addProperty("observationId", "obs-1");
            t.addProperty("pageVersion", version);
            return t;
        }

        @Override public JsonObject visualAction(String action, JsonObject args) {
            visualCalls++;
            JsonObject o = new JsonObject();
            o.addProperty("status", "passed");
            o.addProperty("action", action);
            return o;
        }
    }

    private PathSimSession session;
    private BrowserConfig cfg;

    @Before public void setUp() {
        session = new PathSimSession();
        cfg = session.config;
        cfg.targetPathEnabled = true;
        cfg.coordinateFallbackEnabled = false;
        session.adoptConfig(cfg);
        TabAuditJournal.shared().clear();
    }

    private static JsonObject args(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    private void nashornDom() throws Exception {
        engine = BrowserDomTestSupport.engine();
        engine.eval(BrowserDomTestSupport.prelude()
                + "var host=E('div',{id:'cardHost'},null,[E('button',{id:'innerBtn',class:'b'},['影子按钮'])]);\n"
                + "var light=E('button',{id:'lightBtn'},['普通按钮']);\n"
                + "var closedHost=E('div',{id:'closedHost'},['封闭宿主']);\n"
                + "var closedRoot=S(closedHost,[E('button',{id:'closedBtn'},['封闭内按钮'])]);\n"
                + "delete closedHost.shadowRoot;\n"
                + "var html=E('html',{},[E('body',{},[host,light,closedHost])]);\n"
                + "var document=D([html]);\n");
        session.nashorn = engine;
    }

    @Test public void openShadowElementTargetPathHasShadowHostAndFrameChain() throws Exception {
        nashornDom();
        JsonObject tp = TargetPathSupport.probeTargetPath(session, "", "#innerBtn", "e9");
        assertEquals(1, tp.getAsJsonArray("openShadowChain").size());
        String hostLabel = tp.getAsJsonArray("openShadowChain").get(0).getAsString();
        assertTrue(hostLabel.contains("div#cardHost") || hostLabel.contains("div"));
        assertEquals("e9", tp.get("ref").getAsString());
        assertTrue(tp.has("observationEpoch"));
        assertTrue(tp.has("targetId"));

        JsonObject tpFrame = TargetPathSupport.probeTargetPath(session, "iframe#f1 >> iframe#f2", "#innerBtn", null);
        assertEquals(2, tpFrame.getAsJsonArray("frameChain").size());
        assertEquals("iframe#f1", tpFrame.getAsJsonArray("frameChain").get(0).getAsString());
    }

    @Test public void lightDomHasEmptyOpenShadowChainAndExecuteReturnsTargetPath() throws Exception {
        nashornDom();
        JsonObject tpLight = TargetPathSupport.probeTargetPath(session, "", "#lightBtn", null);
        assertEquals(0, tpLight.getAsJsonArray("openShadowChain").size());

        BrowserActionTool tool = new BrowserActionTool(session);
        tool.setClosedLoopConfig(cfg);
        ToolResult r = tool.execute(args(
                "{action:'click',selector:'#lightBtn',expectedVersion:'v1',receiptSelector:'#done',receiptText:'saved',timeoutMs:500}"));
        assertTrue(r.output, r.ok);
        JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
        assertTrue(j.has("targetPath"));
        assertTrue(j.getAsJsonObject("targetPath").has("frameChain"));
        assertTrue(j.getAsJsonObject("targetPath").has("openShadowChain"));
        assertEquals(session.observationEpoch(), j.getAsJsonObject("targetPath").get("observationEpoch").getAsLong());
    }

    @Test public void ambiguousFailureReturnsAmbiguousTargetCodeViaExecute() throws Exception {
        session.ambiguous = true;
        BrowserActionTool tool = new BrowserActionTool(session);
        tool.setClosedLoopConfig(cfg);
        ToolResult r = tool.execute(args("{action:'click',selector:'.dup',expectedVersion:'v1',receiptSelector:'#done',receiptText:'saved',timeoutMs:250}"));
        assertFalse(r.ok);
        JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
        assertEquals("ambiguousTarget", j.get("errorCode").getAsString());
        assertEquals("ambiguousTarget", j.get("code").getAsString());
    }

    @Test public void crossOriginOrMissingFrameReturnsCrossOriginFrameCode() throws Exception {
        session.frameThrows = true;
        BrowserActionTool tool = new BrowserActionTool(session);
        tool.setClosedLoopConfig(cfg);
        ToolResult r = tool.execute(args("{action:'click',selector:'#btn',frameSelector:'iframe#cross',expectedVersion:'v1',receiptSelector:'#done',timeoutMs:200}"));
        assertFalse(r.ok);
        JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
        assertEquals("crossOriginFrame", j.get("errorCode").getAsString());
        assertTrue("保留原中文错误文本", j.get("message").getAsString().contains("跨域") || j.get("message").getAsString().contains("frame"));
        assertEquals("crossOriginFrame", TargetPathSupport.classifyErrorCode("frame必须唯一", null));
    }

    @Test public void closedShadowContentIsNotFoundAndNeverPierced() throws Exception {
        nashornDom();
        JsonObject tp = TargetPathSupport.probeTargetPath(session, "", "#closedBtn", null);
        assertEquals(0, tp.get("matches").getAsInt());
        assertEquals(0, tp.getAsJsonArray("openShadowChain").size());
        assertEquals("not_found", TargetPathSupport.classifyErrorCode("元素未找到：#closedBtn", null));

        session.clicked = false;
        PathSimSession s2 = new PathSimSession();
        s2.nashorn = null;
        s2.clicked = false;
        // 让模拟探针对 closedBtn 永远 visible=false / matches=0 模拟不可见节点
        PathSimSession closedSim = new PathSimSession() {
            @Override synchronized String inspect(String expression) throws IOException {
                if (expression.contains("openShadowChain")) return "{\"matches\":0,\"openShadowChain\":[]}";
                if (expression.contains("e.click();")) { clickActions++; return "{\"executed\":true}"; }
                JsonObject o = new JsonObject();
                o.addProperty("pageVersion", "v1"); o.addProperty("visible", false); o.addProperty("interactive", false);
                o.addProperty("matches", 0); o.addProperty("disabled", false); o.addProperty("authRequired", false);
                o.addProperty("text", ""); o.addProperty("url", "http://127.0.0.1/x");
                return o.toString();
            }
        };
        closedSim.config.targetPathEnabled = true;
        closedSim.adoptConfig(closedSim.config);
        BrowserActionTool tool = new BrowserActionTool(closedSim);
        tool.setClosedLoopConfig(closedSim.config);
        ToolResult r = tool.execute(args("{action:'click',selector:'#closedBtn',expectedVersion:'v1',receiptSelector:'#done',receiptText:'ok',timeoutMs:200}"));
        assertFalse(r.ok);
        JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
        assertEquals("not_found", j.get("errorCode").getAsString());
        assertEquals(0, closedSim.clickActions);
    }

    @Test public void defaultSwitchOffAddsNothingAndBaselineOutputUnchanged() throws Exception {
        session.config.targetPathEnabled = false;
        session.adoptConfig(session.config);
        ToolResult r1 = new BrowserActionTool(session).execute(args("{action:'click',selector:'#lightBtn',expectedVersion:'v1',receiptSelector:'#done',receiptText:'saved',timeoutMs:500}"));
        assertTrue(r1.output, r1.ok);
        assertFalse(r1.output.contains("targetPath"));
        assertFalse(r1.output.contains("errorCode"));

        session.ambiguous = true;
        ToolResult f1 = new BrowserActionTool(session).execute(args("{action:'click',selector:'.dup',expectedVersion:'v1',receiptSelector:'#done',timeoutMs:200}"));
        assertFalse(f1.ok);
        assertFalse(f1.output.contains("errorCode"));
    }

    @Test public void staleFailureMapsToStaleCode() throws Exception {
        assertEquals("stale", TargetPathSupport.classifyErrorCode("stale_page: 页面版本改变，请重新观察；未执行", null));
        session.version = "v2";
        BrowserActionTool tool = new BrowserActionTool(session);
        tool.setClosedLoopConfig(cfg);
        ToolResult r = tool.execute(args("{action:'click',selector:'#submit',expectedVersion:'v1',receiptSelector:'#done',receiptText:'saved',timeoutMs:200}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("stale") || r.output.contains("errorCode"));
        assertEquals("stale", JsonParser.parseString(r.output).getAsJsonObject().get("errorCode").getAsString());
    }

    @Test public void coordinateFallbackOffRefusesAllowCoordinateButKeepsBaselineXyClick() throws Exception {
        cfg.coordinateFallbackEnabled = false;
        session.adoptConfig(cfg);
        BrowserActionTool tool = new BrowserActionTool(session);
        tool.setClosedLoopConfig(cfg);
        ToolResult refused = tool.execute(args("{action:'click',selector:'#canvas',allowCoordinate:true,x:40,y:60}"));
        assertFalse(refused.ok);
        assertEquals(0, session.visualCalls);
        assertTrue(refused.output.contains("coordinateFallbackEnabled"));

        // 既有 xy_click 坐标路径保持基线行为不被新开关拦截
        ToolResult xy = tool.execute(args("{action:'xy_click',x:40,y:60}"));
        assertTrue(xy.output, xy.ok);
        assertEquals(1, session.visualCalls);
        assertFalse("基线 xy_click 不附新 coordinateEvidence 字段", xy.output.contains("coordinateEvidence"));
    }

    @Test public void coordinateFallbackRequiresConfirmationAndEpochAndProducesEvidence() throws Exception {
        cfg.coordinateFallbackEnabled = true;
        session.adoptConfig(cfg);
        ConfirmGate approvingGate = new ConfirmGate(Config.load(tmp.newFolder("gate").toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ConfirmGate denyGate = new ConfirmGate(Config.load(tmp.newFolder("gate2").toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT));
        BrowserManager mgr = BrowserManager.ofSession(session);

        BrowserActionTool noGateTool = new BrowserActionTool(session, null);
        noGateTool.setClosedLoopConfig(cfg);
        ToolResult unconfirmed = noGateTool.execute(args("{action:'click',allowCoordinate:true,x:40,y:60}"));
        assertFalse(unconfirmed.ok);
        assertEquals(0, session.visualCalls);
        ToolResult noConfirmFlag = noGateTool.execute(args("{action:'click',allowCoordinate:true,x:40,y:60,userConfirmed:true}"));
        assertFalse(noConfirmFlag.ok);
        assertEquals("坐标兜底无确认通道/未确认时不得派发", 0, session.visualCalls);

        BrowserActionTool tool = new BrowserActionTool(mgr, null, null, approvingGate);
        tool.setClosedLoopConfig(cfg);
        ToolResult stale = tool.execute(args("{action:'click',allowCoordinate:true,x:40,y:60,userConfirmed:true,expectedObservationEpoch:" + (session.observationEpoch() + 99) + "}"));
        assertFalse(stale.ok);
        assertEquals(0, session.visualCalls);

        long epoch = session.observationEpoch();
        ToolResult ok = tool.execute(args("{action:'click',allowCoordinate:true,x:40,y:60,userConfirmed:true,expectedObservationEpoch:" + epoch + "}"));
        assertTrue(ok.output, ok.ok);
        assertEquals(1, session.visualCalls);
        JsonObject j = JsonParser.parseString(ok.output).getAsJsonObject();
        assertTrue(j.has("coordinateEvidence"));
        assertEquals(40.0, j.getAsJsonObject("coordinateEvidence").get("x").getAsDouble(), 0.001);
        assertEquals(60.0, j.getAsJsonObject("coordinateEvidence").get("y").getAsDouble(), 0.001);
        assertTrue(j.getAsJsonObject("coordinateEvidence").has("basis"));

        BrowserActionTool denyTool = new BrowserActionTool(mgr, null, null, denyGate);
        denyTool.setClosedLoopConfig(cfg);
        ToolResult denied = denyTool.execute(args("{action:'click',allowCoordinate:true,x:41,y:61,userConfirmed:true}"));
        assertFalse(denied.ok);
        assertEquals(1, session.visualCalls);
    }
}
