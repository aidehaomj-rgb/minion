package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;
import javafx.application.Platform;
import javafx.css.PseudoClass;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.ToggleButton;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 指挥舱（路线图 T11）：模式胶囊的交互、上下文构成明细与进度环的明细显示，界面冒烟 */
public class CommandDockTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    @Test public void clickingASegmentReportsItAndOnlyOneSegmentStaysHighlighted() throws Exception {
        ModeCapsule capsule = new ModeCapsule();
        List<DockModes.Mode> clicks = new ArrayList<DockModes.Mode>();
        capsule.setAction(clicks::add);
        fx(() -> {
            assertEquals(3, capsule.getChildrenUnmodifiable().size());
            assertNull("还没告诉它状态时一段都不亮", capsule.selected());
            capsule.segment(DockModes.Mode.AUTO).fire();
            assertEquals(java.util.Collections.singletonList(DockModes.Mode.AUTO), clicks);
            capsule.show(DockModes.Mode.PLAN);
            assertEquals(DockModes.Mode.PLAN, capsule.selected());
            assertTrue(capsule.segment(DockModes.Mode.PLAN).isSelected());
            assertFalse(capsule.segment(DockModes.Mode.AUTO).isSelected());
            assertEquals("程序刷新高亮不算用户点击", 1, clicks.size());
        });
    }

    @Test public void segmentsLookLikeToggleButtonsSoTheStylesheetCanTellTheSelectedOne() throws Exception {
        ModeCapsule capsule = new ModeCapsule();
        fx(() -> {
            ToggleButton first = capsule.segment(DockModes.Mode.CHAT), last = capsule.segment(DockModes.Mode.AUTO);
            assertTrue(first.getStyleClass().contains("dock-mode-first"));
            assertTrue(last.getStyleClass().contains("dock-mode-last"));
            assertEquals("对话", first.getText());
            capsule.show(DockModes.Mode.AUTO);
            capsule.applyCss();
            PseudoClass selected = PseudoClass.getPseudoClass("selected");
            assertTrue(last.getPseudoClassStates().toString(), last.getPseudoClassStates().contains(selected));
            assertFalse("一段亮着时其它段不亮", first.getPseudoClassStates().contains(selected));
        });
    }

    @Test public void theContextRingShowsTheBreakdownOnlyWhenThereIsOne() throws Exception {
        ContextRing ring = new ContextRing();
        fx(() -> {
            assertEquals("", ring.breakdown());
            ring.setBreakdown("系统提示  3200  ▍▍▍");
            assertEquals("系统提示  3200  ▍▍▍", ring.breakdown());
            ring.setBreakdown("  ");
            assertEquals("空白等于清除", "", ring.breakdown());
            ring.setBreakdown(null);
            assertEquals("", ring.breakdown());
        });
    }

    @Test public void theBreakdownSplitsIntoOneColoredRowPerKindPlusATotal() throws Exception {
        ContextRing ring = new ContextRing();
        fx(() -> {
            javafx.scene.control.Label[] rows = ring.breakdownRows();
            assertEquals(5, rows.length);
            assertEquals("没设置时一行都不显示", 0, visibleRows(rows));
            ring.setBreakdown(ContextBreakdown.describe(3000, 1000, 6000, 10000));
            assertEquals("四类构成 + 合计", 5, visibleRows(rows));
            String[] kinds = {"系统提示", "技能与文件", "工具定义与回执", "历史与推理"};
            for (int i = 0; i < kinds.length; i++) {
                assertTrue(rows[i].getText(), rows[i].getText().startsWith(kinds[i]));
                assertEquals("每类一种取色", "ring-part-" + i, rows[i].getStyleClass().get(1));
            }
            assertTrue("合计放最后一行并弱化", rows[4].getText().startsWith("（本地粗估"));
            assertEquals("ring-part-total", rows[4].getStyleClass().get(1));
            ring.setBreakdown("a\nb\nc\nd\ne\nf");
            assertEquals("超过 5 行时多余行并进最后一行", "e\nf", rows[4].getText());
            ring.setBreakdown("a");
            assertEquals(1, visibleRows(rows));
            assertEquals("", rows[1].getText());
            assertFalse(rows[1].isManaged());
        });
    }

    private static int visibleRows(javafx.scene.control.Label[] rows) {
        int visible = 0;
        for (javafx.scene.control.Label row : rows) if (row.isVisible() && row.isManaged()) visible++;
        return visible;
    }

    /** 一行里“名称 + 数值”这段的显示宽度（中文算两格）：各行相等才说明数字是对齐的 */
    private static int valueEnd(String line) {
        int bar = line.indexOf("  ▍");
        return ContextBreakdown.displayWidth(bar < 0 ? line.trim() : line.substring(0, bar));
    }

    @Test public void theBreakdownGroupsTheLocalEstimateIntoFourReadableParts() {
        String text = ContextBreakdown.describe(3000, 1000, 6000, 10000);
        String[] lines = text.split("\n");
        assertEquals(5, lines.length);
        assertTrue(lines[0], lines[0].startsWith("系统提示") && lines[0].contains(" 3000  "));
        assertTrue(lines[1], lines[1].startsWith("技能与文件") && lines[1].contains(" 1000  "));
        assertTrue(lines[2], lines[2].startsWith("工具定义与回执") && lines[2].contains(" 6000  "));
        assertTrue(lines[3], lines[3].startsWith("历史与推理") && lines[3].contains("10000  "));
        for (int i = 0; i < 4; i++)
            assertEquals("名称按显示宽度补齐、数值右对齐，四行的数字末尾在同一列: " + lines[i],
                    ContextBreakdown.LABEL_WIDTH + 5, valueEnd(lines[i]));
        assertTrue(text, text.endsWith("（本地粗估，合计 20000 tokens）"));
        assertEquals("没有任何内容时不显示", "", ContextBreakdown.describe(0, 0, 0, 0));
        String only = ContextBreakdown.describe(0, 50, 0, 0);
        assertTrue("有但很少也至少给一格: " + only, only.contains("▍"));
        assertEquals(ContextBreakdown.bar(0, 100), "");
        assertEquals(ContextBreakdown.BAR_MAX, ContextBreakdown.bar(100, 100).length());
        assertEquals("两个汉字占四格", 4, ContextBreakdown.displayWidth("中文"));
        assertEquals(3, ContextBreakdown.displayWidth("a中"));
    }
}
