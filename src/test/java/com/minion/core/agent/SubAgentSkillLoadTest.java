package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.skills.Skill;
import com.minion.core.tools.SkillTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * W13 子 Agent 只读加载技能：正文（参数替换后）作为工具结果回到子 Agent 自己的上下文——不注入主会话、
 * 不派生 fork 子代理、不执行内联 shell；没有加载器的入口保持原来的禁用。
 */
public class SubAgentSkillLoadTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeLlmClient llm;
    private AgentLoop loop;
    private final Map<String, Skill> skills = new HashMap<String, Skill>();

    @Before
    public void setup() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, new RecordingUi(), null,
                new com.minion.core.tools.Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        Path dir = tmp.newFolder("skills").toPath();
        Path standards = Files.write(dir.resolve("coding-standards.md"),
                "---\nname: coding-standards\n---\n正文".getBytes(StandardCharsets.UTF_8));
        skills.put("coding-standards", new Skill("coding-standards", "项目编码规范",
                "## 规范\n先写测试再实现。\n参数: $ARGUMENTS\n模块: ${模块}\n技能目录: ${SKILL_DIR}", standards.toString(), Skill.SOURCE_PROJECT));
        skills.put("forked", new Skill("forked", "要另起子代理的技能", "正文", null, Skill.SOURCE_GLOBAL,
                null, null, null, null, null, null, false, true, "fork", null, null));
        skills.put("with-shell", new Skill("with-shell", "带内联命令的技能", "当前分支: !`git branch --show-current`", null, Skill.SOURCE_GLOBAL));
        skills.put("user-only", new Skill("user-only", "只能用户显式调用", "正文", null, Skill.SOURCE_GLOBAL,
                null, null, null, null, null, null, true, true, "inline", null, null));
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 24001; i++) huge.append('规');
        skills.put("huge", new Skill("huge", "正文超限", huge.toString(), null, Skill.SOURCE_GLOBAL));
        loop.setAllSkills(new ArrayList<Skill>(skills.values()));
    }

    private SubAgentLoop child(SubAgentLoop.SkillLoader loader, AgentToolPolicy policy) {
        SubAgentLoop sub = new SubAgentLoop("系统", "实现登录接口", tmp.getRoot().getPath(), llm, loop.registry(),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        sub.skillLoader = loader;
        TaskState state = new TaskState(); state.begin("主任务", true);
        TaskState.Child record = state.startChild("实现登录接口");
        sub.setExecutionScope(new com.minion.core.tools.Workspace(tmp.getRoot().getPath()), state, record.id, policy);
        return sub;
    }

    private SubAgentLoop.SkillLoader loader() {
        return ((SkillTool) loop.registry().get("Skill")).subAgentLoader();
    }

    private static ToolCall call(String id, String name, String args) {
        ToolCall call = new ToolCall(); call.id = id; call.name = name; call.arguments = args; return call;
    }

    /** 子 Agent 先加载技能，再做一次成功的普通动作（读技能不算进展，结束核验要看到一条成功的操作回执），最后交付 */
    private void scriptSkillCall(String args, String done) {
        llm.addTurnWithTools(Collections.singletonList(call("s1", "Skill", args)), null);
        llm.addTurnWithTools(Collections.singletonList(call("e1", "example", "{\"text\":\"checked\"}")), null);
        llm.addTurn(done);
    }

    private static String runAsAgentLoopDoes(SubAgentLoop sub, Path root) {
        return ConfirmGate.nonInteractiveWithin(root, sub::run);
    }

    /** 第 n 次模型请求里最后一条工具结果的正文 */
    private static String toolResult(FakeLlmClient llm, int requestIndex) {
        List<Message> messages = llm.requests.get(requestIndex).messages;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (message.role == Message.Role.TOOL) return String.valueOf(message.content);
        }
        return "(没有工具结果消息)";
    }

    private static JsonObject schemaOf(FakeLlmClient llm, String tool) {
        for (JsonObject schema : llm.requests.get(0).tools)
            if (tool.equals(schema.getAsJsonObject("function").get("name").getAsString())) return schema;
        return null;
    }

    @Test public void bodyComesBackAsTheToolResult_expanded_andNeverTouchesTheMainSession() throws Exception {
        scriptSkillCall("{\"name\":\"coding-standards\",\"args\":\"登录接口\",\"namedArgs\":{\"模块\":\"auth\"}}", "完成");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        assertEquals("完成", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        String result = toolResult(llm, 1);
        assertTrue(result, result.contains("<skill name=\"coding-standards\">"));
        assertTrue("$ARGUMENTS 替换: " + result, result.contains("参数: 登录接口"));
        assertTrue("命名参数替换: " + result, result.contains("模块: auth"));
        assertTrue("${SKILL_DIR} 替换: " + result, result.contains(tmp.getRoot().toPath().resolve("skills").toString()));
        assertTrue("用户参数随正文一起返回: " + result, result.contains("用户参数: 登录接口"));
        for (Message message : loop.messages())
            assertFalse("技能正文不得注入主会话", message.pinned);
        assertEquals("只有子 Agent 自己的三次请求（加载技能、一次动作、交付）", 3, llm.requests.size());
    }

    @Test public void toolTableDescribesTheReadOnlyVersion() throws Exception {
        scriptSkillCall("{\"name\":\"coding-standards\"}", "完成");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        runAsAgentLoopDoes(sub, tmp.getRoot().toPath());
        JsonObject schema = schemaOf(llm, "Skill");
        assertNotNull("注入了加载器的子 Agent 能看到 Skill", schema);
        assertTrue(schema.getAsJsonObject("function").get("description").getAsString().contains("只读"));
        JsonObject parameters = schema.getAsJsonObject("function").getAsJsonObject("parameters");
        JsonObject properties = parameters.getAsJsonObject("properties");
        assertTrue(properties.has("name") && properties.has("args") && properties.has("namedArgs"));
        assertEquals("只有 name 必填，与主会话一致", 1, parameters.getAsJsonArray("required").size());
    }

    @Test public void forkSkillIsRefusedWithoutDispatchingAnotherAgent() throws Exception {
        scriptSkillCall("{\"name\":\"forked\"}", "改用主 Agent 加载");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        assertEquals("改用主 Agent 加载", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        String result = toolResult(llm, 1);
        assertTrue(result, result.contains("context: fork") && result.contains("未加载"));
        assertEquals("没有另起子代理：只有子 Agent 自己的三次请求", 3, llm.requests.size());
    }

    @Test public void inlineShellIsNeverExecuted() throws Exception {
        scriptSkillCall("{\"name\":\"with-shell\"}", "改用主 Agent 加载");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        assertEquals("改用主 Agent 加载", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        String result = toolResult(llm, 1);
        assertTrue(result, result.contains("内联 shell") && result.contains("未加载"));
        assertFalse("没有执行、也没有把带命令的正文交出去", result.contains("git branch"));
    }

    @Test public void userOnlySkillStaysOffLimitsForTheModel() throws Exception {
        scriptSkillCall("{\"name\":\"user-only\"}", "改用主 Agent 加载");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        assertEquals("改用主 Agent 加载", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        assertTrue(toolResult(llm, 1).contains("disable-model-invocation"));
    }

    @Test public void oversizedBodyIsRefundedWithAReadHintInsteadOfFloodingTheChild() throws Exception {
        scriptSkillCall("{\"name\":\"huge\"}", "改用主 Agent 加载");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        assertEquals("改用主 Agent 加载", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        String result = toolResult(llm, 1);
        assertTrue(result, result.contains(String.valueOf(SkillTool.SUB_AGENT_MAX_CHARS)) && result.contains("Read"));
    }

    /** 根控制面过滤会藏掉内部控制工具的调用与结果；子 Agent 只读加载的技能正文就是工具结果本身，必须成对留在请求里 */
    @Test public void skillCallAndResultStayInTheRequest_legacyProjection() throws Exception {
        scriptSkillCall("{\"name\":\"coding-standards\"}", "完成");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        assertEquals("完成", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        assertSkillPairVisible();
    }

    @Test public void skillCallAndResultStayInTheRequest_prefixStableProjection() throws Exception {
        scriptSkillCall("{\"name\":\"coding-standards\"}", "完成");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "", null));
        sub.setPreservePrefixCache(true);   // context.preservePrefixCache=true 时的投影
        assertEquals("完成", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        assertSkillPairVisible();
    }

    private void assertSkillPairVisible() {
        List<Message> messages = llm.requests.get(1).messages;
        String callId = null;
        for (Message message : messages)
            if (message.toolCalls != null) for (ToolCall toolCall : message.toolCalls)
                if ("Skill".equals(toolCall.name)) callId = toolCall.id;
        assertNotNull("Skill 的调用留在请求里", callId);
        boolean paired = false;
        for (Message message : messages)
            if (message.role == Message.Role.TOOL && callId.equals(message.toolCallId)
                    && String.valueOf(message.content).contains("先写测试再实现")) paired = true;
        assertTrue("Skill 的结果（技能正文）留在请求里，且与调用配对", paired);
    }

    @Test public void unknownSkillIsReportedWithoutLoadingAnything() throws Exception {
        scriptSkillCall("{\"name\":\"nope\"}", "改用主 Agent 加载");
        assertEquals("改用主 Agent 加载", runAsAgentLoopDoes(child(loader(), new AgentToolPolicy(false, "", null)), tmp.getRoot().toPath()));
        assertTrue(toolResult(llm, 1).contains("未找到技能: nope"));
    }

    @Test public void withoutLoaderSkillStaysDisabled() throws Exception {
        scriptSkillCall("{\"name\":\"coding-standards\"}", "改用主 Agent 加载");
        SubAgentLoop sub = child(null, new AgentToolPolicy(false, "", null));
        assertEquals("改用主 Agent 加载", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        assertNull("没有加载器的入口不暴露 Skill", schemaOf(llm, "Skill"));
        // 这条拒绝属于内部控制面、不进模型请求：直接问工具执行路径
        Method runOneTool = SubAgentLoop.class.getDeclaredMethod("runOneTool", ToolCall.class);
        runOneTool.setAccessible(true);
        com.minion.core.tools.ToolResult refused = (com.minion.core.tools.ToolResult)
                runOneTool.invoke(sub, call("s9", "Skill", "{\"name\":\"coding-standards\"}"));
        assertFalse(refused.ok);
        assertTrue(refused.output, refused.output.contains("Skill 工具已禁用"));
    }

    @Test public void explicitAllowListStillHidesSkill() throws Exception {
        scriptSkillCall("{\"name\":\"coding-standards\"}", "改用主 Agent 加载");
        SubAgentLoop sub = child(loader(), new AgentToolPolicy(false, "Read,Grep,example", null));
        assertEquals("改用主 Agent 加载", runAsAgentLoopDoes(sub, tmp.getRoot().toPath()));
        assertNull("分工白名单里没列 Skill 就不暴露", schemaOf(llm, "Skill"));
        assertTrue("模型违规调用也按权限拒绝", toolResult(llm, 1).contains("工具权限拒绝"));
    }

    @Test public void policyLetsReadOnlyAndIsolatedChildrenLoadSkills() {
        JsonObject args = new JsonObject(); args.addProperty("name", "coding-standards");
        assertTrue("只读探查的子 Agent 可以读技能", new AgentToolPolicy(true, "", null).permits("Skill", args));
        assertTrue("只读策略的可见列表里有 skill", new AgentToolPolicy(true, "", null).visible("skill"));
        AgentToolPolicy isolated = new AgentToolPolicy(false, "", tmp.getRoot().toString(), true);
        assertTrue("隔离输出目录下的子 Agent 也能读技能", isolated.visible("skill"));
        assertTrue(isolated.permits("skill", args));
        for (String blocked : Arrays.asList("task", "context", "askuserquestion", "enterworktree"))
            assertFalse(blocked + " 仍然禁用", new AgentToolPolicy(false, "", null).visible(blocked));
    }

    @Test public void agentLoopGivesItsChildrenTheLoaderBoundToTheLiveSkillTable() throws Exception {
        Method wiring = AgentLoop.class.getDeclaredMethod("childSkillLoader");
        wiring.setAccessible(true);
        SubAgentLoop.SkillLoader loader = (SubAgentLoop.SkillLoader) wiring.invoke(loop);
        assertNotNull("会话里有 Skill 工具就有加载器", loader);
        Skill late = new Skill("late-skill", "后来才出现的技能", "晚到的正文", null, Skill.SOURCE_GLOBAL);
        List<Skill> all = new ArrayList<Skill>(loop.allSkills());
        all.add(late);
        loop.setAllSkills(all);
        assertTrue("按调用时的技能表解析，不是装配时的快照", loader.load("late-skill", null, null).output.contains("晚到的正文"));
        ToolRegistry bare = new ToolRegistry();
        AgentLoop withoutSkillTool = new AgentLoop(new FakeLlmClient(), bare,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(), null, new com.minion.core.tools.Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        // 构造 AgentLoop 会自动注册 Skill 工具；把它换成同名替身，模拟“装配时被筛掉”的会话
        bare.replaceInstance(bare.get("Skill"), new com.minion.core.tools.example.ExampleTool() {
            @Override public String name() { return "Skill"; }
        });
        assertNull("会话没有真正的技能工具时不给加载器", wiring.invoke(withoutSkillTool));
    }
}
