package com.minion.gui;

import org.junit.Test;

import static org.junit.Assert.*;

/** 一体顶栏（路线图 T10）里随快捷键注册表显示的按键文字 */
public class MainWindowTopBarTest {
    @Test public void shortcutLabelsReadLikeTheOnScreenKeyCaps() {
        assertEquals("Ctrl+K", MainWindow.shortcutLabel("ctrl+k"));
        assertEquals("Ctrl+Shift+C", MainWindow.shortcutLabel("ctrl+shift+c"));
        assertEquals("Alt+P", MainWindow.shortcutLabel(" alt+p "));
        assertEquals("Escape", MainWindow.shortcutLabel("escape"));
    }

    @Test public void noBindingMeansNoKeyCap() {
        assertEquals("", MainWindow.shortcutLabel(null));
        assertEquals("", MainWindow.shortcutLabel("   "));
        assertEquals("Ctrl+K", MainWindow.shortcutLabel("ctrl++k"));
    }
}
