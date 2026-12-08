package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class AgentMemoryRecallTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private AgentLoop loop(Path project,Path app,FakeLlmClient llm) {
        Workspace ws=new Workspace(project.toString());
        AgentLoop loop=new AgentLoop(llm,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(app),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){},null,ws,Session.create(ws.workDir(),"fake"));
        loop.setGlobalMemoryRoot(app);
        return loop;
    }

    @Test public void newConversationReceivesBoundedVerifiedIndexWithoutPrivateCrossProjectChat() throws Exception {
        Path app=tmp.newFolder("app").toPath();
        Path a=tmp.newFolder("project-a").toPath();Path b=tmp.newFolder("project-b").toPath();
        ProjectMemoryStore first=new ProjectMemoryStore(a);
        ProjectMemoryStore.Entry privateFact=first.remember("decision","项目一数据库仅在内网","已核验项目资料");
        first.setVerified(privateFact.id,true);
        ProjectMemoryStore global=ProjectMemoryStore.global(app);
        ProjectMemoryStore.Entry preference=global.remember("feedback","不要修改无关项目文件","用户显式共享");
        global.setVerified(preference.id,true);
        FakeLlmClient modelA=new FakeLlmClient();modelA.addTurn("收到");
        AgentLoop loopA=loop(a,app,modelA);
        try {
            loopA.runUserTurn("帮我写一个分析脚本");
            String request=content(modelA);
            assertTrue(request.contains("项目一数据库仅在内网"));
            assertTrue(request.contains("不要修改无关项目文件"));
            assertEquals(2,loopA.messages().size());
            assertEquals(Message.Role.USER,loopA.messages().get(0).role);
        } finally {loopA.shutdown();}
        FakeLlmClient modelB=new FakeLlmClient();modelB.addTurn("收到");
        AgentLoop loopB=loop(b,app,modelB);
        try {
            loopB.runUserTurn("帮我写一个分析脚本");
            String request=content(modelB);
            assertFalse(request.contains("项目一数据库仅在内网"));
            assertTrue(request.contains("不要修改无关项目文件"));
        } finally {loopB.shutdown();}
    }

    @Test public void optionalExtractionCreatesUnverifiedCandidateAfterSuccessfulTurn() throws Exception {
        Path app=tmp.newFolder("app2").toPath();Path project=tmp.newFolder("project").toPath();
        ProjectMemoryStore memory=new ProjectMemoryStore(project);memory.setAutoExtractEnabled(true);
        FakeLlmClient model=new FakeLlmClient();model.addTurn("收到");model.stopStatuses.add("completed");
        AgentLoop loop=loop(project,app,model);
        try {
            loop.runUserTurn("以后都先核对文件再修改");
            assertEquals(1,memory.list().size());
            assertFalse(memory.list().get(0).verified);
            assertTrue(memory.search("先核对文件",5).isEmpty());
        } finally {loop.shutdown();}
    }

    @Test public void globalIdentityIsVisibleAcrossProjectsOnlyAfterReviewAndWhileUseEnabled() throws Exception {
        Path app=tmp.newFolder("identity-app").toPath();
        Path project=tmp.newFolder("identity-project").toPath();
        ProjectMemoryStore profile=ProjectMemoryStore.global(app);
        profile.setGlobalGenerateEnabled(true);
        FakeLlmClient first=new FakeLlmClient();first.addTurn("收到");first.stopStatuses.add("completed");
        AgentLoop capture=loop(project,app,first);
        try { capture.runUserTurn("我是数据分析师"); }
        finally { capture.shutdown(); }
        assertEquals(1,profile.list().size());
        assertFalse(profile.list().get(0).verified);
        Path other=tmp.newFolder("other-project").toPath();
        FakeLlmClient before=new FakeLlmClient();before.addTurn("收到");
        AgentLoop noRecall=loop(other,app,before);
        try {noRecall.runUserTurn("做一个表格");assertFalse(content(before).contains("数据分析师"));}
        finally {noRecall.shutdown();}
        profile.setVerified(profile.list().get(0).id,true);
        profile.setGlobalUseEnabled(false);
        FakeLlmClient disabled=new FakeLlmClient();disabled.addTurn("收到");
        AgentLoop off=loop(other,app,disabled);
        try {off.runUserTurn("做一个表格");assertFalse(content(disabled).contains("数据分析师"));}
        finally {off.shutdown();}
        profile.setGlobalUseEnabled(true);
        FakeLlmClient enabled=new FakeLlmClient();enabled.addTurn("收到");
        AgentLoop on=loop(other,app,enabled);
        try {on.runUserTurn("做一个表格");assertTrue(content(enabled).contains("数据分析师"));}
        finally {on.shutdown();}
    }

    /** W16：召回精排默认关（不多发侧路请求）；开了以后词法多召回几条交给模型，按它回的编号顺序注入 */
    @Test public void llmRecallReranksOnlyWhenTheSwitchIsOn() throws Exception {
        Path app = tmp.newFolder("rerank-app").toPath();
        Path project = tmp.newFolder("rerank-project").toPath();
        ProjectMemoryStore memory = new ProjectMemoryStore(project);
        String[] texts = {"部署约定：先停服务再替换 jar，最后看启动日志", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行"};
        List<String> ids = new ArrayList<String>();
        for (String text : texts) {
            ProjectMemoryStore.Entry e = memory.remember("project", text, "用户明确要求");
            memory.setVerified(e.id, true);
            ids.add(e.id);
        }

        // 关（默认）：不多发请求，命中的几条按词法结果注入
        FakeLlmClient off = new FakeLlmClient(); off.addTurn("收到"); off.addTurn("收到");
        AgentLoop loopOff = loop(project, app, off);
        try { loopOff.runUserTurn("你好"); loopOff.runUserTurn("部署和周报的约定是什么"); }
        finally { loopOff.shutdown(); }
        assertTrue("默认不发精排请求", off.completeChatRequests.isEmpty());
        List<String> offOrder = recallOrder(lastRequest(off), ids);
        assertTrue(offOrder.toString(), offOrder.size() >= 2);

        // 开：模型回 [2,1]——第 2 行排到第 1 行前面
        FakeLlmClient on = new FakeLlmClient(); on.addTurn("收到"); on.addTurn("收到");
        AgentLoop loopOn = loop(project, app, on);
        loopOn.setLlmRecallEnabled(true);
        try {
            loopOn.runUserTurn("你好");
            assertTrue("没有可排的候选时不请求", on.completeChatRequests.isEmpty());
            on.compressResult = "[2,1]";
            loopOn.runUserTurn("部署和周报的约定是什么");
        } finally { loopOn.shutdown(); }
        assertEquals(1, on.completeChatRequests.size());
        java.util.regex.Matcher line = java.util.regex.Pattern
                .compile("\\n(\\d+)\\. project \\| .*?([0-9a-f-]{36})\\.md \\| ").matcher(on.completeChatRequests.get(0));
        java.util.Map<String, String> numbered = new java.util.HashMap<String, String>();
        while (line.find()) numbered.put(line.group(1), line.group(2));
        assertTrue(numbered.toString(), numbered.size() >= 2);
        List<String> onOrder = recallOrder(lastRequest(on), ids);
        assertEquals("只留模型挑的两条，按它给的顺序", java.util.Arrays.asList(numbered.get("2"), numbered.get("1")), onOrder);
        assertNotEquals("和词法顺序不一样才算排过", offOrder.subList(0, 2), onOrder);
    }

    /** 请求里「[项目记忆 id …」出现的先后 */
    private static List<String> recallOrder(String request, List<String> ids) {
        List<String[]> found = new ArrayList<String[]>();
        for (String id : ids) {
            int at = request.indexOf("[项目记忆 " + id);
            if (at >= 0) found.add(new String[]{String.valueOf(at), id});
        }
        java.util.Collections.sort(found, (a, b) -> a[0].compareTo(b[0]));
        List<String> order = new ArrayList<String>();
        for (String[] hit : found) order.add(hit[1]);
        return order;
    }

    private static String lastRequest(FakeLlmClient client) {
        StringBuilder out = new StringBuilder();
        for (Message message : client.requests.get(client.requests.size() - 1).messages)
            if (message.content != null) out.append(message.content).append('\n');
        return out.toString();
    }

    private static String content(FakeLlmClient client) {
        StringBuilder out=new StringBuilder();
        for(Message message:client.requests.get(0).messages)
            if(message.content!=null)out.append(message.content).append('\n');
        return out.toString();
    }
}
