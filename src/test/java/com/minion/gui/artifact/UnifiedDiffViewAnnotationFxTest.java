package com.minion.gui.artifact;

import com.minion.core.diff.LineDiff;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.StackPane;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** M4-B：Diff 行内批注交互（JFXPanel，无真实窗口）：已有批注标记 / 右键变更行回调 / 上下文。 */
public class UnifiedDiffViewAnnotationFxTest {
    private static final String BEFORE = "a\nb\nc\n";
    private static final String AFTER = "a\nB\nc\n";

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

    private static void showInScene(UnifiedDiffView view) {
        StackPane holder = new StackPane(view);
        holder.getStyleClass().addAll("minion-workbench", "theme-obsidian");
        Scene scene = new Scene(holder, 700, 500);
        scene.getStylesheets().addAll(com.minion.gui.theme.Theme.STYLESHEET, com.minion.gui.theme.Theme.WORKBENCH);
        holder.applyCss();
        holder.layout();
    }

    private static String rowText(Node node) {
        StringBuilder out = new StringBuilder();
        if (!(node instanceof Parent)) return "";
        for (Node child : ((Parent) node).getChildrenUnmodifiable()) {
            if (child.getStyleClass().contains("diff-text")) {
                out.append(codeText(child));
            } else if (child instanceof Parent) {
                out.append(rowText(child));
            }
        }
        return out.toString();
    }

    private static String codeText(Node node) {
        StringBuilder out = new StringBuilder();
        if (!(node instanceof Parent)) return "";
        for (Node child : ((Parent) node).getChildrenUnmodifiable()) {
            if (child instanceof javafx.scene.text.Text) out.append(((javafx.scene.text.Text) child).getText());
            else if (child instanceof Parent) out.append(codeText(child));
        }
        return out.toString();
    }

    private static final class Request {
        LineDiff.Row row;
        List<String> before, after;
        String existing;
    }

    @Test public void existingAnnotationShowsMarkerAndClickOpensEditorCallback() throws Exception {
        final UnifiedDiffView[] view = {null};
        final List<Request> requests = new ArrayList<Request>();
        fx(() -> {
            view[0] = new UnifiedDiffView(BEFORE, AFTER);
            view[0].setAnnotationLookup(row -> row.sign == '+' ? "已有批注" : null);
            view[0].setLineAnnotationHandler(new UnifiedDiffView.LineAnnotationHandler() {
                @Override public void annotate(LineDiff.Row row, List<String> before, List<String> after, String existing) {
                    Request r = new Request();
                    r.row = row; r.before = before; r.after = after; r.existing = existing;
                    requests.add(r);
                }
            });
            showInScene(view[0]);
            List<Label> marks = new ArrayList<Label>();
            for (Node node : view[0].list().lookupAll(".diff-annotation-mark"))
                if (node instanceof Label) marks.add((Label) node);
            assertEquals("只有标注过的行显示『批注』标记", 1, marks.size());
            assertEquals("批注", marks.get(0).getText());
            marks.get(0).fireEvent(new MouseEvent(MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, MouseButton.PRIMARY, 1,
                    false, false, false, false, true, false, false, false, false, true, null));
        });
        fx(() -> {
            assertEquals(1, requests.size());
            Request r = requests.get(0);
            assertEquals("B", r.row.text);
            assertEquals('+', r.row.sign);
            assertEquals("已有批注", r.existing);
            assertTrue("上下文前应含改动前后的相邻行：" + r.before, r.before.contains("b") || r.before.contains("a"));
            assertTrue("上下文后应含 c：" + r.after, r.after.contains("c"));
        });
    }

    @Test public void rightClickOnUnannotatedChangeRowOpensCallbackWithNoExistingComment() throws Exception {
        final List<Request> requests = new ArrayList<Request>();
        fx(() -> {
            UnifiedDiffView view = new UnifiedDiffView(BEFORE, AFTER);
            view.setLineAnnotationHandler(new UnifiedDiffView.LineAnnotationHandler() {
                @Override public void annotate(LineDiff.Row row, List<String> before, List<String> after, String existing) {
                    Request r = new Request();
                    r.row = row; r.before = before; r.after = after; r.existing = existing;
                    requests.add(r);
                }
            });
            showInScene(view);
            assertTrue("没有批注时不显示标记", view.list().lookupAll(".diff-annotation-mark").isEmpty());
            Node target = null;
            for (Node node : view.list().lookupAll(".list-cell")) {
                if ("B".equals(rowText(node).trim())) { target = node; break; }
            }
            assertNotNull("应找到新增行单元格", target);
            target.fireEvent(new ContextMenuEvent(ContextMenuEvent.CONTEXT_MENU_REQUESTED, 0, 0, 20, 20, false, null));
        });
        fx(() -> {
            assertEquals(1, requests.size());
            assertEquals("B", requests.get(0).row.text);
            assertNull(requests.get(0).existing);
        });
    }
}
