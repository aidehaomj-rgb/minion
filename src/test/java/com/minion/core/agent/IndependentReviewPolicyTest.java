package com.minion.core.agent;
import com.google.gson.*;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class IndependentReviewPolicyTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void explorerCanInspectGitButCannotWriteOrUseNetworkVerification(){AgentToolPolicy p=new AgentToolPolicy(true,"Git,ArtifactVerification");assertTrue(p.visible("Git"));assertTrue(p.permits("Git",args("diff")));assertTrue(p.permits("Git",args("review_snapshot")));assertFalse(p.permits("Git",args("push")));assertFalse(p.permits("Git",args("worktree_create")));assertTrue(p.permits("ArtifactVerification",args("image")));assertFalse(p.permits("ArtifactVerification",args("http")));assertFalse(StopGate.mutationEvidence("ArtifactVerification",args("webpage")));}
    @Test public void reviewUsesActualDiffAndReadOnlyChildWithoutClaimingTests()throws Exception{
        Path root=tmp.newFolder("review").toPath();Process git=new ProcessBuilder("git","init",root.toString()).redirectErrorStream(true).start();Assume.assumeTrue(git.waitFor(10,TimeUnit.SECONDS)&&git.exitValue()==0);
        Files.write(root.resolve("changed.py"),"print('untracked real diff')\n".getBytes("UTF-8"));Workspace ws=new Workspace(root.toString());Session session=Session.create(root.toString(),"fake");
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),new ConfirmGate(Config.load(root),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,ws,session);
        AtomicReference<JsonObject> dispatched=new AtomicReference<JsonObject>();loop.setSubAgentRunner(a->{dispatched.set(a);return "当前差异未发现确定缺陷，未运行测试";});
        try{session.taskState.begin("只读审查代码",true);ToolResult r=loop.reviewChanges(new JsonObject());assertTrue(r.output,r.ok);JsonObject out=JsonParser.parseString(r.output).getAsJsonObject();assertFalse(out.get("testsRun").getAsBoolean());assertNotNull(dispatched.get());assertEquals("explore",dispatched.get().get("mode").getAsString());assertTrue(dispatched.get().get("prompt").getAsString().contains("untracked real diff"));assertEquals("Read,Grep,Glob,Git",dispatched.get().get("allowedTools").getAsString());assertFalse(dispatched.get().has("model"));assertEquals("print('untracked real diff')\n",new String(Files.readAllBytes(root.resolve("changed.py")),"UTF-8"));}
        finally{loop.shutdown();}
    }
    @Test public void largeDiffUsesCompleteIndependentBatchesInsteadOfRejectingEverything()throws Exception{
        Path root=tmp.newFolder("large-review").toPath();Process git=new ProcessBuilder("git","init",root.toString()).redirectErrorStream(true).start();Assume.assumeTrue(git.waitFor(10,TimeUnit.SECONDS)&&git.exitValue()==0);
        for(Object[] file:new Object[][]{{"a.txt",'a',35000},{"b.txt",'b',35000},{"c.txt",'c',20000}}){char[] chars=new char[(Integer)file[2]];java.util.Arrays.fill(chars,(Character)file[1]);Files.write(root.resolve((String)file[0]),new String(chars).getBytes("UTF-8"));}
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),new ConfirmGate(Config.load(root),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,new Workspace(root.toString()),Session.create(root.toString(),"fake"));
        List<JsonObject> dispatched=new ArrayList<JsonObject>();loop.setSubAgentRunner(a->{dispatched.add(a);return "本批未发现确定缺陷，未运行测试";});
        try{ToolResult r=loop.reviewChanges(new JsonObject());assertTrue(r.output,r.ok);JsonObject out=JsonParser.parseString(r.output).getAsJsonObject();int batches=out.get("batchCount").getAsInt();assertTrue(batches>=2);assertEquals("textual_changes_only_chunked",out.get("coverage").getAsString());assertEquals(batches,out.getAsJsonArray("batches").size());assertEquals(batches,dispatched.size());assertFalse(out.get("testsRun").getAsBoolean());for(JsonObject child:dispatched)assertTrue(child.get("prompt").getAsString().contains("跨文件交互"));}
        finally{loop.shutdown();}
    }
    @Test public void generatedFilesThatDoNotFitAreSkippedAndNamedInTheResult()throws Exception{
        Path root=tmp.newFolder("skipped-review").toPath();Process git=new ProcessBuilder("git","init",root.toString()).redirectErrorStream(true).start();Assume.assumeTrue(git.waitFor(10,TimeUnit.SECONDS)&&git.exitValue()==0);
        char[] lock=new char[70000];java.util.Arrays.fill(lock,'x');Files.write(root.resolve("package-lock.json"),("{\"lockpad\": \""+new String(lock)+"\"}").getBytes("UTF-8"));
        Files.write(root.resolve("a.txt"),"a real change\n".getBytes("UTF-8"));
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),new ConfirmGate(Config.load(tmp.newFolder("skipped-review-cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,new Workspace(root.toString()),Session.create(root.toString(),"fake"));
        List<JsonObject> dispatched=new ArrayList<JsonObject>();loop.setSubAgentRunner(a->{dispatched.add(a);return "本批未发现确定缺陷，未运行测试";});
        try{ToolResult r=loop.reviewChanges(new JsonObject());assertTrue(r.output,r.ok);JsonObject out=JsonParser.parseString(r.output).getAsJsonObject();
            assertEquals(1,out.get("batchCount").getAsInt());assertEquals(1,dispatched.size());
            com.google.gson.JsonArray scope=sentBatch(dispatched.get(0)).getAsJsonObject("scope").getAsJsonArray("paths");
            assertEquals("只带着剩下的文件重新读了一次",1,scope.size());assertEquals("a.txt",scope.get(0).getAsString());
            assertTrue("送审的那一批只有真正的改动",dispatched.get(0).toString().contains("a real change"));assertFalse("锁文件没有进任何一批",dispatched.get(0).toString().contains("lockpad"));
            assertEquals("textual_changes_only_with_skipped_generated_files",out.get("coverage").getAsString());
            com.google.gson.JsonArray skipped=out.getAsJsonArray("skipped");assertEquals(1,skipped.size());
            JsonObject item=skipped.get(0).getAsJsonObject();assertEquals("package-lock.json",item.get("path").getAsString());assertTrue(item.get("reason").getAsString(),item.get("reason").getAsString().contains("生成物"));
            String result=out.get("result").getAsString();assertTrue(result,result.contains("## 未送审（已跳过）"));assertTrue(result,result.contains("- package-lock.json："));assertTrue(result,result.contains("以下结论不覆盖这些文件。"));
            assertFalse(out.get("testsRun").getAsBoolean());}
        finally{loop.shutdown();}
    }
    @Test public void aReviewScopeWithOnlyGeneratedFilesReviewsNothingAndSaysSo()throws Exception{
        Path root=tmp.newFolder("only-generated").toPath();Process git=new ProcessBuilder("git","init",root.toString()).redirectErrorStream(true).start();Assume.assumeTrue(git.waitFor(10,TimeUnit.SECONDS)&&git.exitValue()==0);
        char[] lock=new char[70000];java.util.Arrays.fill(lock,'y');Files.write(root.resolve("yarn.lock"),new String(lock).getBytes("UTF-8"));
        // Config.load 会在目录里生成 config.properties：配置放到仓库外，范围里才真的只有锁文件
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),new ConfirmGate(Config.load(tmp.newFolder("only-generated-cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,new Workspace(root.toString()),Session.create(root.toString(),"fake"));
        List<JsonObject> dispatched=new ArrayList<JsonObject>();loop.setSubAgentRunner(a->{dispatched.add(a);return "本批未发现确定缺陷，未运行测试";});
        try{ToolResult r=loop.reviewChanges(new JsonObject());assertTrue(r.output,r.ok);assertEquals("没有起任何子 Agent，实际输出=" + r.output.substring(0, Math.min(1500, r.output.length())), 0, dispatched.size());
            assertTrue(r.output,r.output.contains("未送审（已跳过）"));assertTrue(r.output,r.output.contains("yarn.lock"));assertTrue(r.output,r.output.contains("没有审阅任何代码差异，未运行测试"));}
        finally{loop.shutdown();}
    }
    @Test public void aTrackedFileWithAHugeDiffIsReviewedInHunkPartsThroughTheRealFlow()throws Exception{
        Path root=tmp.newFolder("hunk-review").toPath();git(root,"init");Files.createDirectories(root.resolve("src"));
        StringBuilder base=new StringBuilder();for(int i=0;i<1000;i++)base.append("base line ").append(i).append('\n');
        Files.write(root.resolve("src/App.java"),base.toString().getBytes("UTF-8"));git(root,"add",".");git(root,"-c","user.name=t","-c","user.email=t@invalid","commit","-m","base");
        // 在 8 个相隔很远的位置各插入 20 行长文本：真实 git diff 会给出 8 个 hunk，合计约 16 万字符
        String[] lines=base.toString().split("\n");StringBuilder changed=new StringBuilder();int at=0;
        for(int h=0;h<8;h++){int stop=(h+1)*120;while(at<stop&&at<lines.length)changed.append(lines[at++]).append('\n');
            for(int i=0;i<20;i++)changed.append("+added ").append(h).append('.').append(i).append(' ').append(new String(new char[1000]).replace('\0','x')).append('\n');}
        while(at<lines.length)changed.append(lines[at++]).append('\n');
        Files.write(root.resolve("src/App.java"),changed.toString().getBytes("UTF-8"));
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),new ConfirmGate(Config.load(tmp.newFolder("hunk-review-cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,new Workspace(root.toString()),Session.create(root.toString(),"fake"));
        List<JsonObject> dispatched=new ArrayList<JsonObject>();loop.setSubAgentRunner(a->{dispatched.add(a);return "本批未发现确定缺陷，未运行测试";});
        try{ToolResult r=loop.reviewChanges(new JsonObject());assertTrue(r.output,r.ok);JsonObject out=JsonParser.parseString(r.output).getAsJsonObject();
            int parts=out.get("batchCount").getAsInt();assertTrue("按 hunk 切成的份数不少于 3，实际 "+parts,parts>=3);assertEquals(parts,dispatched.size());
            assertEquals("textual_changes_only_chunked",out.get("coverage").getAsString());assertFalse("没有跳过任何文件",out.has("skipped"));assertFalse(out.get("result").getAsString().contains("未送审"));
            int hunksSeen=0;
            for(int i=0;i<parts;i++){JsonObject part=sentBatch(dispatched.get(i));assertEquals(i+1,part.getAsJsonObject("split").get("part").getAsInt());assertEquals(parts,part.getAsJsonObject("split").get("parts").getAsInt());
                assertEquals("hunk",part.getAsJsonObject("split").get("by").getAsString());assertTrue(part.get("diffText").getAsString().length()<=IndependentReviewBatches.MAX_DIFF_CHARS);
                for(String line:part.get("diffText").getAsString().split("\n",-1))if(line.startsWith("@@ -"))hunksSeen++;}
            assertEquals("每个 hunk 恰好送审一次",8,hunksSeen);}
        finally{loop.shutdown();}
    }
    @Test public void anEmptyScopeStillSaysThereIsNoDiff()throws Exception{
        Path root=tmp.newFolder("empty-review").toPath();git(root,"init");
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),new ConfirmGate(Config.load(tmp.newFolder("empty-review-cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,new Workspace(root.toString()),Session.create(root.toString(),"fake"));
        List<JsonObject> dispatched=new ArrayList<JsonObject>();loop.setSubAgentRunner(a->{dispatched.add(a);return "本批未发现确定缺陷，未运行测试";});
        try{ToolResult r=loop.reviewChanges(new JsonObject());assertTrue(r.output,r.ok);assertEquals("没有起任何子 Agent",0,dispatched.size());
            assertTrue(r.output,r.output.contains("没有所选范围的代码差异"));assertFalse(r.output,r.output.contains("生成物"));}
        finally{loop.shutdown();}
    }
    @Test public void namingAGeneratedFileInPathsGetsItReviewedInParts()throws Exception{
        Path root=tmp.newFolder("named-lock").toPath();git(root,"init");
        StringBuilder lock=new StringBuilder();for(int i=0;i<700;i++)lock.append("line ").append(i).append(' ').append(new String(new char[100]).replace('\0','x')).append('\n');
        Files.write(root.resolve("yarn.lock"),lock.toString().getBytes("UTF-8"));
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),new ConfirmGate(Config.load(tmp.newFolder("named-lock-cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,new Workspace(root.toString()),Session.create(root.toString(),"fake"));
        List<JsonObject> dispatched=new ArrayList<JsonObject>();loop.setSubAgentRunner(a->{dispatched.add(a);return "本批未发现确定缺陷，未运行测试";});
        try{JsonObject request=new JsonObject();com.google.gson.JsonArray paths=new com.google.gson.JsonArray();paths.add("yarn.lock");request.add("paths",paths);
            ToolResult r=loop.reviewChanges(request);assertTrue(r.output,r.ok);JsonObject out=JsonParser.parseString(r.output).getAsJsonObject();
            int parts=out.get("batchCount").getAsInt();assertTrue("点名后按行块切成了多份，实际 "+parts,parts>=2);assertEquals(parts,dispatched.size());
            assertFalse("点名要审的锁文件没有进跳过名单",out.has("skipped"));assertEquals("textual_changes_only_chunked",out.get("coverage").getAsString());
            StringBuilder reassembled=new StringBuilder();for(int i=0;i<parts;i++){JsonObject part=sentBatch(dispatched.get(i));assertEquals(i+1,part.getAsJsonObject("split").get("part").getAsInt());
                // 每份都带完整头部：空的 staged / unstaged 节标题 + untracked 标题；正文从标题之后算起
                String text=part.get("diffText").getAsString();assertTrue(text,text.startsWith("\n### staged\n\n### unstaged\n\n### untracked yarn.lock\n"));
                reassembled.append(text.substring("\n### staged\n\n### unstaged\n\n### untracked yarn.lock\n".length()));}
            assertEquals("各份拼回来就是锁文件全文",lock.toString(),reassembled.toString());}
        finally{loop.shutdown();}
    }
    private static void git(Path dir,String... args)throws Exception{List<String> command=new ArrayList<String>();command.add("git");for(String a:args)command.add(a);
        Process p=new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();Assume.assumeTrue(p.waitFor(20,TimeUnit.SECONDS)&&p.exitValue()==0);}
    /** 子 Agent 收到的审查提示里 <minion_review_data> 包着的那一批快照 */
    private static JsonObject sentBatch(JsonObject child){String prompt=child.get("prompt").getAsString();String tag="<minion_review_data>\n";
        return JsonParser.parseString(prompt.substring(prompt.indexOf(tag)+tag.length(),prompt.indexOf("\n</minion_review_data>"))).getAsJsonObject();}
    private static JsonObject args(String action){JsonObject a=new JsonObject();a.addProperty("action",action);return a;}
}
