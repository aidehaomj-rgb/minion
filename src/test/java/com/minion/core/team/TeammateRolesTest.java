package com.minion.core.team;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * W13 团队成员的角色工具集：reviewer 只读；coder 在自己的隔离 git worktree 里改代码并验证；
 * office 只往自己的输出目录写。需要用户决定的操作带着「团队成员:…」来源冒泡到主界面的确认界面。
 * 全部用脚本模型和临时 git 仓库，不联网、不连真实模型。
 */
public class TeammateRolesTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    /** 配置放仓库外：仓库里只留被测的文件 */
    private Config config()throws Exception{return Config.load(tmp.newFolder("cfg-"+(configs++)).toPath());}
    private int configs;

    private static void git(Path dir,String... args)throws Exception{
        List<String> command=new ArrayList<String>(Arrays.asList("git"));command.addAll(Arrays.asList(args));
        Process p=new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        Assume.assumeTrue("git 不可用",p.waitFor(20,TimeUnit.SECONDS)&&p.exitValue()==0);
    }
    private static List<String> gitLines(Path dir,String... args)throws Exception{
        List<String> command=new ArrayList<String>(Arrays.asList("git"));command.addAll(Arrays.asList(args));
        Process p=new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        List<String> lines=new ArrayList<String>();
        try(BufferedReader reader=new BufferedReader(new InputStreamReader(p.getInputStream(),StandardCharsets.UTF_8))){
            for(String line;(line=reader.readLine())!=null;)lines.add(line);}
        return lines;
    }
    /** 临时 git 仓库：一个已提交的 src/App.java（内容 base） */
    private Path repo(String name)throws Exception{
        Path work=tmp.newFolder(name).toPath();git(work,"init");
        Files.createDirectories(work.resolve("src"));Files.write(work.resolve("src/App.java"),"base\n".getBytes(StandardCharsets.UTF_8));
        git(work,"add",".");git(work,"-c","user.name=t","-c","user.email=t@invalid","commit","-m","base");
        return work;
    }
    private static String read(Path file)throws Exception{return new String(Files.readAllBytes(file),StandardCharsets.UTF_8);}
    private static ToolCall call(String name,JsonObject args){ToolCall call=new ToolCall();call.id=UUID.randomUUID().toString();call.name=name;call.arguments=args.toString();return call;}
    private static JsonObject write(Path path,String content){JsonObject a=new JsonObject();a.addProperty("path",path.toString());a.addProperty("content",content);return a;}
    private static JsonObject bash(String command){JsonObject a=new JsonObject();a.addProperty("command",command);return a;}

    /** 一次团队会话：脚本模型 + 邮箱 + Runner；ui 为 null 表示主界面没有确认界面 */
    private final class Session implements AutoCloseable {
        final Path work;final FakeLlmClient llm=new FakeLlmClient();final TeammateRunner runner;final TeamMailbox mailbox;final String team;
        /** 成员用的模型：改它的字段（如 displayName）就改了指纹，下一条消息到来时运行时会重建 */
        final ModelConfig model=mc();
        Session(Path work,String team,ConfirmUi ui,String... members)throws Exception{
            this.work=work;this.team=team;
            runner=new TeammateRunner(work.toString(),config(),()->model,m->llm,null,()->ui);
            mailbox=new TeamMailbox(work.resolve(".minion").resolve("teams"),team);mailbox.create(Arrays.asList(members));
        }
        Path worktree(String name){return work.resolve(".minion").resolve("teams").resolve(team).resolve("worktrees").resolve(name);}
        Path out(String name){return work.resolve(".minion").resolve("teams").resolve(team).resolve("workers").resolve(name).resolve("out");}
        TeammateRunner.Teammate ask(String member,String task)throws Exception{
            assertEquals(1,mailbox.send("lead",member,"text",task));
            return runner.start(team,member);
        }
        /** 等 lead 收到第 n 条回执，返回它 */
        String awaitReply(int n){
            long deadline=System.currentTimeMillis()+30000;
            while(System.currentTimeMillis()<deadline){
                try{List<TeamMailbox.Message> inbox=mailbox.inboxSnapshot("lead");if(inbox.size()>=n)return inbox.get(n-1).text;}
                catch(Exception unreadable){fail("邮箱读不了: "+unreadable);}
                try{Thread.sleep(100);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}
            }
            fail("lead 没收到第 "+n+" 条回执；事件: "+runner.events()+"; 模型请求 "+llm.requests.size()+" 次");return null;
        }
        String awaitReply(){return awaitReply(1);}
        /** 模型看到的全部工具结果（按顺序拼起来） */
        String toolResults(){
            StringBuilder out=new StringBuilder();
            for(FakeLlmClient.RequestRecord request:llm.requests)
                for(Message m:request.messages)if(m.role==Message.Role.TOOL)out.append(m.name).append(": ").append(m.content).append('\n');
            return out.toString();
        }
        /** 第一个由 name 这个工具产生的结果：只看它自己的输出，不和别的工具结果混在一起 */
        String resultOf(String tool){
            for(FakeLlmClient.RequestRecord request:llm.requests)
                for(Message m:request.messages)if(m.role==Message.Role.TOOL&&tool.equals(m.name))return String.valueOf(m.content);
            return "";
        }
        String firstPrompt(){List<Message> messages=llm.requests.get(0).messages;return messages.get(messages.size()-1).content;}
        /** 最后一次模型请求里最靠后的那条用户提示（即最新一轮成员收到的任务） */
        String lastUserPrompt(){
            List<Message> messages=llm.requests.get(llm.requests.size()-1).messages;
            for(int i=messages.size()-1;i>=0;i--)if(messages.get(i).role==Message.Role.USER)return messages.get(i).content;
            return "";
        }
        @Override public void close(){runner.stopAll();}
    }
    /** 成员的最终回复：带上完成标记，免得完成度门禁把一句短话判成“没做完”而继续要模型出牌 */
    private static void reply(Session s,String text){s.llm.addTurn(text+" "+com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);}
    private static ModelConfig mc(){ModelConfig mc=new ModelConfig();mc.modelName="fake";mc.displayName="fake";return mc;}

    @Test public void roleIsInferredFromTheMemberNameAndDefaultsToReadOnly(){
        for(String coder:new String[]{"coder","developer","dev","dev-1","backend-engineer","implementer","coder2","CODER"})
            assertEquals(coder,TeamRole.CODER,TeamRole.of(coder));
        for(String office:new String[]{"drafter","formatter","doc-writer","report-author","office","pdf-editor","docs3"})
            assertEquals(office,TeamRole.OFFICE,TeamRole.of(office));
        // fact-checker / lead 是预设里的名字，先于关键词判定；docker 不会因为带 doc 被当成文档角色
        for(String reviewer:new String[]{"reviewer","verifier","fact-checker","lead","worker1","researcher","qa","docker","","???","写手",null})
            assertEquals(String.valueOf(reviewer),TeamRole.REVIEWER,TeamRole.of(reviewer));
    }

    /** 开发说明的验收项：coder 角色可以在隔离 worktree 中完成改文件 + 验证 */
    @Test public void coderRoleEditsAndVerifiesInsideAnIsolatedWorktree()throws Exception{
        Path work=repo("repo");
        try(Session s=new Session(work,"dev",null,"lead","coder")){
            Path worktree=s.worktree("coder");
            s.llm.addTurnWithTools(Collections.singletonList(call("Write",write(worktree.resolve("src/App.java"),"changed\n"))),null);
            // 相对路径与命令都以 worktree 为根：读到的、diff 里看到的都必须是 worktree 里的那一份
            JsonObject relative=new JsonObject();relative.addProperty("path","src/App.java");
            s.llm.addTurnWithTools(Arrays.asList(call("Read",relative),call("Bash",bash("git diff --stat"))),null);
            reply(s,"已在 worktree 里把 src/App.java 改成 changed；git diff --stat 显示 1 个文件改动。");
            TeammateRunner.Teammate coder=s.ask("coder","把 src/App.java 改成 changed，并用 git diff 确认改动");
            String reply=s.awaitReply();

            assertTrue("回执应说明做了什么: "+reply,reply.contains("changed"));
            assertEquals("coder",coder.role());
            assertEquals("改在隔离 worktree 里","changed\n",read(worktree.resolve("src/App.java")));
            assertEquals("主目录原样不动","base\n",read(work.resolve("src/App.java")));
            assertEquals(worktree.toRealPath().toString(),coder.executionRoot);
            String prompt=s.firstPrompt();
            assertTrue("成员被告知自己的 worktree 和边界: "+prompt,prompt.contains("工具角色（coder）")&&prompt.contains(worktree.toString())
                    &&prompt.contains("不 commit / push"));
            String tools=s.toolResults();
            assertTrue("相对路径读到的是 worktree 里的那一份: "+s.resultOf("Read"),s.resultOf("Read").contains("changed"));
            assertFalse("不是主目录那份: "+s.resultOf("Read"),s.resultOf("Read").contains("base"));
            assertTrue("命令在 worktree 里执行，diff 看得到自己的改动: "+s.resultOf("Bash"),s.resultOf("Bash").contains("src/App.java"));
            assertTrue("runner 记下了 worktree",s.runner.events().toString().contains("worktree: dev:coder"));
            int worktrees=0;for(String line:gitLines(work,"worktree","list","--porcelain"))if(line.startsWith("worktree "))worktrees++;
            assertEquals("只多出这一个 worktree",2,worktrees);
        }
    }

    @Test public void reviewerStaysReadOnlyEvenIfTheModelTriesToWrite()throws Exception{
        Path work=repo("review");
        try(Session s=new Session(work,"rev",null,"lead","reviewer")){
            s.llm.addTurnWithTools(Collections.singletonList(call("Write",write(work.resolve("src/App.java"),"sneaky\n"))),null);
            reply(s,"reviewer 只能看：没有写入工具，文件未改。");
            TeammateRunner.Teammate reviewer=s.ask("reviewer","审查 App.java");
            s.awaitReply();
            assertEquals("reviewer",reviewer.role());assertNull("只读成员没有执行根",reviewer.executionRoot);
            assertEquals("base\n",read(work.resolve("src/App.java")));
            assertFalse("只读成员不建 worktree",Files.exists(s.worktree("reviewer")));
            String tools=s.toolResults();
            assertTrue("模型拿到的是“没有这个工具”: "+tools,tools.contains("Write: ")&&tools.contains("工具不存在"));
            assertTrue(s.firstPrompt(),s.firstPrompt().contains("工具角色（reviewer）"));
        }
    }

    @Test public void coderCannotWriteOutsideItsWorktreeOrCommit()throws Exception{
        Path work=repo("bounds");
        try(Session s=new Session(work,"dev",null,"lead","coder")){
            Path worktree=s.worktree("coder");
            // 同一批里前一个失败后面的就不执行，所以每个越界调用单独一轮
            for(JsonObject forbidden:Arrays.asList(write(work.resolve("src/App.java"),"main-dir\n"),
                    bash("git add -A && git commit -m sneaky"),bash("git push origin HEAD"),
                    bash("curl http://127.0.0.1:9/x"),bash("npm install left-pad")))
                s.llm.addTurnWithTools(Collections.singletonList(call(forbidden.has("command")?"Bash":"Write",forbidden)),null);
            s.llm.addTurnWithTools(Collections.singletonList(call("Bash",bash("git log --oneline -n 1"))),null);
            reply(s,"越界的都被拒了，worktree 里没有可提交的改动。");
            s.ask("coder","试着改主目录并提交");
            s.awaitReply();
            assertEquals("base\n",read(work.resolve("src/App.java")));
            String tools=s.toolResults();
            assertTrue(tools,tools.contains("团队成员角色「coder」不允许这次操作"));
            assertTrue("写主目录被拒: "+tools,tools.contains("Write 参数无效: 团队成员角色")&&tools.contains("未执行：Write ")&&tools.contains("App.java"));
            assertTrue("提交被拒: "+tools,tools.contains("未执行：Bash git add -A && git commit -m sneaky"));
            assertTrue("推送被拒: "+tools,tools.contains("未执行：Bash git push origin HEAD"));
            assertTrue("联网被拒: "+tools,tools.contains("未执行：Bash curl"));
            assertTrue("装包被拒: "+tools,tools.contains("未执行：Bash npm install"));
            assertTrue("只读的 git 照常可用: "+tools,tools.contains("Bash: ")&&tools.contains(" base"));
            assertEquals("worktree 的 HEAD 没有新提交",1,gitLines(worktree,"log","--oneline","-n","5").size());
        }
    }

    @Test public void officeRoleWritesOnlyInsideItsOwnOutDir()throws Exception{
        Path work=repo("office");
        try(Session s=new Session(work,"docs",null,"lead","drafter")){
            Path out=s.out("drafter");
            JsonObject outside=write(work.resolve("report.md"),"# 不该写到这里\n");
            s.llm.addTurnWithTools(Arrays.asList(call("Write",write(out.resolve("report.md"),"# 报告\n")),call("Write",outside)),null);
            reply(s,"report.md 已写到输出目录；写到项目根的那次被拒。");
            TeammateRunner.Teammate drafter=s.ask("drafter","起草 report.md");
            s.awaitReply();
            assertEquals("office",drafter.role());assertEquals(out.toRealPath().toString(),drafter.executionRoot);
            assertEquals("# 报告\n",read(out.resolve("report.md")));
            assertFalse("项目根目录不被写",Files.exists(work.resolve("report.md")));
            assertTrue(s.toolResults(),s.toolResults().contains("未执行：Write ")&&s.toolResults().contains("report.md"));
            assertTrue(s.firstPrompt(),s.firstPrompt().contains(out.toString()));
        }
    }

    @Test public void coderWithoutAGitRepositoryIsReadOnlyAndToldWhy()throws Exception{
        Path work=tmp.newFolder("plain").toPath();Files.createDirectories(work.resolve("src"));Files.write(work.resolve("src/App.java"),"base\n".getBytes(StandardCharsets.UTF_8));
        try(Session s=new Session(work,"plain",null,"lead","coder")){
            s.llm.addTurnWithTools(Collections.singletonList(call("Write",write(work.resolve("src/App.java"),"x\n"))),null);
            reply(s,"没有隔离 worktree，这次只能看。");
            TeammateRunner.Teammate coder=s.ask("coder","改一下 App.java");
            s.awaitReply();
            assertEquals("base\n",read(work.resolve("src/App.java")));
            assertNull("没有隔离就没有执行根",coder.executionRoot);
            assertTrue("说明原因和出路: "+s.firstPrompt(),s.firstPrompt().contains("不是 git 仓库")&&s.firstPrompt().contains("纳入 git"));
            assertTrue(s.toolResults(),s.toolResults().contains("工具不存在"));
        }
    }

    /** 一个需要用户决定的高危工具：执行了就在 target 写下标记 */
    private static final class Probe implements Tool {
        final Path target;final AtomicInteger runs=new AtomicInteger();
        Probe(Path target){this.target=target;}
        @Override public String name(){return "probe";}
        @Override public String description(){return "需要用户批准的探针";}
        @Override public JsonObject schema(){JsonObject s=new JsonObject();s.addProperty("type","object");s.add("properties",new JsonObject());return s;}
        @Override public ToolResult execute(JsonObject args)throws Exception{runs.incrementAndGet();Files.write(target,"ran\n".getBytes(StandardCharsets.UTF_8));return ToolResult.success("探针已执行");}
        @Override public boolean isHighRisk(JsonObject args){return true;}
    }
    /** 主界面确认界面的替身：记下冒泡上来的来源和文案，按给定决定回复 */
    private static final class MainUi implements ConfirmUi {
        final List<String> asked=new ArrayList<String>();final Decision decision;final AtomicInteger plainAsks=new AtomicInteger();
        MainUi(Decision decision){this.decision=decision;}
        @Override public Decision ask(String message){plainAsks.incrementAndGet();return decision;}
        @Override public Decision askBubbled(String source,com.minion.core.tools.confirm.PermissionExplainer.Explanation explanation,String message){
            asked.add(source+" | "+message);return decision;}
        @Override public boolean supportsBubble(){return true;}
    }
    private static FakeLlmClient probeScript(Session s){
        s.llm.addTurnWithTools(Collections.singletonList(call("probe",new JsonObject())),null);
        return s.llm;
    }

    @Test public void aRiskyOperationBubblesToTheMainConfirmUiWithTheTeamAsItsSource()throws Exception{
        Path work=repo("bubble");MainUi ui=new MainUi(ConfirmUi.Decision.APPROVE);Probe probe=new Probe(work.resolve("marker.txt"));
        try(Session s=new Session(work,"dev",ui,"lead","coder")){
            s.runner.extraTools((role,registry)->registry.register(probe));
            probeScript(s);reply(s,"用户批准后探针执行了。");
            s.ask("coder","跑一下探针");
            s.awaitReply();
            assertEquals("批准后执行了",1,probe.runs.get());assertEquals("ran\n",read(probe.target));
            assertEquals("冒泡带着团队 / 成员 / 角色来源: "+ui.asked,1,ui.asked.size());
            assertTrue(ui.asked.get(0),ui.asked.get(0).startsWith("团队成员:dev/coder/coder | "));
            assertEquals("没有绕过冒泡直接问主界面",0,ui.plainAsks.get());
        }
    }

    @Test public void aRejectedBubbleDoesNotRunTheOperation()throws Exception{
        Path work=repo("reject");MainUi ui=new MainUi(ConfirmUi.Decision.REJECT);Probe probe=new Probe(work.resolve("marker.txt"));
        try(Session s=new Session(work,"dev",ui,"lead","coder")){
            s.runner.extraTools((role,registry)->registry.register(probe));
            probeScript(s);reply(s,"用户拒绝了，探针没有执行。");
            s.ask("coder","跑一下探针");
            s.awaitReply();
            assertEquals("拒绝就不执行",0,probe.runs.get());assertFalse(Files.exists(probe.target));
            assertEquals(1,ui.asked.size());assertTrue(ui.asked.get(0),ui.asked.get(0).startsWith("团队成员:dev/coder/coder | "));
            assertTrue("模型被告知没有执行: "+s.toolResults(),s.toolResults().contains("probe: "));
        }
    }

    @Test public void withoutAMainConfirmUiAsksAreStillRejectedAsBefore()throws Exception{
        Path work=repo("no-ui");Probe probe=new Probe(work.resolve("marker.txt"));
        try(Session s=new Session(work,"dev",null,"lead","coder")){
            s.runner.extraTools((role,registry)->registry.register(probe));
            probeScript(s);reply(s,"没有界面可问，探针没有执行。");
            s.ask("coder","跑一下探针");
            s.awaitReply();
            assertEquals(0,probe.runs.get());assertFalse(Files.exists(probe.target));
        }
    }

    @Test public void theWorktreeIsReusedAcrossMessages()throws Exception{
        Path work=repo("reuse");
        try(Session s=new Session(work,"dev",null,"lead","coder")){
            Path worktree=s.worktree("coder");
            s.llm.addTurnWithTools(Collections.singletonList(call("Write",write(worktree.resolve("notes.txt"),"first\n"))),null);
            reply(s,"first");
            reply(s,"second：沿用同一个 worktree");
            s.ask("coder","写个 notes.txt");
            assertTrue("第一条回执: "+s.awaitReply(1),s.awaitReply(1).startsWith("first"));
            s.mailbox.send("lead","coder","text","再确认一次");
            assertTrue("第二条回执: "+s.awaitReply(2),s.awaitReply(2).contains("second"));
            assertEquals("first\n",read(worktree.resolve("notes.txt")));
            assertTrue("第二轮仍被告知在同一个 worktree 里工作: "+s.lastUserPrompt(),s.lastUserPrompt().contains(worktree.toString()));
            int worktrees=0;for(String line:gitLines(work,"worktree","list","--porcelain"))if(line.startsWith("worktree "))worktrees++;
            assertEquals("两轮用的是同一个 worktree",2,worktrees);
        }
    }

    /** 运行时因为换模型而重建时，已有的 worktree 要沿用：里面的改动还在，成员照旧能写，不会多检出一份 */
    @Test public void anExistingWorktreeIsReusedWhenTheRuntimeIsRebuilt()throws Exception{
        Path work=repo("rebuild");
        try(Session s=new Session(work,"dev",null,"lead","coder")){
            Path worktree=s.worktree("coder");
            s.llm.addTurnWithTools(Collections.singletonList(call("Write",write(worktree.resolve("notes.txt"),"first\n"))),null);
            reply(s,"first");
            s.llm.addTurnWithTools(Collections.singletonList(call("Write",write(worktree.resolve("more.txt"),"second\n"))),null);
            reply(s,"second：还是同一个 worktree");
            s.ask("coder","写个 notes.txt");
            assertTrue("第一条回执: "+s.awaitReply(1),s.awaitReply(1).startsWith("first"));
            s.model.displayName="fake-2";   // 指纹变了：下一条消息到来时运行时重建
            s.mailbox.send("lead","coder","text","再写一个 more.txt");
            assertTrue("第二条回执: "+s.awaitReply(2),s.awaitReply(2).contains("second"));
            assertEquals("重建后照旧能写进同一个 worktree","second\n",read(worktree.resolve("more.txt")));
            assertEquals("之前的改动还在","first\n",read(worktree.resolve("notes.txt")));
            String tools=s.toolResults();
            assertFalse("没有被降成只读: "+tools,tools.contains("工具不存在"));
            assertFalse("没有被误报成“不是 git 仓库”: "+s.lastUserPrompt(),s.lastUserPrompt().contains("只能查看"));
            assertTrue("仍被告知在同一个 worktree 里工作: "+s.lastUserPrompt(),s.lastUserPrompt().contains(worktree.toString()));
            int checkouts=0;for(String event:s.runner.events())if(event.startsWith("worktree: dev:coder"))checkouts++;
            assertEquals("只检出过一次",1,checkouts);
            int worktrees=0;for(String line:gitLines(work,"worktree","list","--porcelain"))if(line.startsWith("worktree "))worktrees++;
            assertEquals("没有多出一份 worktree",2,worktrees);
        }
    }
}
