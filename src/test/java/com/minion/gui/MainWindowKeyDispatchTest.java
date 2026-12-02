package com.minion.gui;

import org.junit.Test;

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
}
