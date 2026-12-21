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

    /** 通用已核验条目进入常驻索引；同一批条目不再发起精排或追加 Top-K 副本。 */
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

        // 开：通用条目全部已有常驻索引，因此没有索引外候选需要精排
        FakeLlmClient on = new FakeLlmClient(); on.addTurn("收到"); on.addTurn("收到");
        AgentLoop loopOn = loop(project, app, on);
        loopOn.setLlmRecallEnabled(true);
        try {
            loopOn.runUserTurn("你好");
            assertTrue("没有可排的候选时不请求", on.completeChatRequests.isEmpty());
            on.compressResult = "[2,1]";
            loopOn.runUserTurn("部署和周报的约定是什么");
        } finally { loopOn.shutdown(); }
        assertEquals("通用条目已在常驻索引中，不再发重复精排请求",0,on.completeChatRequests.size());
        List<String> onOrder = recallOrder(lastRequest(on), ids);
        assertEquals("同一批通用记忆只按常驻索引顺序出现",offOrder,onOrder);
        for(String id:ids)assertEquals("常驻索引与 Top-K 不重复",1,lastRequest(on).split(java.util.regex.Pattern.quote(id),-1).length-1);
    }

    /** 索引外候选仍走完整精排：开关关闭用词法，开启后按模型编号顺序注入。 */
    @Test public void llmRecallReranksIndexOutsideCandidates() throws Exception {
        Path app=tmp.newFolder("rerank-outside-app").toPath(),project=tmp.newFolder("rerank-outside-project").toPath();
        ProjectMemoryStore memory=new ProjectMemoryStore(project);
        String[] texts={"部署约定：先停服务再替换 jar，最后看启动日志","周报约定：周报固定周五下午提交","数据库约定：备份在凌晨两点执行"};
        FakeLlmClient off=new FakeLlmClient();off.addTurn("收到");off.addTurn("收到");
        AgentLoop loopOff=loop(project,app,off);
        List<String> offIds=new ArrayList<String>();
        try{
            loopOff.runUserTurn("你好");
            for(String text:texts)offIds.add(scopedVerified(memory,text,loopOff.session.taskState.id).id);
            loopOff.runUserTurn("部署和周报的约定是什么");
        }finally{loopOff.shutdown();}
        assertTrue(off.completeChatRequests.isEmpty());
        List<String> offOrder=recallOrder(lastRequest(off),offIds);assertTrue(offOrder.size()>=2);

        Path onProject=tmp.newFolder("rerank-outside-on-project").toPath();ProjectMemoryStore onMemory=new ProjectMemoryStore(onProject);
        FakeLlmClient on=new FakeLlmClient();on.addTurn("收到");on.addTurn("收到");
        AgentLoop loopOn=loop(onProject,app,on);loopOn.setLlmRecallEnabled(true);
        List<String> onIds=new ArrayList<String>();
        try{
            loopOn.runUserTurn("你好");
            assertTrue(on.completeChatRequests.isEmpty());
            for(String text:texts)onIds.add(scopedVerified(onMemory,text,loopOn.session.taskState.id).id);
            on.compressResult="[2,1]";loopOn.runUserTurn("部署和周报的约定是什么");
        }finally{loopOn.shutdown();}
        assertEquals(1,on.completeChatRequests.size());
        java.util.regex.Matcher line=java.util.regex.Pattern.compile("\\n(\\d+)\\. project \\| .*?([0-9a-f-]{36})\\.md \\| ").matcher(on.completeChatRequests.get(0));
        java.util.Map<String,String> numbered=new java.util.HashMap<String,String>();while(line.find())numbered.put(line.group(1),line.group(2));
        assertTrue(numbered.size()>=2);
        assertEquals(java.util.Arrays.asList(numbered.get("2"),numbered.get("1")),recallOrder(lastRequest(on),onIds));
        assertNotEquals(offOrder.subList(0,2),recallOrder(lastRequest(on),onIds));
    }

    @Test public void entriesTruncatedFromResidentIndexRemainRecallable() throws Exception {
        Path app=tmp.newFolder("truncate-app").toPath(),project=tmp.newFolder("truncate-project").toPath();
        ProjectMemoryStore memory=new ProjectMemoryStore(project);ProjectMemoryStore.Entry first=null;
        for(int i=0;i<201;i++){
            String text=i==0?"最早一条部署约定：先停服务再替换 jar":"普通项目约定第 "+i+" 条";
            ProjectMemoryStore.Entry entry=memory.remember("project",text,"用户明确要求");memory.setVerified(entry.id,true);
            if(i==0)first=entry;
        }
        FakeLlmClient model=new FakeLlmClient();model.addTurn("收到");
        AgentLoop loop=loop(project,app,model);
        try{loop.runUserTurn("最早一条部署约定是什么");}finally{loop.shutdown();}
        assertTrue("截断条目必须进入 Top-K",lastRequest(model).contains("[项目记忆 "+first.id));
    }

    /** 英文通用记忆同样常驻；有索引时不因中文查询再发精排或注入重复副本。 */
    @Test public void crossLanguageMemoryIsInjectedThroughTheRerankWithoutLexicalOverlap() throws Exception {
        Path app = tmp.newFolder("xlang-app").toPath();
        Path project = tmp.newFolder("xlang-project").toPath();
        ProjectMemoryStore memory = new ProjectMemoryStore(project);
        for (String text : new String[]{"周报约定：周报固定周五下午提交", "数据库约定：备份在凌晨两点执行"}) {
            ProjectMemoryStore.Entry e = memory.remember("project", text, "用户明确要求");
            memory.setVerified(e.id, true);
        }
        final String[] englishId={""};
        String question = "部署替换包之前要先做什么";
        assertTrue("前提：词法找不到任何一条", memory.search(question, 8).isEmpty());
        final int[] reranks = {0};
        FakeLlmClient on = new FakeLlmClient() {
            @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis) {
                reranks[0]++;
                for (String line : messages.get(messages.size() - 1).content.split("\n"))
                    if (line.matches("\\d+\\. .*" + englishId[0] + "\\.md.*")) return "[" + line.substring(0, line.indexOf('.')) + "]";
                return "[]";
            }
        };
        on.addTurn("收到"); on.addTurn("收到");
        AgentLoop loop = loop(project, app, on);
        loop.setLlmRecallEnabled(true);
        try {
            loop.runUserTurn("你好");
            assertEquals("新对话的开头已经把这几条列为已核验索引：没有别的可排，不请求", 0, reranks[0]);
            englishId[0]=scopedVerified(memory,"Deploy convention: stop the service before replacing the jar, then check the startup log",loop.session.taskState.id).id;
            loop.runUserTurn(question);
        } finally { loop.shutdown(); }
        assertEquals("索引外英文候选经模型选中",1,reranks[0]);
        assertTrue(lastRequest(on),lastRequest(on).contains("[项目记忆 "+englishId[0]));
    }

    /** WP6：精排请求超时时保留词法结果，顺序和开关关着时一样，回合照常完成 */
    @Test public void aRerankTimeoutKeepsTheLexicalMemoriesInTheDefaultOrder() throws Exception {
        Path app = tmp.newFolder("timeout-app").toPath();
        Path project = tmp.newFolder("timeout-project").toPath();
        ProjectMemoryStore memory = new ProjectMemoryStore(project);
        List<String> ids = new ArrayList<String>();
        for (String text : new String[]{"部署约定：先停服务再替换 jar，最后看启动日志", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行"}) {
            ProjectMemoryStore.Entry e = memory.remember("project", text, "用户明确要求");
            memory.setVerified(e.id, true);
            ids.add(e.id);
        }
        String question = "部署和周报的约定是什么";
        FakeLlmClient off = new FakeLlmClient(); off.addTurn("收到"); off.addTurn("收到");
        AgentLoop loopOff = loop(project, app, off);
        try {
            loopOff.runUserTurn("你好");
            for(String text:new String[]{"部署约定：先停服务再替换 jar，最后看启动日志","周报约定：周报固定周五下午提交","数据库约定：备份在凌晨两点执行"})
                scopedVerified(memory,text,loopOff.session.taskState.id);
            loopOff.runUserTurn(question);
        } finally { loopOff.shutdown(); }
        List<String> offOrder = recallOrder(lastRequest(off), java.util.Arrays.asList("部署约定","周报约定","数据库约定"));

        final int[] reranks = {0};
        FakeLlmClient slow = new FakeLlmClient() {
            @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis)
                    throws com.minion.core.llm.LlmException {
                reranks[0]++;
                throw new com.minion.core.llm.LlmException(com.minion.core.llm.LlmException.Type.TIMEOUT, "预算化短问答超时", false);
            }
        };
        slow.addTurn("收到"); slow.addTurn("收到");
        AgentLoop loopOn = loop(project, app, slow);
        loopOn.setLlmRecallEnabled(true);
        try {
            loopOn.runUserTurn("你好");
            for(String text:new String[]{"部署约定：先停服务再替换 jar，最后看启动日志","周报约定：周报固定周五下午提交","数据库约定：备份在凌晨两点执行"})
                scopedVerified(memory,text,loopOn.session.taskState.id);
            loopOn.runUserTurn(question);
        } finally { loopOn.shutdown(); }
        assertEquals("索引外候选发生一次精排并超时",1,reranks[0]);
        assertEquals("超时之后给的就是默认路径的词法结果", offOrder, recallOrder(lastRequest(slow), java.util.Arrays.asList("部署约定","周报约定","数据库约定")));
        assertEquals("两个回合的主请求都照常发出", off.requests.size(), slow.requests.size());
    }

    /** WP6：写到会话上的精排预算（整次墙钟超时、输出上限）就是那次请求实际用的 */
    @Test public void theRerankBudgetOnTheLoopIsWhatTheRequestUses() throws Exception {
        Path app = tmp.newFolder("budget-app").toPath();
        Path project = tmp.newFolder("budget-project").toPath();
        ProjectMemoryStore memory = new ProjectMemoryStore(project);
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行"}) {
            ProjectMemoryStore.Entry e = memory.remember("project", text, "用户明确要求");
            memory.setVerified(e.id, true);
        }
        final List<Long> deadlines = new ArrayList<Long>();
        final List<Integer> caps = new ArrayList<Integer>();
        FakeLlmClient on = new FakeLlmClient() {
            @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis) {
                deadlines.add(timeoutMillis);
                caps.add(maxTokens);
                return "[1]";
            }
        };
        on.addTurn("收到"); on.addTurn("收到");
        AgentLoop loop = loop(project, app, on);
        loop.setLlmRecallEnabled(true);
        loop.configureLlmRecall(2500L, 128);
        try {
            loop.runUserTurn("你好");
            scopedVerified(memory,"部署约定：先停服务再替换 jar",loop.session.taskState.id);
            scopedVerified(memory,"周报约定：周报固定周五下午提交",loop.session.taskState.id);
            loop.runUserTurn("部署和周报的约定是什么");
        } finally { loop.shutdown(); }
        assertEquals(java.util.Collections.singletonList(2500L),deadlines);
        assertEquals(java.util.Collections.singletonList(128),caps);
    }

    @Test public void emptyResidentRecallKeepsFixedEmptyResultInsteadOfGlobalProfileDuplicate() throws Exception {
        Path app=tmp.newFolder("fixed-app").toPath(),project=tmp.newFolder("fixed-project").toPath();
        ProjectMemoryStore global=ProjectMemoryStore.global(app);
        ProjectMemoryStore.Entry entry=global.remember("user","我偏好简洁回答","用户明确要求");global.setVerified(entry.id,true);
        AgentLoop loop=loop(project,app,new FakeLlmClient());
        try{
            loop.memoryRecallPending=true;loop.recallUserText="你好";
            assertNull(loop.recallForRequest());
            Message cached=loop.recallForRequest();
            assertNotNull("空召回也必须保留 fixedRecall",cached);
            assertTrue("空召回不得留下多余空换行",cached.content==null||cached.content.isEmpty());
            assertFalse("不得回退 globalProfileHint 重复注入",cached.content!=null&&cached.content.contains(entry.id));
        }finally{loop.shutdown();}
    }

    /** 新对话、新任务不自动带进别的对话的任务摘要、触碰文件和交付物（跨会话情景记忆）：只有用户这句话明确提到之前的工作时
     *  才取，和「历史原文」同一道门 */
    @Test public void otherConversationsTaskSummariesComeInOnlyWhenTheUserRefersToEarlierWork() throws Exception {
        Path app=tmp.newFolder("app-ep").toPath();Path project=tmp.newFolder("project-ep").toPath();
        // 另一个对话做完的任务：目标、摘要、触碰文件、交付物（EpisodeStore.record 落盘时文件和交付并排在摘要里）
        java.nio.file.Files.createDirectories(project.resolve(".minion"));
        String episode="{\"sessionId\":\"other-session\",\"taskId\":\"t-other\",\"objective\":\"整理七家企业报关数据\","
                +"\"summary\":\"已生成报关分析报告\\n目标: 整理七家企业报关数据\\n触碰文件: 七家企业报关数据.xlsx\\n交付: 报关分析报告.docx\","
                +"\"at\":1,\"files\":[\"七家企业报关数据.xlsx\"],\"artifacts\":[\"报关分析报告.docx\"]}";
        java.nio.file.Files.write(project.resolve(".minion").resolve("episodes.jsonl"),
                (episode+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));

        FakeLlmClient fresh=new FakeLlmClient();fresh.addTurn("收到");
        AgentLoop loop=loop(project,app,fresh);
        try {
            loop.runUserTurn("帮我整理七家企业报关数据并生成报关分析报告");   // 字面和那个任务重合，但没有提到“之前 / 上次”
            String request=content(fresh);
            assertFalse("新对话不应带进别的对话的任务摘要",request.contains("[相关历史任务摘要"));
            assertFalse(request.contains("报关分析报告.docx"));
        } finally {loop.shutdown();}

        FakeLlmClient referring=new FakeLlmClient();referring.addTurn("收到");
        AgentLoop referringLoop=loop(project,app,referring);
        try {
            referringLoop.runUserTurn("上次整理七家企业报关数据那个任务的内容是什么");
            String request=content(referring);
            assertTrue(request,request.contains("[相关历史任务摘要 t-other"));
            assertTrue(request.contains("报关分析报告.docx"));
        } finally {referringLoop.shutdown();}
    }

    private static ProjectMemoryStore.Entry scopedVerified(ProjectMemoryStore store,String text,String taskId) throws Exception {
        ProjectMemoryStore.Details details=new ProjectMemoryStore.Details();details.conditions=new ProjectMemoryStore.Conditions();details.conditions.revision=1L;
        ProjectMemoryStore.Entry entry=store.remember("project",text,"用户明确要求",details);store.setVerified(entry.id,true);return entry;
    }

    /** 请求里常驻索引或 Top-K 中各条目 ID 的出现先后。 */
    private static List<String> recallOrder(String request, List<String> ids) {
        List<String[]> found = new ArrayList<String[]>();
        for (String id : ids) {
            int at = request.indexOf(id);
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
