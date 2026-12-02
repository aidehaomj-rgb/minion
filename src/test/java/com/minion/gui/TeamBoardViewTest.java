package com.minion.gui;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.team.TeamMailbox;
import com.minion.gui.session.SessionManager;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.ListView;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 团队面板每秒刷新：邮箱没变就不换列表（每秒换一个新的 ObservableList 会让 ListView 重建单元格、丢掉选中） */
public class TeamBoardViewTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    /** 邮箱目录换成临时目录；后台任务同步执行；不启动 teammate 线程 */
    private final class Manager extends SessionManager {
        private final Path teams;
        Manager(Path jar,Path teams){
            super(new com.minion.core.tools.confirm.ConfirmUi(){
                @Override public Decision ask(String message){return Decision.REJECT;}
            },Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
            this.teams=teams;
        }
        @Override public LlmClient newLlm(ModelConfig mc){return new FakeLlmClient();}
        @Override public Path teamsRoot(){return teams;}
        @Override public com.minion.core.team.TeammateRunner teamRunner(){return null;}
        @Override public boolean background(Runnable work){work.run();return true;}
    }

    @Test public void unchangedMailboxKeepsTheListInstanceAndTheSelection()throws Exception{
        new JFXPanel();
        Path root=tmp.newFolder("teams").toPath();
        TeamMailbox mailbox=new TeamMailbox(root,"team1");
        mailbox.create(Arrays.asList("lead","dev1"));
        mailbox.send("lead","*","text","hi");
        Manager manager=new Manager(tmp.newFolder("jar").toPath(),root);
        final TeamBoardView view=fx(()->new TeamBoardView(manager,null));
        try{
            final ListView<String> messages=field(view,"messages");
            long deadline=System.currentTimeMillis()+10000;
            while(System.currentTimeMillis()<deadline&&fx(()->messages.getItems().size())!=1)Thread.sleep(30);
            assertEquals(1,fx(()->messages.getItems().size()).intValue());
            final Object[] first=new Object[1];
            fx(()->{messages.getSelectionModel().select(0);first[0]=messages.getItems();return null;});
            // 邮箱没变：多刷几次（含定时器的一拍），列表实例与选中都不变
            for(int i=0;i<3;i++){refreshAndWait(view);Thread.sleep(400);}
            assertSame("邮箱没变就不该换列表",first[0],fx(()->messages.getItems()));
            assertEquals(0,fx(()->messages.getSelectionModel().getSelectedIndex()).intValue());
            // 邮箱变了：列表更新
            mailbox.send("dev1","lead","text","reply");
            deadline=System.currentTimeMillis()+10000;
            while(System.currentTimeMillis()<deadline&&fx(()->messages.getItems().size())!=2){
                refreshAndWait(view);Thread.sleep(100);
            }
            assertEquals(2,fx(()->messages.getItems().size()).intValue());
            assertNotSame(first[0],fx(()->messages.getItems()));
        }finally{fx(()->{view.dispose();return null;});}
    }

    /** 刷新结果经 runLater 回到界面线程：调用后再排一个屏障，等它执行完 */
    private static void refreshAndWait(TeamBoardView view)throws Exception{
        fx(()->{
            java.lang.reflect.Method refresh=TeamBoardView.class.getDeclaredMethod("refresh");
            refresh.setAccessible(true);refresh.invoke(view);
            return null;
        });
        CountDownLatch done=new CountDownLatch(1);
        javafx.application.Platform.runLater(done::countDown);
        assertTrue("界面线程没有处理刷新结果",done.await(10,TimeUnit.SECONDS));
    }

    @SuppressWarnings("unchecked")
    private static <T>T field(Object owner,String name)throws Exception{
        java.lang.reflect.Field field=owner.getClass().getDeclaredField(name);
        field.setAccessible(true);return (T)field.get(owner);
    }

    private static <T>T fx(Callable<T> task)throws Exception{
        FutureTask<T> future=new FutureTask<T>(task);javafx.application.Platform.runLater(future);
        return future.get(15,TimeUnit.SECONDS);
    }
}
