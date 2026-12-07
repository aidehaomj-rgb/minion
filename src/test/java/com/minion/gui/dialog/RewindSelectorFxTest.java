package com.minion.gui.dialog;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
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

    private final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(new ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.REJECT; }
            }, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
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
}
