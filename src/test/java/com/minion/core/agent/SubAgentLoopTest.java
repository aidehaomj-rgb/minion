package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class SubAgentLoopTest {
    @Test public void roundLimitStopsARunawayChildWithoutRemoteReviewLoop() throws Exception {
        FakeLlmClient llm=new FakeLlmClient();
        ToolRegistry registry=new ToolRegistry();registry.register(new com.minion.core.tools.example.ExampleTool());
        ToolCall call=new ToolCall();call.id="round";call.name="example";call.arguments="{\"text\":\"still working\"}";
        llm.addTurnWithTools(Collections.singletonList(call),null);
        SubAgentLoop sub=new SubAgentLoop("系统","持续处理",tmp.getRoot().toString(),llm,registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.roundLimit=2;
        assertTrue(sub.run().contains("轮数上限"));
        assertFalse(sub.succeeded());assertEquals(2,llm.requests.size());
    }
    @Test public void executionTimeoutStopsAChildEvenWhenToolsKeepReturning() throws Exception {
        FakeLlmClient slow=new FakeLlmClient(){
            @Override public void streamChat(List<Message> messages,List<JsonObject> tools,
                                             com.minion.core.llm.StreamHandler handler)throws LlmException{
                try{Thread.sleep(80);}catch(InterruptedException interrupted){
                    Thread.currentThread().interrupt();
                    throw new LlmException(LlmException.Type.TIMEOUT,"interrupted",false);
                }
                ToolCall call=new ToolCall();call.id="slow";call.name="example";call.arguments="{\"text\":\"tick\"}";
                handler.onFinish("tool_calls",new com.minion.core.llm.Usage(),Collections.singletonList(call));
            }
        };
        ToolRegistry registry=new ToolRegistry();registry.register(new com.minion.core.tools.example.ExampleTool());
        SubAgentLoop sub=new SubAgentLoop("系统","执行限时任务",tmp.getRoot().toString(),slow,registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.setExecutionTimeoutMillis(20);
        assertTrue(sub.run().contains("执行超时"));assertFalse(sub.succeeded());
    }
    /** 2026-12-03（热修设计 §3.6）：单个子任务一次运行的输入 + 输出 + 思考 token 累计超过 agent.child.maxTokensPerRun 时按【budget】失败结束；
     *  不配置（0）不限制。 */
    @Test public void tokenBudgetPerRunStopsARunawayChild() throws Exception {
        final int[] calls={0};
        FakeLlmClient hungry=new FakeLlmClient(){
            @Override public void streamChat(List<Message> messages,List<JsonObject> tools,
                                             com.minion.core.llm.StreamHandler handler)throws LlmException{
                calls[0]++;
                ToolCall call=new ToolCall();call.id="tick";call.name="example";call.arguments="{\"text\":\"tick\"}";
                com.minion.core.llm.Usage usage=new com.minion.core.llm.Usage();usage.inputTokens=400;usage.outputTokens=150;
                handler.onFinish("tool_calls",usage,Collections.singletonList(call));
            }
        };
        ToolRegistry registry=new ToolRegistry();registry.register(new com.minion.core.tools.example.ExampleTool());
        SubAgentLoop sub=new SubAgentLoop("系统","token 预算任务",tmp.getRoot().toString(),hungry,registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.maxTokensPerRun=1000;   // 每轮 550：两轮后 1100 ≥ 1000
        String result=sub.run();
        assertTrue(result,result.contains("【budget】"));
        assertTrue(result,result.contains("1000"));
        assertFalse(sub.succeeded());
        assertEquals("第 3 轮轮首停下：只发了 2 次请求",2,calls[0]);

        SubAgentLoop unlimited=new SubAgentLoop("系统","token 预算任务",tmp.getRoot().toString(),hungry,registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        unlimited.roundLimit=5;   // 不配置上限：只受轮数上限约束
        assertTrue(unlimited.run().contains("轮数上限"));
    }
    @Test public void consecutiveToolFailuresTripAnIndependentCircuitBreaker() throws Exception {
        FakeLlmClient llm=new FakeLlmClient();
        ToolRegistry registry=new ToolRegistry();registry.register(new com.minion.core.tools.Tool(){
            public String name(){return "fail";}
            public String description(){return "always fails";}
            public JsonObject schema(){return new JsonObject();}
            public com.minion.core.tools.ToolResult execute(JsonObject args){
                return com.minion.core.tools.ToolResult.errorWithoutSideEffects("boom");
            }
        });
        ToolCall call=new ToolCall();call.id="bad";call.name="fail";call.arguments="{}";
        llm.addTurnWithTools(Collections.singletonList(call),null);
        SubAgentLoop sub=new SubAgentLoop("系统","失败熔断",tmp.getRoot().toString(),llm,registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.maxConsecutiveToolFailures=2;
        assertTrue(sub.run().contains("连续工具失败"));assertFalse(sub.succeeded());
    }
    @Test public void streamingLoopRecoversWithoutPollutingChildHistory() throws Exception {
        FakeLlmClient llm=new FakeLlmClient();llm.addTurn(com.minion.core.llm.RepetitionGuardTest.loopText());llm.addTurn("子任务核验完成");
        SubAgentLoop sub=new SubAgentLoop("系统","校验result_1",tmp.getRoot().toString(),llm,new ToolRegistry(),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        assertEquals("子任务核验完成",sub.run());assertTrue(sub.succeeded());assertEquals(1,llm.actionRecoveryCalls);
        assertFalse(llm.requests.get(1).messages.stream().anyMatch(m->m.content!=null&&m.content.contains("good")));
    }
    @Test public void childStreamingLoopBudgetCannotBecomeSuccess() throws Exception {
        FakeLlmClient llm=new FakeLlmClient();llm.addTurn(com.minion.core.llm.RepetitionGuardTest.loopText());
        SubAgentLoop sub=new SubAgentLoop("系统","校验result_1",tmp.getRoot().toString(),llm,new ToolRegistry(),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        assertTrue(sub.run().contains("未完成"));assertFalse(sub.succeeded());assertEquals(4,llm.requests.size());
    }
    @Test public void v25ChildUsesConfiguredThresholdAndOutputReserve() throws Exception {
        Config config=Config.load(tmp.getRoot().toPath());
        SubAgentLoop sub=new SubAgentLoop("系统","仅子任务",tmp.getRoot().toString(),new FakeLlmClient(),new ToolRegistry(),
                new ConfirmGate(config,new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.setContextWindow(1000000,0.95,65536,180000);
        java.lang.reflect.Field field=SubAgentLoop.class.getDeclaredField("context"); field.setAccessible(true);
        com.minion.core.context.ContextManager cm=(com.minion.core.context.ContextManager)field.get(sub);
        assertEquals(180000,cm.autoCompressAtTokens());
        sub.setContextWindow(1000000,0.9,8192);
        cm=(com.minion.core.context.ContextManager)field.get(sub);
        assertEquals(150000,cm.autoCompressAtTokens());
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void childTodoAndContextCannotMutateParent() throws Exception {
        Config config=Config.load(tmp.getRoot().toPath());
        TodoList parent=new TodoList(); parent.items.add(new TodoList.TodoItem("主任务",false));
        ToolRegistry registry=new ToolRegistry(); registry.register(new com.minion.core.tools.TodoWriteTool(parent));
        Session session=Session.create(tmp.getRoot().toString(),"fake");
        registry.register(new com.minion.core.tools.context.ContextTool(session,131072,config));
        FakeLlmClient llm=new FakeLlmClient();
        ToolCall todo=new ToolCall(); todo.id="todo"; todo.name="TodoWrite";
        todo.arguments="{\"items\":[{\"text\":\"子任务\",\"done\":false}]}";
        ToolCall context=new ToolCall(); context.id="ctx"; context.name="Context";
        context.arguments="{\"action\":\"policy\",\"outputMode\":\"verbose\"}";
        llm.addTurnWithTools(Arrays.asList(todo,context),null);
        ToolCall mark=new ToolCall();mark.id="child-mark";mark.name="TodoWrite";mark.arguments="{\"action\":\"mark\",\"index\":0}";
        llm.addTurnWithTools(Collections.singletonList(mark),null);llm.addTurn("子任务已完成");
        RecordingUi ui=new RecordingUi();
        SubAgentLoop sub=new SubAgentLoop("系统","仅子任务",tmp.getRoot().toString(),llm,registry,
                new ConfirmGate(config,new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),ui);
        java.nio.file.Path record=tmp.getRoot().toPath().resolve("child.json"); sub.setRecordPath(record);
        sub.run();
        assertTrue(sub.succeeded()); assertEquals("主任务",parent.items.get(0).text);
        List<Message> secondRequest=llm.requests.get(1).messages;
        assertEquals("secondRequest="+secondRequest+" warnings="+ui.warnings+" errors="+ui.errors
                        +" toolCalls="+ui.toolCalls,
                4,secondRequest.size());
        assertTrue("secondRequest="+secondRequest,secondRequest.get(3).content.contains("子任务"));
        for(JsonObject schema:llm.lastRequestTools) assertNotEquals("Context",schema.getAsJsonObject("function").get("name").getAsString());
        String saved=new String(java.nio.file.Files.readAllBytes(record),java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(saved.contains("仅子任务")); assertTrue(saved.contains("returned_needs_review"));
        assertTrue(saved.contains("子任务"));
    }

    /** WP20 §9.6.8：子 Agent 仍不能修改根清单——它的 TodoRead 也只读得到自己的本地清单。
     *  这里故意往子 Agent 的工具表里登记「主清单」的 TodoWrite / TodoRead，验证执行时被换成本地那一份。 */
    @Test public void childTodoToolsOnlyEverSeeTheLocalListNotTheRootOne() throws Exception {
        Config config=Config.load(tmp.getRoot().toPath());
        TodoList parent=new TodoList(); parent.items.add(new TodoList.TodoItem("主任务",false));
        ToolRegistry registry=new ToolRegistry();
        registry.register(new com.minion.core.tools.TodoWriteTool(parent));
        registry.register(new com.minion.core.tools.TodoReadTool(parent));
        FakeLlmClient llm=new FakeLlmClient();
        ToolCall write=new ToolCall(); write.id="w"; write.name="TodoWrite";
        write.arguments="{\"items\":[{\"content\":\"子任务甲\",\"status\":\"in_progress\"}]}";
        ToolCall read=new ToolCall(); read.id="r"; read.name="TodoRead"; read.arguments="{}";
        llm.addTurnWithTools(Arrays.asList(write,read),null);
        ToolCall mark=new ToolCall();mark.id="child-mark";mark.name="TodoWrite";mark.arguments="{\"action\":\"mark\",\"index\":0}";
        llm.addTurnWithTools(Collections.singletonList(mark),null);llm.addTurn("子任务已完成");
        SubAgentLoop sub=new SubAgentLoop("系统","仅子任务",tmp.getRoot().toString(),llm,registry,
                new ConfirmGate(config,new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.run();
        assertTrue(sub.succeeded());
        assertEquals("根清单没被子 Agent 改动",1,parent.items.size());
        assertEquals("主任务",parent.items.get(0).text);
        assertFalse(parent.items.get(0).done);
        StringBuilder toolResults=new StringBuilder();
        for(Message m:llm.requests.get(1).messages) if(m.role==Message.Role.TOOL&&m.content!=null) toolResults.append(m.content).append('\n');
        assertTrue("子 Agent 读到的是自己的本地清单："+toolResults,toolResults.toString().contains("子任务甲"));
        assertFalse("读不到主清单："+toolResults,toolResults.toString().contains("主任务"));
    }

    @Test public void childHasIndependentCompactionAndAssignmentAnchor() throws Exception {
        Config config=Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm=new FakeLlmClient(); ToolRegistry registry=new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ToolCall call=new ToolCall(); call.id="one"; call.name="example";
        call.arguments="{\"text\":\""+String.join("",java.util.Collections.nCopies(500,"证据"))+"\"}";
        llm.addTurnWithTools(Collections.singletonList(call),"读取中"); llm.addTurn("完成子范围");
        SubAgentLoop sub=new SubAgentLoop("系统","只查20-30行",tmp.getRoot().toString(),llm,registry,
                new ConfirmGate(config,new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.setRecordPath(tmp.getRoot().toPath().resolve("child.json"));
        java.lang.reflect.Field seeded=SubAgentLoop.class.getDeclaredField("messages");seeded.setAccessible(true);
        @SuppressWarnings("unchecked") List<Message> seededMessages=(List<Message>)seeded.get(sub);
        for(int i=0;i<10;i++){
            seededMessages.add(Message.user(String.join("",java.util.Collections.nCopies(300,"旧资料"+i))));
            seededMessages.add(Message.assistant(String.join("",java.util.Collections.nCopies(300,"旧回复"+i))));
        }
        sub.setContextWindow(100,0.8); sub.run();
        assertFalse(llm.completeChatRequests.isEmpty());
        assertTrue(llm.lastRequestMessages.toString(),llm.lastRequestMessages.stream()
                .anyMatch(m -> m.summary && m.content.contains("只查20-30行")));
        assertTrue(llm.requests.stream().anyMatch(r->r.messages.stream().anyMatch(m->m.content!=null
                &&m.content.startsWith("[系统子任务压缩续接]")&&m.content.contains("只查20-30行"))));
        assertFalse(new com.minion.core.storage.HistoryArchive(tmp.getRoot().toPath(), "child")
                .search("只查20-30行", 5).isEmpty());
    }

    @Test
    public void subAgent_runsOwnLoop_returnsFinalText() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        // 子 agent 无 task 工具
        assertNull(registry.get("task"));
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();

        // 子 agent 内部：工具调用一轮（带 thinking）→ 总结
        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"子任务\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null, "子agent思考");
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        // 子 agent 请求 = [system, user(任务描述)]
        assertEquals(Message.Role.SYSTEM, llm.lastRequestMessages.get(0).role);
        assertTrue(llm.lastRequestMessages.get(1).content.contains("调研一下"));
        // tool 结果已进入子 agent 自己的消息
        assertTrue(ui.toolCalls.contains("example"));
        // C1 契约：第二轮请求中，tool 消息前必须有含对应 tool_call_id 的 assistant tool_calls 消息
        List<Message> round2 = llm.requests.get(1).messages;
        assertEquals(4, round2.size());
        assertEquals(Message.Role.ASSISTANT, round2.get(2).role);
        assertNotNull(round2.get(2).toolCalls);
        assertEquals("s1", round2.get(2).toolCalls.get(0).id);
        assertEquals(Message.Role.TOOL, round2.get(3).role);
        // M3 契约：子 agent 与主循环一致，reasoningContent 必须原样回传（思考模式 + 工具调用否则 400）
        assertEquals("子agent思考", round2.get(2).reasoningContent);
        assertTrue(round2.get(2).toApiJson().has("reasoning_content"));
        assertEquals("子agent思考", round2.get(2).toApiJson().get("reasoning_content").getAsString());
    }

    @Test
    public void subAgent_finishLength_autoContinuesAndCombinesText() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnLength(null, "前半段", "思考");
        llm.addTurn("后半段");
        RecordingUi ui = new RecordingUi();
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui);
        assertEquals("前半段后半段", sub.run());
        assertEquals(2, llm.requests.size());
        assertTrue(llm.requests.get(1).messages.get(llm.requests.get(1).messages.size() - 1)
                .content.contains("系统续接"));
    }

    @Test
    public void subAgent_thinkingOnlyStop_autoContinues() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(null, null, "只有思考");
        llm.addTurn("实际结果");
        RecordingUi ui = new RecordingUi();
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui);
        assertEquals("实际结果", sub.run());
        assertEquals(2, llm.requests.size());
        assertTrue(llm.requests.get(1).messages.get(llm.requests.get(1).messages.size() - 1)
                .content.contains("只有思考"));
        assertEquals(1, llm.withoutThinkingCalls);
    }

    /** 办公室实测（2026-12-01）：子 agent 思考稍长就在 8192 的输出上限上被截断。主 Agent 撞上限会升档，子 agent 也要会 */
    @Test public void lengthTruncationEscalatesOnceThenSucceeds() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnLength(null, null, "很长的思考");
        llm.addTurn("实际结果");
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        sub.setOwnClient(true);
        sub.setLengthEscalation(8192, 8192, 64000);
        assertEquals("实际结果", sub.run());
        assertEquals(64000, llm.lastMaxTokensOverride);
        assertEquals(2, llm.requests.size());
        assertTrue(llm.requests.get(1).messages.get(llm.requests.get(1).messages.size() - 1)
                .content.contains("只有思考"));
        assertEquals(1, llm.withoutThinkingCalls);
    }

    /** 只有思考的空转：升档那一次不计入，之后连续 2 次就以 output_limit 结束——最坏 3 次请求，而不是 12 次；
     *  空转期间不再强制压缩子 agent 上下文（压缩只会逼它重读、再次膨胀） */
    @Test public void thinkingOnlyLengthStopsFastAfterEscalation() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnLength(null, null, "只有思考");
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        sub.setOwnClient(true);
        sub.setLengthEscalation(8192, 8192, 64000);
        String result = sub.run();
        assertTrue(result, result.contains("【output_limit】"));
        assertTrue(result, result.contains("已升档 max_tokens=64000"));
        assertTrue(result, result.contains("由主Agent接手"));
        assertFalse(sub.succeeded());
        assertEquals(3, llm.requests.size());
        assertTrue(String.valueOf(llm.completeChatRequests.size()), llm.completeChatRequests.isEmpty());
    }

    /** 与主 Agent 共用模型客户端时不许升档（会连带改掉主 Agent 的 max_tokens）：2 次空转后结束，并说明原因 */
    @Test public void sharedClientNeverEscalatesAndSaysWhy() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnLength(null, null, "只有思考");
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        sub.setLengthEscalation(8192, 8192, 64000);
        String result = sub.run();
        assertTrue(result, result.contains("【output_limit】"));
        assertTrue(result, result.contains("与主Agent共用客户端"));
        assertFalse(sub.succeeded());
        assertEquals(-1, llm.lastMaxTokensOverride);
        assertEquals(2, llm.requests.size());
    }

    /** 用户已经显式配了更大的输出档：尊重，不升档 */
    @Test public void explicitlyConfiguredLargerTierIsNotEscalated() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnLength(null, null, "只有思考");
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        sub.setOwnClient(true);
        sub.setLengthEscalation(16384, 8192, 64000);
        String result = sub.run();
        assertTrue(result, result.contains("显式配置为 16384"));
        assertEquals(-1, llm.lastMaxTokensOverride);
        assertEquals(2, llm.requests.size());
    }

    /** 工具调用被截断（一次写一个很大的 JSON）：提示要改成“拆成多批”，而不是“从头重新生成整个调用”；
     *  半截的参数永远不能被执行 */
    @Test public void truncatedToolCallAsksForBatchesThenStops() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ToolCall half = new ToolCall();
        half.id = "half"; half.name = "example"; half.arguments = "{\"text\":\"abc";
        llm.addTurnLength(Collections.singletonList(half), null, null);
        RecordingUi ui = new RecordingUi();
        SubAgentLoop sub = new SubAgentLoop("系统", "写一个大文件", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui);
        sub.setOwnClient(true);
        sub.setLengthEscalation(8192, 8192, 64000);
        String result = sub.run();
        assertTrue(result, result.contains("【output_limit】"));
        assertTrue(result, result.contains("工具调用在输出上限处被截断"));
        assertFalse(sub.succeeded());
        assertEquals(3, llm.requests.size());
        assertTrue(llm.requests.get(1).messages.get(llm.requests.get(1).messages.size() - 1)
                .content.contains("拆成多批"));
        assertTrue("半截的工具调用不得执行", ui.toolCalls.isEmpty());
    }

    /** 正常结束却只有思考：和撞上限的空转共用同一个上限，连续 2 次就结束 */
    @Test public void thinkingOnlyStopTwiceFailsFast() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(null, null, "只有思考");
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        String result = sub.run();
        assertTrue(result, result.contains("【output_limit】"));
        assertFalse(sub.succeeded());
        assertEquals(2, llm.requests.size());
    }

    /** 空转之后一旦有成功的工具轮，计数清零：偶发一两次空转不该让长任务提前失败 */
    @Test public void emptyRoundsResetAfterAProductiveToolRound() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ToolCall call = new ToolCall(); call.id = "c1"; call.name = "example"; call.arguments = "{\"text\":\"干活\"}";
        llm.addTurnLength(null, null, "只有思考");
        llm.addTurnWithTools(Collections.singletonList(call), null);
        llm.addTurnLength(null, null, "又是思考");
        llm.addTurn("最终结果");
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        assertEquals("最终结果", sub.run());
        assertEquals(4, llm.requests.size());
    }

    /** 办公室实测（2026-12-01）：唯一跑完并写出 result_2.json 的子 Agent，因为结束核验请求超时被判成 failed_or_interrupted，
     *  协调队列里“失败”的子任务不能再被复核释放。核验器没给出结论 ≠ 交付被否定：按“已返回待复核”登记，产物与证据保留 */
    @Test public void reviewerOutageKeepsDeliverableAsReturnedNeedsReview() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurn("抽取结果已写入 result_2.json");
        llm.stopReviewError = new LlmException(LlmException.Type.TIMEOUT, "结束核验请求失败: timeout", false);
        SubAgentLoop sub = new SubAgentLoop("系统", "抽取第 2 块", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        String result = sub.run();
        assertEquals(SubAgentLoop.CHILD_STOP_REVIEW_ATTEMPTS, llm.stopReviewRequests.size());
        assertTrue(result, result.contains("结束核验没有完成"));
        assertTrue(result, result.contains("抽取结果已写入 result_2.json"));
        assertTrue("应登记为已返回待复核，而不是失败", sub.succeeded());
        assertTrue(sub.lastStopDecision().reviewUnavailable);
        assertFalse(sub.lastStopDecision().valid);
    }
    /** 核验器给出了结论（需要用户补充）：不是请求故障，行为与修复前一致——不登记为已返回 */
    @Test public void reviewerVerdictWaitingUserStillReturnsUnconfirmed() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurn("还差一份资料才能继续");
        llm.stopStatuses.add("waiting_user");
        SubAgentLoop sub = new SubAgentLoop("系统", "抽取第 2 块", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        String result = sub.run();
        assertTrue(result, result.contains("需主Agent处理"));
        assertFalse(sub.succeeded());
        assertFalse(sub.lastStopDecision().reviewUnavailable);
    }

    /** 本地已知还有待办没做完时，不因为核验器不可用就登记为“已返回待复核” */
    @Test public void reviewerOutageDoesNotOverrideKnownPendingWork() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolCall todo = new ToolCall(); todo.id = "todo"; todo.name = "TodoWrite";
        todo.arguments = "{\"items\":[\"还没做的第二步\"]}";
        llm.addTurnWithTools(Collections.singletonList(todo), null);
        llm.addTurn("第一步已完成");
        llm.stopReviewError = new LlmException(LlmException.Type.TIMEOUT, "结束核验请求失败: timeout", false);
        SubAgentLoop sub = new SubAgentLoop("系统", "抽取第 2 块", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        String result = sub.run();
        assertTrue(result, result.contains("需主Agent处理"));
        assertFalse("有待办未完成，不能登记为已返回", sub.succeeded());
        assertTrue(sub.lastStopDecision().reviewUnavailable);
    }

    /** “核验没有完成”的提示必须排在回执最前面：回执会被 executeChild / finishChild / child_status 逐级截断 */
    @Test public void unverifiedNoticeIsNotTruncatedAway() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        StringBuilder longResult = new StringBuilder("抽取结果：");
        for (int i = 0; i < 600; i++) longResult.append("第").append(i).append("条已写入；");
        llm.addTurn(longResult.toString());
        llm.stopReviewError = new LlmException(LlmException.Type.TIMEOUT, "结束核验请求失败: timeout", false);
        SubAgentLoop sub = new SubAgentLoop("系统", "抽取第 2 块", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        String result = sub.run();
        assertTrue(result, result.startsWith("[结束核验没有完成"));
        assertTrue(result, result.contains("抽取结果："));
    }

    /** 有可见正文的轮次就是进展：空转计数要清零，否则“空转 → 正文续接 → 再空转一次”会被当成连续两次空转 */
    @Test public void visibleTextResetsTheEmptyRoundCounters() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnLength(null, null, "只有思考");
        llm.addTurnLength(null, "已经写出一半", null);
        llm.addTurnLength(null, null, "又是思考");
        llm.addTurn("最终结果");
        SubAgentLoop sub = new SubAgentLoop("系统", "长任务", tmp.getRoot().getPath(), llm,
                new ToolRegistry(), new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        assertEquals("已经写出一半最终结果", sub.run());
        assertEquals(4, llm.requests.size());
    }

    /** 进展心跳要在工具开跑之前就写出去：等到下一次模型响应再写，长工具执行期间 child_status 的 idleSeconds 会虚高，
     *  主 Agent 可能据此误取消正在干活的子任务 */
    @Test public void progressHeartbeatIsWrittenRightAfterTheModelResponds() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        final TaskState state = new TaskState(); state.begin("任务", true);
        final TaskState.Child child = state.startChild("分工");
        final long[] responseStartedAt = {0}, heartbeatSeenByTool = {0};
        com.minion.core.tools.Tool probe = new com.minion.core.tools.Tool() {
            public String name() { return "probe"; }
            public String description() { return "记录执行时看到的心跳"; }
            public JsonObject schema() { return new JsonObject(); }
            public com.minion.core.tools.ToolResult execute(JsonObject args) {
                heartbeatSeenByTool[0] = state.child(child.id).lastProgressAt;
                return com.minion.core.tools.ToolResult.success("done");
            }
        };
        ToolRegistry registry = new ToolRegistry(); registry.register(probe);
        FakeLlmClient llm = new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                             com.minion.core.llm.StreamHandler handler) throws LlmException {
                if (responseStartedAt[0] == 0) responseStartedAt[0] = System.currentTimeMillis();   // 只记第一次模型响应
                super.streamChat(messages, tools, handler);
            }
        };
        ToolCall call = new ToolCall(); call.id = "probe"; call.name = "probe"; call.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(call), null);
        llm.addTurn("完成");
        SubAgentLoop sub = new SubAgentLoop("系统", "任务", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        sub.setExecutionScope(new Workspace(tmp.getRoot().getPath()), state, child.id, new AgentToolPolicy(false, "", null));
        assertEquals("完成", sub.run());
        assertTrue("心跳应在模型响应之后、工具执行之前写入；实际心跳 " + heartbeatSeenByTool[0]
                + "，模型开始响应 " + responseStartedAt[0], heartbeatSeenByTool[0] >= responseStartedAt[0]);
    }

    /** I4-① 构造 AgentLoop 后 task 工具自动注册 */
    @Test
    public void agentLoop_autoRegistersTaskTool() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(), null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        assertNotNull(loop);
        assertNotNull(registry.get("task"));
        assertEquals("task", registry.get("task").name());
    }

    /** I4-②③ 生产装配链端到端：构造自动注册 → 默认 runner → buildSystemPrompt → SubAgentLoop → 结果回注主会话 */
    @Test
    public void taskTool_endToEnd_defaultRunner() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;
        // 主 agent 出 task 调用牌 → 默认 runner 派发子 agent（子 agent 消费第 2 张牌）
        ToolCall tc = new ToolCall();
        tc.id = "t1";
        tc.name = "task";
        tc.arguments = "{\"description\":\"子任务甲\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("子任务甲完成");
        llm.addTurn("总结");
        loop.runUserTurn("派发");

        // V26: 子Agent返回不是主任务完成。脚本化模型拒绝实际核对，
        // 统一状态检查在无进展预算（主流对齐后 12→4）内反复续接，之后明确暂停，不能静默结束或报成功。
        List<Message> msgs = loop.messages();
        assertEquals(8, msgs.size()); // 4 条基础消息（用户/assistant/task工具/总结）+ 4 次无进展续接
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertTrue(msgs.get(2).content.contains("子任务甲完成"));
        assertEquals("总结", msgs.get(3).content);

        // 请求序列：0=主agent第1轮（含 task schema），1=子agent（不含 task），2=主agent第2轮
        assertEquals(7, llm.requests.size()); // 主3轮 + 4 次无进展续接
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("paused", loop.session().taskState.status);
        assertTrue(loop.session().taskState.hasPendingChildReviews());
        assertTrue(llm.requests.get(0).tools.stream()
                .anyMatch(t -> "task".equals(t.getAsJsonObject("function").get("name").getAsString())));
        assertTrue(llm.requests.get(1).tools.stream()
                .noneMatch(t -> "task".equals(t.getAsJsonObject("function").get("name").getAsString())));
        assertTrue(llm.requests.get(1).tools.stream()
                .anyMatch(t -> "example".equals(t.getAsJsonObject("function").get("name").getAsString())));
        // 子 agent 请求 = [system, user(任务描述)]，system 包含任务说明
        assertEquals(2, llm.requests.get(1).messages.size());
        assertTrue(llm.requests.get(1).messages.get(1).content.contains("子任务甲"));
    }

    /** I4-④ 子 agent 内 task 调用被防御拦截：错误 tool 结果，不派发嵌套子 agent */
    @Test
    public void subAgent_rejectsTaskToolCall() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        class CapturingUi extends RecordingUi {
            final List<com.minion.core.tools.ToolResult> results = new ArrayList<com.minion.core.tools.ToolResult>();
            @Override public synchronized void onToolResult(String name, com.minion.core.tools.ToolResult result) {
                super.onToolResult(name, result);
                results.add(result);
            }
        }
        CapturingUi ui = new CapturingUi();
        // 构造 AgentLoop 让 registry 真实含 task（生产中即此状态）
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;

        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "task";
        tc.arguments = "{\"description\":\"再派发\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("只做了自己的事");
        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui);
        assertEquals("只做了自己的事", sub.run());
        // 防御拦截：task 调用作为错误 tool 结果回传
        assertTrue(ui.toolResults.contains("task"));
        com.minion.core.tools.ToolResult err = ui.results.get(0);
        assertFalse(err.ok);
        assertTrue(err.output.contains("task"));
        // 未派发嵌套子 agent：请求仅 2 次（工具轮 + 总结轮），无第三次派发请求
        assertEquals(2, llm.requests.size());
    }

    @Test
    public void subAgent_loopStopsWhenNoMoreTools() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        llm.addTurn("直接回答");
        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi());
        assertEquals("直接回答", sub.run());
    }

    @Test
    public void taskTool_dispatches() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.setSubAgentRunner(args ->
                new SubAgentLoop("sys", args.get("description").getAsString(),
                        tmp.getRoot().getPath(), llm, registry, confirm, ui).run());

        com.minion.core.tools.TaskTool task = new com.minion.core.tools.TaskTool(loop);
        llm.addTurn("子agent结果");
        JsonObject args = JsonParser.parseString("{\"description\":\"完成子任务\"}").getAsJsonObject();
        com.minion.core.tools.ToolResult r = task.execute(args);
        assertTrue(r.ok);
        assertEquals("子agent结果", r.output);
    }

    /** 子 agent 工具集剔除 AskUserQuestion（防嵌套挂起）；违规调用返回错误不挂起 */
    @Test
    public void subAgent_excludesAskUserQuestionTool() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        registry.register(new com.minion.core.tools.AskUserQuestionTool(new RecordingUi()));
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();

        com.minion.core.llm.ToolCall tc = new com.minion.core.llm.ToolCall();
        tc.id = "s1";
        tc.name = "AskUserQuestion";
        tc.arguments = "{\"question\":\"问？\"}";
        llm.addTurnWithTools(java.util.Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.run();
        // schema 已剔除（模型不可见）
        for (com.google.gson.JsonObject s : llm.requests.get(0).tools) {
            String name = s.getAsJsonObject("function").get("name").getAsString();
            assertFalse("子 agent 不得暴露 AskUserQuestion", "AskUserQuestion".equals(name));
        }
        // 防御：即使模型违规调用，也返回错误、不挂起
        assertTrue(ui.toolResults.contains("AskUserQuestion"));
        assertTrue(ui.asksStarted.isEmpty());
    }

    /** 子 agent 工具集剔除 Skill（防正文注入主会话）；违规调用返回错误 */
    @Test
    public void subAgent_excludesSkillTool() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        // 构造 AgentLoop 让 registry 真实含 Skill（生产中即此状态）
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));

        com.minion.core.llm.ToolCall tc = new com.minion.core.llm.ToolCall();
        tc.id = "s1";
        tc.name = "Skill";
        tc.arguments = "{\"name\":\"brainstorming\"}";
        llm.addTurnWithTools(java.util.Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.run();
        // schema 已剔除（模型不可见）
        for (com.google.gson.JsonObject s : llm.requests.get(0).tools) {
            String name = s.getAsJsonObject("function").get("name").getAsString();
            assertFalse("子 agent 不得暴露 Skill", "Skill".equals(name));
        }
        // 防御：即使模型违规调用，也返回错误、不注入主会话
        assertTrue(ui.toolResults.contains("Skill"));
        for (com.minion.core.llm.Message m : loop.messages()) {
            assertFalse("技能正文不得注入主会话", m.pinned);
        }
    }

    /**
     * 回归：模型热切换后子 agent 必须与主 agent 用同一客户端。
     * 根因——默认 subAgentRunner 的 lambda 写在构造器内，简单名 llm 捕获的是构造器形参
     * （旧客户端引用）而非可变字段 this.llm，导致 setLlm 切模型后主 agent 用新模型、
     * 子 agent 仍用旧模型（实际事故：切 qwen 后子 agent 继续烧 deepseek 额度，402 余额不足）。
     */
    @Test
    public void subAgent_usesLlmClient_afterSetLlm() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient oldLlm = new FakeLlmClient();  // 会话创建时的模型（事故中的 deepseek）
        FakeLlmClient newLlm = new FakeLlmClient();  // setLlm 切换后的模型（事故中的 qwen）
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(oldLlm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;
        loop.setLlm(newLlm); // 模拟设置窗切换模型（SessionManager.applyModelChanged 同路径）

        ToolCall tc = new ToolCall();
        tc.id = "t1";
        tc.name = "task";
        tc.arguments = "{\"description\":\"派发子任务\"}";
        // 切换后主 agent 用 newLlm：第 1 轮发 task → 子 agent 一轮 → 第 2 轮总结
        newLlm.addTurnWithTools(Collections.singletonList(tc), null);
        newLlm.addTurn("子agent结果");
        newLlm.addTurn("主agent总结");
        oldLlm.addTurn("旧模型回答"); // 旧客户端的牌：仅 bug 版本会被子 agent 取走

        loop.runUserTurn("派发");

        assertTrue("子 agent 请求必须出现在切换后的客户端上（system + user(任务) 形态）",
                newLlm.requests.stream().anyMatch(r -> r.messages.size() == 2
                        && r.messages.get(0).role == Message.Role.SYSTEM
                        && r.messages.get(1).content.contains("派发子任务")));
        assertEquals("旧模型客户端不得再收到任何请求（子 agent 尤其不行），实际 "
                + oldLlm.requests.size() + " 次", 0, oldLlm.requests.size());
    }

    /** 子 agent 429 长重试：先 429 后成功，进度经 onRetryProgress 进指示器，成功后静默恢复，与主循环一致 */
    @Test
    public void subAgent_rateLimit_retryThenSuccess() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 100, 60000); // 测试短退避
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        assertTrue(ui.warnings.stream().allMatch(s -> s.contains("正在核验"))); // 重试成功仍静默；只允许独立结束核验提示
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
        assertTrue(ui.errors.isEmpty());
    }

    /** 子 agent 429 持续失败：超总时长后总结停止，不无限重试 */
    @Test
    public void subAgent_rateLimit_exhausted_stopsWithSummary() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 20, 50); // 快速耗尽
        long start = System.currentTimeMillis();
        String result = sub.run();
        assertTrue("应在数百毫秒内停止", System.currentTimeMillis() - start < 5000);
        assertTrue(result.contains("失败"));
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).contains("重试了"));
        assertTrue(ui.errors.get(0).contains("仍失败"));
        assertTrue(llm.requests.size() >= 2 && llm.requests.size() <= 5);
        assertTrue(!ui.retryAttempts().isEmpty());
        assertEquals(Integer.valueOf(0), ui.retryAttempts().get(ui.retryAttempts().size() - 1));
    }

    /** 子 agent 429 长重试中遇永久性网络错误（retryable=false，DNS 解析失败）：退出重试并复位指示器 */
    @Test
    public void subAgent_rateLimit_thenPermanentNetwork_resetsRetryProgress() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurnThrow(new LlmException(LlmException.Type.NETWORK,
                "网络错误: no-host.invalid（域名无法解析，请检查设置中的 API 地址）", false));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 20, 60000);
        String result = sub.run();
        // 永久性网络错误：不继续退避，立即失败返回，错误文案准确（非"429 重试超时"）
        assertTrue(result.contains("失败"));
        assertTrue(result.contains("域名无法解析"));
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).contains("域名无法解析"));
        // 指示器复位：末位必须为 0，不残留"429限流，正在重试中...N次"
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
        assertTrue(ui.warnings.isEmpty());
    }

    /** 子 agent 网络超时：进入长重试，成功后静默恢复（与主循环一致） */
    @Test
    public void subAgent_networkTimeout_retryThenSuccess() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.TIMEOUT, "请求超时：60 秒内未收到模型输出", true));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 0, 10, 60000);
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size());
        assertEquals("网络超时", ui.retryProgress.get(0).label);
        assertTrue(ui.errors.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
    }

    /** 子 agent 零增量闸门：已吐字后网络掉断 → 不重试 */
    @Test
    public void subAgent_partialOutputThenNetwork_noRetry() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnPartialThenThrow("半截正文",
                new LlmException(LlmException.Type.NETWORK, "网络错误: Connection reset", true));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 0, 10, 60000);
        sub.run();
        assertEquals(1, llm.requests.size());
        assertTrue(ui.retryAttempts().isEmpty());
        assertEquals(1, ui.errors.size());
    }

    /** 子 agent 网络类耗尽：总结文案用中文标签前缀 */
    @Test
    public void subAgent_networkTimeout_exhausted_usesLabel() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.TIMEOUT, "请求超时", true));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 0, 10, 50);
        String result = sub.run();
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).startsWith("子 agent 网络超时 重试了"));
        assertTrue(result.contains("网络超时"));
    }

    /** 子 agent 429 重试成功但流中断（onError 回调）：错误已在回调提示，指示器复位 */
    @Test
    public void subAgent_rateLimit_thenStreamError_noFalseRecovery() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurnError("连接中断"); // 重试请求：streamChat 正常返回但 handler 走 onError 回调

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 100, 60000); // 测试短退避
        String result = sub.run();
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        // 成功路径静默恢复（无警告），onError 回调已提示错误
        assertTrue(ui.warnings.isEmpty());
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).contains("连接中断"));
        // 指示器复位：进入重试（1）→ 退出（0）
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
    }

    /** 子 agent 500 服务端报错：进长重试，成功后静默恢复（与主循环一致） */
    @Test
    public void subAgent_serverError500_retryThenSuccess() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(LlmException.of(500, "{\"error\":\"internal\"}"));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 0, 10, 60000); // 测试短固定间隔
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size());
        assertTrue(ui.warnings.stream().allMatch(s -> s.contains("正在核验")));
        assertTrue(ui.errors.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
    }

    /** 子 agent 重试循环内错误码切换（429 → 502）：进度携带最近一次错误码/响应体 */
    @Test
    public void subAgent_retry_codeSwitches_suffixFollowsLatestError() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(LlmException.of(502, "{\"message\":\"bad gateway\"}"));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 0, 10, 60000);
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        // 请求序列：原始 429 → 重试1 429 → 重试2 502 → 重试3 成功（FakeLlmClient 每 streamChat 消耗一回合）
        assertEquals(4, llm.requests.size());
        assertEquals(4, ui.retryProgress.size());
        assertEquals(1, ui.retryProgress.get(0).attempt);
        assertEquals(429, ui.retryProgress.get(0).httpCode);
        assertEquals(2, ui.retryProgress.get(1).attempt);
        assertEquals(429, ui.retryProgress.get(1).httpCode);
        assertEquals(3, ui.retryProgress.get(2).attempt);
        assertEquals(502, ui.retryProgress.get(2).httpCode);
        assertEquals("{\"message\":\"bad gateway\"}", ui.retryProgress.get(2).body);
        assertEquals(0, ui.retryAttempts().get(ui.retryAttempts().size() - 1).intValue()); // 末位复位
    }
}
