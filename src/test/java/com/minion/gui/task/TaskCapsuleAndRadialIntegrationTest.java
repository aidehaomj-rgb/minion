package com.minion.gui.task;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.TaskBoardModel;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.gui.MainWindow;
import com.minion.gui.TaskStrip;
import com.minion.gui.config.UiConfig;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.RadialThemeTransition;
import com.minion.gui.theme.UiStyle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 03 胶囊与原 TaskStrip 同源数据链路、08 径向换肤降级清理与开关默认值测试。 */
public class TaskCapsuleAndRadialIntegrationTest {

    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    private static final ConfirmUi NOBODY = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SessionManager manager;
    private String savedStyle, savedRadial, savedCapsule;

    @Before public void setUp() {
        savedStyle = System.getProperty(UiStyle.PROPERTY);
        savedRadial = System.getProperty(UiConfig.SYS_RADIAL_THEME);
        savedCapsule = System.getProperty(UiConfig.SYS_TASK_CAPSULE);
        System.setProperty(UiStyle.PROPERTY, "modern");
        System.clearProperty(UiConfig.SYS_RADIAL_THEME);
        System.clearProperty(UiConfig.SYS_TASK_CAPSULE);
        UiStyle.reload();
    }

    @After public void tearDown() {
        if (manager != null) manager.shutdown();
        restore(UiStyle.PROPERTY, savedStyle);
        restore(UiConfig.SYS_RADIAL_THEME, savedRadial);
        restore(UiConfig.SYS_TASK_CAPSULE, savedCapsule);
        UiStyle.reload();
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    private SessionManager open() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        assertTrue(ws.update("default", project.toString(), null, null));
        manager = new SessionManager(NOBODY, Config.load(jar), jar, ws, ModelManager.load(jar), new ArrayList<Skill>(),
                new ToolPluginManager(ToolStore.load(jar)), null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
        };
        return manager;
    }

    private static ToolResult commit(SessionHandle h, String content, String status) throws Exception {
        String readOutput = h.loop.registry().get("TodoRead").execute(new JsonObject()).output;
        JsonObject read = JsonParser.parseString(readOutput.substring(0, readOutput.indexOf('\n'))).getAsJsonObject();
        long version = read.getAsJsonObject("todo_snapshot").get("listVersion").getAsLong();
        JsonObject args = new JsonObject();
        com.google.gson.JsonArray items = new com.google.gson.JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("content", content);
        item.addProperty("status", status);
        items.add(item);
        args.add("items", items);
        args.addProperty("expectedListVersion", version);
        return h.loop.registry().get("TodoWrite").execute(args);
    }

    @Test public void hiddenTaskStripEngineDrivesCapsuleProjectionAndHidesWhenEmpty() throws Exception {
        SessionManager m = open();
        SessionHandle h = m.createSession("胶囊数据链路");
        m.activateSession(h);
        Path jar = tmp.getRoot().toPath().resolve("jar");

        final TaskStrip[] stripHolder = new TaskStrip[1];
        final AtomicInteger callbacks = new AtomicInteger();
        final TaskCapsule capsule = fx(() -> {
            TaskCapsule c = new TaskCapsule();
            TaskStrip strip = new TaskStrip(m, Config.load(jar), () -> { });
            strip.stop(); // 停 1 秒轮询与监听：只手动触发 refresh，证明同步来自 afterRefresh 回调
            strip.setVisible(false);
            strip.setManaged(false);
            strip.setAfterRefresh(() -> {
                callbacks.incrementAndGet();
                SessionHandle cur = m.currentSession();
                List<TaskBoardModel.BoardRow> r = (cur == null || cur.deleted || !cur.isLoaded())
                        ? java.util.Collections.<TaskBoardModel.BoardRow>emptyList()
                        : TaskBoardModel.currentSnapshot(cur.session, m.backgroundRegistryOf(cur.id));
                String sum = r.isEmpty() ? "" : TaskStrip.summaryText(r, TaskBoardModel.reconciliation(cur.session), "");
                MainWindow.applyRowsToCapsule(c, r, sum, 12L);
            });
            stripHolder[0] = strip;
            return c;
        });

        Method refresh = TaskStrip.class.getDeclaredMethod("refresh");
        refresh.setAccessible(true);
        fx(() -> { refresh.invoke(stripHolder[0]); return null; });
        fx(() -> {
            assertTrue(callbacks.get() >= 1);
            assertFalse("初始空清单胶囊隐藏不占位", capsule.isVisible());
            assertFalse(capsule.isManaged());
            assertFalse(capsule.isClockRunning());
            assertFalse("modern 下不注入深色硬编码内联背景", capsule.getStyle().contains("#232B36"));
            return null;
        });

        assertTrue(commit(h, "甲任务", "in_progress").ok);
        fx(() -> { refresh.invoke(stripHolder[0]); return null; });
        fx(() -> {
            assertTrue(capsule.isVisible() && capsule.isManaged());
            assertTrue(capsule.isClockRunning());
            assertEquals(TaskStrip.summaryText(TaskBoardModel.currentSnapshot(h.session, m.backgroundRegistryOf(h.id)),
                    TaskBoardModel.reconciliation(h.session), ""), capsule.titleLabel().getText());
            assertEquals("0/1", capsule.progressLabel().getText());
            assertEquals("00:12", capsule.timeLabel().getText());

            AtomicInteger detail = new AtomicInteger();
            AtomicInteger stop = new AtomicInteger();
            capsule.setOnOpenDetail(detail::incrementAndGet);
            capsule.setOnStop(stop::incrementAndGet);
            capsule.detailButton().fire();
            capsule.stopButton().fire();
            assertEquals(1, detail.get());
            assertEquals(1, stop.get());

            MainWindow.applyRowsToCapsule(capsule, java.util.Collections.<TaskBoardModel.BoardRow>emptyList(), "", 0);
            assertFalse(capsule.isVisible() && capsule.isManaged());
            assertFalse(capsule.isClockRunning());
            capsule.dispose();
            return null;
        });
    }

