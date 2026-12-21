package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ToolReadOnlyPolicyTest {
    private static JsonObject action(String action) {
        JsonObject args=new JsonObject();
        args.addProperty("action",action);
        return args;
    }

    @Test
    public void networkAndFileReadsAreNotMutationEvidence() {
        assertTrue(ToolExecutionGuard.readOnly("WebFetch",new JsonObject()));
        assertTrue(ToolExecutionGuard.readOnly("Files",action("search")));
        assertTrue(ToolExecutionGuard.readOnly("Files",action("read_chunk")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction",action("text")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction",action("ax_snapshot")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction",action("snapshot")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction",action("scroll_into_view")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction",action("extract_content")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction",action("read_all")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction",action("help")));
        for(String read:new String[]{"ax_find","wait_text","wait_url","wait_gone","tabs","site_list","site_get",
                "flow_list","flow_get","download_status"})assertTrue(read,ToolExecutionGuard.readOnly("BrowserAction",action(read)));
        assertTrue(ToolExecutionGuard.readOnly("BrowserDebug",action("network")));
        assertTrue(ToolExecutionGuard.readOnly("BrowserDebug",action("audit")));
        JsonObject body=action("response_body");body.addProperty("requestId","r1");
        assertTrue(com.minion.core.tools.browser.BrowserDebugTool.readOnlyAction(body)==ToolExecutionGuard.readOnly("BrowserDebug",body));
        JsonArray id=new JsonArray();id.add("r1");body.add("requestId",id);
        assertFalse(com.minion.core.tools.browser.BrowserDebugTool.readOnlyAction(body));
        assertFalse("Guard 必须与 BrowserDebugTool 同样拒绝非标量 requestId",ToolExecutionGuard.readOnly("BrowserDebug",body));
    }

    @Test
    public void writesClicksAndUnknownActionsRemainSideEffecting() {
        assertFalse(ToolExecutionGuard.readOnly("Files",action("delete")));
        assertFalse(ToolExecutionGuard.readOnly("BrowserAction",action("click")));
        assertFalse(ToolExecutionGuard.readOnly("BrowserAction",action("upload")));
        assertFalse(ToolExecutionGuard.readOnly("UnknownTool",action("read")));
    }

    /** P3-5：action / command 是非标量（单元素数组、对象）时不能静默解包成只读，统一 fail-closed。 */
    @Test
    public void nonPrimitiveActionOrCommandFailsClosed() {
        JsonObject arrayAction = new JsonObject();
        JsonArray one = new JsonArray();
        one.add("help");
        arrayAction.add("action", one);
        JsonObject objectAction = new JsonObject();
        objectAction.add("action", JsonParser.parseString("{\"name\":\"help\"}"));
        for (String tool : new String[]{"Files","Browser","BrowserAction","BrowserDebug","Process","RuntimeJobs",
                "Git","Build","Artwork","Chart","Document","SiteSearch","Excel","Knowledge","ArtifactVerification"}) {
            assertFalse(tool + " 单元素数组 action 必须 fail-closed", readOnlyNoThrow(tool, arrayAction));
            assertFalse(tool + " 对象 action 必须 fail-closed", readOnlyNoThrow(tool, objectAction));
        }
        // Excel filter 非标量也不能解包放行
        JsonObject excel = action("read");
        JsonArray filter = new JsonArray();
        filter.add("");
        excel.add("filter", filter);
        assertFalse(readOnlyNoThrow("Excel", excel));

        JsonObject arrayCommand = new JsonObject();
        JsonArray ls = new JsonArray();
        ls.add("ls");
        arrayCommand.add("command", ls);
        assertFalse("Bash command 数组必须 fail-closed", readOnlyNoThrow("Bash", arrayCommand));
        JsonObject objectCommand = new JsonObject();
        objectCommand.add("command", JsonParser.parseString("{\"cmd\":\"ls\"}"));
        assertFalse(readOnlyNoThrow("Bash", objectCommand));
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction", action("help")));
        assertTrue(ToolExecutionGuard.readOnly("Git", action("status")));
    }

    private static boolean readOnlyNoThrow(String tool, JsonObject args) {
        try {
            return ToolExecutionGuard.readOnly(tool, args);
        } catch (RuntimeException unexpected) {
            fail(tool + " 解析非标量参数不应抛异常: " + unexpected);
            return false;
        }
    }
}
