package com.minion.gui.input;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.TextArea;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 欢迎页（没有打开的对话）在输入框里发 /new：只建一个对话，不多出一个“载体”空对话（审查发现的缺陷）。 */
public class InputViewNewConversationFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    SessionManager manager;
    InputView view;
    TextArea input;
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }
    @Before public void setup() throws Exception {
        Path root = temp.getRoot().toPath();   // 不写 workspace.json：load 会建出默认项目
        Config config = Config.load(root);
        manager = new SessionManager(request -> ConfirmUi.Decision.REJECT, config, root, WorkspaceManager.load(root),
                ModelManager.load(root), Collections.emptyList(), null, null) {
            @Override public String currentWorkspaceDir() { return null; }
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
        };
        view = fx(() -> new InputView(manager, config));
        input = (TextArea) field("input");
        fx(() -> { view.bindSession(null); return null; });
        flush();
    }
    @After public void close() throws Exception {
        fx(() -> { view.bindSession(null); return null; });
        ((java.util.concurrent.ExecutorService) field("filePool")).shutdownNow();
        if (manager != null) manager.shutdown();
    }
    <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(15, TimeUnit.SECONDS); }
    void flush() throws Exception { fx(() -> null); fx(() -> null); }
    Object field(String name) throws Exception { Field f = InputView.class.getDeclaredField(name); f.setAccessible(true); return f.get(view); }
    Object call(String name) throws Exception { Method m = InputView.class.getDeclaredMethod(name); m.setAccessible(true); return m.invoke(view); }

    private void send(String text) throws Exception {
        fx(() -> { input.setText(text); return null; });
        fx(() -> { call("onAction"); return null; });
        flush();
    }

    @Test public void slashNewCreatesExactlyOneConversationEachTime() throws Exception {
        assertNull(manager.currentSession());
        assertTrue(manager.sessions().isEmpty());
        send("/new");
        assertEquals("只建了一个对话（原来会先建一个载体对话，再多出一个）", 1, manager.sessions().size());
        assertSame(manager.sessions().get(0), manager.currentSession());
        send("/new");
        assertEquals("再发一次：共两个，仍然没有多出来的空对话", 2, manager.sessions().size());
        assertSame(manager.sessions().get(0), manager.currentSession());
    }

    @Test public void otherCommandsAndPlainTextStillGetACarrierConversation() throws Exception {
        send("/auto");
        assertEquals(1, manager.sessions().size());
        assertSame("命令在载体对话里执行，载体就是当前对话", manager.sessions().get(0), manager.currentSession());
    }
}
