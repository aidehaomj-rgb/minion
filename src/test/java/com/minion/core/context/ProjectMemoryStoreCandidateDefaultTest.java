package com.minion.core.context;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.ToolResult;
import com.minion.core.agent.Session;
import com.minion.core.tools.context.MemoryTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 2.4.45 C2：项目的自动候选提取没有开关文件时默认开启，显式关闭才停；候选始终未核验、不进检索。 */
public class ProjectMemoryStoreCandidateDefaultTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static AutoMemoryExtractor.Candidate correction(String text){
        AutoMemoryExtractor.Turn turn=new AutoMemoryExtractor.Turn();turn.latestRequirement=text;
        return new AutoMemoryExtractor().extract(turn).get(0);
    }
    private static JsonObject action(String action){
        JsonObject args=new JsonObject();args.addProperty("action",action);return args;
    }
    private static Path flag(Path project){return project.resolve(".minion/memory/auto-extract.enabled");}

    @Test public void aProjectWithoutTheFlagExtractsUnverifiedCandidatesThatStayOutOfRecall()throws Exception{
        Path project=tmp.newFolder("fresh").toPath();
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        assertTrue(store.autoExtractEnabled());
        assertFalse("读取开关不创建开关文件",Files.exists(flag(project)));
        ProjectMemoryStore.Entry fromTurnEnd=store.proposeCandidate(correction("报告格式不对，请改成先写结论再列证据"),"s1");
        assertNotNull(fromTurnEnd);assertTrue(fromTurnEnd.candidate);assertFalse(fromTurnEnd.verified);
        ProjectMemoryStore.Entry fromUser=store.proposeFromUser("以后都先核对文件再修改","s1");
        assertNotNull(fromUser);assertFalse(fromUser.verified);
        assertEquals(2,store.list().size());
        assertTrue(store.search("先写结论",5).isEmpty());assertTrue(store.search("先核对文件",5).isEmpty());
        assertTrue(store.verifiedIndex(6).isEmpty());
        assertFalse("未核验候选不生成常驻索引",Files.exists(project.resolve(".minion/memory/MEMORY.md")));
        // 核验之后才进入检索
        store.setVerified(fromTurnEnd.id,true);
        assertEquals(1,store.search("先写结论",5).size());assertEquals(1,store.verifiedIndex(6).size());
        assertTrue(store.search("先核对文件",5).isEmpty());
    }

    @Test public void anExplicitOffFileStopsExtractionAndIsNotRewritten()throws Exception{
        Path project=tmp.newFolder("off").toPath();
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        store.setAutoExtractEnabled(false);
        assertEquals("off",new String(Files.readAllBytes(flag(project)),StandardCharsets.UTF_8).trim());
        assertFalse(store.autoExtractEnabled());
        assertNull(store.proposeCandidate(correction("报告格式不对，请改成先写结论再列证据"),"s1"));
        assertNull(store.proposeFromUser("以后都先核对文件再修改","s1"));
        assertTrue(store.list().isEmpty());
        assertEquals("off",new String(Files.readAllBytes(flag(project)),StandardCharsets.UTF_8).trim());
        store.setAutoExtractEnabled(true);
        assertTrue(new ProjectMemoryStore(project).autoExtractEnabled());
        assertNotNull(store.proposeFromUser("以后都先核对文件再修改","s2"));
        // 文件里写的不是 on：按关闭处理
        Files.write(project.resolve(".minion/memory/auto-extract.enabled"),"anything".getBytes(StandardCharsets.UTF_8));
        assertFalse(new ProjectMemoryStore(project).autoExtractEnabled());
    }

    @Test public void globalMemoryNeverExtractsAutomatically()throws Exception{
        ProjectMemoryStore global=ProjectMemoryStore.global(tmp.newFolder("app").toPath());
        assertFalse(global.autoExtractEnabled());
        assertNull(global.proposeFromUser("以后都先核对文件再修改","s1"));
        assertNull(global.proposeCandidate(correction("报告格式不对，请改成先写结论再列证据"),"s1"));
    }

    @Test public void memoryStatusCountsPendingAndVerifiedEntriesAndNamesDisabledRecallSources()throws Exception{
        Path app=tmp.newFolder("app").toPath();
        Path project=tmp.newFolder("project").toPath();
        Session session=Session.create(project.toString(),"fake");
        Workspace ws=new Workspace(project.toString());
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        MemoryTool tool=new MemoryTool(ws,null,null,session.id,session,app);
        JsonObject status=action("status");
        String empty=tool.execute(status).output;
        assertTrue(empty,empty.contains("\n待核验候选: 0 条\n已核验: 0 条\n"));
        assertTrue(empty,empty.contains("\n召回禁用原因: 无"));
        assertTrue(empty,empty.contains("项目自动候选提取: 开启（仅待核验）"));

        ProjectMemoryStore.Entry first=store.proposeCandidate(correction("报告格式不对，请改成先写结论再列证据"),"s1");
        ProjectMemoryStore.Entry second=store.proposeFromUser("以后都先核对文件再修改","s1");
        store.setVerified(first.id,true);
        String counted=tool.execute(status).output;
        assertTrue(counted,counted.contains("\n待核验候选: 1 条\n已核验: 1 条\n"));
        store.forget(second.id);
        assertTrue(tool.execute(status).output.contains("\n待核验候选: 0 条\n已核验: 1 条\n"));

        Config config=Config.load(tmp.newFolder("config").toPath());
        tool.setConfig(config);
        assertTrue(tool.execute(status).output.contains("\n召回禁用原因: 无"));
        config.set("memory.procedureRecall.enabled","false");
        String reasons=tool.execute(status).output;
        assertTrue(reasons,reasons.contains("\n召回禁用原因: 流程召回已关闭（memory.procedureRecall.enabled=false）"));
        config.set("memory.episodes.enabled","false");
        assertTrue(tool.execute(status).output.contains("；历史任务摘要召回已关闭（memory.episodes.enabled=false）"));

        JsonObject bad=action("auto_extract");bad.addProperty("mode","maybe");
        ToolResult rejected=tool.execute(bad);
        assertFalse(rejected.ok);assertTrue(rejected.output,rejected.output.contains("默认开启"));
    }
}
