package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 路线图 T15：主 Agent 侧的 child_steer 入口（AgentControl child_steer / steerSubAgent）——
 * 只对运行中的子 agent 送达并留下记录；不在运行时如实说“未送达”，不排队、不假装成功。
 */
public class ChildSteerToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private AgentLoop loop;
    @After public void close() { if (loop != null) loop.shutdown(); }

    private JsonObject json(String text) { return new JsonParser().parseString(text).getAsJsonObject(); }

    /** 把一个子 agent 循环登记为“运行中”（生产里由 executeChild 登记，这里直接放进登记表）。 */
    @SuppressWarnings("unchecked")
    private static void registerRunning(AgentLoop loop, String childId, SubAgentLoop sub) throws Exception {
        java.lang.reflect.Field field = AgentLoop.class.getDeclaredField("activeChildren");
        field.setAccessible(true);
        ((java.util.concurrent.ConcurrentMap<String, SubAgentLoop>) field.get(loop)).put(childId, sub);
    }

    private Session session() {
        Session s = Session.create(tmp.getRoot().getPath(), "fake");
        s.taskState.begin("主任务", true);
        return s;
    }

    private AgentLoop newLoop(Session s) {
        Config config = Config.load(tmp.getRoot().toPath());
        loop = new AgentLoop(new FakeLlmClient(), new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi(), null,
                new Workspace(tmp.getRoot().getPath()), s);
        return loop;
    }

    @Test public void steeringReachesARunningChildAndLeavesARecord() throws Exception {
        Session s = session();
        TaskState.Child child = s.taskState.startChild("整理文档");
        AgentLoop loop = newLoop(s);
        FakeLlmClient childLlm = new FakeLlmClient();
        com.minion.core.llm.ToolCall toolCall = new com.minion.core.llm.ToolCall();
        toolCall.id = "call-1"; toolCall.name = "example"; toolCall.arguments = "{}";
        childLlm.addTurnWithTools(java.util.Collections.singletonList(toolCall), null);   // 一次成功的操作回执，结束核验才放行
        childLlm.addTurn("子任务完成");
        ToolRegistry childTools = new ToolRegistry();
        childTools.register(new com.minion.core.tools.Tool() {
            public String name() { return "example"; }
            public String description() { return "测试用工具"; }
            public JsonObject schema() { return com.minion.core.tools.SchemaGenerator.objectSchema(description(), new String[0], new String[0]); }
            public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        });
        SubAgentLoop sub = new SubAgentLoop("系统", "整理文档", tmp.getRoot().toString(), childLlm, childTools,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        registerRunning(loop, child.id, sub);

        ToolResult viaTool = loop.controlChildren(json("{\"action\":\"child_steer\",\"childId\":\"" + child.id
                + "\",\"note\":\"改为只改 README\"}"));
        assertTrue(viaTool.output, viaTool.ok);
        assertTrue(viaTool.output, viaTool.output.contains("已排入"));
        assertTrue("卡片入口走同一个方法", loop.steerSubAgent(child.id, "测试文件不要动", true));

        assertEquals(Arrays.asList("[主Agent] 改为只改 README", "[用户] 测试文件不要动"), s.taskState.child(child.id).steers);

        assertEquals("子任务完成", sub.run());
        List<Message> request = childLlm.requests.get(0).messages;
        assertEquals("[协调补充] 改为只改 README", request.get(request.size() - 2).content);
        assertEquals("测试文件不要动", request.get(request.size() - 1).content);
    }

    @Test public void steeringAChildThatIsNotRunningIsReportedAsNotDelivered() throws Exception {
        Session s = session();
        TaskState.Child child = s.taskState.startChild("整理文档");            // 有记录，但没有循环在跑
        AgentLoop loop = newLoop(s);
        ToolResult result = loop.controlChildren(json("{\"action\":\"child_steer\",\"childId\":\"" + child.id
                + "\",\"note\":\"改为只改 README\"}"));
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("不在运行") && result.output.contains("未排入"));
        assertFalse(loop.steerSubAgent(child.id, "改为只改 README", true));
        assertFalse(loop.steerSubAgent("no-such-child", "x", true));
        assertFalse(loop.steerSubAgent(null, "x", true));
        assertTrue("没排入就不能留下“已排入”的记录", s.taskState.child(child.id).steers.isEmpty());
    }

    @Test public void childSteerNeedsAChildIdAndANote() throws Exception {
        AgentLoop loop = newLoop(session());
        ToolResult noId = loop.controlChildren(json("{\"action\":\"child_steer\",\"note\":\"改方向\"}"));
        assertFalse(noId.ok);
        assertTrue(noId.output, noId.output.contains("childId"));
        ToolResult noNote = loop.controlChildren(json("{\"action\":\"child_steer\",\"childId\":\"c1\"}"));
        assertFalse(noNote.ok);
        assertTrue(noNote.output, noNote.output.contains("note"));
        assertFalse(loop.controlChildren(json("{\"action\":\"child_steer\",\"childId\":\"c1\",\"note\":\"   \"}")).ok);
    }

    @Test public void steerRecordIsBoundedClippedAndSurvivesOldSessions() throws Exception {
        Session s = session();
        TaskState.Child child = s.taskState.startChild("整理文档");
        char[] big = new char[3000]; Arrays.fill(big, '字');
        for (int i = 0; i < 20; i++) assertTrue(s.taskState.recordChildSteer(child.id, "指令 " + i));
        assertTrue(s.taskState.recordChildSteer(child.id, new String(big)));
        List<String> steers = s.taskState.child(child.id).steers;
        assertEquals(20, steers.size());
        assertEquals("指令 1", steers.get(0));                               // 最早的一条被挤掉
        assertEquals(2000, steers.get(19).length());                         // 太长的一条截到 2000 字
        assertFalse(s.taskState.recordChildSteer("no-such-child", "x"));
        // 旧会话记录没有 steers 字段：读出来是空列表而不是 null
        TaskState.Child legacy = new com.google.gson.Gson().fromJson(
                "{\"id\":\"old\",\"taskId\":\"t\",\"assignment\":\"a\",\"status\":\"done\"}", TaskState.Child.class);
        TaskState state = s.taskState;
        java.lang.reflect.Field children = TaskState.class.getDeclaredField("children"); children.setAccessible(true);
        @SuppressWarnings("unchecked") List<TaskState.Child> list = (List<TaskState.Child>) children.get(state);
        list.add(legacy);
        assertTrue(s.taskState.child("old").steers.isEmpty());
    }
}
