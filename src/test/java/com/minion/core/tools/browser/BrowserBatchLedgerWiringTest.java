package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.*;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR17：模型调 BrowserBatch 开跑的批量作业登记进会话的运行任务账本（右侧「运行」面板看进度），
 * 从账本那一行停止时要它停。不要 Chrome：步骤工具是替身（{@link BatchStandIns}），主循环用 {@link FakeLlmClient}。
 */
public class BrowserBatchLedgerWiringTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private AgentLoop loop;
    private BrowserManager manager;
    private BrowserSiteStore sites;
    private BrowserFlowStore store;
    private final List<String> trace=Collections.synchronizedList(new ArrayList<String>());
    private ConfirmGate gate;

    @Before public void setup()throws Exception{
        BrowserConfig config=new BrowserConfig();
        config.path=tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager=new BrowserManager(config);
        sites=new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        store=new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"),sites);
        manager.setSites(sites);manager.setFlows(store);
        BrowserFlow flow=BrowserFlow.of("g","批量用例");
        BrowserFlow.Input month=new BrowserFlow.Input();month.name="month";flow.inputs.add(month);
        flow.steps.add(new JsonParser().parse("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}").getAsJsonObject());
        flow.steps.add(new JsonParser().parse("{\"tool\":\"BrowserScreenshot\",\"path\":\"shot-${month}.png\"}").getAsJsonObject());
        store.save(flow);
        BatchStandIns.reset();
    }

    @After public void teardown()throws Exception{
        BrowserBatchRunnerTest.await(()->BrowserBatches.current()==null,15000);
        BatchStandIns.tearDown();
        if(loop!=null){loop.interrupt();loop.shutdown();}
        if(manager!=null)manager.shutdown();
    }

    private static ToolCall call(String name,JsonObject args){ToolCall call=new ToolCall();call.id=UUID.randomUUID().toString();call.name=name;call.arguments=args.toString();return call;}

    @Test public void aBatchStartedByTheModelLandsInTheSessionLedger_andIsStoppedFromThere()throws Exception{
        Path root=tmp.newFolder("project").toPath();Workspace ws=new Workspace(root.toString());
        Files.write(root.resolve("in.csv"),"month\n01\n02\n03\n".getBytes(StandardCharsets.UTF_8));
        BatchStandIns.blockOn="shot-02.png";
        gate=new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        BrowserActionTool action=new BrowserActionTool(manager,ws,null,gate);
        action.bindFlowTools(new BatchStandIns.Browser(trace),new BatchStandIns.Shot(trace),new BatchStandIns.Debug(trace));
        BrowserBatchTool batch=new BrowserBatchTool(action,sites,store,ws,gate,tmp.getRoot().toPath().resolve("batches"),new BrowserBatchTool.Limits(),null);
        FakeLlmClient main=new FakeLlmClient();
        JsonObject args=new JsonObject();args.addProperty("action","start");args.addProperty("flow","g");args.addProperty("input","in.csv");args.addProperty("userConfirmed",true);
        main.addTurnWithTools(Collections.singletonList(call("BrowserBatch",args)),"批量作业已开跑。");
        main.addTurn("批量作业已开跑。");
        ToolRegistry registry=new ToolRegistry();registry.register(action);registry.register(batch);
        loop=new AgentLoop(main,registry,new SystemPromptBuilder(null),gate,new RecordingUi(),null,ws,Session.create(root.toString(),"fake"));
        loop.roundLimit=6;
        loop.runUserTurn("把这个都跑一遍");

        assertNotNull("用过工具后账本应已打开",loop.peekRuntimeJobs());
        RuntimeJobRegistry.JobRecord job=null;
        for(RuntimeJobRegistry.JobRecord candidate:loop.peekRuntimeJobs().list())
            if(BrowserBatchTool.JOB_KIND.equals(candidate.kind))job=candidate;
        assertNotNull("批量作业应登记在会话账本里（种类 browser:batch）",job);
        assertTrue(job.externalInstanceId,job.externalInstanceId.startsWith("b-"));
        assertEquals(RuntimeJobRegistry.Status.RUNNING,job.status);
        assertTrue(job.detail,job.detail.contains("行"));
        assertTrue(BrowserBatchRunnerTest.await(()->BatchStandIns.RUNS.get()>=2,10000));

        String reply=loop.stopRuntimeJob(job.jobId);
        assertTrue(reply,reply.contains("已请求停止批量作业")&&reply.contains("续跑"));
        final String batchId=job.externalInstanceId;
        assertTrue(BrowserBatchRunnerTest.await(()->BrowserBatches.get(batchId)==null,15000));
        RuntimeJobRegistry.JobRecord after=loop.peekRuntimeJobs().get(job.jobId);
        assertEquals("批次停下之后自己报的终态是「已取消」",RuntimeJobRegistry.Status.CANCELLED,after.status);
        assertTrue(after.detail,after.detail.contains("中断 1"));
        String again=loop.stopRuntimeJob(job.jobId);
        assertTrue(again,again.contains("已经不在运行"));
    }

    @Test public void stoppingSomeOtherBrowserJobStillGoesTheOldWay()throws Exception{
        // 种类带 browser: 前缀但不是批量：仍然落到原来那一支（下载取消），不会被批量那一支截走
        Path root=tmp.newFolder("project").toPath();Workspace ws=new Workspace(root.toString());
        BrowserActionTool action=new BrowserActionTool(manager,ws,null,new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)));
        FakeLlmClient main=new FakeLlmClient();
        main.addTurn("好。");
        ToolRegistry registry=new ToolRegistry();registry.register(action);
        loop=new AgentLoop(main,registry,new SystemPromptBuilder(null),new ConfirmGate(Config.load(tmp.newFolder("cfg2").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,ws,Session.create(root.toString(),"fake"));
        loop.roundLimit=4;
        loop.runUserTurn("看一下");
        Object ticket=loop.backgroundWorkLedger().started("browser:download","浏览器下载：a.bin","some-guid",null,BackgroundWorkLedger.RUNNING,"等了 1 秒");
        assertNotNull(ticket);
        RuntimeJobRegistry.JobRecord job=null;
        for(RuntimeJobRegistry.JobRecord candidate:loop.peekRuntimeJobs().list())
            if("browser:download".equals(candidate.kind))job=candidate;
        assertNotNull(job);
        String reply=loop.stopRuntimeJob(job.jobId);
        assertTrue(reply,reply.contains("浏览器")&&!reply.contains("批量作业"));
    }
}
