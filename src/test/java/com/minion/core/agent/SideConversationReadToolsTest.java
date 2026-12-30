package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.GlobTool;
import com.minion.core.tools.GrepTool;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.knowledge.KnowledgeTool;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 2.4.46 组合 1：{@code /btw} 可选的只读工具——三类白名单筛选与薄只读循环（用脚本桩模型 + 真实的 ReadTool / KnowledgeTool）。
 * 工作区文件只建在临时目录里，不读任何真实文件。
 */
public class SideConversationReadToolsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Workspace workspace;
    private Path root;

    @Before public void workspace() throws Exception {
        root = tmp.newFolder("ws").toPath();
        workspace = new Workspace(root.toString());
        Files.write(root.resolve("note.txt"),("旁支标记: SIDE-CONTENT-42\n").getBytes(StandardCharsets.UTF_8));
    }

    private static ToolCall call(String id, String name, String args) {
        ToolCall call = new ToolCall();
        call.id = id;
        call.name = name;
        call.arguments = args;
        return call;
    }

    private static List<Message> question() {
        List<Message> request = new ArrayList<Message>();
        request.add(Message.user("当前任务背景：整理笔记\n旁支问题：note.txt 里写了什么"));
        return request;
    }

    // ===== 白名单：只认三个本地文件只读工具本身的实例 =====

    @Test public void onlyTheThreeReadToolClassesThemselvesPassTheFilter() {
        Tool looksLikeRead = new Tool() {
            @Override public String name() { return "Read"; }
            @Override public String description() { return "名字叫 Read，但不是 ReadTool"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { throw new AssertionError("不该执行"); }
        };
        Tool anonymousSubclass = new ReadTool(workspace) { };
        Tool disabled = new Tool() {
            @Override public String name() { return "Read"; }
            @Override public String description() { return "已停用"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { throw new AssertionError("不该执行"); }
            @Override public boolean isEnabled() { return false; }
        };
        ReadTool read = new ReadTool(workspace);
        GlobTool glob = new GlobTool(workspace);
        GrepTool grep = new GrepTool(workspace);
        KnowledgeTool knowledge = new KnowledgeTool(workspace);

        List<Tool> mixed = Arrays.<Tool>asList(knowledge, looksLikeRead, read, grep, null, disabled, anonymousSubclass, glob);

        List<Tool> kept = SideConversationReadTools.filter(mixed);

        assertEquals("混入的其它工具（含 KnowledgeTool）被过滤，只剩三类本身，顺序不变",
                Arrays.<Tool>asList(read, grep, glob), kept);
        assertFalse("KnowledgeTool 不在白名单里", SideConversationReadTools.isAllowed(knowledge));
        assertTrue(SideConversationReadTools.filter(null).isEmpty());
        assertTrue(SideConversationReadTools.filter(new ArrayList<Tool>()).isEmpty());
        List<JsonObject> schemas = SideConversationReadTools.schemas(kept);
        assertEquals(3, schemas.size());
        assertEquals("Read", schemas.get(0).getAsJsonObject("function").get("name").getAsString());
        assertEquals("工具 schema 原样带过去", read.schema(), schemas.get(0).getAsJsonObject("function").get("parameters"));
    }

    // ===== 薄只读循环 =====

    @Test public void aToolCallIsAnsweredWithTheFileContentAndTheModelUsesIt() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        List<ToolCall> first = new ArrayList<ToolCall>();
        first.add(call("call_1", "Read", "{\"path\":\"note.txt\"}"));
        llm.addTurnWithTools(first, null);
        llm.addTurn("note.txt 里写着 SIDE-CONTENT-42");
        List<Tool> tools = SideConversationReadTools.filter(Arrays.<Tool>asList(new ReadTool(workspace)));

        String answer = SideConversationReadTools.run(llm, question(), tools);

        assertEquals("note.txt 里写着 SIDE-CONTENT-42", answer);
        assertEquals("两轮：一次工具调用、一次最终回答", 2, llm.requests.size());
        List<Message> sent = llm.requests.get(1).messages;
        assertEquals("系统提示在最前，用带工具的那一句", SideConversationReadTools.SYSTEM_PROMPT, sent.get(0).content);
        Message assistant = sent.get(2);
        assertEquals("assistant", assistant.role.name().toLowerCase());
        assertEquals(1, assistant.toolCalls.size());
        assertEquals("call_1", assistant.toolCalls.get(0).id);
        Message result = sent.get(3);
        assertEquals("tool", result.role.name().toLowerCase());
        assertEquals("call_1", result.toolCallId);
        assertEquals("Read", result.name);
        assertTrue("工具结果带着文件内容：" + result.content, result.content.contains("SIDE-CONTENT-42"));
        assertEquals("请求带上了工具 schema", 1, llm.requests.get(0).tools.size());
    }

    @Test public void aPlainAnswerNeedsNoToolRound() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurn("直接回答");
        String answer = SideConversationReadTools.run(llm, question(), new ArrayList<Tool>());
        assertEquals("直接回答", answer);
        assertEquals(1, llm.requests.size());
        assertEquals("没有工具就不带工具 schema", 0, llm.requests.get(0).tools.size());
    }

    @Test public void toolsOutsideTheWhitelistAreNeverExecuted() throws Exception {
        final AtomicInteger executions = new AtomicInteger();
        Tool write = new Tool() {
            @Override public String name() { return "Write"; }
            @Override public String description() { return "写工具"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { executions.incrementAndGet(); return ToolResult.success("写好了"); }
        };
        ToolResult direct = SideConversationReadTools.execute(Arrays.<Tool>asList(write), call("c", "Write", "{\"path\":\"x\"}"));
        assertFalse(direct.ok);
        assertTrue(direct.output, direct.output.contains("旁路不提供工具 Write"));
        assertEquals("写工具没有被执行", 0, executions.get());

        // 即使有人把写工具混进清单，模型点名要它时也只得到一句拒绝
        FakeLlmClient llm = new FakeLlmClient();
        List<ToolCall> first = new ArrayList<ToolCall>();
        first.add(call("c1", "Write", "{\"path\":\"x\"}"));
        first.add(call("c2", "Read", "{not json"));
        llm.addTurnWithTools(first, null);
        llm.addTurn("没有可用的工具，我不知道");
        SideConversationReadTools.run(llm, question(), Arrays.<Tool>asList(write, new ReadTool(workspace)));
        Message refusal = llm.requests.get(1).messages.get(3);
        assertEquals("c1", refusal.toolCallId);
        assertTrue(refusal.content, refusal.content.contains("旁路不提供工具 Write"));
        Message malformed = llm.requests.get(1).messages.get(4);
        assertEquals("c2", malformed.toolCallId);
        assertTrue(malformed.content, malformed.content.contains("不是合法的 JSON"));
        assertEquals("写工具自始至终没有被执行", 0, executions.get());
    }

    @Test public void knowledgeIsNotOfferedAndNeverRunsInTheSideChannel() throws Exception {
        Path knowledgeRoot = root.resolve(".minion").resolve("knowledge");
        KnowledgeTool knowledge = new KnowledgeTool(workspace);
        ReadTool read = new ReadTool(workspace);

        // 直接点名 Knowledge（哪怕它的实例就在传入的清单里）：只得到一句「不提供」，不执行
        ToolResult add = SideConversationReadTools.execute(Arrays.<Tool>asList(knowledge, read),
                call("k1", "Knowledge", "{\"action\":\"add\",\"title\":\"旁路\",\"content\":\"不该写进去\"}"));
        assertFalse(add.ok);
        assertTrue(add.output, add.output.contains("旁路不提供工具 Knowledge"));
        ToolResult list = SideConversationReadTools.execute(Arrays.<Tool>asList(knowledge, read),
                call("k2", "Knowledge", "{\"action\":\"list\"}"));
        assertFalse("查询也一样：Knowledge 不在提供列表里", list.ok);
        assertTrue(list.output, list.output.contains("旁路不提供工具 Knowledge"));
        assertEquals("知识库目录没有被创建，什么都没写", false, Files.exists(knowledgeRoot));

        // 整个循环：请求里没有 Knowledge 的 schema，模型调用它时只拿到拒绝说明
        FakeLlmClient llm = new FakeLlmClient();
        List<ToolCall> first = new ArrayList<ToolCall>();
        first.add(call("k3", "Knowledge", "{\"action\":\"search\",\"query\":\"旁路\"}"));
        first.add(call("r3", "Read", "{\"path\":\"note.txt\"}"));
        llm.addTurnWithTools(first, null);
        llm.addTurn("只读到了 note.txt");
        SideConversationReadTools.run(llm, question(), Arrays.<Tool>asList(knowledge, read));

        List<JsonObject> offered = llm.requests.get(0).tools;
        assertEquals("请求里只有 Read 的 schema", 1, offered.size());
        assertEquals("Read", offered.get(0).getAsJsonObject("function").get("name").getAsString());
        Message refused = llm.requests.get(1).messages.get(3);
        assertEquals("k3", refused.toolCallId);
        assertTrue(refused.content, refused.content.contains("旁路不提供工具 Knowledge"));
        Message fileContent = llm.requests.get(1).messages.get(4);
        assertEquals("r3", fileContent.toolCallId);
        assertTrue(fileContent.content, fileContent.content.contains("SIDE-CONTENT-42"));
        assertEquals("知识库目录仍然不存在", false, Files.exists(knowledgeRoot));
    }

    @Test public void readingOutsideTheWorkspaceIsRefusedByTheToolsOwnGuard() throws Exception {
        Path outside = tmp.newFolder("outside").toPath().resolve("secret-marker.txt");
        Files.write(outside, "OUTSIDE-MARKER".getBytes(StandardCharsets.UTF_8));
        ReadTool read = new ReadTool(workspace);

        JsonObject args = new JsonObject();
        args.addProperty("path", outside.toString());
        ToolResult result = SideConversationReadTools.execute(Arrays.<Tool>asList(read), call("r1", "Read", args.toString()));
        assertFalse("工作区之外的文件读不到", result.ok);
        assertFalse(result.output, result.output.contains("OUTSIDE-MARKER"));
    }

    @Test public void theLoopStopsAtTheRoundLimitWithAReadableNotice() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        for (int i = 0; i < SideConversationReadTools.MAX_ROUNDS + 2; i++) {
            List<ToolCall> again = new ArrayList<ToolCall>();
            again.add(call("call_" + i, "Read", "{\"path\":\"note.txt\"}"));
            llm.addTurnWithTools(again, null);
        }

        String answer = SideConversationReadTools.run(llm, question(), Arrays.<Tool>asList(new ReadTool(workspace)));

        assertEquals(SideConversationReadTools.ROUND_LIMIT_NOTICE, answer);
        assertTrue(answer, answer.contains("4 轮") && answer.contains("已停止"));
        assertEquals("请求次数封顶", SideConversationReadTools.MAX_ROUNDS, llm.requests.size());
        int toolResults = 0;
        for (Message m : llm.requests.get(SideConversationReadTools.MAX_ROUNDS - 1).messages)
            if ("tool".equals(m.role.name().toLowerCase())) toolResults++;
        assertEquals("最后一轮的工具调用不再执行（执行了也没有下一轮能用它）",
                SideConversationReadTools.MAX_ROUNDS - 1, toolResults);
    }

    @Test public void modelFailuresSurfaceAsTheSameException() {
        FakeLlmClient viaCallback = new FakeLlmClient();
        viaCallback.addTurnError("旁路模型出错");
        try {
            SideConversationReadTools.run(viaCallback, question(), new ArrayList<Tool>());
            fail("应当抛出");
        } catch (LlmException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("旁路模型出错"));
        }

        FakeLlmClient thrown = new FakeLlmClient();
        thrown.addTurnThrow(LlmException.of(401, "{\"error\":{\"message\":\"invalid api_key\"}}"));
        try {
            SideConversationReadTools.run(thrown, question(), new ArrayList<Tool>());
            fail("应当抛出");
        } catch (LlmException expected) {
            assertEquals(401, expected.httpCode);
        }

        LlmClient silent = new LlmClient() {
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools, com.minion.core.llm.StreamHandler handler) { }
            @Override public String completeChat(List<Message> messages, String systemPrompt) { return ""; }
        };
        try {
            SideConversationReadTools.run(silent, question(), new ArrayList<Tool>());
            fail("既不回调也不抛错的连接按失败处理");
        } catch (LlmException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("没有返回结果"));
        }
    }
}
