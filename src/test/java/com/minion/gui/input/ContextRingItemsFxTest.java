package com.minion.gui.input;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Label;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 路线图 T17：上下文浮层里“固定到上下文的文件”与“最大的工具输出”两行（纯提示行；操作入口在右键菜单）。 */
public class ContextRingItemsFxTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    @Test public void thePopoverListsPinnedFilesAndTheLargestFoldableOutputs() throws Exception {
        fx(() -> {
            ContextRing ring = new ContextRing();
            Label[] rows = ring.contextItemRows();
            Label pinned = rows[0], largest = rows[1];
            assertEquals("没固定文件时提示怎么固定", "固定到上下文：无（成果列表里右键文件，或 /pin <路径>）", pinned.getText());
            assertFalse("没有大输出时不占行", largest.isVisible() || largest.isManaged());
            ring.setPinnedFiles(Arrays.asList("docs/spec.md", "notes/规则.md"));
            ring.setLargestOutputs(Arrays.<Object[]>asList(new Object[] {"Bash", "call-9", 12345}, new Object[] {"Read", "call-3", 4000}));
            assertEquals("固定到上下文：docs/spec.md、notes/规则.md", pinned.getText());
            assertTrue(largest.isVisible() && largest.isManaged());
            assertEquals("最大输出：Bash 12345 字符；Read 4000 字符（时间轴里右键工具行可折叠）", largest.getText());
            ring.setPinnedFiles(Collections.<String>emptyList());
            ring.setLargestOutputs(Collections.<Object[]>emptyList());
            assertTrue(pinned.getText().startsWith("固定到上下文：无"));
            assertFalse(largest.isVisible());
        });
    }
}
