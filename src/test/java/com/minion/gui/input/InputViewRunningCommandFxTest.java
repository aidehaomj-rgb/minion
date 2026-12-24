package com.minion.gui.input;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.TextArea;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 输入框里的斜杠命令：空闲时立即执行并通知主窗口刷新下拉；任务运行中，/help 清单里的命令同样立即执行，
 *  而不是把“/auto”这几个字排给下一个任务（审查发现）；其余文字走输入框手动发送入口 sendUserInput（默认立即 steer）。 */
public class InputViewRunningCommandFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    /** 把分发、发送、排队都记下来，不真的执行 */
    private static final class Recording extends SessionManager {
        final List<String> dispatched = new ArrayList<String>(), sent = new ArrayList<String>(), staged = new ArrayList<String>(),
                userInputs = new ArrayList<String>();
        Recording(Config config, Path root, WorkspaceManager ws, ModelManager models) {
            super(request -> ConfirmUi.Decision.REJECT, config, root, ws, models, Collections.emptyList(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
        @Override public String currentWorkspaceDir() { return null; }
        @Override public void dispatchCommand(SessionHandle h, String text) { dispatched.add(text); }
        @Override public void send(SessionHandle h, String text, List<ImagePart> images) { sent.add(text); }
        @Override public void sendUserInput(SessionHandle h, String text, List<ImagePart> images) { userInputs.add(text); }
        @Override public void stageGuidance(SessionHandle h, String text, List<ImagePart> images) { staged.add(text); }
    }
    Recording manager;
    InputView view;
    TextArea input;
    SessionHandle h;
    int hooks;
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }
    @Before public void setup() throws Exception {
        Path root = temp.getRoot().toPath();
        Config config = Config.load(root);
        manager = new Recording(config, root, WorkspaceManager.load(root), ModelManager.load(root));
        Session session = Session.create(".", "no-model");
        h = new SessionHandle("running-command", "default", session, null, new SessionController(), "标题", false, null);
        view = fx(() -> new InputView(manager, config));
        input = (TextArea) field("input");
        fx(() -> { view.setAfterCommand(() -> hooks++); view.bindSession(h); return null; });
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
    private void send(String text) throws Exception {
        fx(() -> { input.setText(text); return null; });
        fx(() -> { Method m = InputView.class.getDeclaredMethod("onAction"); m.setAccessible(true); m.invoke(view); return null; });
        flush();
    }
    private void running(boolean running) throws Exception {
        h.running = running;
        fx(() -> { view.onRunningChanged(h, running); return null; });
        flush();
    }

    @Test public void whileIdleACommandIsDispatchedAndTheWindowIsToldToRefreshItsDropdowns() throws Exception {
        running(false);
        send("/auto");
        assertEquals(Collections.singletonList("/auto"), manager.dispatched);
        assertEquals("命令后通知主窗口刷新模型 / 权限下拉", 1, hooks);
        assertTrue(manager.sent.isEmpty());
        send("/model qwen3-max");
        assertEquals(Arrays.asList("/auto", "/model qwen3-max"), manager.dispatched);
        assertEquals(2, hooks);
    }

    @Test public void plainTextDoesNotTriggerTheDropdownRefresh() throws Exception {
        running(false);
        send("继续");
        // 非命令文本同样经 dispatchCommand（由会话管理层决定按普通消息发送），这里只关心输入框一侧的分工
        assertEquals(Collections.singletonList("继续"), manager.dispatched);
        assertEquals("普通消息不重建菜单", 0, hooks);
    }

    /** 任务运行中：/help 清单里的命令立即执行，其余文字走 sendUserInput 立即 steer（不再默认 stage 排队） */
    @Test public void aDocumentedCommandTypedWhileRunningRunsNow() throws Exception {
        running(true);
        send("/auto");
        assertEquals("运行中输入 /auto：立即执行，而不是排给模型", Collections.singletonList("/auto"), manager.dispatched);
        assertEquals(1, hooks);
        send("/model qwen3-max");
        send("/plan");
        send("/new 默认项目");
        assertEquals(Arrays.asList("/auto", "/model qwen3-max", "/plan", "/new 默认项目"), manager.dispatched);
        assertTrue("没有被排给下一个任务的命令", manager.staged.isEmpty());
        send("/not-a-command");
        send("接着上一步继续");
        assertEquals("不在清单里的文字走输入框手动发送入口立即 steer",
                Arrays.asList("/not-a-command", "接着上一步继续"), manager.userInputs);
        assertTrue("不再默认 stage 排队", manager.staged.isEmpty());
        send("!echo direct");
        send("&echo background");
        assertEquals(Arrays.asList("/auto", "/model qwen3-max", "/plan", "/new 默认项目", "!echo direct", "&echo background"),
                manager.dispatched);
        assertEquals("! 与 & 前缀保持直执分发，不进 steer", 2, manager.userInputs.size());
        assertEquals(6, hooks);
        assertTrue(manager.sent.isEmpty());
    }
}
