package com.minion.gui.command;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 组合 A P0-2：{@code /effort} 的命令入口（{@link CommandDispatcher}）——接了线就把参数原文交给会话层，
 * 没接线时逐字回到接线前的占位提示。
 */
public class EffortCommandEntryTest {

    private static final String PLACEHOLDER =
            "推理力度切换：请在设置窗口（模型配置）调整 model.reasoningEffort\n当前: 未知";

    @Test public void unwiredDispatcherKeepsTheVerbatimPlaceholder() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        assertEquals("没接线时逐字回到接线前的占位提示", PLACEHOLDER, dispatcher.dispatch(null, "/effort"));
        assertEquals(PLACEHOLDER, dispatcher.dispatch(null, "/effort low"));
        assertEquals(PLACEHOLDER, dispatcher.dispatch(null, "/EFFORT max"));
        assertEquals(PLACEHOLDER, dispatcher.dispatch(null, "  /effort   inherit  "));
    }

    @Test public void wiredDispatcherHandsTheArgumentToTheSessionLayer() {
        final String[] seen = new String[2];
        CommandDispatcher dispatcher = new CommandDispatcher().effort((h, argument) -> {
            seen[0] = argument;
            seen[1] = h == null ? "null" : "session";
            return "回执:" + argument;
        });
        assertEquals("回执:low", dispatcher.dispatch(null, "/effort low"));
        assertEquals("low", seen[0]);
        assertEquals("null", seen[1]);
        assertEquals("不带参数传空串（= 查看当前生效档位）", "回执:", dispatcher.dispatch(null, "/effort"));
        assertEquals("", seen[0]);
        assertEquals("回执:inherit", dispatcher.dispatch(null, "  /effort   inherit  "));
        assertEquals("inherit", seen[0]);
        assertEquals("未知参数也原样交给会话层判定", "回执:turbo", dispatcher.dispatch(null, "/EFFORT turbo"));
        assertEquals("turbo", seen[0]);
    }

    @Test public void aHandlerThatDeclinesFallsBackToTheVerbatimPlaceholder() {
        CommandDispatcher dispatcher = new CommandDispatcher().effort((h, argument) -> null);
        assertEquals("处理器返回 null 时回到占位提示", PLACEHOLDER, dispatcher.dispatch(null, "/effort low"));
        CommandDispatcher cleared = new CommandDispatcher().effort((h, argument) -> "已设为 low")
                .effort(null);
        assertEquals("撤销接线后也回到占位提示", PLACEHOLDER, cleared.dispatch(null, "/effort low"));
    }

    @Test public void theCommandIsListedInHelpSoItRunsWhileATaskIsRunning() {
        String help = new CommandDispatcher().dispatch(null, "/help");
        assertTrue("帮助里有 /effort", help.contains("/effort [low|medium|high|xhigh|max|inherit]"));
        assertTrue("运行中也能立即执行（只写会话字段，不打断在途的流）", CommandDispatcher.isDocumented("/effort low"));
        assertTrue(CommandDispatcher.isDocumented("/EFFORT"));
        List<String[]> catalog = CommandDispatcher.helpCatalog();
        String description = null;
        for (String[] entry : catalog) if ("/effort".equals(entry[0])) description = entry[1];
        assertNotNull("命令面板里有 /effort", description);
        assertFalse("命令面板的说明不为空", description.trim().isEmpty());
    }
}
