package com.minion.gui.command;

import org.junit.Test;

import static org.junit.Assert.*;

/** 2.4.44 M2-4：/vim 的说明。不带参数的 /vim 是开关（会话层直接翻转，不进分发器）；
 *  带参数或单独进分发器时给的那句说明要跟实际行为一致，不再是「V68 已内嵌 Emacs 子集、完整键位待 UI 切片」那句过时的话。 */
public class CommandDispatcherVimHelpTest {
    private static final String[] WAYS_IN = {"/vim", "/vim on", "/VIM", "  /vim  "};

    @Test public void theNoteDescribesTheRealToggleInsteadOfTheStaleEmacsSubset() {
        for (String way : WAYS_IN) {
            String note = new CommandDispatcher().dispatch(null, way);
            assertNotNull(way, note);
            assertTrue(way + " → " + note, note.contains("/vim") && note.contains("开关"));
            assertTrue(way + " → " + note, note.contains("NORMAL"));
            assertTrue(way + " → " + note, note.contains("i") && note.contains("插入"));
            assertTrue(way + " → " + note, note.contains("Esc"));
        }
    }

    @Test public void theStaleWordingIsGone() {
        String note = new CommandDispatcher().dispatch(null, "/vim");
        assertFalse(note, note.contains("Emacs"));
        assertFalse(note, note.contains("待 UI 切片"));
        assertFalse(note, note.contains("V68"));
    }
}
