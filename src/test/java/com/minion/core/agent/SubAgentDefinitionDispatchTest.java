package com.minion.core.agent;

import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W6：task subagent_type 派发到自定义子代理定义时，定义的正文是该子代理的角色提示词、
 * modelTier 按定义走（任意外部模型名被拒）、记录记住自己是谁；技能的 agent 也按名复用定义。
 * 以前这一段没有任何用例：定义的正文被丢掉，modelTier 也读不到。
 */
public class SubAgentDefinitionDispatchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String ROLE = "[子代理角色定义 reviewer]";

    private void agent(String name, String frontmatter, String body) throws Exception {
        Path file = tmp.getRoot().toPath().resolve(".minion").resolve("agents").resolve(name + ".md");
        Files.createDirectories(file.getParent());
        Files.write(file, ("---\n" + frontmatter + "\n---\n\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private AgentLoop loop(FakeLlmClient llm) {
        Workspace ws = new Workspace(tmp.getRoot().toString());
        return new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, ws, Session.create(ws.workDir(), "parent"));
    }

    /** 子代理用单独的客户端；记下给它选的模型 */
    private static FakeLlmClient childClient(AgentLoop loop, final List<String> models) {
        final FakeLlmClient child = new FakeLlmClient();
        loop.setAgentRuntimeFactory((name, id) -> {
            models.add(name);
            return new AgentRuntime(child, name == null ? "parent" : name, 60000, .8, new ToolRegistry(), loop.workspace(), true);
        });
        return child;
    }

    private static String childSystem(FakeLlmClient child) {
        List<Message> first = child.requests.get(0).messages;
        return first.isEmpty() || first.get(0).content == null ? "" : first.get(0).content;
    }

    /** 定义正文放在子代理系统提示词最前面，通用规则跟在后面；记录记住 subagent_type；tools 白名单照旧合并 */
    @Test public void subagentTypeGetsTheRolePromptAndIsRemembered() throws Exception {
        agent("reviewer", "name: reviewer\ndescription: 代码审查\ntools: Read", "你是代码审查员：只读，给出带文件行号的意见。");
        FakeLlmClient parent = new FakeLlmClient();
        AgentLoop loop = loop(parent);
        try {
            List<String> models = new ArrayList<String>();
            FakeLlmClient child = childClient(loop, models);
            child.addTurn("审查完成");
            loop.session().taskState.begin("审一下", false);
            String result = loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"审查 Main.java\",\"subagent_type\":\"Reviewer\"}").getAsJsonObject());
            assertTrue(result, result.contains("审查完成"));
            String system = childSystem(child);
            assertTrue(system, system.startsWith(ROLE + "\n你是代码审查员：只读，给出带文件行号的意见。"));
            assertTrue("通用规则仍在", system.contains("你是一个子 agent"));
            TaskState.Child record = loop.session().taskState.childSnapshot().get(0);
            assertEquals("reviewer", record.subagentType);
            assertEquals("Read", record.allowedTools);
            assertNull("没写 modelTier = 跟随主模型", models.get(0));

            // 调用方显式给了 allowedTools 时以调用方为准
            FakeLlmClient second = childClient(loop, models);
            second.addTurn("审查完成");
            loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"再审\",\"subagent_type\":\"reviewer\",\"allowedTools\":\"Grep\"}").getAsJsonObject());
            assertEquals("Grep", loop.session().taskState.childSnapshot().get(1).allowedTools);

            // 没有对应定义的类型照旧报未知
            assertTrue(loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"x\",\"subagent_type\":\"ghost\"}").getAsJsonObject()).contains("未知 subagent_type"));
        } finally { loop.shutdown(); }
    }

    /** 定义写了 modelTier 而调用方没给：按定义的层级解析；调用方显式给了以调用方为准 */
    @Test public void definitionModelTierAppliesUnlessTheCallerSpecifiesOne() throws Exception {
        agent("quick", "name: quick\nmodelTier: fast", "快。");
        FakeLlmClient parent = new FakeLlmClient();
        AgentLoop loop = loop(parent);
        try {
            loop.setChildModelTierResolver(tier -> "fast".equals(tier) ? "快速模型" : null);
            List<String> models = new ArrayList<String>();
            FakeLlmClient child = childClient(loop, models);
            child.addTurn("好");
            loop.session().taskState.begin("快一点", false);
            assertTrue(loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"x\",\"subagent_type\":\"quick\"}").getAsJsonObject()).contains("好"));
            assertEquals("快速模型", models.get(0));
            assertEquals("fast", loop.session().taskState.childSnapshot().get(0).modelTier);

            FakeLlmClient inherit = childClient(loop, models);
            inherit.addTurn("好");
            loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"x\",\"subagent_type\":\"quick\",\"modelTier\":\"inherit\"}").getAsJsonObject());
            assertNull("调用方显式 inherit：不用定义的层级", models.get(1));
        } finally { loop.shutdown(); }
    }

    /** 任意外部模型名：定义里写 gpt-4o 不会被当成模型，也不会悄悄换成主模型，派发时明确拒绝 */
    @Test public void arbitraryModelNameInTheDefinitionIsRejected() throws Exception {
        agent("foreign", "name: foreign\nmodelTier: gpt-4o", "x");
        AgentLoop loop = loop(new FakeLlmClient());
        try {
            List<String> models = new ArrayList<String>();
            FakeLlmClient child = childClient(loop, models);
            child.addTurn("不该跑到这里");
            loop.session().taskState.begin("x", false);
            String result = loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"x\",\"subagent_type\":\"foreign\"}").getAsJsonObject());
            assertTrue(result, result.contains("modelTier 只支持 inherit/fast/strong/vision，收到「gpt-4o」"));
            assertTrue("拒绝在启动子代理之前", models.isEmpty());
            assertTrue(child.requests.isEmpty());
        } finally { loop.shutdown(); }
    }

    /** 技能 frontmatter 的 agent 按名查到定义时，fork 子代理沿用它的角色提示词；找不到就是主提示词 */
    @Test public void forkPromptReusesTheNamedDefinition() throws Exception {
        agent("reviewer", "name: reviewer", "你是代码审查员。");
        AgentLoop loop = loop(new FakeLlmClient());
        try {
            assertTrue(loop.forkSystemPrompt("reviewer").startsWith(ROLE));
            assertTrue(loop.hasAgentDefinition("REVIEWER"));
            String plain = loop.forkSystemPrompt("nobody");
            assertFalse(plain.contains("子代理角色定义"));
            assertEquals(plain, loop.forkSystemPrompt(""));
            assertEquals(plain, loop.forkSystemPrompt(null));
        } finally { loop.shutdown(); }
    }

    /** /agents 的数据源：项目定义在前、插件的在后，各带来源 */
    @Test public void agentDefinitionsListProjectThenPluginWithSources() throws Exception {
        agent("reviewer", "name: reviewer", "x");
        AgentLoop loop = loop(new FakeLlmClient());
        try {
            AgentDefinitions.Definition plugin = AgentDefinitions.parse(
                    write("office-worker", "name: office-worker"), AgentDefinitions.pluginSource("demo"));
            loop.setPluginAgentDefinitions(Arrays.asList(plugin));
            List<AgentDefinitions.Definition> all = loop.agentDefinitions();
            assertEquals(2, all.size());
            assertEquals("reviewer", all.get(0).name);
            assertEquals(AgentDefinitions.SOURCE_PROJECT, all.get(0).source);
            assertEquals("office-worker", all.get(1).name);
            assertEquals("plugin:demo", all.get(1).source);
            // 项目里的同名定义优先于插件里的
            agent("office-worker", "name: office-worker", "项目里的");
            assertTrue(loop.forkSystemPrompt("office-worker").contains("项目里的"));
        } finally { loop.shutdown(); }
    }

    private Path write(String name, String frontmatter) throws Exception {
        Path file = tmp.newFolder().toPath().resolve(name + ".md");
        Files.write(file, ("---\n" + frontmatter + "\n---\n\n只处理文档。\n").getBytes(StandardCharsets.UTF_8));
        return file;
    }
}
