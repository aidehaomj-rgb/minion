package com.minion.gui.mark;

import com.minion.gui.icon.IconFactory;
import com.minion.gui.theme.Theme;
import com.minion.gui.theme.UiStyle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.SVGPath;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** StatusMarkView 矢量图形规格、切换清理、无障碍/提示与主题色联动 FX 测试。 */
public class StatusMarkViewTest {

    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    @Test public void sevenKindsDrawExactShapesAndSwitchWithoutResidue() throws Exception {
        fx(() -> {
            StatusMarkView view = new StatusMarkView();
            assertEquals(StatusMarkView.IDLE, view.getKind());
            assertEquals(0, view.getChildren().size());
            assertSlot(view);

            String[] kinds = {
                    "WAIT_CONFIRM", "RUNNING", "FAILED", "PAUSED",
                    "COMPLETED_UNREAD", "COMPLETED_READ", "IDLE"
            };
            for (int round = 0; round < 3; round++) {
                for (String kind : kinds) {
                    view.setMark(kind);
                    assertEquals(kind, view.getKind());
                    assertSlot(view);
                    assertNull("无光晕效果", view.getEffect());
                    for (Node child : view.getChildren()) assertNull(child.getEffect());
                    switch (kind) {
                        case StatusMarkView.WAIT_CONFIRM: {
                            assertEquals(1, view.getChildren().size());
                            Circle ring = (Circle) view.getChildren().get(0);
                            assertEquals(6.0, ring.getCenterX(), 0.001);
                            assertEquals(6.0, ring.getCenterY(), 0.001);
                            assertEquals(4.0, ring.getRadius(), 0.001);
                            assertEquals(2.0, ring.getStrokeWidth(), 0.001);
                            assertEquals(10.0, ring.getBoundsInParent().getWidth(), 0.05);
                            break;
                        }
                        case StatusMarkView.RUNNING: {
                            assertEquals(1, view.getChildren().size());
                            Circle dot = (Circle) view.getChildren().get(0);
                            assertEquals(4.0, dot.getRadius(), 0.001);
                            assertEquals(8.0, dot.getBoundsInParent().getWidth(), 0.05);
                            assertEquals(8.0, dot.getBoundsInParent().getHeight(), 0.05);
                            break;
                        }
                        case StatusMarkView.FAILED: {
                            assertEquals(1, view.getChildren().size());
                            SVGPath cross = (SVGPath) view.getChildren().get(0);
                            assertEquals(2.0, cross.getStrokeWidth(), 0.001);
                            assertEquals(10.0, cross.getBoundsInParent().getWidth(), 0.2);
                            assertEquals(10.0, cross.getBoundsInParent().getHeight(), 0.2);
                            break;
                        }
                        case StatusMarkView.PAUSED: {
                            assertEquals(2, view.getChildren().size());
                            Rectangle r1 = (Rectangle) view.getChildren().get(0);
                            Rectangle r2 = (Rectangle) view.getChildren().get(1);
                            assertEquals(2.0, r1.getWidth(), 0.001);
                            assertEquals(10.0, r1.getHeight(), 0.001);
                            assertEquals(2.0, r2.getWidth(), 0.001);
                            assertEquals(10.0, r2.getHeight(), 0.001);
                            assertEquals(3.0, r2.getX() - (r1.getX() + r1.getWidth()), 0.001);
                            break;
                        }
                        case StatusMarkView.COMPLETED_UNREAD:
                        case StatusMarkView.COMPLETED_READ: {
                            assertEquals(1, view.getChildren().size());
                            SVGPath check = (SVGPath) view.getChildren().get(0);
                            assertEquals(StrokeLineCap.ROUND, check.getStrokeLineCap());
                            assertEquals(StrokeLineJoin.ROUND, check.getStrokeLineJoin());
                            assertTrue(check.getContent() != null && !check.getContent().isEmpty());
                            if (StatusMarkView.COMPLETED_UNREAD.equals(kind))
                                assertEquals(2.0, check.getStrokeWidth(), 0.001);
                            else
                                assertEquals(1.8, check.getStrokeWidth(), 0.001);
                            break;
                        }
                        default:
                            assertEquals(0, view.getChildren().size());
                    }
                }
            }
        });
    }

    private static void assertSlot(StatusMarkView view) {
        assertEquals(12.0, view.getMinWidth(), 0.001);
        assertEquals(12.0, view.getMinHeight(), 0.001);
        assertEquals(12.0, view.getPrefWidth(), 0.001);
        assertEquals(12.0, view.getPrefHeight(), 0.001);
        assertTrue(view.isManaged());
        assertFalse(view.isFocusTraversable());
    }

