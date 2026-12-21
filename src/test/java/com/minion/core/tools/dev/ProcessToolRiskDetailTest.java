package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.minion.core.tools.Workspace;
import org.junit.Test;
import static org.junit.Assert.*;

public class ProcessToolRiskDetailTest {
    private final ProcessTool tool=new ProcessTool(new Workspace("."));
    private static JsonObject args(String action,String command){JsonObject o=new JsonObject();o.addProperty("action",action);if(command!=null)o.addProperty("command",command);return o;}
    @Test public void existingHighRiskActionsRemainAndExplainTheirReasons() {
        for(String action:new String[]{"start","stop","clean"})assertTrue(tool.isHighRisk(args(action,"echo ok")));
        assertFalse(tool.isHighRisk(args("list",null)));
        String detail=tool.riskDetail(args("start","p^o^w^e^r^s^h^e^l^l -enc AAAA"));
        assertTrue(detail,detail.contains("PowerShell")||detail.contains("嵌套"));
    }
    @Test public void malformedScalarsFailClosed() {
        JsonObject args=args("start",null);com.google.gson.JsonArray one=new com.google.gson.JsonArray();one.add("echo ok");args.add("command",one);
        assertTrue(tool.isHighRisk(args));assertTrue(tool.riskDetail(args).contains("标量"));
    }
}
