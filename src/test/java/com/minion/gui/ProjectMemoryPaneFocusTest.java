package com.minion.gui;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.Region;
import javafx.stage.Stage;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 2026-12-10 审计 P1 #34：记忆面板进了场景就要挂上「窗口重新拿到焦点时刷新」。任务面板的页签是选中时才把内容放进
 * 场景的——这时场景早就在窗口里了，只听「场景换窗口」永远等不到（自动刷新失效），而且每切一次页签就多挂一个摘不掉的。
 * 窗口用不显示的替身（真窗口会往桌面上弹）。
 */
public class ProjectMemoryPaneFocusTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static final ConfirmUi NOBODY = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final class Manager extends SessionManager {
        final AtomicInteger reloads = new AtomicInteger();
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(NOBODY, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
        /** 面板每次刷新都经这里去后台读项目记忆：数它 */
        @Override public boolean background(Runnable work) { reloads.incrementAndGet(); return super.background(work); }
    }

    /** 不显示的窗口，只能手动给焦点 / 收焦点 */
    private static final class FakeStage extends Stage {
        void focus(boolean focused) { setFocused(focused); }
    }

    /** 一个不显示的窗口，里面已经有一个场景——任务面板里内容进场景时就是这种情况 */
    private static final class Desk {
        final FakeStage stage = new FakeStage();
        final Group root = new Group();
        Desk() { stage.setScene(new Scene(root)); }
    }

    private static Desk desk() throws Exception { return fx(Desk::new); }   // 窗口和场景都要在界面线程上建

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        try {
            return f.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof AssertionError) throw (AssertionError) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    /** 窗口收一次焦点再给回来（焦点没变就不会有事件） */
    private static void regainFocus(FakeStage stage) throws Exception {
        fx(() -> { stage.focus(false); stage.focus(true); return null; });
    }

    /** 等面板把手上这一次读取做完（做完以前它不响应下一次刷新） */
    private static void settled(Region pane) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!fx(() -> !pane.isDisable())) {
            if (System.nanoTime() > end) fail("记忆面板一直没有读完项目");
            Thread.sleep(20);
        }
    }

    @Test public void theRealPaneRefreshesWhenItsWindowRegainsFocusThoughTheSceneWasAlreadyInAWindow() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        assertTrue(ws.update("default", project.toString(), null, null));      // 项目放临时目录，不落在仓库里
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            SessionHandle h = m.createSession("记忆面板");
            Desk desk = desk();
            ProjectMemoryPane pane = fx(() -> new ProjectMemoryPane(desk.stage, m, h));
            settled(pane);
            int base = m.reloads.get();            // 构造时那一次读取
            assertEquals(1, base);

            fx(() -> desk.root.getChildren().add(pane));   // 页签选中：内容放进场景
            regainFocus(desk.stage);
            assertTrue("窗口重新拿到焦点：面板自己刷新，不用点「刷新」", m.reloads.get() > base);
            settled(pane);
            int attached = m.reloads.get();

            fx(() -> desk.root.getChildren().remove(pane));   // 切到别的页签
            assertNull(fx(() -> pane.getScene()));
            regainFocus(desk.stage);
            assertEquals("面板不在场景里：窗口拿到焦点也不去读", attached, m.reloads.get());

            fx(() -> desk.root.getChildren().add(pane));      // 切回来
            regainFocus(desk.stage);
            assertTrue("切回来以后照样刷新", m.reloads.get() > attached);
            settled(pane);
        } finally { m.shutdown(); }
    }

    @Test public void rejectedBackgroundAndRepeatedScopeClickNeverLeavePaneDisabledOrUnscoped() throws Exception {
        Path jar=tmp.newFolder("reject-jar").toPath();WorkspaceManager ws=WorkspaceManager.load(jar);
        Path project=tmp.newFolder("reject-project").toPath();assertTrue(ws.update("default",project.toString(),null,null));
        SessionManager rejecting=new SessionManager(NOBODY,Config.load(jar),jar,ws,ModelManager.load(jar),new ArrayList<Skill>(),null,null){
            @Override public boolean background(Runnable work){return false;}
        };
        try{
            SessionHandle h=rejecting.createSession("记忆拒绝");ProjectMemoryPane pane=fx(()->new ProjectMemoryPane(null,rejecting,h));
            assertFalse("后台拒绝时按钮必须恢复",pane.isDisable());
            java.util.List<ToggleButton> scopes=new ArrayList<ToggleButton>();
            for(javafx.scene.Node node:pane.lookupAll(".toggle-button"))if(node instanceof ToggleButton)scopes.add((ToggleButton)node);
            assertEquals(2,scopes.size());scopes.get(0).fire();assertTrue(scopes.get(0).isSelected());
            scopes.get(1).fire();assertTrue(scopes.get(1).isSelected());assertFalse(scopes.get(0).isSelected());
        }finally{rejecting.shutdown();}
    }

    @Test public void exactlyOneFocusListenerStaysOnTheWindowAcrossTabSwitches() throws Exception {
        final int[] refreshed = {0};
        Desk desk = desk();
        Region node = fx(() -> {                   // 任何节点都一样：监听挂在节点的 sceneProperty 上
            Region n = new Region();
            n.sceneProperty().addListener(ProjectMemoryPane.focusRefresher(() -> refreshed[0]++));
            return n;
        });
        regainFocus(desk.stage);
        assertEquals("面板还没进场景：窗口拿到焦点也不刷新", 0, refreshed[0]);

        fx(() -> desk.root.getChildren().add(node));   // 场景早就在窗口里了：要直接挂上
        regainFocus(desk.stage);
        assertEquals(1, refreshed[0]);
        for (int round = 1; round <= 3; round++) { // 页签来回切
            fx(() -> desk.root.getChildren().remove(node));
            assertNull(fx(() -> node.getScene()));
            regainFocus(desk.stage);
            assertEquals("切走了：窗口上的监听要摘掉", round, refreshed[0]);
            fx(() -> desk.root.getChildren().add(node));
            regainFocus(desk.stage);
            assertEquals("切回来：每次只刷新一次，监听不叠加", round + 1, refreshed[0]);
        }
    }
}
