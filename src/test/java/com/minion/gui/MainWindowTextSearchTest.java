package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

public class MainWindowTextSearchTest {
    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    @Test public void findsAcrossTextFlowRunsAndLabeledNodes() throws Exception {
        fx(() -> {
            TextFlow flow = new TextFlow(new Text("季度"), new Text("汇总"), new Text("报告"));
            assertSame(flow, MainWindow.findTextNode(flow, "季度汇总报告"));
            Label label = new Label("Ordinary label text");
            assertSame(label, MainWindow.findTextNode(label, "LABEL TEXT"));
            assertNull(MainWindow.findTextNode(flow, "不存在"));
        });
    }

    private static void fx(Runnable runnable) throws Exception {
        CompletableFuture<Void> done = new CompletableFuture<Void>();
        Platform.runLater(() -> {
            try {
                runnable.run();
                done.complete(null);
            } catch (Throwable error) {
                done.completeExceptionally(error);
            }
        });
        done.get(10, TimeUnit.SECONDS);
    }
}