    @Test public void unknownKindFallsBackToIdleWithoutError() throws Exception {
        fx(() -> {
            StatusMarkView view = new StatusMarkView("UNKNOWN_THING");
            assertEquals(StatusMarkView.IDLE, view.getKind());
            assertEquals(0, view.getChildren().size());
            assertSlot(view);
            view.setMark(null);
            assertEquals(StatusMarkView.IDLE, view.getKind());
            assertEquals(0, view.getChildren().size());
            view.setMark(" running ");
            assertEquals(StatusMarkView.RUNNING, view.getKind());
            assertEquals(1, view.getChildren().size());
        });
    }

    @Test public void accessibleTextAndTooltipUpdateIncludingNullTooltip() throws Exception {
        fx(() -> {
            StatusMarkView view = new StatusMarkView();
            view.setMark("RUNNING", "会话甲：运行中", "会话甲正在运行（审批 0）");
            assertEquals("会话甲：运行中", view.getAccessibleText());
            assertNotNull(view.getTooltip());
            assertEquals("会话甲正在运行（审批 0）", view.getTooltip().getText());

            Tooltip same = view.getTooltip();
            view.setMark("FAILED", "会话甲：失败", "失败原因摘要");
            assertSame("非空 Tooltip 复用实例更新文本", same, view.getTooltip());
            assertEquals("失败原因摘要", view.getTooltip().getText());

            view.setMark("COMPLETED_UNREAD", "已完成", null);
            assertNull(view.getTooltip());
            assertEquals("已完成", view.getAccessibleText());

            view.setMark("COMPLETED_READ");
            assertEquals("已完成", view.getAccessibleText());
            assertNotNull(view.getTooltip());
            view.setMark("IDLE");
            assertNull(view.getAccessibleText());
            assertNull(view.getTooltip());
        });
    }

