package com.minion.core.tools.mcp;

import com.google.gson.JsonObject;
import com.minion.core.mcp.McpToolInfo;
import org.junit.Test;

import static org.junit.Assert.*;

public class McpReadOnlyClassificationTest {
    @Test public void omittedDestructiveHintDefaultsToDestructive(){
        McpToolInfo info=new McpToolInfo("unknown","unknown",new JsonObject());
        assertTrue(info.destructiveHint);
        assertFalse(info.readOnlyHint);
    }
    @Test public void annotationsAreDisplayOnlyAndNeverGrantPermissionOrConcurrency(){
        JsonObject schema=new JsonObject();
        McpProxyTool read=new McpProxyTool(null,"s",new McpToolInfo(
                "lookup","lookup",schema,true,false,true));
        McpProxyTool write=new McpProxyTool(null,"s",new McpToolInfo(
                "mutate","mutate",schema,true,true,false));
        assertFalse("server readOnlyHint must not bypass ConfirmGate or PLAN", read.isReadOnly(new JsonObject()));
        assertFalse(read.isConcurrencySafe(new JsonObject()));
        assertTrue(read.isHighRisk(new JsonObject()));
        assertFalse(read.isDestructive(new JsonObject()));
        assertFalse(write.isReadOnly(new JsonObject()));
        assertTrue(write.isDestructive(new JsonObject()));
    }
}
