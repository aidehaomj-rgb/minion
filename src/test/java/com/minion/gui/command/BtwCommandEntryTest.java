package com.minion.gui.command;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 组合 A P0-1：{@code /btw} 的命令入口（{@link CommandDispatcher}）——接了线走旁路通道，
 * 没接线 / 开关关掉时逐字回到接线前的占位提示。
 */
public class BtwCommandEntryTest {

    private static final String PLACEHOLDER =
            "旁支提问请使用 task 工具（mode=explore）或 AgentControl side_query：\n/btw 的独立通道随 §8.1 接线";
    private static final String USAGE = "用法: /btw <旁支问题>（不打断主线）";

    @Test public void unwiredDispatcherKeepsTheVerbatimPlaceholder() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        assertEquals("没接线时逐字回到接线前的占位提示", PLACEHOLDER, dispatcher.dispatch(null, "/btw 旁支问题"));
        assertEquals(PLACEHOLDER, dispatcher.dispatch(null, "/旁支 旁支问题"));
        assertEquals(PLACEHOLDER, dispatcher.dispatch(null, "/BTW 旁支问题"));
    }

    @Test public void emptyQuestionGivesTheUsage() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        assertEquals(USAGE, dispatcher.dispatch(null, "/btw"));
        assertEquals(USAGE, dispatcher.dispatch(null, "/btw   "));
        assertEquals(USAGE, dispatcher.dispatch(null, "/旁支"));
    }

    @Test public void wiredDispatcherHandsTheWholeQuestionToTheSideChannel() {
        final String[] seen = new String[2];
        CommandDispatcher dispatcher = new CommandDispatcher().sideConversation((h, question) -> {
            seen[0] = question;
            seen[1] = h == null ? "null" : "session";
            return "旁支问题已发出（不打断主线）：" + question;
        });
        assertEquals("旁支问题已发出（不打断主线）：为什么  这么慢", dispatcher.dispatch(null, "  /btw   为什么  这么慢  "));
        assertEquals("问题原文（去掉首尾空白）交给旁路通道", "为什么  这么慢", seen[0]);
        assertEquals("null", seen[1]);
    }

    @Test public void aHandlerThatDeclinesFallsBackToTheVerbatimPlaceholder() {
        CommandDispatcher dispatcher = new CommandDispatcher().sideConversation((h, question) -> null);
        assertEquals("开关关掉时（处理器返回 null）逐字回到占位提示", PLACEHOLDER, dispatcher.dispatch(null, "/btw 旁支问题"));
        CommandDispatcher cleared = new CommandDispatcher().sideConversation((h, question) -> "已发出")
                .sideConversation(null);
        assertEquals("撤销接线后也回到占位提示", PLACEHOLDER, cleared.dispatch(null, "/btw 旁支问题"));
    }

    @Test public void theCommandIsListedInHelpSoItRunsWhileATaskIsRunning() {
        String help = new CommandDispatcher().dispatch(null, "/help");
        assertTrue("帮助里有 /btw", help.contains("/btw <旁支问题>"));
        assertTrue("运行中也能立即执行", CommandDispatcher.isDocumented("/btw 旁支问题"));
        assertTrue(CommandDispatcher.isDocumented("/BTW"));
        List<String[]> catalog = CommandDispatcher.helpCatalog();
        String description = null;
        for (String[] entry : catalog) if ("/btw".equals(entry[0])) description = entry[1];
        assertNotNull("命令面板里有 /btw", description);
        assertFalse("命令面板的说明不为空", description.trim().isEmpty());
    }
}
