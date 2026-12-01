package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.EditTool;
import com.minion.core.tools.PlanModeTools;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.WriteTool;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * 路线图 T16（计划模式通道修复）：计划回合里模型能把计划写进本会话的计划文件、用 ExitPlanMode 交付、
 * 用 AskUserQuestion 提问；其他文件、命令与外部副作用照旧被只读守卫拦住。修复前这三件事全被拦，
 * 进了计划模式就只能把计划当正文输出。
 */
public class PlanModeChannelTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private AgentLoop loop;
    @After public void close() { if (loop != null) loop.shutdown(); }

    private static JsonObject args(Path path, String content) {
        JsonObject a = new JsonObject(); a.addProperty("path", path.toString()); a.addProperty("content", content); return a;
    }
    private static ToolCall call(String name, JsonObject args) {
        ToolCall c = new ToolCall(); c.id = "call-" + name; c.name = name; c.arguments = args.toString(); return c;
    }
    private static Tool stub(String name) {
        return new Tool() {
            public String name() { return name; }
            public String description() { return "测试桩：" + name; }
            public JsonObject schema() { return SchemaGenerator.objectSchema(description(), new String[0], new String[0]); }
            public ToolResult execute(JsonObject args) { return ToolResult.success("stub ok"); }
        };
    }

    @Test public void theGuardOpensOnlyThePlanFileItself() throws Exception {
        Path root = tmp.getRoot().toPath();
        Workspace ws = new Workspace(root.toString());
        ToolExecutionGuard guard = new ToolExecutionGuard(ws, false);
        guard.setReadOnlyTurn(true);
        WriteTool write = new WriteTool(ws);
        Path plan = PlanModeTools.planFile(root.toString(), "session-1"), other = root.resolve("src/Main.java");
        // 没设置计划文件：计划回合不含任何写入口（fail-closed）
        assertFalse(guard.execute(write, args(plan, "# 计划")).ok);
        guard.setPlanFile(plan);
        assertTrue(guard.execute(write, args(plan, "# 计划")).ok);
        assertEquals("# 计划", new String(Files.readAllBytes(plan), StandardCharsets.UTF_8));
        ToolResult blocked = guard.execute(write, args(other, "x"));
        assertFalse(blocked.ok);
        assertTrue(blocked.output, blocked.output.contains("计划/审查只读回合"));
        assertFalse(Files.exists(other));
        // 用相对路径指向同一个文件也算；指向别的文件不算
        JsonObject relative = new JsonObject(); relative.addProperty("path", ".minion/plans/session-1.md"); relative.addProperty("content", "# 计划2");
        assertTrue(guard.execute(write, relative).ok);
        JsonObject disguised = new JsonObject(); disguised.addProperty("path", ".minion/plans/../plans/session-1.md.bak"); disguised.addProperty("content", "x");
        assertFalse(guard.execute(write, disguised).ok);
        // 提问、进出计划模式本身没有副作用：放行；其他工具照旧被拦
        assertTrue(guard.execute(stub("AskUserQuestion"), new JsonObject()).ok);
        assertTrue(guard.execute(stub("ExitPlanMode"), new JsonObject()).ok);
        assertTrue(guard.execute(stub("EnterPlanMode"), new JsonObject()).ok);
        assertFalse(guard.execute(stub("Bash"), new JsonObject()).ok);
        assertFalse(guard.execute(stub("Write"), new JsonObject()).ok);       // 没给 path 的写入不放行
        // 计划回合结束后一切如常
        guard.setReadOnlyTurn(false);
        assertTrue(guard.execute(write, args(other, "x")).ok);
        assertTrue(Files.exists(other));
    }

    @Test public void theStaticReadOnlyPredicateIsUntouched() {
        // StopGate 用静态 readOnly() 的反面判定“变更证据”，计划回合的例外不能改它
        assertFalse(ToolExecutionGuard.readOnly("AskUserQuestion", new JsonObject()));
        assertFalse(ToolExecutionGuard.readOnly("EnterPlanMode", new JsonObject()));
        assertFalse(ToolExecutionGuard.readOnly("ExitPlanMode", new JsonObject()));
        assertFalse(ToolExecutionGuard.readOnly("Write", new JsonObject()));
        assertTrue(ToolExecutionGuard.readOnly("Read", new JsonObject()));
    }

    @Test public void aPlanTurnCanWriteThePlanFileDeliverItAndFinish() throws Exception {
        Path root = tmp.getRoot().toPath();
        Config config = Config.load(root);
        ConfirmGate gate = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        FakeLlmClient llm = new FakeLlmClient();
        Session s = Session.create(root.toString(), "fake");
        Workspace ws = new Workspace(root.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new WriteTool(ws, null, null, gate));
        registry.register(new EditTool(ws, null, null, gate));
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(root + "/project.md"), gate, new RecordingUi(), null, ws, s);
        loop.roundLimit = 10;
        Path plan = PlanModeTools.planFile(root.toString(), s.id);
        llm.addTurnWithTools(Collections.singletonList(call("Write", args(plan, "# 计划\n1. 读取\n2. 修改并测试"))), null);
        llm.addTurnWithTools(Collections.singletonList(call("ExitPlanMode", new JsonObject())), null);
        llm.addTurn("计划：先读取，再修改并测试。");
        loop.requestExecutionMode(ExecutionMode.PLAN);
        loop.runUserTurn("制定修改方案");

        assertEquals("plan", s.taskState.executionMode);
        assertEquals("# 计划\n1. 读取\n2. 修改并测试", new String(Files.readAllBytes(plan), StandardCharsets.UTF_8));
        Message writeResult = loop.messages().get(2);
        assertFalse(writeResult.content, writeResult.content.contains("只读回合"));
        Message exitResult = loop.messages().get(4);
        assertFalse(exitResult.content, exitResult.content.contains("只读回合"));
        assertTrue(exitResult.content, exitResult.content.contains("计划如下"));
        // 系统提示里给出了计划文件路径，模型才知道往哪写
        assertTrue(llm.requests.get(0).messages.stream().anyMatch(m->m.content!=null
                &&m.content.contains("本会话的计划文件：" + plan)));
    }

    @Test public void aPlanTurnStillRefusesEveryOtherWrite() throws Exception {
        Path root = tmp.getRoot().toPath();
        Config config = Config.load(root);
        ConfirmGate gate = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        FakeLlmClient llm = new FakeLlmClient();
        Session s = Session.create(root.toString(), "fake");
        Workspace ws = new Workspace(root.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new WriteTool(ws, null, null, gate));
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(root + "/project.md"), gate, new RecordingUi(), null, ws, s);
        loop.roundLimit = 10;
        Path other = root.resolve("src/Main.java");
        llm.addTurnWithTools(Collections.singletonList(call("Write", args(other, "x"))), null);
        llm.addTurn("计划：先读取文件，再修改并测试。");
        loop.requestExecutionMode(ExecutionMode.PLAN);
        loop.runUserTurn("制定修改方案");
        assertTrue(loop.messages().get(2).content.contains("计划/审查只读回合"));
        assertFalse(Files.exists(other));
    }
}
