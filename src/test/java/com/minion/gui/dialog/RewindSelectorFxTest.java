package com.minion.gui.dialog;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.skills.Skill;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 回退选择器的真实流程（2026-12-07 W4）：装配、对主窗口模态、点「回退」后在后台线程执行、
 * 期间按钮禁用；刷新后的列表与初始列表走同一个解析，事件 ID 不以 e 开头的回退点不会消失。
 * 窗口只装配不显示。
 */
public class RewindSelectorFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        return f.get(30, TimeUnit.SECONDS);
    }

    /** 记录回退是在哪条线程上、会话是不是正占着派发权的时候执行的；可以注入后台异常 */
    private final class Manager extends SessionManager {
        volatile boolean runningWhileRewinding;
        volatile Thread rewindingThread;
        volatile Throwable failure;

        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(new ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.REJECT; }
            }, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }

        @Override public String rewindExecuteDispatched(Session s, String eventId, String mode) {
            SessionHandle current = currentSession();
            runningWhileRewinding = current != null && current.running;
            rewindingThread = Thread.currentThread();
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            if (failure instanceof AssertionError) throw (AssertionError) failure;
            return super.rewindExecuteDispatched(s, eventId, mode);
        }
    }

    /** 两条事件 ID 都不以 e 开头（随机 UUID 里约 15/16 都是这样） */
    private static final String OLDER = "1a2b3c4d-5e6f-4a70-8a90-000000000001";
    private static final String NEWER = "9f8e7d6c-5b4a-4398-8765-432100000002";

    @Test public void refreshedPointsSurviveARewindWhateverTheirEventIdStartsWith() throws Exception {
        Path jar = tmp.newFolder("rewind-fx").toPath();
        final Manager manager = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle handle = manager.createSession("回退");
        manager.activateSession(handle);
        Message older = Message.realUser("第一条"), newer = Message.realUser("第二条");
        older.eventId = OLDER;
        newer.eventId = NEWER;
        handle.session.messages.add(older);
        handle.session.messages.add(newer);
        final Stage owner = fx(() -> new Stage());
        try {
            final ListView<String>[] list = new ListView[1];
            final Button[] execute = new Button[1], close = new Button[1];
            final Label[] result = new Label[1];
            fx(() -> {
                Stage selector = RewindSelector.build(owner, manager, handle);
                assertNotNull(selector);
                assertEquals("选择器对主窗口模态", Modality.WINDOW_MODAL, selector.getModality());
                assertEquals(owner, selector.getOwner());
                VBox root = (VBox) selector.getScene().getRoot();
                list[0] = (ListView<String>) root.getChildren().get(2);
                HBox buttons = (HBox) root.getChildren().get(3);
                execute[0] = (Button) buttons.getChildren().get(0);
                close[0] = (Button) buttons.getChildren().get(1);
                result[0] = (Label) root.getChildren().get(4);
                assertEquals("初始列表（新的在前）", Arrays.asList(NEWER + "  第二条", OLDER + "  第一条"), list[0].getItems());
                assertFalse(execute[0].isDisabled());

                // 选较早的那条，按默认范围（仅回退对话）回退
                list[0].getSelectionModel().select(1);
                execute[0].fire();
                // 点下去立即禁用：恢复在后台线程上，FX 线程没有等它
                assertTrue("回退执行期间按钮应禁用", execute[0].isDisabled());
                assertTrue("回退执行期间不许关窗", close[0].isDisabled());
                return null;
            });

            // 等后台回退完成、结果回到 FX 线程
            long deadline = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < deadline && fx(() -> execute[0].isDisabled())) Thread.sleep(20);

            fx(() -> {
                assertFalse("回退完成后按钮恢复", execute[0].isDisabled());
                assertFalse(close[0].isDisabled());
                assertTrue(result[0].getText(), result[0].getText().startsWith("回退完成（mode=conversation）"));
                assertEquals("刷新后剩下的回退点不以 e 开头，也必须还在",
                        Collections.singletonList(OLDER + "  第一条"), list[0].getItems());
                assertTrue("选中项已清", list[0].getSelectionModel().isEmpty());
                assertEquals("对话只保留到目标消息", 1, handle.session.messages.size());
                return null;
            });
        } finally { manager.shutdown(); }
    }

    @Test public void buildRefusesSessionsThatCannotBeRewound() throws Exception {
        Path jar = tmp.newFolder("rewind-refuse").toPath();
        Manager manager = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle handle = manager.createSession("不可回退");
        try {
            handle.running = true;
            assertNull(fx(() -> RewindSelector.build(new Stage(), manager, handle)));
            handle.running = false;
            handle.deleted = true;
            assertNull(fx(() -> RewindSelector.build(new Stage(), manager, handle)));
            handle.deleted = false;
            handle.session = null;
            assertNull(fx(() -> RewindSelector.build(new Stage(), manager, handle)));
        } finally { manager.shutdown(); }
    }

    /**
     * 审计 P0-8：回退在会话自己的工作线程上、占着派发权执行（这期间定时任务 / IDE 桥 / 队列任务进不来）；
     * 回退之后，回退前那份 token 观测不能再当成现状——否则回退掉一条很大的回复、对话再长回同样的条数时，
     * 会拿那份（含大回复的）观测值去判压缩。
     */
    @Test public void rewindHoldsTheDispatchRunsOnTheSessionWorkerAndDropsStaleObservations() throws Exception {
        Path jar = tmp.newFolder("rewind-dispatch").toPath();
        Manager manager = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle handle = manager.createSession("回退");
        manager.activateSession(handle);
        ContextManager cm = handle.loop.contextManager();
        Message older = Message.realUser("第一条");
        older.eventId = OLDER;
        handle.session.messages.add(older);
        handle.session.messages.add(Message.assistant(bigReply()));
        // 服务端对“第一条 + 一条很大的回复”这份历史报了正好到压缩线的总输入
        List<Message> projected = cm.prepareForRequest(handle.session.messages);
        cm.observeRequestTokens(projected, projected, 0, cm.autoCompressAtTokens());
        assertTrue(cm.shouldCompress(handle.session.messages));
        Stage owner = fx(() -> new Stage());
        try {
            Ui ui = fireRewind(owner, manager, handle, 0);     // 回退点只有“第一条”
            waitUntilEnabled(ui.execute);
            fx(() -> {
                assertFalse("回退完成后按钮恢复", ui.execute.isDisabled());
                return null;
            });
            assertTrue("回退期间会话占着派发权", manager.runningWhileRewinding);
            assertTrue("回退在会话自己的工作线程上，与这份会话的其它任务串行", handle.pool
                    .submit(() -> Thread.currentThread() == manager.rewindingThread).get(10, TimeUnit.SECONDS));
            assertFalse("派发权已归还", handle.running);
            assertEquals("对话只保留到目标消息", 1, handle.session.messages.size());

            // 对话重新长回两条（这回是很短的回复）：条数不低于观测时的 2 条，回退前那份观测若还在就会被当成现状
            handle.session.messages.add(Message.assistant("很短的回复"));
            assertTrue("本地预估应低于压缩线，实际 " + cm.estimate(handle.session.messages),
                    cm.estimate(handle.session.messages) < cm.autoCompressAtTokens());
            assertFalse("回退前那份观测对应的是另一份历史，不能再拿来判压缩",
                    cm.shouldCompress(handle.session.messages));
        } finally { manager.shutdown(); }
    }

    /** 一条很大的回复（本地估算 10 万 token 以上）：服务端报的总量落在它上面时，校准比例接近 1 */
    private static String bigReply() {
        String text = "很长的回复内容，按字符估算 token。";
        while (com.minion.core.context.TokenCounter.estimate(text) < 100000) text = text + text;
        return text;
    }

    /** 审计 P0-8：后台抛异常（乃至错误）也要归还派发权、放开按钮——以前线程一死，模态窗就再也关不掉 */
    @Test public void aFailingRewindStillReleasesTheWindowAndTheDispatch() throws Exception {
        for (Throwable boom : new Throwable[]{new RuntimeException("模拟：后台异常"), new AssertionError("模拟：后台错误")}) {
            Path jar = tmp.newFolder("rewind-fail-" + boom.getClass().getSimpleName()).toPath();
            Manager manager = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
            SessionHandle handle = manager.createSession("回退失败");
            manager.activateSession(handle);
            Message older = Message.realUser("第一条"), newer = Message.realUser("第二条");
            older.eventId = OLDER;
            newer.eventId = NEWER;
            handle.session.messages.add(older);
            handle.session.messages.add(newer);
            manager.failure = boom;
            Stage owner = fx(() -> new Stage());
            try {
                Ui ui = fireRewind(owner, manager, handle, 1);
                waitUntilEnabled(ui.execute);
                fx(() -> {
                    assertFalse("后台异常之后按钮要恢复", ui.execute.isDisabled());
                    assertFalse("后台异常之后关窗要放开", ui.close.isDisabled());
                    assertTrue(ui.result.getText(), ui.result.getText().startsWith("回退失败")
                            && (boom instanceof Error || ui.result.getText().contains(boom.getMessage())));
                    return null;
                });
                assertFalse("派发权已归还", handle.running);
                assertEquals("失败的回退不动对话", 2, handle.session.messages.size());
            } finally { manager.shutdown(); }
        }
    }

    /** 会话正在关闭、工作线程不收任务：直接说清楚没执行，不能把窗口留在禁用状态 */
    @Test public void aRewindRejectedByAShuttingDownWorkerIsReportedNotStranded() throws Exception {
        Path jar = tmp.newFolder("rewind-rejected").toPath();
        Manager manager = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle handle = manager.createSession("回退被拒");
        manager.activateSession(handle);
        Message older = Message.realUser("第一条"), newer = Message.realUser("第二条");
        older.eventId = OLDER;
        newer.eventId = NEWER;
        handle.session.messages.add(older);
        handle.session.messages.add(newer);
        handle.pool.shutdown();
        Stage owner = fx(() -> new Stage());
        try {
            Ui ui = fireRewind(owner, manager, handle, 1);
            fx(() -> {
                assertFalse(ui.execute.isDisabled());
                assertFalse(ui.close.isDisabled());
                assertEquals("会话正在关闭，回退未执行", ui.result.getText());
                return null;
            });
            assertFalse(handle.running);
        } finally { manager.shutdown(); }
    }

    /** 选择器上的三个控件 */
    private static final class Ui {
        final Button execute, close;
        final Label result;
        Ui(Button execute, Button close, Label result) { this.execute = execute; this.close = close; this.result = result; }
    }

    /** 装配选择器、选中第 index 行、点「回退」 */
    private static Ui fireRewind(Stage owner, SessionManager manager, SessionHandle handle, int index)
            throws Exception {
        return fx(() -> {
            Stage selector = RewindSelector.build(owner, manager, handle);
            assertNotNull(selector);
            VBox root = (VBox) selector.getScene().getRoot();
            @SuppressWarnings("unchecked") ListView<String> list = (ListView<String>) root.getChildren().get(2);
            HBox row = (HBox) root.getChildren().get(3);
            Ui ui = new Ui((Button) row.getChildren().get(0), (Button) row.getChildren().get(1),
                    (Label) root.getChildren().get(4));
            list.getSelectionModel().select(index);
            ui.execute.fire();
            return ui;
        });
    }

    /** 等回退结束、界面回到可操作的状态 */
    private static void waitUntilEnabled(final Button execute) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline && fx(() -> execute.isDisabled())) Thread.sleep(20);
    }
}
