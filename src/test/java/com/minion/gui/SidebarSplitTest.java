package com.minion.gui;
import org.junit.Test;
import javafx.scene.control.SplitPane;
import javafx.scene.layout.Region;
import javafx.geometry.Orientation;
import static org.junit.Assert.*;
public class SidebarSplitTest {
    @Test public void defaultsKeepLeftRailAndGiveConversationMoreRoom() {
        assertEquals(244, SidebarSplit.defaultSidebarWidth(960), .001);
        assertEquals(244, SidebarSplit.defaultSidebarWidth(1230), .001);
        assertEquals(360, SidebarSplit.defaultSidebarWidth(2200), .001);
        assertEquals(300, 714 * (1 - SidebarSplit.defaultConversationShare(714)), .001);
        assertEquals(394.4, 986 * (1 - SidebarSplit.defaultConversationShare(986)), .001);
        assertEquals(720, 2100 * (1 - SidebarSplit.defaultConversationShare(2100)), .001);
        assertTrue(600 * SidebarSplit.defaultConversationShare(600) >= 300 - .001);
    }
    @Test public void adjustableDividerAndContentLimits() {
        new javafx.embed.swing.JFXPanel();
        Region left = new Region(), right = new Region();
        SplitPane split = SidebarSplit.create(left, right);
        assertEquals(Orientation.HORIZONTAL, split.getOrientation());
        assertEquals(0.25, split.getDividerPositions()[0], 0.001);
        split.setDividerPositions(0.4);
        assertEquals(0.4, split.getDividerPositions()[0], 0.001);
        assertEquals(180, left.getMinWidth(), 0);
        assertEquals(360, right.getMinWidth(), 0);
        assertFalse(SplitPane.isResizableWithParent(left));
    }
    @Test public void collapsingIsJudgedFromTheDividerPositionAndExpandingRestoresIt() {
        assertTrue(SidebarSplit.collapsed(0));
        assertTrue("SplitPane 的落点带微小误差也算收起", SidebarSplit.collapsed(0.003));
        assertFalse(SidebarSplit.collapsed(0.0041));
        assertFalse(SidebarSplit.collapsed(0.25));
        assertEquals(0.27, SidebarSplit.expandPosition(0.27, 1200), 0.0001);
        assertEquals("没有记录就回到默认侧栏宽度", 244 / 1200.0, SidebarSplit.expandPosition(-1, 1200), 0.0001);
        assertEquals("分隔器还没量出宽度时给一个安全位置", 0.25, SidebarSplit.expandPosition(-1, 0), 0.0001);
    }
    @Test public void nativeStylePreservesOtherBitsAndNoCaption() {
        int original = 0x90000000;
        int style = WindowsTaskbar.minimizeStyle(original);
        assertEquals(original, style & original);
        assertEquals(0xA0000, style & 0xA0000);
        assertEquals(0, style & 0xC00000);
        assertEquals(style, WindowsTaskbar.minimizeStyle(style));
    }
}
