package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.system.SleepInhibitor;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

/** M4-B：ComputerBatch 活跃执行期间保持防休眠计数，正常 / 异常结束都归零。 */
public class SleepInhibitorComputerBatchTest {
    private static Tool probe(final int[] seen, final boolean fail) {
        return new Tool() {
            @Override public String name() { return "Probe"; }
            @Override public String description() { return "probe"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) {
                seen[0] = SleepInhibitor.shared().activeCount();
                if (fail) throw new IllegalStateException("boom");
                return ToolResult.success("ok");
            }
        };
    }

    private static JsonObject request(String tool) {
        JsonArray steps = new JsonArray();
        JsonObject call = new JsonObject();
        call.addProperty("tool", tool);
        call.add("args", new JsonObject());
        steps.add(call);
        JsonObject request = new JsonObject();
        request.add("steps", steps);
        return request;
    }

    @Test public void batchExecutionHoldsLeaseAndReleasesAfterSuccessAndException() {
        int[] seen = {0};
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        tools.put("Mouse", probe(seen, false));
        ComputerBatch batch = new ComputerBatch(tools, new ComputerUseSession(), timeout -> true, 10);
        assertTrue(batch.execute(request("Mouse")).ok);
        assertTrue("批次步骤执行时应在防休眠持有中，实际=" + seen[0], seen[0] > 0);
        assertEquals("批次结束后必须归零", 0, SleepInhibitor.shared().activeCount());

        seen[0] = 0;
        tools.put("Mouse", probe(seen, true));
        ComputerBatch failing = new ComputerBatch(tools, new ComputerUseSession(), timeout -> true, 10);
        assertFalse(failing.execute(request("Mouse")).ok);
        assertTrue(seen[0] > 0);
        assertEquals("异常路径也必须释放", 0, SleepInhibitor.shared().activeCount());
    }
}
