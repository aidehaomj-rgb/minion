package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.confirm.ConfirmGate;
import org.junit.Test;
import static org.junit.Assert.*;

public class BashToolSecurityWiringTest {
    @Test public void nonScalarCommandIsHighRisk() {
        BashTool tool=new BashTool(new Workspace("."));
        JsonObject args=new JsonObject();JsonArray one=new JsonArray();one.add("echo safe");args.add("command",one);
        assertTrue(tool.isHighRisk(args));
        args.add("command",JsonParserHolder.OBJECT);assertTrue(tool.isHighRisk(args));
    }
    @Test public void nestedAnalyzersOnlyTighten() {
        assertTrue(BashTool.windowsAnalyzerRisk("cmd /c dir",false));
        assertTrue(BashTool.windowsAnalyzerRisk("powershell -e AAAA",false));
        assertTrue(BashTool.windowsAnalyzerRisk("p^o^w^e^r^s^h^e^l^l -enc AAAA",true));
        assertFalse(BashTool.windowsAnalyzerRisk("echo safe",false));
    }
    private static final class JsonParserHolder {static final com.google.gson.JsonElement OBJECT=com.google.gson.JsonParser.parseString("{}");}
}
