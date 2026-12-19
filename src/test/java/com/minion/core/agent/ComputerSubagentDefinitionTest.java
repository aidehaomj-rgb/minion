package com.minion.core.agent;

import org.junit.Test;

import static org.junit.Assert.*;

public class ComputerSubagentDefinitionTest {
    @Test public void computerAgentHasOnlyDesktopToolsAndARecoveryDiscipline() {
        AgentDefinitions.Definition definition = AgentDefinitions.computer();
        assertEquals("computer", definition.name);
        assertEquals(AgentDefinitions.SOURCE_BUILTIN, definition.source);
        assertEquals(AgentDefinitions.COMPUTER_TOOLS, definition.tools);
        assertTrue(definition.tools.contains("ComputerControl"));
        assertFalse(definition.tools.contains("Bash"));
        assertTrue(definition.systemPrompt.contains("inputTargetId"));
        assertTrue(definition.systemPrompt.contains("applied/not_applied"));
        assertTrue(definition.systemPrompt.contains("UAC"));
        assertTrue(ChildOrchestrationFacade.isComputerType(" Computer "));
        assertFalse(ChildOrchestrationFacade.isComputerType("browser"));
        assertTrue(PromptTemplates.computerDispatchSection().contains("网页优先 browser/CDP"));
    }
}
