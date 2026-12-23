package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.context.ExternalToolResultStore;
import com.minion.core.context.ToolBudgetPolicy;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.context.MemoryTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * P1-2 生产接线：模型经 Memory 工具的 read_tool_result 读回外置结果；/new 与装载会话后外置作用域跟着切到新会话；
 * 子 Agent 的大结果预算与根任务同口径（开关默认关不变）。
 */
public class LayeredSessionScopeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static String text(String marker, int chars) {
        StringBuilder sb = new StringBuilder(chars + 32);
        sb.append("HEAD_").append(marker).append('\n');
        int i = 0;
        while (sb.length() < chars) sb.append(i++ % 2 == 0 ? "0123456789abcdef" : "工具输出数据行，包含中文与换行测试。\n");
        sb.append("\nTAIL_").append(marker);
        return sb.toString();
    }

    private static JsonObject readArgs(String handle) {
        JsonObject args = new JsonObject();
        args.addProperty("action", "read_tool_result");
        args.addProperty("id", handle);
        return args;
    }

    private static final class Rig {
        final Config config;
        final FakeLlmClient llm = new FakeLlmClient();
        final Session session;
        final ContextManager cm;
        final AgentLoop loop;

        Rig(Path dir, boolean toolBudgetOn) throws Exception {
            config = Config.load(dir);
            if (toolBudgetOn) {
                config.set("context.toolBudget.enabled", "true");
                config.set("context.toolBudget.singleMaxChars", "2000");
                config.set("context.toolBudget.batchMaxChars", "8000");
            }
            session = Session.create(dir.toString(), "test-model");
            ToolRegistry registry = new ToolRegistry();
            registry.register(new MemoryTool(new Workspace(dir.toString()), null, null, session.id, session));
            cm = new ContextManager(200000, 0.8, 24, llm, 0);
            ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            loop = new AgentLoop(llm, registry, new SystemPromptBuilder(dir.resolve("project.md").toString()),
                    confirm, new RecordingUi(), cm, new Workspace(dir.toString()), session);
        }

        Tool memory() { return loop.registry().get("Memory"); }
    }

    /** 回一大段固定正文，用来撑出一次大结果。 */
    private static final class BigOutputTool implements Tool {
        final String output;
        BigOutputTool(String marker) { output = text(marker, 9000); }
        @Override public String name() { return "BigOutput"; }
        @Override public String description() { return "回一大段正文（测试用）"; }
        @Override public JsonObject schema() { return SchemaGenerator.objectSchema("大结果", new String[0], new String[0]); }
        @Override public boolean isReadOnly(JsonObject args) { return true; }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.success(output); }
    }

    @Test public void memoryToolReadsExternalizedResultsThroughExecuteInSegments() throws Exception {
        Path dir = tmp.newFolder().toPath();
        Rig rig = new Rig(dir, true);
        assertTrue("开关显式打开后 live 预算生效", rig.cm.toolBudgetLiveEnabled());
        String original = text("READBACK_TOKEN", 21000);
        ExternalToolResultStore.ExternalResult ext = rig.cm.externalToolResultStore().externalize(rig.session.id, original, "Bash");
        assertTrue(ext.message, ext.ok);
        Tool memory = rig.memory();

        StringBuilder back = new StringBuilder();
        int offset = 0, reads = 0;
        while (true) {
            JsonObject args = readArgs(ext.handle);
            args.addProperty("offset", offset);
            args.addProperty("limit", 4096);
            assertTrue("读回是只读动作", memory.isReadOnly(args));
            assertFalse("读回不是高危动作", memory.isHighRisk(args));
            ToolResult r = memory.execute(args);
            assertTrue(r.output, r.ok);
            int nl = r.output.indexOf('\n');
            JsonObject head = new JsonParser().parse(r.output.substring(0, nl)).getAsJsonObject();
            assertEquals(ext.handle, head.get("handle").getAsString());
            assertEquals(offset, head.get("offset").getAsInt());
            back.append(r.output.substring(nl + 1));
            reads++;
            if (!head.get("hasMore").getAsBoolean()) break;
            assertTrue("nextOffset 必须严格前进", head.get("nextOffset").getAsInt() > offset);
            offset = head.get("nextOffset").getAsInt();
        }
        assertTrue("按 limit 分多次读", reads > 1);
        assertEquals("经工具 execute 读回的字节与原文一致", original, back.toString());
        assertEquals(original.length(), ext.totalChars);

        // 生产 live 投影给出的回执写明用哪个工具、哪些参数读回，回执里的句柄经 execute 读得回原文
        List<Message> history = new ArrayList<Message>();
        Message call = Message.assistant("调用工具");
        ToolCall tc = new ToolCall(); tc.id = "live-1"; tc.name = "Bash"; tc.arguments = "{}";
        List<ToolCall> calls = new ArrayList<ToolCall>(); calls.add(tc); call.toolCalls = calls;
        history.add(call);
        history.add(Message.toolResult("live-1", "Bash", original, true));
        JsonObject receipt = null;
        for (Message m : rig.cm.prepareForRequest(history))
            if (m.role == Message.Role.TOOL) receipt = ToolBudgetPolicy.parseReceipt(m.content);
        assertNotNull(receipt);
        String liveHandle = receipt.get("handle").getAsString();
        assertFalse(liveHandle.isEmpty());
        String receiptText = null;
        for (Message m : rig.cm.prepareForRequest(history))
            if (m.role == Message.Role.TOOL) receiptText = m.content;
        assertTrue("回执要提示模型读回入口: " + receiptText, receiptText.contains("read_tool_result") && receiptText.contains("Memory"));
        assertTrue(memory.execute(readArgs(liveHandle)).output.contains("READBACK_TOKEN"));

        // 非法句柄、数组参数、别的会话的句柄、没绑定宿主的工具：都读不到，也不回显对方内容
        assertFalse(memory.execute(readArgs("../etc/passwd")).ok);
        assertFalse(memory.execute(readArgs("")).ok);
        JsonObject arrayId = readArgs(ext.handle);
        arrayId.add("id", new JsonArray());
        assertFalse(memory.execute(arrayId).ok);
        ExternalToolResultStore.ExternalResult foreign = new ExternalToolResultStore(dir, "another-session")
                .externalize("another-session", text("FOREIGN_SECRET_TOKEN", 3000), "Bash");
        assertTrue(foreign.message, foreign.ok);
        ToolResult denied = memory.execute(readArgs(foreign.handle));
        assertFalse("别的会话的句柄读不到", denied.ok);
        assertFalse("拒绝时不回显对方内容", denied.output.contains("FOREIGN_SECRET_TOKEN"));
        MemoryTool unbound = new MemoryTool(new Workspace(dir.toString()), null, null, rig.session.id, rig.session);
        assertFalse("没绑定宿主的工具读不到", unbound.execute(readArgs(ext.handle)).ok);
    }

    @Test public void newAndRestoredSessionsRebindTheExternalScope() throws Exception {
        Path dir = tmp.newFolder().toPath();
        Rig rig = new Rig(dir, true);
        String oldId = rig.session.id;
        ExternalToolResultStore.ExternalResult before = rig.cm.externalToolResultStore().externalize(oldId, text("OLD_SCOPE", 9000), "Bash");
        assertTrue(before.message, before.ok);

        rig.loop.startNewSession();                                   // /new
        String newId = rig.session.id;
        assertNotEquals(oldId, newId);
        ExternalToolResultStore.ExternalResult after = rig.cm.externalToolResultStore().externalize(newId, text("NEW_SCOPE", 9000), "Bash");
        assertTrue("/new 之后外置仍要成功（作用域已切到新会话）: " + after.message, after.ok);
        Path newDir = new ExternalToolResultStore(dir, newId).sessionDir();
        Path oldDir = new ExternalToolResultStore(dir, oldId).sessionDir();
        assertTrue("新会话的外置落在新会话目录", Files.exists(newDir.resolve(after.handle + ".txt")));
        assertFalse("不再写进旧会话目录", Files.exists(oldDir.resolve(after.handle + ".txt")));
        assertFalse("旧句柄在新会话读不到", rig.cm.readToolResultSegment(newId, before.handle, 0, 100).ok);
        assertFalse("新句柄拿旧会话号也读不到", rig.cm.readToolResultSegment(oldId, after.handle, 0, 100).ok);
        assertTrue("新句柄用新会话号读得回", rig.cm.readToolResultSegment(newId, after.handle, 0, 100).ok);
        Tool memory = rig.memory();
        assertFalse("模型读回入口同样拒绝旧句柄", memory.execute(readArgs(before.handle)).ok);
        ToolResult fresh = memory.execute(readArgs(after.handle));
        assertTrue(fresh.output, fresh.ok);
        assertTrue(fresh.output.contains("NEW_SCOPE"));

        rig.loop.restoreSession(Session.create(dir.toString(), "test-model"));   // 装载别的会话
        String restoredId = rig.session.id;
        assertNotEquals(newId, restoredId);
        ExternalToolResultStore.ExternalResult restored = rig.cm.externalToolResultStore()
                .externalize(restoredId, text("RESTORED_SCOPE", 9000), "Bash");
        assertTrue("装载会话后外置仍要成功: " + restored.message, restored.ok);
        assertFalse("/new 那个会话的句柄读不到了", memory.execute(readArgs(after.handle)).ok);
        assertTrue(memory.execute(readArgs(restored.handle)).ok);
    }

    private static JsonObject childReceipt(FakeLlmClient childLlm) {
        if (childLlm.requests.size() < 2) return null;
        for (Message m : childLlm.requests.get(1).messages)
            if (m.role == Message.Role.TOOL && m.content != null && m.content.startsWith(ToolBudgetPolicy.META_BEGIN))
                return ToolBudgetPolicy.parseReceipt(m.content);
        return null;
    }

    private static FakeLlmClient runChild(Path dir, Config config, ContextManager root) throws Exception {
        ToolRegistry childRegistry = new ToolRegistry();
        childRegistry.register(new BigOutputTool("CHILD_BIG_TOKEN"));
        FakeLlmClient childLlm = new FakeLlmClient();
        ToolCall call = new ToolCall(); call.id = "c1"; call.name = "BigOutput"; call.arguments = "{}";
        childLlm.addTurnWithTools(Collections.singletonList(call), null);
        childLlm.addTurn("子任务完成");
        SubAgentLoop sub = new SubAgentLoop("系统", "子任务", dir.toString(), childLlm, childRegistry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        if (root != null) sub.inheritToolBudget(root);
        sub.setContextWindow(100000, 0.8);                             // 新建上下文管理器之后仍带着根任务的预算口径
        sub.run();
        return childLlm;
    }

    @Test public void childAgentInheritsTheRootToolBudgetScopeOnlyWhenEnabled() throws Exception {
        Path on = tmp.newFolder().toPath();
        Rig rigOn = new Rig(on, true);
        FakeLlmClient childLlm = runChild(on, rigOn.config, rigOn.cm);
        JsonObject receipt = childReceipt(childLlm);
        assertNotNull("子 Agent 的大结果按根任务的预算外置", receipt);
        String handle = receipt.get("handle").getAsString();
        assertFalse(receipt.toString(), handle.isEmpty());
        ExternalToolResultStore.ReadResult back = rigOn.cm.readToolResultSegment(rigOn.session.id, handle, 0, 20000);
        assertTrue("子 Agent 的句柄落在根会话目录，经根会话读得回: " + back.message, back.ok);
        assertTrue(back.content.contains("CHILD_BIG_TOKEN"));
        assertEquals(receipt.get("totalChars").getAsInt(), back.totalChars);

        Path off = tmp.newFolder().toPath();
        Rig rigOff = new Rig(off, false);
        FakeLlmClient childOff = runChild(off, rigOff.config, rigOff.cm);
        JsonObject offReceipt = childReceipt(childOff);
        assertTrue("开关默认关：子 Agent 不外置、不给句柄",
                offReceipt == null || offReceipt.get("handle").getAsString().isEmpty());
    }
}
