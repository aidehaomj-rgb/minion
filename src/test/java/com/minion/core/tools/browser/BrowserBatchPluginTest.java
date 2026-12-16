package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 浏览器插件建工具时把批量作业的入口一并建出来（内网浏览器方案 BR17）：和本会话那一个 BrowserAction 绑在一起，
 * 上限取 tools.json 的 browser.batchMaxRows / batchRowTimeoutMs / batchRetries；经它真能开跑一批。不要 Chrome：步骤工具是替身。
 * 插件把审计挂在「程序目录」下（测试里就是仓库的 target/），所以建完工具立刻换成自己的临时目录——不往仓库里写东西。
 */
public class BrowserBatchPluginTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private BrowserBatchTool batch;
    private final List<String> trace = new ArrayList<String>();

    @After public void tearDown() throws Exception {
        BrowserBatchRunnerTest.await(() -> BrowserBatches.current() == null, 15000);
        BatchStandIns.tearDown();
        if (manager != null) manager.shutdown();
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private void build(BrowserConfig config, Path ws, BrowserSiteStore sites, BrowserFlowStore store) {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        manager = new BrowserManager(config);
        manager.setSites(sites);
        manager.setFlows(store);
        List<Tool> tools = new BrowserPlugin(config, manager, null).createTools(new ToolContext(new Workspace(ws.toString()), null, null,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui).forSession("sess-plugin")));
        manager.bindAudit(new BrowserAudit(tmp.getRoot().toPath().resolve("audit.jsonl")));
        BrowserActionTool action = null;
        for (Tool t : tools) {
            if (t instanceof BrowserBatchTool) batch = (BrowserBatchTool) t;
            if (t instanceof BrowserActionTool) action = (BrowserActionTool) t;
        }
        assertNotNull("插件建出来的工具里有 BrowserBatch", batch);
        assertNotNull(action);
        assertSame("批量作业用的就是本会话那一个 BrowserAction", action, batch.action());
    }

    @Test public void thePluginMakesTheBatchToolWithTheConfiguredLimits_andItRunsABatch() throws Exception {
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        config.batchMaxRows = 20;
        config.batchRowTimeoutMs = 45000;
        config.batchRetries = 2;
        Path ws = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(ws);
        // 流程和断点都用测试自己的目录（不碰程序目录下共用的那一份）
        BrowserSiteStore sites = new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        BrowserFlowStore store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"), sites);
        build(config, ws, sites, store);
        assertEquals(20, batch.limits().maxRows);
        assertEquals(45000L, batch.limits().rowTimeoutMs);
        assertEquals(2, batch.limits().retries);
        assertEquals("BrowserBatch", batch.name());
        assertTrue("status / list 不改任何东西", batch.isReadOnly(json("action", "status", "batchId", "b-1")) && batch.isReadOnly(json("action", "list")));
        assertFalse(batch.isReadOnly(json("action", "start")));

        // 经插件建的这个工具开跑一批
        BrowserFlow flow = BrowserFlow.of("g", "批量用例");
        BrowserFlow.Input month = new BrowserFlow.Input();
        month.name = "month";
        flow.inputs.add(month);
        flow.steps.add(new JsonParser().parse("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}").getAsJsonObject());
        flow.steps.add(new JsonParser().parse("{\"tool\":\"BrowserScreenshot\",\"path\":\"shot-${month}.png\"}").getAsJsonObject());
        store.save(flow);
        BatchStandIns.reset();
        batch.action().bindFlowTools(new BatchStandIns.Browser(trace), new BatchStandIns.Shot(trace), new BatchStandIns.Debug(trace));
        batch.stateDir(tmp.getRoot().toPath().resolve("batches"));
        StringBuilder tooMany = new StringBuilder("month\n");
        for (int i = 0; i < 21; i++) tooMany.append("r").append(i).append('\n');
        Files.write(ws.resolve("in.csv"), tooMany.toString().getBytes(StandardCharsets.UTF_8));
        ToolResult refused = batch.execute(json("action", "start", "flow", "g", "input", "in.csv", "userConfirmed", true));
        assertFalse(refused.output, refused.ok);        assertTrue("插件给的行数上限管用：" + refused.output, refused.output.contains("超过单批上限 20 行"));
        Files.write(ws.resolve("in.csv"), "month\n01\n02\n03\n".getBytes(StandardCharsets.UTF_8));
        ToolResult started = batch.execute(json("action", "start", "flow", "g", "input", "in.csv", "userConfirmed", true));
        assertTrue(started.output, started.ok);
        String id = new JsonParser().parse(started.output).getAsJsonObject().get("batchId").getAsString();
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        assertEquals("completed", new JsonParser().parse(batch.execute(json("action", "status", "batchId", id)).output).getAsJsonObject().get("status").getAsString());
        assertTrue("断点在换过去的目录里", Files.isRegularFile(tmp.getRoot().toPath().resolve("batches").resolve(id + ".state.json")));
        assertFalse("没有往程序目录（测试里就是仓库的 target/）里写断点", Files.isDirectory(BrowserBatchState.defaultDir()));
    }

    @Test public void theLimitsGivenByToolsJsonAreRespected_byDefaultFiveHundredRows() throws Exception {
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        Path ws = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(ws);
        build(config, ws, new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites")), new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows")));
        assertEquals("默认（方案的值）：500 行、10 分钟、不重试", 500, batch.limits().maxRows);
        assertEquals(600000L, batch.limits().rowTimeoutMs);
        assertEquals(0, batch.limits().retries);
    }
}
