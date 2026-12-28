package com.minion.gui;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 主窗口快捷键分发只吞自己真的处理的动作；撤销 / 复制 / 滚动 / Esc 中断留给焦点控件（2026-12-02 审查） */
public class MainWindowKeyDispatchTest {
    @Test public void onlyHandledActionsAreSwallowed() {
        for (String handled : new String[]{"task_panel", "background_panel", "transcript_toggle", "thinking_toggle",
                "permission_mode_cycle", "model_select", "history_search"})
            assertTrue(handled, MainWindow.handlesRegisteredAction(handled));
        for (String passthrough : new String[]{"undo_input", "copy_selection", "scroll_top", "scroll_bottom",
                "stash_prompt", "external_editor", "interrupt"})
            assertFalse(passthrough + " 没有处理代码，不能吞", MainWindow.handlesRegisteredAction(passthrough));
        assertFalse(MainWindow.handlesRegisteredAction(null));
    }

    /** M2-1：Ctrl+Home / Ctrl+End 按焦点分派。焦点在输入框里、命令面板或全局搜索开着、聊天查找条开着、拿不到滚动容器，
     *  这几种都不拦（留给获得焦点的控件，一次也不滚）；其余把主聊天滚动容器滚到顶（0.0）或底（1.0）并返回 true，调用方据此消费按键 */
    @Test public void scrollTopAndBottomScrollTheChatOnlyWhenFocusIsOutsideTheComposer() {
        List<Double> scrolled = new ArrayList<Double>();
        assertTrue(MainWindow.scrollChat("scroll_top", false, false, false, true, scrolled::add));
        assertEquals(Collections.singletonList(0.0), scrolled);
        assertTrue(MainWindow.scrollChat("scroll_bottom", false, false, false, true, scrolled::add));
        assertEquals(Arrays.asList(0.0, 1.0), scrolled);

        scrolled.clear();
        assertFalse("焦点在输入框里：留给输入框自己的过滤器（正文首尾）",
                MainWindow.scrollChat("scroll_top", true, false, false, true, scrolled::add));
        assertFalse("命令面板或全局搜索开着", MainWindow.scrollChat("scroll_top", false, true, false, true, scrolled::add));
        assertFalse("聊天查找条开着", MainWindow.scrollChat("scroll_bottom", false, false, true, true, scrolled::add));
        assertFalse("拿不到滚动容器时不拦", MainWindow.scrollChat("scroll_bottom", false, false, false, false, scrolled::add));
        assertEquals("这几种都不拦，一次也不滚", Collections.emptyList(), scrolled);

        assertFalse("别的动作不经这里", MainWindow.scrollChat("stash_prompt", false, false, false, true, scrolled::add));
        assertFalse(MainWindow.scrollChat(null, false, false, false, true, scrolled::add));
        assertTrue(scrolled.isEmpty());
    }
}
