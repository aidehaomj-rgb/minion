package com.minion.core.tools;

import com.minion.core.tools.example.ExampleTool;
import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

/** Skill fork must retain the assembled tool instances, not recreate a second execution stack. */
public class SkillForkRegistryTest {
    @Test public void explicitWhitelistReusesAssembledOfficeTool() {
        ToolRegistry parent = new ToolRegistry();
        Tool document = new ExampleTool() {
            @Override public String name() { return "Document"; }
        };
        Tool write = new ExampleTool() {
            @Override public String name() { return "Write"; }
        };
        parent.register(document);
        parent.register(write);
        ToolRegistry fork = SkillTool.forkRegistry(parent, Arrays.asList("document"));
        assertSame(document, fork.get("Document"));
        assertNull(fork.get("Write"));
    }

    @Test public void defaultIsReadOnlyAndNestedOrchestrationIsRemoved() {
        ToolRegistry parent = new ToolRegistry();
        parent.register(new ExampleTool() {
            @Override public String name() { return "Read"; }
        });
        parent.register(new ExampleTool() {
            @Override public String name() { return "Skill"; }
        });
        parent.register(new ExampleTool() {
            @Override public String name() { return "Write"; }
        });
        ToolRegistry fork = SkillTool.forkRegistry(parent, Collections.<String>emptyList());
        assertNotNull(fork.get("Read"));
        assertNull(fork.get("Write"));
        ToolRegistry explicit = SkillTool.forkRegistry(parent, Arrays.asList("Read", "Skill"));
        assertNull("Skill cannot recursively launch an unrestricted skill fork", explicit.get("Skill"));
    }
}
