package com.minion.gui.command;

import org.junit.Test;

import static org.junit.Assert.*;

public class ComputerCommandTest {
    @Test public void computerCommandIsLocalAndUsesTheBoundControl() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        assertTrue(dispatcher.dispatch(null, "/computer").contains("未启用"));
        final String[] seen = new String[1];
        dispatcher.computer((handle, parts) -> { seen[0] = String.join("|", parts); return "{\"status\":\"ready\"}"; });
        assertEquals("{\"status\":\"ready\"}", dispatcher.dispatch(null, "/computer status"));
        assertEquals("/computer|status", seen[0]);
        assertTrue(dispatcher.dispatch(null, "/help").contains("/computer"));
    }
}
