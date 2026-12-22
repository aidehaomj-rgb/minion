package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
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

/** P2-3：跨轮复用 toolCallId 不得把新写动作折叠到旧的 VERIFIED 上；同轮同参数保持 actionId 稳定。 */
public class ActionIdCollisionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final Tool WRITE_TOOL = new Tool() {
        @Override public String name() { return "Bash"; }
        @Override public String description() { return "测试写工具"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
    };

    private AgentLoop newLoop() throws Exception {
        Path root = tmp.newFolder("ws").toPath();
        Workspace ws = new Workspace(root.toString());
        ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        return new AgentLoop(new FakeLlmClient(), new ToolRegistry(), new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, ws, Session.create(ws.workDir(), "fake"));
    }

    private static Message assistantWith(ToolCall call) {
        Message m = Message.assistant(null);
        m.toolCalls = new ArrayList<ToolCall>();
        m.toolCalls.add(call);
        return m;
    }

    private static ToolCall call(String id, String args) {
        ToolCall c = new ToolCall();
        c.id = id; c.name = "Bash"; c.arguments = args;
        return c;
    }

    private static String before(AgentLoop loop, ToolCall call) {
        JsonObject args = new JsonParser().parseString(call.arguments).getAsJsonObject();
        return RecoverySupport.beforeToolExecution(loop, WRITE_TOOL, call, args, null);
    }

    @Test public void reusedToolCallIdAcrossTurnsGetsDistinctActionIdsAndSecondWriteIsRecorded() throws Exception {
        AgentLoop loop = newLoop();
        try {
            String sid = loop.session.id;
            ToolCall first = call("call_0", "{\"command\":\"curl -X POST /oa/submit -d id=1\"}");
            loop.session.messages.add(assistantWith(first));
            String id1 = before(loop, first);
            loop.actionLedger().recordReceiptObserved(id1, "第一次写成功", true);
            assertEquals(ActionStatus.VERIFIED, loop.actionLedger().latest(sid, id1).getStatus());

            ToolCall second = call("call_0", "{\"command\":\"curl -X POST /oa/submit -d id=2\"}");
            loop.session.messages.add(Message.toolResult("call_0", "Bash", "ok", true));
            loop.session.messages.add(assistantWith(second));
            String id2 = before(loop, second);

            assertNotEquals("跨轮同 toolCallId 不同写目标必须生成不同 actionId", id1, id2);
            assertEquals("第二次写动作必须完整记上派发态，不被旧 VERIFIED 短路",
                    ActionStatus.UNKNOWN, loop.actionLedger().latest(sid, id2).getStatus());
            assertEquals(ActionStatus.VERIFIED, loop.actionLedger().latest(sid, id1).getStatus());

            // 同轮同一逻辑调用重试：同一 assistant 批次内 actionId 稳定
            String id2Again = before(loop, second);
            assertEquals("同轮同参数重试 actionId 必须稳定", id2, id2Again);
        } finally {
            loop.shutdown();
        }
    }

    @Test public void explicitActionIdCollisionWithDifferentParamsDerivesNewIdWithoutSwallowingWrite() throws Exception {
        Path dir = tmp.newFolder("ledger").toPath();
        ActionLedger ledger = new ActionLedger(dir, "sess-c", true, null);
        ActionEvent first = ledger.recordIntentWithId("sess-c", "fixed-id", 3L, "g", "form_submit",
                "{\"a\":1}", false, false, "call_0", "t1");
        ledger.recordVerified(first.getActionId(), "T-1", "dig", "已核验");

        ActionEvent second = ledger.recordIntentWithId("sess-c", "fixed-id", 3L, "g", "form_submit",
                "{\"a\":2}", false, false, "call_0", "t2");
        assertNotEquals("显式 actionId 撞不同参数时必须派生新 id", first.getActionId(), second.getActionId());
        assertEquals("fixed-id", second.getAttributes().get("collisionFrom"));
        assertEquals(ActionStatus.NOT_SENT, second.getStatus());

        ActionEvent replaySecond = ledger.recordIntentWithId("sess-c", "fixed-id", 3L, "g", "form_submit",
                "{\"a\":2}", false, false, "call_0", "t2");
        assertEquals("同一冲突动作重试必须稳定复用派生 id", second.getActionId(), replaySecond.getActionId());

        // 参数键序与空白不同视为同一份参数
        ActionEvent sameParams = ledger.recordIntentWithId("sess-c", "fixed-id", 3L, "g", "form_submit",
                "{ \"b\": 1, \"a\": 2 }", false, false, "call_0", "t1");
        ActionEvent reordered = ledger.recordIntentWithId("sess-c", sameParams.getActionId(), 3L, "g", "form_submit",
                "{\"a\":2,\"b\":1}", false, false, "call_0", "t1");
        assertEquals(sameParams.getActionId(), reordered.getActionId());
    }
}
