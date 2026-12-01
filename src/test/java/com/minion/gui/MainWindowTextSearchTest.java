package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertEquals;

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

    @Test public void collectsDistinctHitsForNextSearchNavigation() throws Exception {
        fx(()->{
            TextFlow first=new TextFlow(new Text("命中一"));
            Label second=new Label("命中二");
            VBox root=new VBox(first,second);
            java.util.List<Node> hits=new java.util.ArrayList<Node>();
            MainWindow.findTextNodes(root,"命中",hits);
            assertEquals(2,hits.size());
            assertSame(first,hits.get(0));
            assertSame(second,hits.get(1));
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
