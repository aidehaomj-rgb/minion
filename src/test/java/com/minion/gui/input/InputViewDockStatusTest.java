package com.minion.gui.input;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.*;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

/** 输入舱只读状态（规划中 / 自动审批 / 完全授权）：没有这些状态时隐藏且不占位，有才出现在发送键左侧。 */
public class InputViewDockStatusTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    SessionManager manager;InputView view;SessionHandle a;
    @BeforeClass public static void toolkit()throws Exception {javax.swing.SwingUtilities.invokeAndWait(()->new JFXPanel());}
    @Before public void setup()throws Exception {
        Path root=temp.getRoot().toPath();Files.write(root.resolve("workspace.json"),"{\"workspaces\":[]}".getBytes(StandardCharsets.UTF_8));
        Config config=Config.load(root);
        manager=new SessionManager(request->ConfirmUi.Decision.REJECT,config,root,WorkspaceManager.load(root),ModelManager.load(root),Collections.emptyList(),null,null){
            @Override public String currentWorkspaceDir(){return null;}
        };
        a=handle("项目甲");view=fx(()->new InputView(manager,config));
        fx(()->{view.bindSession(a);return null;});
    }
    SessionHandle handle(String project){Session s=Session.create(".","no-model");s.id="duplicate-id";return new SessionHandle(s.id,project,s,null,new SessionController(),project,false,null);}
    @After public void close()throws Exception {
        if(view!=null){fx(()->{view.bindSession(null);return null;});((ExecutorService)field("filePool")).shutdownNow();}
        if(a!=null)a.pool.shutdownNow();if(manager!=null)manager.shutdown();
    }
    <T>T fx(Callable<T> c)throws Exception {FutureTask<T> f=new FutureTask<T>(c);Platform.runLater(f);return f.get(10,TimeUnit.SECONDS);}
    Object field(String name)throws Exception {Field f=InputView.class.getDeclaredField(name);f.setAccessible(true);return f.get(view);}

    @Test public void theStatusStaysHiddenUntilThereIsSomethingToShow()throws Exception {
        fx(()->{
            Label status=(Label)field("dockStatusLabel");
            @SuppressWarnings("unchecked") List<javafx.scene.Node> row=((HBox)field("bottomRow")).getChildren();
            assertTrue(status.getStyleClass().contains("dock-status"));
            assertFalse("还没接上文字来源：不显示", status.isVisible());
            assertFalse("不显示时也不占位", status.isManaged());
            view.setDockStatusSource(()->null);
            assertFalse(status.isVisible());
            view.setDockStatusSource(()->"规划中 · 自动审批");
            assertTrue(status.isVisible());
            assertEquals("规划中 · 自动审批", status.getText());
            assertSame(field("sendButton"), row.get(row.size() - 1));
            assertSame("上传键、进度环之后，占位与发送键之前", status, row.get(row.size() - 3));
            view.setDockStatusSource(()->"  ");
            assertFalse("空白等于没有", status.isVisible());
            return null;
        });
    }

    @Test public void theStatusFollowsTheTextSourceOnEveryRefresh()throws Exception {
        String[] state={"自动审批"};
        fx(()->{view.setDockStatusSource(()->state[0]);return null;});
        Label status=(Label)field("dockStatusLabel");
        fx(()->{assertTrue(status.isVisible());assertEquals("自动审批",status.getText());return null;});
        state[0]=null;
        fx(()->{view.refreshDockStatus();assertFalse(status.isVisible());return null;});
        state[0]="完全授权";
        fx(()->{view.refreshDockStatus();assertEquals("完全授权",status.getText());return null;});
    }
}
