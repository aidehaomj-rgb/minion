package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ActionLedger;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/** BrowserFlowRunner ext=false 基线等价与 readbackTool 支持名单/大小写独立测试。 */
public class BrowserFlowRunnerKimiTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeAction extends BrowserActionTool {
        FakeAction(Workspace ws, Config cfg) {
            super((BrowserManager) null, ws, new BrowserTabHandle(),
                    new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)));
        }
        @Override public boolean isReadOnly(JsonObject args) {
            return args != null && args.has("action") && "ax_snapshot".equals(args.get("action").getAsString());
        }
        @Override public ToolResult execute(JsonObject args) {
            return ToolResult.success("{\"ok\":true,\"text\":\"done\"}");
        }
    }

    private FakeAction tool() throws Exception {
        Path root = tmp.newFolder("ws-" + System.nanoTime()).toPath();
        return new FakeAction(new Workspace(root.toString()), Config.load(root.resolve("cfg-" + System.nanoTime())));
    }

    private static Set<String> keys(JsonObject o) {
        return o.entrySet().stream().map(java.util.Map.Entry::getKey).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    @Test public void extOffWithBoundLedgerMatchesUnboundBaselineAndWritesNoBatchLedger() throws Exception {
        Path dir = tmp.newFolder("ledger").toPath();
        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(dir, "bsid"), "bsid", true, null);
        FakeAction a = tool();
        BrowserFlow flow = BrowserFlow.of("kimi-b-off", "默认等价");
        flow.steps = JsonParser.parseString("[{\"tool\":\"BrowserAction\",\"action\":\"click\"},{\"tool\":\"BrowserAction\",\"action\":\"ax_snapshot\"}]").getAsJsonArray();

        JsonObject withLedger = new BrowserFlowRunner(a, null, aWorkspace(a))
                .bindLedger(ledger, "bsid", 5L).extendedSchema(() -> false).run(flow, null);
        JsonObject baseline = new BrowserFlowRunner(tool(), null, aWorkspace(a))
                .extendedSchema(() -> false).run(flow, null);
        assertEquals("completed", withLedger.get("status").getAsString());
        assertEquals(keys(baseline), keys(withLedger));
        com.google.gson.JsonArray s1 = withLedger.getAsJsonArray("steps");
        com.google.gson.JsonArray s0 = baseline.getAsJsonArray("steps");
        assertEquals(s0.size(), s1.size());
        for (int i = 0; i < s0.size(); i++) {
            JsonObject r1 = s1.get(i).getAsJsonObject();
            assertEquals(keys(s0.get(i).getAsJsonObject()), keys(r1));
            assertFalse(r1.has("actionId"));
            assertFalse(r1.has("actionStatus"));
            assertFalse(r1.has("sendStatus"));
            assertFalse(r1.has("readback"));
        }
        assertEquals(0, ledger.eventsForSession("bsid").size());
    }

    @Test public void boundForExpectCaseInsensitiveAndSupportedNamesDocumented() throws Exception {
        FakeAction a = tool();
        BrowserFlowRunner runner = new BrowserFlowRunner(a, null, aWorkspace(a));
        assertSame(a, runner.boundForExpect("browseraction"));
        assertSame(a, runner.boundForExpect("BROWSERACTION"));
        assertNull(runner.boundForExpect("NotABrowserTool"));

        BrowserFlow f = BrowserFlow.of("kimi-probe", "探针大小写");
        f.steps = JsonParser.parseString("[{\"id\":\"s1\",\"tool\":\"BrowserAction\",\"action\":\"click\","
                + "\"expect\":{\"readbackTool\":\"browseraction\",\"readbackArgs\":{\"action\":\"ax_snapshot\"},\"textContains\":\"done\"}}]").getAsJsonArray();
        JsonObject rep = runner.extendedSchema(() -> true).run(f, null);
        assertEquals("completed", rep.get("status").getAsString());

        BrowserFlow bad = BrowserFlow.of("kimi-probe-bad", "探针未知");
        bad.steps = JsonParser.parseString("[{\"tool\":\"BrowserAction\",\"action\":\"click\",\"expect\":{\"readbackTool\":\"Bogus\",\"textContains\":\"x\"}}]").getAsJsonArray();
        JsonObject badRep = new BrowserFlowRunner(a, null, aWorkspace(a)).extendedSchema(() -> true).run(bad, null);
        String err = badRep.get("error").getAsString();
        assertTrue(err.contains("BrowserScreenshot"));
        assertTrue(err.contains("BrowserDebug"));
        assertTrue(err.contains("BrowserAction"));
    }

    private static Workspace aWorkspace(BrowserActionTool a) {
        try {
            java.lang.reflect.Field f = BrowserActionTool.class.getDeclaredField("workspace");
            f.setAccessible(true);
            return (Workspace) f.get(a);
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