    @Test public void capsuleOwnerStopValidationAndNonRunningProjectionSafety() throws Exception {
        SessionManager m = open();
        SessionHandle h = m.createSession("会话A");
        m.activateSession(h);
        SessionHandle hB = m.createSession("会话B");

        assertFalse("owner 为 null 不可停", MainWindow.isCapsuleStopTargetValid(null, h));
        assertFalse("current 为 null 不可停", MainWindow.isCapsuleStopTargetValid(h, null));
        assertFalse("胶囊展示 A 但当前切到 B 时绝不误停 B", MainWindow.isCapsuleStopTargetValid(h, hB));
        h.running = false;
        assertFalse("目标会话未在运行时不可停", MainWindow.isCapsuleStopTargetValid(h, h));
        h.running = true;
        assertTrue("胶囊归属与当前会话一致且运行中才允许停", MainWindow.isCapsuleStopTargetValid(h, h));
        h.deleted = true;
        assertFalse(MainWindow.isCapsuleStopTargetValid(h, h));
        h.deleted = false;
        h.running = false;

        Path jar = tmp.getRoot().toPath().resolve("jar");
        fx(() -> {
            TaskCapsule c = new TaskCapsule();
            c.setAnimated(false);
            final AtomicInteger stop = new AtomicInteger();
            c.setOnStop(stop::incrementAndGet);

            // 纯已完成 board 残留行：胶囊整体隐藏、不占位、停表，停止按钮隐藏
            commit(h, "已完成事项", "completed");
            List<TaskBoardModel.BoardRow> doneRows = TaskBoardModel.currentSnapshot(h.session, m.backgroundRegistryOf(h.id));
            assertFalse(doneRows.isEmpty());
            MainWindow.applyRowsToCapsule(c, doneRows, "摘要", 99L, false);
            assertFalse("纯已完成残留行不显示胶囊", c.isVisible());
            assertFalse(c.isManaged());
            assertFalse(c.isClockRunning());
            assertFalse(c.stopButton().isVisible());
            assertTrue(c.stopButton().isDisabled());

            // 未运行但有未完成待办步骤：胶囊可显示明细，但停止按钮隐藏/禁用且回调不执行
            commit(h, "待办事项", "pending");
            List<TaskBoardModel.BoardRow> pendingRows = TaskBoardModel.currentSnapshot(h.session, m.backgroundRegistryOf(h.id));
            assertTrue(MainWindow.hasUnfinishedCapsuleSteps(pendingRows));
            MainWindow.applyRowsToCapsule(c, pendingRows, "待办摘要", 15L, false);
            assertTrue(c.isVisible());
            assertFalse(c.stopButton().isVisible());
            assertTrue(c.stopButton().isDisabled());
            assertFalse(c.isClockRunning());
            c.stopButton().fire();
            assertEquals(0, stop.get());
            c.dispose();
            return null;
        });
    }

    @Test public void taskStripStopCanBeResumedForWindowReshow() throws Exception {
        SessionManager m = open();
        Path jar = tmp.getRoot().toPath().resolve("jar");
        fx(() -> {
            TaskStrip strip = new TaskStrip(m, Config.load(jar), () -> { });
            assertFalse(strip.isStopped());
            strip.stop();
            strip.stop();
            assertTrue(strip.isStopped());
            strip.resume();
            assertFalse("窗口重显 resume 后数据引擎恢复运行", strip.isStopped());
            strip.resume(); // 幂等
            assertFalse(strip.isStopped());
            strip.stop();
            assertTrue(strip.isStopped());
            return null;
        });
    }

    @Test public void configDefaultsAndRadialDegradationAndUiStyleReload() throws Exception {
        assertTrue(UiConfig.radialThemeEnabled());
        assertTrue(UiConfig.taskCapsuleEnabled());
        assertTrue(UiConfig.beamEnabled());
        assertTrue(UiConfig.microMotionEnabled());
        System.setProperty(UiConfig.SYS_RADIAL_THEME, "false");
        assertFalse(UiConfig.radialThemeEnabled());
        System.setProperty(UiConfig.SYS_RADIAL_THEME, "true");

        fx(() -> {
            VBox parent = new VBox();
            StackPane target = new StackPane();
            target.getStyleClass().add("minion-workbench");
            parent.getChildren().add(target);
            AtomicInteger applied = new AtomicInteger();
            // 未挂载到显示窗口时安全降级：同步执行换肤恰好一次且不挂任何 ImageView 叠层
            RadialThemeTransition.run(target, Double.NaN, Double.NaN, 320, applied::incrementAndGet);
            assertEquals(1, applied.get());
            assertEquals("未挂载窗口不残留叠层", 1, parent.getChildren().size());
            RadialThemeTransition.cancelActive(target);
            return null;
        });
    }
}
