package com.minion.gui;

import com.minion.core.tools.browser.BrowserInput;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.StackPane;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class ImageViewCoordinateTest {
    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    @Test public void nonMatchingAspectRatioIsMappedExactlyOnce() throws Exception {
        FutureTask<double[]> task = new FutureTask<double[]>(() -> {
            ImageView view = new ImageView(new WritableImage(100, 50));
            view.setPreserveRatio(true); view.setFitWidth(400); view.setFitHeight(300);
            StackPane root = new StackPane(view);
            new Scene(root); root.applyCss(); root.layout();
            assertEquals(200, view.getBoundsInLocal().getHeight(), .001);
            double[] wrong = BrowserInput.map(view.getFitWidth(), view.getFitHeight(), 100, 50, 100, 50, 200, 100);
            assertEquals(12.5, wrong[1], .001);
            return BrowserInput.map(view.getBoundsInLocal().getWidth(), view.getBoundsInLocal().getHeight(), 100, 50, 100, 50, 200, 100);
        });
        Platform.runLater(task);
        assertArrayEquals(new double[]{50, 25}, task.get(10, TimeUnit.SECONDS), .001);
    }
}
