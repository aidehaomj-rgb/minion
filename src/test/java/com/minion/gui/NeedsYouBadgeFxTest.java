package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** M4-B：顶栏 Needs You 数字角标（红/琥珀、0 隐藏、点击单项定位、tooltip 不泄露敏感正文）。 */
public class NeedsYouBadgeFxTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        try { task.get(30, TimeUnit.SECONDS); }
        catch (ExecutionException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof AssertionError) throw (AssertionError) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new RuntimeException(cause);
        }
    }

    private static NeedsYouModel.Snapshot snapshot(NeedsYouModel.Signal... signals) {
        NeedsYouModel model = new NeedsYouModel();
        model.update(Arrays.asList(signals));
        return model.snapshot();
    }

    @Test public void emptyHidesBadgeAndSingleItemShowsCountAndNavigates() throws Exception {
        final List<NeedsYouModel.Item> opened = new ArrayList<NeedsYouModel.Item>();
        final NeedsYouBadge[] badge = new NeedsYouBadge[1];
        fx(() -> {
            badge[0] = new NeedsYouBadge(opened::add);
            badge[0].apply(NeedsYouModel.Snapshot.empty());
            assertFalse(badge[0].isVisible());
            assertFalse(badge[0].isManaged());
            assertEquals("", badge[0].getText());
            assertFalse(badge[0].getStyleClass().contains("needs-you-red"));

            badge[0].apply(snapshot(new NeedsYouModel.Signal("s1", "周报整理", NeedsYouModel.Kind.CONFIRM, 2)));
            assertTrue(badge[0].isVisible());
            assertTrue(badge[0].isManaged());
            assertEquals("2", badge[0].getText());
            assertTrue(badge[0].getStyleClass().contains("needs-you-red"));
            assertFalse(badge[0].getStyleClass().contains("needs-you-amber"));
            assertTrue(badge[0].getTooltip().getText(), badge[0].getTooltip().getText().contains("周报整理"));
            assertTrue(badge[0].getTooltip().getText(), badge[0].getTooltip().getText().contains("等待确认"));
            badge[0].fire();
            assertEquals(1, opened.size());
            assertEquals("s1", opened.get(0).sessionId);
            assertEquals(NeedsYouModel.Kind.CONFIRM, opened.get(0).kind);
        });
    }

    @Test public void takeoverUsesAmberAndMultipleItemsTooltipIsBounded() throws Exception {
        fx(() -> {
            NeedsYouBadge badge = new NeedsYouBadge(item -> { });
            badge.apply(snapshot(
                    new NeedsYouModel.Signal("b", "浏览器会话", NeedsYouModel.Kind.BROWSER, 1),
                    new NeedsYouModel.Signal("d", "桌面会话", NeedsYouModel.Kind.DESKTOP, 1)));
            assertEquals("2", badge.getText());
            assertTrue(badge.getStyleClass().contains("needs-you-amber"));
            assertFalse(badge.getStyleClass().contains("needs-you-red"));
            assertTrue(badge.getTooltip().getText(), badge.getTooltip().getText().contains("2 个会话 / 2 项"));

            List<NeedsYouModel.Signal> many = new ArrayList<NeedsYouModel.Signal>();
            for (int i = 0; i < 15; i++)
                many.add(new NeedsYouModel.Signal("s" + i, "会话" + i, NeedsYouModel.Kind.CONFIRM, 1));
            NeedsYouModel model = new NeedsYouModel();
            model.update(many);
            String tip = NeedsYouBadge.tooltipText(model.snapshot());
            assertTrue(tip, tip.contains("还有 5 项"));
            assertTrue("tooltip 有上限", tip.split("\n").length <= 13);

            badge.apply(NeedsYouModel.Snapshot.empty());
            assertFalse(badge.isVisible());
            assertFalse(badge.getStyleClass().contains("needs-you-amber"));
        });
    }
}
