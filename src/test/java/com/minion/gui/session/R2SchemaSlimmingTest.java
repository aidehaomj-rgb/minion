package com.minion.gui.session;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.context.TokenCounter;
import com.minion.core.skills.Skill;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ToolSearchTool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static org.junit.Assert.*;

public class R2SchemaSlimmingTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final ConfirmUi UI=new ConfirmUi(){public Decision ask(String message){return Decision.APPROVE;}};
    @Test public void all87SchemasMeetTheSecondWaveBudget() throws Exception {
        Path jar=tmp.newFolder("jar").toPath();ToolPluginManager plugins=new ToolPluginManager(ToolStore.load(jar));
        SessionManager manager=new SessionManager(UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),plugins,null);
        try {
            SessionHandle handle=manager.createSession(null);for(ToolPlugin plugin:plugins.plugins())plugins.setEnabled(plugin.id(),true);
            List<JsonObject> schemas=handle.loop.registry().schemas();assertEquals(87,schemas.size());
            int total=TokenCounter.estimate(new Gson().toJson(schemas));
            System.out.println("R2_ALL_SCHEMA_TOKENS="+total+" tools="+schemas.size());
            for(JsonObject schema:schemas) {
                JsonObject fn=schema.getAsJsonObject("function");String name=fn.get("name").getAsString();
                int schemaTokens=TokenCounter.estimate(new Gson().toJson(schema));System.out.println("R2_TOOL "+name+"="+schemaTokens+" desc="+fn.get("description").getAsString().length());
                if(Arrays.asList("Document","AgentControl","task","Memory").contains(name)) {
                    int length=fn.get("description").getAsString().length();System.out.println("R2_DESCRIPTION "+name+"="+length);
                    assertTrue(name+" description="+length,length<=320);
                }
            }
            assertTrue("87 工具 Schema 估算须 <=14300，实际 "+total,total<=14300);
            ToolResult documentHelp=handle.loop.registry().get("Document").execute(args("help","pdf"));
            assertTrue(documentHelp.ok&&documentHelp.output.contains("pdf_pages"));
            ToolResult controlHelp=handle.loop.registry().get("AgentControl").execute(args("help","children"));
            assertTrue(controlHelp.ok&&controlHelp.output.contains("child_wait"));
            assertFalse(handle.loop.registry().get("Document").execute(args("help","unknown")).ok);
        } finally {manager.shutdown();plugins.shutdown();}
    }
    @Test public void toolSearchRemembersDiscoveredNamesWithoutChangingItsLegacyConstructor() {
        ToolRegistry registry=new ToolRegistry();registry.register(new Tool(){public String name(){return "Example";}public String description(){return "example search";}
            public JsonObject schema(){return new JsonObject();}public ToolResult execute(JsonObject args){return ToolResult.success("ok");}});
        List<String> remembered=new ArrayList<String>();ToolSearchTool search=new ToolSearchTool(registry,remembered::add);
        JsonObject args=new JsonObject();args.addProperty("query","select:Example");assertTrue(search.execute(args).ok);assertEquals(Arrays.asList("Example"),remembered);
        assertNotNull(new ToolSearchTool(registry).description());
    }
    private static JsonObject args(String action,String topic){JsonObject out=new JsonObject();out.addProperty("action",action);out.addProperty("topic",topic);return out;}
}
