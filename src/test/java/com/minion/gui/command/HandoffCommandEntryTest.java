package com.minion.gui.command;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/** 2.4.46 组合 1：{@code /handoff} 的命令入口（{@link CommandDispatcher}）——接了线就把正文交给会话层，没接线时给一句固定提示。 */
public class HandoffCommandEntryTest {
    private static final String UNWIRED =
            "模型切换与路由：当前环境没有接线的会话，/handoff 在图形界面的会话里查看";

    @Test public void unwiredDispatcherKeepsTheFixedNotice() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        assertEquals(UNWIRED, dispatcher.dispatch(null, "/handoff"));
        assertEquals(UNWIRED, dispatcher.dispatch(null, "/HANDOFF"));
        assertEquals("多余的参数不改变结果", UNWIRED, dispatcher.dispatch(null, "  /handoff   now  "));
    }

    @Test public void wiredDispatcherHandsTheSessionToTheSessionLayer() {
        final Object[] seen = new Object[1];
        final String[] argument = new String[1];
        CommandDispatcher dispatcher = new CommandDispatcher().handoff((h, text) -> {
            seen[0] = h;
            argument[0] = text;
            return "回执:" + (h == null ? "无会话" : "有会话");
        });
        assertEquals("回执:无会话", dispatcher.dispatch(null, "/handoff"));
        assertNull(seen[0]);
        assertEquals("/handoff 没有参数，传进去的是空串", "", argument[0]);
    }

    @Test public void aHandlerThatDeclinesFallsBackToTheFixedNotice() {
        CommandDispatcher dispatcher = new CommandDispatcher().handoff((h, text) -> null);
        assertEquals(UNWIRED, dispatcher.dispatch(null, "/handoff"));
        CommandDispatcher cleared = new CommandDispatcher().handoff((h, text) -> "已接线").handoff(null);
        assertEquals("撤销接线后回到固定提示", UNWIRED, cleared.dispatch(null, "/handoff"));
    }

    @Test public void theCommandIsListedInHelpSoItRunsWhileATaskIsRunning() {
        String help = new CommandDispatcher().dispatch(null, "/help");
        assertTrue("帮助里有 /handoff", help.contains("/handoff"));
        assertTrue("运行中也能立即执行（只读，不打断在途的流）", CommandDispatcher.isDocumented("/handoff"));
        assertTrue(CommandDispatcher.isDocumented("/HANDOFF"));
        List<String[]> catalog = CommandDispatcher.helpCatalog();
        String description = null;
        int found = 0;
        for (String[] entry : catalog) if ("/handoff".equals(entry[0])) { description = entry[1]; found++; }
        assertEquals("命令面板里 /handoff 只出现一次", 1, found);
        assertNotNull("命令面板里有 /handoff", description);
        assertFalse("命令面板的说明不为空", description.trim().isEmpty());
    }
}
