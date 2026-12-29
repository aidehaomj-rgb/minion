package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 阻断分类（规格 35 的 A2）不给失败的动作增加任何浏览器副作用：分类只在调试连接已经通着的时候探页面。
 * 连接没通（刚建好的会话）、或者失败来自发命令之前的静态预检时，只按报错文字归类——不连接、不启动 Chrome、不发命令。
 * 会话用的是路径栏空着的 launcher：真去连接它会替测试启动一个本机 Chrome。
 */
public class BrowserBlockGuideNoConnectTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 只记账的 CDP 替身：连接和每条命令都记下来 */
    private static class RecordingCdp extends CdpClient {
        final List<String> methods = new ArrayList<String>();
        int connects;
        boolean connected;
        RecordingCdp() { super(100, 100); }
        @Override public void connect(String wsUrl) { connects++; connected = true; }
        @Override public boolean isConnected() { return connected; }
        @Override public JsonObject command(String method, JsonObject params) { methods.add(method); return new JsonObject(); }
    }

    private RecordingCdp cdp;
    private BrowserActionTool tool;

    @Before public void setUp() throws Exception {
        cdp = new RecordingCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 100), cdp);
        session.setPolicy(BrowserPolicy.parse("http://127.0.0.1:1", "", ""));
        BrowserManager manager = BrowserManager.ofSession(session);
        manager.setFlows(new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows")));
        tool = new BrowserActionTool(manager, new Workspace(tmp.newFolder("ws").toString()), null, null);
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    /** 连接没通的会话上，被站点策略挡回的新页签：结果照旧是拒绝，分类没有去连接浏览器 */
    @Test public void aRefusedActionOnAnUnconnectedSessionDoesNotConnectToClassify() {
        ToolResult refused = tool.execute(json("action", "new_tab", "value", "http://localhost:2/plain.html"));
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("站点策略拒绝"));
        assertEquals("分类不替调用方连接（连接会启动 Chrome、附着模式下还会开页签）", 0, cdp.connects);
        assertEquals("一条命令都没发", 0, cdp.methods.size());
    }

    /** 静态预检拒绝的批次：一步都没发，分类也不发；连接已经通着也一样 */
    @Test public void aPrecheckRefusedBatchStaysFreeOfCommandsEvenWhenConnected() {
        cdp.connected = true;
        JsonArray steps = new JsonArray();
        steps.add(json("action", "wait_text", "value", "done"));
        steps.add(json("action", "clik", "selector", "#a"));
        JsonObject batch = new JsonObject();
        batch.addProperty("action", "batch");
        batch.add("steps", steps);
        ToolResult out = tool.execute(batch);
        assertFalse(out.output, out.ok);
        JsonObject report = new JsonParser().parseString(out.output).getAsJsonObject();
        assertEquals("PRECHECK_REFUSED", report.get("failureClass").getAsString());
        assertEquals("预检拒绝和页面无关：分类不探页面", 0, cdp.methods.size());
        assertFalse(out.output, out.output.contains(BrowserBlockGuide.MARK));
    }
}
