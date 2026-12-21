package com.minion.gui.input;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.TextArea;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** M4-B：Diff 批注整理文本送入输入框（追加且不自动发送；无会话时拒绝）。 */
public class InputViewPrefillPromptFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private SessionManager manager;
    private InputView view;
    private SessionHandle handle;

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
    }

    @Before public void setup() throws Exception {
        Path root = temp.getRoot().toPath();
        Files.write(root.resolve("workspace.json"), "{\"workspaces\":[]}".getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(root);
        manager = new SessionManager(request -> ConfirmUi.Decision.REJECT, config, root,
                WorkspaceManager.load(root), ModelManager.load(root), Collections.emptyList(), null, null) {
            @Override public String currentWorkspaceDir() { return null; }
        };
        Session session = Session.create(".", "no-model");
        session.id = "prefill-session";
        handle = new SessionHandle(session.id, "项目甲", session, null, new SessionController(), "项目甲", false, null);
        view = fx(() -> new InputView(manager, config));
        fx(() -> { view.bindSession(handle); return null; });
        flush();
    }

    @After public void close() throws Exception {
        if (view != null) {
            fx(() -> { view.bindSession(null); return null; });
            ((ExecutorService) field("filePool")).shutdownNow();
        }
        if (handle != null) handle.pool.shutdownNow();
        if (manager != null) manager.shutdown();
    }

    private <T> T fx(Callable<T> call) throws Exception {
        FutureTask<T> task = new FutureTask<T>(call);
        Platform.runLater(task);
        try { return task.get(10, TimeUnit.SECONDS); }
        catch (ExecutionException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof AssertionError) throw (AssertionError) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new RuntimeException(cause);
        }
    }

    private void flush() throws Exception { fx(() -> null); fx(() -> null); }

    private Object field(String name) throws Exception {
        Field field = InputView.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(view);
    }

    @Test public void prefillAppendsToDraftWithoutSendingAndRejectsEmptyOrClosedSession() throws Exception {
        fx(() -> {
            TextArea input = (TextArea) field("input");
            input.setText("已有草稿");
            assertTrue(view.prefillPrompt("【变更行批注】第一条"));
            assertEquals("已有草稿\n\n【变更行批注】第一条", input.getText());
            assertTrue(view.prefillPrompt("第二条"));
            assertEquals("已有草稿\n\n【变更行批注】第一条\n\n第二条", input.getText());
            assertFalse("空文本不插入", view.prefillPrompt("   "));
            assertEquals("已有草稿\n\n【变更行批注】第一条\n\n第二条", input.getText());
            view.bindSession(null);
            return null;
        });
        flush();
        fx(() -> {
            assertFalse("没有当前会话时不写入、不抛异常", view.prefillPrompt("不能插入"));
            return null;
        });
    }

    /** P3-6：appendBrowserReference 与 prefillPrompt 同口径：空引用 / 无会话 / 已删除会话返回 false 且不写入。 */
    @Test public void appendBrowserReferenceRejectsEmptyClosedOrDeletedSession() throws Exception {
        final String ref = "@page[button:\"确认\" selector=\"#ok\"]";
        fx(() -> {
            TextArea input = (TextArea) field("input");
            input.setText("草稿");
            assertTrue(view.appendBrowserReference(ref));
            assertEquals("草稿 " + ref, input.getText());
            assertFalse("空引用返回 false", view.appendBrowserReference("   "));
            assertEquals("草稿 " + ref, input.getText());
            view.bindSession(null);
            return null;
        });
        flush();
        fx(() -> {
            TextArea input = (TextArea) field("input");
            String before = input.getText();
            assertFalse("没有当前会话返回 false", view.appendBrowserReference("不能插入"));
            assertEquals(before, input.getText());
            return null;
        });
        fx(() -> {
            view.bindSession(handle);
            inputSet("已有内容");
            handle.deleted = true;
            assertFalse("已删除会话返回 false", view.appendBrowserReference("删除后不能插入"));
            assertEquals("已有内容", inputGet());
            handle.deleted = false;
            return null;
        });
        flush();
    }

    private void inputSet(final String text) throws Exception {
        ((TextArea) field("input")).setText(text);
    }

    private String inputGet() throws Exception {
        return ((TextArea) field("input")).getText();
    }
}
