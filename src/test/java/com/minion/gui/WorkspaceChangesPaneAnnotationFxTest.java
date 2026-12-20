package com.minion.gui;

import com.minion.core.agent.Session;
import com.minion.core.diff.DiffAnnotations;
import com.minion.core.diff.LineDiff;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Paths;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** M4-B：变更面板行内批注的保存 / 清洗 / 「发给 Agent 修正」接入（JFXPanel，无真实窗口）。 */
public class WorkspaceChangesPaneAnnotationFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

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

    private static LineDiff.Row changedRow() {
        for (LineDiff.Row row : LineDiff.of("a\nb\nc\n", "a\nB\nc\n").rows)
            if (row.sign == '+') return row;
        throw new AssertionError("测试对照里应有新增行");
    }

    @Test public void annotationIsCleanedSavedAndSentToInputSink() throws Exception {
        fx(() -> {
            WorkspaceChangesPane pane = new WorkspaceChangesPane(path -> { });
            WorkspaceChangesPane.Change change = new WorkspaceChangesPane.Change(" M", Paths.get("src/A.java"), "src/A.java");
            LineDiff.Row row = changedRow();
            assertFalse("空批注优雅拒绝", pane.applyAnnotation(change, row, "  \n ", null, null));
            assertEquals(0, pane.annotations().size());
            assertTrue(pane.applyAnnotation(change, row, " 这里要判空\u0007 ", Arrays.asList("a"), Arrays.asList("c")));
            assertEquals(1, pane.annotations().size());
            DiffAnnotations.Annotation saved = pane.annotations().all().get(0);
            assertEquals("src/A.java", saved.file);
            assertEquals(row.newNumber, saved.newLine);
            assertEquals("这里要判空", saved.comment);
            assertEquals(Arrays.asList("a"), saved.before);
            assertEquals(Arrays.asList("c"), saved.after);

            Session session = Session.create(tmp.getRoot().toPath().toString(), "fake");
            SessionHandle handle = new SessionHandle("sess-1", "ws", session, null, null, "会话", false, null);
            try {
                final String[] sent = {null};
                pane.setPromptSink(text -> { sent[0] = text; return true; });
                pane.setSession(handle);
                // setSession 会清空批注（切换会话边界），重新写一条再发
                assertTrue(pane.applyAnnotation(change, row, "这里要判空", Arrays.asList("a"), Arrays.asList("c")));
                assertTrue(pane.sendAnnotationsToInput());
                assertNotNull("批注应整理进输入框 sink", sent[0]);
                assertTrue(sent[0], sent[0].contains("【变更行批注（共 1 条）】"));
                assertTrue(sent[0], sent[0].contains("文件 \"src/A.java\""));
                assertTrue(sent[0], sent[0].contains("批注 \"这里要判空\""));
                assertTrue(sent[0], sent[0].contains("上下文前 [\"a\"]"));

                pane.setPromptSink(text -> false);
                assertFalse("输入框不可用时不假称成功", pane.sendAnnotationsToInput());
                handle.deleted = true;
                pane.setPromptSink(text -> true);
                assertFalse("会话已关闭时不发送", pane.sendAnnotationsToInput());
            } finally {
                handle.pool.shutdownNow();
            }
        });
    }

    @Test public void closedOrEmptyPaneBoundariesDoNotThrow() throws Exception {
        fx(() -> {
            WorkspaceChangesPane pane = new WorkspaceChangesPane(path -> { });
            assertFalse("没有批注不发", pane.sendAnnotationsToInput());
            WorkspaceChangesPane.Change change = new WorkspaceChangesPane.Change(" M", Paths.get("src/A.java"), "src/A.java");
            LineDiff.Row row = changedRow();
            StringBuilder huge = new StringBuilder();
            for (int i = 0; i < 700; i++) huge.append('长');
            assertTrue(pane.applyAnnotation(change, row, huge.toString(), null, null));
            assertTrue("超长批注被截断", pane.annotations().all().get(0).comment.length() <= DiffAnnotations.MAX_COMMENT_CHARS);
            // 没有当前会话（关闭/未打开）：不调用输入框、不抛异常
            pane.setSession(null);
            assertFalse("无会话时不发送", pane.sendAnnotationsToInput());
            // 切换会话会清空当前面板批注，避免把旧会话的批注发给新会话
            assertEquals(0, pane.annotations().size());
        });
    }
}