    @Test public void colorsFollowThemeLookedUpTokensWithoutGlow() throws Exception {
        final String[] oldProp = {System.getProperty(UiStyle.PROPERTY)};
        fx(() -> {
            String savedTheme = Theme.activeId();
            try {
                System.clearProperty(UiStyle.PROPERTY);
                UiStyle.reload();

                final StatusMarkView running = new StatusMarkView(StatusMarkView.RUNNING);
                final StatusMarkView wait = new StatusMarkView(StatusMarkView.WAIT_CONFIRM);
                final StatusMarkView failed = new StatusMarkView(StatusMarkView.FAILED);
                final StatusMarkView paused = new StatusMarkView(StatusMarkView.PAUSED);
                final StatusMarkView doneUnread = new StatusMarkView(StatusMarkView.COMPLETED_UNREAD);
                final StatusMarkView doneRead = new StatusMarkView(StatusMarkView.COMPLETED_READ);
                VBox box = new VBox(4, running, wait, failed, paused, doneUnread, doneRead);
                StackPane root = new StackPane(box);
                root.getStyleClass().add("minion-workbench");
                Scene scene = new Scene(root, 120, 200);
                scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);

                Theme.apply(root, "obsidian");
                root.applyCss();
                assertTrue(root.getStyleClass().contains("ui-modern"));

                assertColor(Color.web("#90BDFF"), (Color) ((Circle) running.getChildren().get(0)).getFill());
                assertColor(Color.web("#FFB469"), (Color) ((Circle) wait.getChildren().get(0)).getStroke());
                assertColor(Color.web("#FF9FAD"), (Color) ((SVGPath) failed.getChildren().get(0)).getStroke());
                assertColor(Color.web("#D7DFEF"), (Color) ((Rectangle) paused.getChildren().get(0)).getFill());
                assertColor(Color.web("#79E5AB"), (Color) ((SVGPath) doneUnread.getChildren().get(0)).getStroke());
                assertColor(Color.web("#5B9F81"), (Color) ((SVGPath) doneRead.getChildren().get(0)).getStroke());

                Theme.apply(root, "light");
                root.applyCss();
                assertColor(Color.web("#164FB8"), (Color) ((Circle) running.getChildren().get(0)).getFill());
                assertColor(Color.web("#994000"), (Color) ((Circle) wait.getChildren().get(0)).getStroke());
                assertColor(Color.web("#A62035"), (Color) ((SVGPath) failed.getChildren().get(0)).getStroke());
                assertColor(Color.web("#303F56"), (Color) ((Rectangle) paused.getChildren().get(0)).getFill());
                assertColor(Color.web("#14643D"), (Color) ((SVGPath) doneUnread.getChildren().get(0)).getStroke());
                assertColor(Color.web("#2E7D50"), (Color) ((SVGPath) doneRead.getChildren().get(0)).getStroke());
            } finally {
                Theme.apply(new StackPane(), savedTheme);
                if (oldProp[0] != null) System.setProperty(UiStyle.PROPERTY, oldProp[0]);
                UiStyle.reload();
            }
        });
    }

    private static void assertColor(Color expected, Color actual) {
        assertNotNull(actual);
        assertEquals(expected.getRed(), actual.getRed(), 0.002);
        assertEquals(expected.getGreen(), actual.getGreen(), 0.002);
        assertEquals(expected.getBlue(), actual.getBlue(), 0.002);
    }

    @Test public void themeMountsModernCssAndUiModernOnlyInModernStyle() throws Exception {
        final String[] oldProp = {System.getProperty(UiStyle.PROPERTY)};
        fx(() -> {
            String savedTheme = Theme.activeId();
            try {
                System.setProperty(UiStyle.PROPERTY, "modern");
                UiStyle.reload();
                StackPane root = new StackPane();
                root.getStyleClass().add("minion-workbench");
                new Scene(root);
                Theme.apply(root, "obsidian");
                assertTrue(root.getStyleClass().contains("ui-modern"));
                assertTrue(Theme.hasModernStylesheet(root));
                assertTrue(Theme.isModernApplied(root));

                Dialog<Void> dialog = new Dialog<Void>();
                Theme.style(dialog);
                assertTrue(dialog.getDialogPane().getStyleClass().contains("ui-modern"));
                assertTrue(dialog.getDialogPane().getStyleClass().contains("minion-workbench"));
                int wbIdx = dialog.getDialogPane().getStylesheets().indexOf(Theme.WORKBENCH);
                int modIdx = -1;
                for (int i = 0; i < dialog.getDialogPane().getStylesheets().size(); i++) {
                    if (dialog.getDialogPane().getStylesheets().get(i).endsWith("/theme/modern.css")) modIdx = i;
                }
                assertTrue(wbIdx >= 0 && modIdx > wbIdx);

                System.setProperty(UiStyle.PROPERTY, "classic");
                UiStyle.reload();
                Theme.apply(root, "graphite");
                assertFalse(root.getStyleClass().contains("ui-modern"));
                assertTrue(root.getStyleClass().contains("theme-graphite"));
                assertFalse(Theme.hasModernStylesheet(root));
                Theme.style(dialog);
                assertFalse(dialog.getDialogPane().getStyleClass().contains("ui-modern"));
                assertFalse(Theme.hasModernStylesheet(dialog.getDialogPane()));
            } finally {
                if (oldProp[0] != null) System.setProperty(UiStyle.PROPERTY, oldProp[0]);
                else System.clearProperty(UiStyle.PROPERTY);
                UiStyle.reload();
                Theme.apply(new StackPane(), savedTheme);
            }
        });
    }

    @Test public void completedReadConfigSwitchDefaultsToDim() throws Exception {
        fx(() -> {
            assertFalse(StatusMarkView.isCompletedReadHidden(null));
            com.minion.core.config.Config cfg = com.minion.core.config.Config.load(
                    java.nio.file.Paths.get("target", "uistyle-mark-test"));
            cfg.set("ui.sessionMark.completedRead", "dim");
            assertFalse(StatusMarkView.isCompletedReadHidden(cfg));
            cfg.set("ui.sessionMark.completedRead", "hide");
            assertTrue(StatusMarkView.isCompletedReadHidden(cfg));
            cfg.set("ui.sessionMark.completedRead", "HIDE");
            assertTrue(StatusMarkView.isCompletedReadHidden(cfg));
            try {
                java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get("target", "uistyle-mark-test", "config.properties"));
                java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get("target", "uistyle-mark-test"));
            } catch (Exception ignored) { }
        });
    }

    @Test public void iconFactoryExtensionsReturnFreshSizedNodes() throws Exception {
        fx(() -> {
            SVGPath check1 = IconFactory.checkMark(16);
            SVGPath check2 = IconFactory.checkMark(16);
            assertNotSame(check1, check2);
            assertTrue(check1.getStyleClass().contains("icon-check-mark"));
            assertEquals(1.5, check1.getStrokeWidth() * check1.getScaleX(), 0.001);

            SVGPath cross = IconFactory.crossMark(12);
            assertTrue(cross.getStyleClass().contains("icon-cross-mark"));
            assertEquals(1.5, cross.getStrokeWidth() * cross.getScaleX(), 0.001);

            Circle ring = IconFactory.ringMark(12);
            assertEquals(1.5, ring.getStrokeWidth(), 0.001);
            assertEquals(12.0, ring.getBoundsInLocal().getWidth(), 0.05);
            assertNotSame(ring, IconFactory.ringMark(12));

            SVGPath bars = IconFactory.pauseBars(20);
            assertTrue(bars.getStyleClass().contains("icon-pause-bars"));
            assertEquals(1.5, bars.getStrokeWidth() * bars.getScaleX(), 0.001);

            Label tag1 = IconFactory.createCurrentTag();
            Label tag2 = IconFactory.createCurrentTag();
            assertNotSame(tag1, tag2);
            assertEquals("当前", tag1.getText());
            assertTrue(tag1.getStyleClass().contains("v2-workspace-current-tag"));
        });
    }
}
