package com.minion.gui.command;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.context.MemoryTool;
import com.minion.gui.chat.ToolLabels;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

public class MemoryCommandAndLabelTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Path project,app;
    private Session session;
    private AgentLoop loop;
    private SessionHandle handle;
    private CommandDispatcher dispatcher;

    @Before public void setUp() throws Exception {
        project=tmp.newFolder("project").toPath();app=tmp.newFolder("app").toPath();
        session=Session.create(project.toString(),"fake");
        Workspace workspace=new Workspace(project.toString());
        ToolRegistry registry=new ToolRegistry();registry.register(new MemoryTool(workspace,null,null,session.id,session,app));
        FakeLlmClient llm=new FakeLlmClient();
        loop=new AgentLoop(llm,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(app),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){},null,workspace,session);
        handle=new SessionHandle(session.id,"ws",session,loop,new SessionController(),"记忆",false,llm);
        dispatcher=new CommandDispatcher();
    }

    @After public void tearDown() { if(loop!=null)loop.shutdown();if(handle!=null)handle.pool.shutdownNow(); }

    @Test public void memoryCommandsCoverBothDomainsSearchPinVerifyForgetAndRebuild() throws Exception {
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry entry=store.remember("project","周报格式先给结论","用户明确要求");
        String shortId=entry.id.substring(0,8);
        assertTrue(dispatcher.dispatch(handle,"/memory pin "+shortId).contains("已置顶"));
        assertTrue(store.read(entry.id).pinned);
        assertTrue(dispatcher.dispatch(handle,"/memory unpin "+shortId).contains("已取消置顶"));
        String six=entry.id.substring(0,6);
        assertTrue(dispatcher.dispatch(handle,"/memory pin "+six).contains("已置顶"));
        assertTrue(dispatcher.dispatch(handle,"/memory unpin "+six).contains("已取消置顶"));
        assertTrue(dispatcher.dispatch(handle,"/memory verify --------").contains("6–36"));
        assertTrue(dispatcher.dispatch(handle,"/memory verify "+shortId).contains("已核验"));
        String found=dispatcher.dispatch(handle,"/memory search 周报 格式");
        assertTrue(found,found.contains("周报格式先给结论"));
        assertTrue(dispatcher.dispatch(handle,"/memory list").contains(entry.id));
        assertTrue(dispatcher.dispatch(handle,"/memory status").contains("项目记忆"));
        assertTrue(dispatcher.dispatch(handle,"/memory rebuild").contains("同步重建"));

        ProjectMemoryStore global=ProjectMemoryStore.global(app);
        ProjectMemoryStore.Entry profile=global.remember("user","我偏好简洁回答","用户明确要求");
        assertTrue("测试不预插授权消息，必须走真实本地命令入口",session.messages.isEmpty());
        assertTrue(dispatcher.dispatch(handle,"/memory global_verify "+profile.id.substring(0,9).toUpperCase(java.util.Locale.ROOT)).contains("已核验"));
        assertTrue("本地命令回显不得伪造会话授权历史",session.messages.isEmpty());
        assertTrue(dispatcher.dispatch(handle,"/memory global").contains("简洁回答"));
        String forgotten=dispatcher.dispatch(handle,"/memory forget "+shortId);
        assertTrue(forgotten,forgotten.contains("memory/trash"));
    }

    @Test public void toolLabelsExplainMemoryActions() {
        assertEquals("保存项目记忆",ToolLabels.detail("Memory","{\"action\":\"remember\"}"));
        assertEquals("保存全局记忆",ToolLabels.detail("Memory","{\"action\":\"global_remember\"}"));
        assertEquals("核验记忆 abcd1234",ToolLabels.detail("Memory","{\"action\":\"verify\",\"id\":\"abcd1234\"}"));
        assertEquals("检索记忆 周报",ToolLabels.detail("Memory","{\"action\":\"search\",\"query\":\"周报\"}"));
        assertEquals("置顶记忆 abcd1234",ToolLabels.detail("Memory","{\"action\":\"pin\",\"id\":\"abcd1234\"}"));
        assertEquals("取消置顶记忆 abcd1234",ToolLabels.detail("Memory","{\"action\":\"unpin\",\"id\":\"abcd1234\"}"));
        assertEquals("更新记忆交接",ToolLabels.detail("Memory","{\"action\":\"HANDOFF\"}"));
    }
}
