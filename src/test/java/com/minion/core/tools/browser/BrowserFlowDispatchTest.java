package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@code BrowserAction} 认得四个流程动作（内网浏览器方案 BR16）：flow_list / flow_get / flow_save / flow_run 不会被当成「未知 action」，
 * 缺参数时说清缺什么，列 / 看 / 存不碰页面。只用 BR16 之前就有的入口——在旧代码上编译得过、跑起来是红的（旧代码回「未知 action」）。
 * 不要 Chrome：管理器配的是一个不存在的浏览器路径，这里没有一步走到连接。
 */
public class BrowserFlowDispatchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private BrowserTabHandle handle;
    private BrowserActionTool tool;

    @Before public void setUp() {
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager = new BrowserManager(config);
        handle = new BrowserTabHandle();
        tool = new BrowserActionTool(manager, new Workspace(tmp.getRoot().toString()), handle);
    }

    @After public void tearDown() { manager.shutdown(); }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private List<String> labels() {
        List<String> out = new ArrayList<String>();
        for (String step : handle.recentSteps()) out.add(step.replaceAll(" [0-9.]+s$", ""));
        return out;
    }

    @Test public void theFourFlowActionsAreKnownAndNeverFallThroughToThePage() {
        String[][] cases = {{"flow_get", "flow_get 需要 flowId"}, {"flow_save", "flow_save 需要 flow"}, {"flow_run", "flow_run 需要 flowId"}};
        for (String[] c : cases) {
            ToolResult r = tool.execute(json("action", c[0]));
            assertFalse(c[0] + " → " + r.output, r.output.startsWith("未知 action"));
            assertFalse(c[0] + " → " + r.output, r.ok);
            assertTrue(c[0] + " → " + r.output, r.output.contains(c[1]));
        }
        ToolResult list = tool.execute(json("action", "flow_list"));
        assertFalse(list.output, list.output.startsWith("未知 action"));
        assertTrue(list.output, list.ok);
        JsonObject out = new JsonParser().parse(list.output).getAsJsonObject();
        assertTrue(list.output, out.has("flows") && out.get("flows").isJsonArray() && out.has("dir"));
        assertEquals("只记自己那几条步骤记录，页面上什么都没做",
                Arrays.asList("flow_get ✗", "flow_save ✗", "flow_run ✗", "flow_list ✓"), labels());
    }

    @Test public void theDescriptionAndSchemaNameTheFlowActions() {
        assertTrue("常驻说明精简并指向帮助", tool.description().length() <= 350 && tool.description().contains("help"));
        String description = BrowserActionTool.helpText("flow");
        for (String point : new String[]{"flow_list", "flow_get", "flow_save", "flow_run", "${out}", "${site.origin}", "${snap.snapshotVersion}", "不重试", "userConfirmed=true"})
            assertTrue("流程帮助里要有：" + point, description.contains(point));
        JsonObject properties = tool.schema().getAsJsonObject("properties");
        for (String key : new String[]{"flowId", "flow", "inputs"}) assertTrue("schema 里有 " + key, properties.has(key));
    }
}
