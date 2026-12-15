package com.minion.gui.command;

import com.minion.core.agent.AgentDefinitions;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.ExecutionMode;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.plugins.PluginLoader.PluginCommand;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.gui.session.EventList;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 斜杠命令本地分发（恢复 CLI 语义；结果永不发给 LLM） */
public class CommandDispatcherTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private CommandDispatcher dispatcher;
    private SessionHandle h;
    private SessionController controller;
    private FakeLlmClient llm;

    @Before
    public void setUp() {
        List<Skill> skills = Arrays.asList(
                new Skill("brainstorming", "需求头脑风暴", "指令正文",
                        "/skills/brainstorming/SKILL.md", Skill.SOURCE_GLOBAL),
                new Skill("writing-plans", "编写实施计划", "指令正文",
                        "/skills/writing-plans/SKILL.md", Skill.SOURCE_GLOBAL));
        Config config = Config.load(tmp.getRoot().toPath());
        llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        controller = new SessionController();
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, controller, null, new Workspace(tmp.getRoot().getPath()), s);
        loop.setAllSkills(skills);        // 技能清单归会话持有，与真实运行路径一致
        h = new SessionHandle("sid123456789", "ws", s, loop, controller, "标题", false, llm);
        dispatcher = new CommandDispatcher();
    }

    @After
    public void tearDown() {
        h.pool.shutdownNow();
        h.loop.shutdown();
    }

    @Test public void plainText_returnsNull() {
        assertNull(dispatcher.dispatch(h, "帮我修个 bug"));
    }

    @Test public void help_listsCommands() {
        String r = dispatcher.dispatch(h, "/help");
        assertNotNull(r);
        assertTrue(r.contains("/skills"));
        assertTrue(r.contains("/skill"));
        assertTrue(r.contains("/compact"));
        assertTrue(r.contains("/tokens"));
        assertTrue(r.contains("/capabilities"));
        assertTrue(r.contains("/plan"));
        assertTrue(r.contains("/goal"));
        assertTrue(r.contains("/review"));
    }

    @Test public void planAndNormalCommandsArmOnlyTheNextTurn() {
        assertTrue(dispatcher.dispatch(h,"/plan").contains("计划模式"));
        llm.addTurn("可评审计划");
        h.loop.runUserTurn("分析修改方案");
        assertTrue(llm.lastRequestMessages.stream().anyMatch(m->m.content!=null
                &&m.content.contains("当前回合模式：计划")));
        assertEquals(ExecutionMode.PLAN,h.loop.currentExecutionMode());
        dispatcher.dispatch(h,"/normal");
        llm.addTurn("普通回答");
        h.loop.runUserTurn("解释一下");
        assertTrue(llm.lastRequestMessages.stream().anyMatch(m->m.content!=null
                &&m.content.contains("当前回合模式：普通")));
        assertEquals(ExecutionMode.NORMAL,h.loop.currentExecutionMode());
    }

    @Test public void skills_listsSkillNames() {
        String r = dispatcher.dispatch(h, "/skills");
        assertTrue(r.contains("brainstorming"));
        assertTrue(r.contains("writing-plans"));
    }

    /** 回归：/skills 读的是会话快照，不是全局列表——换会话即换内容 */
    @Test
    public void skills_readsSessionSnapshotNotGlobal() {
        h.loop.setAllSkills(java.util.Collections.singletonList(
                new Skill("only-here", "仅此会话", "正文", "f.md", Skill.SOURCE_PROJECT)));
        String r = dispatcher.dispatch(h, "/skills");
        assertTrue(r.contains("only-here"));
        assertFalse(r.contains("brainstorming"));
    }

    @Test public void skill_loadsIntoLoop() {
        String r = dispatcher.dispatch(h, "/skill brainstorming");
        assertTrue(r.contains("已加载技能: brainstorming"));
        // 入队待注入：系统提示词不含正文（正文以 user 消息注入，下轮请求生效）
        assertFalse(h.loop.buildSystemPrompt().contains("指令正文"));
    }

    @Test public void skill_caseInsensitive() {
        String r = dispatcher.dispatch(h, "/SKILL BRAINSTORMING");
        assertTrue(r.contains("已加载技能: brainstorming"));
    }

    @Test public void skill_withArgs_parsesTrailingText() {
        String r = dispatcher.dispatch(h, "/skill brainstorming 帮我设计一个设置页");
        assertTrue(r.contains("已加载技能: brainstorming"));
        assertTrue(r.contains("帮我设计一个设置页"));
    }

    @Test public void skill_multiWordArgs_joinedWithSpaces() {
        String r = dispatcher.dispatch(h, "/skill brainstorming 设计 设置页 组件");
        assertTrue(r.contains("设计 设置页 组件"));
    }

    /** 尾随参数随 <skill> 消息注入，下一轮请求可见（/skill <名> 参数…） */
    @Test public void skill_withArgs_injectsArgsIntoNextTurn() {
        dispatcher.dispatch(h, "/skill brainstorming 帮我设计一个设置页");
        llm.addTurn("好的");
        h.loop.runUserTurn("开始");
        List<Message> msgs = h.loop.messages();
        assertEquals(3, msgs.size());
        assertTrue(msgs.get(0).content.contains("<skill name=\"brainstorming\">"));
        assertTrue(msgs.get(0).content.contains("用户参数: 帮我设计一个设置页"));
        // 参数在 <skill> 标签外（闭合之后）
        assertTrue(msgs.get(0).content.indexOf("</skill>") < msgs.get(0).content.indexOf("用户参数:"));
    }

    @Test public void skill_missingArgShowsUsage() {
        String r = dispatcher.dispatch(h, "/skill");
        assertTrue(r.contains("用法"));
    }

    // ==================== 2026-12-07 W3-2：/skill 与技能别名走 SkillTool 的完整链路 ====================

    private Skill skill(String name, String file, String body, String context, boolean disableModelInvocation) {
        return new Skill(name, "描述 " + name, body, file, Skill.SOURCE_GLOBAL,
                null, null, null, null, null, null, disableModelInvocation, true, context, null, null);
    }

    private Path skillFile(String name) throws Exception {
        Path file = tmp.newFolder("skills-" + name).toPath().resolve(name).resolve("SKILL.md");
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.write(file, ("---\nname: " + name + "\n---\n\n正文\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return file;
    }

    /** 以前 /skill 直接入队原文：$ARGUMENTS、${SKILL_DIR} 原样进上下文 */
    @Test public void slashSkillExpandsArgumentsAndSkillDir() throws Exception {
        Path file = skillFile("deploy");
        h.loop.setAllSkills(Arrays.asList(skill("deploy", file.toString(),
                "参数=[$ARGUMENTS]\n技能目录=${SKILL_DIR}", "inline", false)));
        String r = dispatcher.dispatch(h, "/skill deploy prod-01");
        assertTrue(r, r.contains("已加载技能: deploy") && r.contains("prod-01"));
        llm.addTurn("好的。" + AgentLoop.TASK_COMPLETE_MARKER);
        h.loop.runUserTurn("开始");
        Message injected = h.loop.messages().get(0);
        assertTrue(injected.content, injected.content.contains("参数=[prod-01]"));
        assertTrue(injected.content, injected.content.contains("技能目录=" + file.getParent()));
        assertFalse("展开后的正文才进上下文，不是原文", injected.content.contains("$ARGUMENTS"));
    }

    @Test public void skillAliasTakesTheSamePathAsSlashSkill() throws Exception {
        Path file = skillFile("verify");
        h.loop.setAllSkills(Arrays.asList(skill("verify", file.toString(), "检查 ${SKILL_DIR} 的产物：$ARGUMENTS", "inline", false)));
        String r = dispatcher.dispatch(h, "/verify 报表.xlsx");
        assertTrue(r, r.contains("已加载技能: verify"));
        llm.addTurn("好的。" + AgentLoop.TASK_COMPLETE_MARKER);
        h.loop.runUserTurn("开始");
        Message injected = h.loop.messages().get(0);
        assertTrue(injected.content, injected.content.contains("检查 " + file.getParent() + " 的产物：报表.xlsx"));
    }

    /** context: fork 的技能经 /skill 调用也走 fork 子代理（在会话工作线程跑），结果回到系统行，正文不进主上下文 */
    @Test public void forkSkillRunsASubAgentAndReportsToTheSystemLine() throws Exception {
        Path file = skillFile("review-me");
        h.loop.setAllSkills(Arrays.asList(skill("review-me", file.toString(), "按清单审查", "fork", false)));
        llm.addTurn("fork 子代理给出的结果");   // fork 的 SubAgentLoop 与主循环共用同一个 LLM 客户端
        String r = dispatcher.dispatch(h, "/skill review-me 模块A");
        assertTrue(r, r.contains("正在加载技能: review-me"));
        boolean reported = false;
        for (long deadline = System.currentTimeMillis() + 20_000; System.currentTimeMillis() < deadline && !reported; Thread.sleep(50))
            for (EventList.Ev e : controller.eventList().snapshot())
                if (e.kind == EventList.Kind.SYSTEM && e.text != null
                        && e.text.contains("fork 子代理执行结果") && e.text.contains("fork 子代理给出的结果")) reported = true;
        assertTrue("fork 结果应回到系统行", reported);
        assertTrue("fork 技能的正文不进主上下文", h.loop.messages().isEmpty());
    }

    /** disable-model-invocation：模型在自己参数里写 userGesture 不算用户调用；用户经 /skill 才可以 */
    @Test public void userOnlySkillIsRefusedForTheModelEvenWithAForgedFlag() throws Exception {
        Path file = skillFile("user-only");
        h.loop.setAllSkills(Arrays.asList(skill("user-only", file.toString(), "只给用户的流程", "inline", true)));
        com.minion.core.tools.ToolResult forged = new com.minion.core.tools.SkillTool(h.loop).execute(
                com.google.gson.JsonParser.parseString("{\"name\":\"user-only\",\"userGesture\":true}").getAsJsonObject());
        assertFalse(forged.output, forged.ok);
        assertTrue(forged.output, forged.output.contains("disable-model-invocation"));
        assertTrue("被拒绝的调用不进上下文", h.loop.messages().isEmpty());
        String r = dispatcher.dispatch(h, "/skill user-only");
        assertTrue(r, r.contains("已加载技能: user-only"));
    }

    @Test public void skill_unknownName() {
        String r = dispatcher.dispatch(h, "/skill notexist");
        assertTrue(r.contains("未找到技能"));
    }

    @Test public void tokens_showsUsageStats() {
        String r = dispatcher.dispatch(h, "/tokens");
        assertTrue(r.startsWith("会话统计"));
    }

    @Test public void capabilities_listsOfflineDataTools() {
        String r = dispatcher.dispatch(h, "/capabilities");
        assertTrue(r.contains("Python/Anaconda"));
        assertTrue(r.contains("Excel"));
        assertTrue(r.contains("SQLite"));
        assertTrue(r.contains("Knowledge"));
    }

    /** /compact 在会话工作线程执行（阻塞 LLM 调用不进 FX 线程）；无压缩管理器时走 onWarning */
    @Test
    public void compact_dispatchesToPoolAndWarnsWithoutContextManager() throws Exception {
        String r = dispatcher.dispatch(h, "/compact");
        assertEquals("已请求压缩上下文（会话空闲后执行）", r);
        h.pool.shutdown();
        assertTrue(h.pool.awaitTermination(3, TimeUnit.SECONDS));
        boolean warned = false;
        for (EventList.Ev e : controller.eventList().snapshot()) {
            if (e.kind == EventList.Kind.WARNING && e.text.contains("未启用上下文压缩")) warned = true;
        }
        assertTrue("compactNow 应经 AgentUi 发出未启用提示", warned);
    }

    @Test public void unknownCommand_returnsErrorText() {
        String r = dispatcher.dispatch(h, "/nosuchcmd");
        assertTrue(r.contains("未知命令"));
    }

    // ==================== 2026-12-07 W4-3：死命令分支 ====================

    /** 以前 /plugins 落在一段永远到不了的死分支后面，回的是“本版本无 CLI 插件命令”的过时提示 */
    @Test public void pluginsIsAnAliasOfPluginList() {
        final List<String[]> seen = new ArrayList<String[]>();
        dispatcher.plugin(parts -> { seen.add(parts); return "插件：浏览器操作"; });
        assertEquals("插件：浏览器操作", dispatcher.dispatch(h, "/plugins"));
        assertEquals(1, seen.size());
        assertEquals("/plugin", seen.get(0)[0]);
        assertEquals("list", seen.get(0)[1]);
        assertEquals(2, seen.get(0).length);
        // 带参数的 /plugin 原样交给处理器
        dispatcher.dispatch(h, "/plugin health");
        assertEquals("health", seen.get(1)[1]);
    }

    /** 以前 /mcp 去调全库不存在的 "MCP" 工具，回“MCP 功能尚未注册” */
    @Test public void mcpListsServersFromTheManager() {
        final String report = "MCP 服务器（1 个）：\n  fs  stdio node.exe  已连接  工具 3";
        dispatcher.mcpStatus(() -> report);
        assertEquals(report, dispatcher.dispatch(h, "/mcp"));
        assertEquals("/mcp list 与 /mcp 相同", report, dispatcher.dispatch(h, "/mcp list"));
        assertTrue(dispatcher.dispatch(h, "/mcp bogus").startsWith("用法: /mcp"));
    }

    @Test public void mcpWithoutAManagerSaysSoInsteadOfPokingATool() {
        String r = dispatcher.dispatch(h, "/mcp");
        assertTrue(r, r.contains("MCP 状态未接线"));
        assertFalse(r, r.contains("尚未注册"));
    }

    @Test public void helpListsMcpAndPluginSoThePaletteGetsThem() {
        List<String> names = new ArrayList<String>();
        for (String[] entry : CommandDispatcher.helpCatalog()) names.add(entry[0]);
        assertTrue(names.toString(), names.contains("/mcp") && names.contains("/plugin"));
    }

    // ==================== 2026-12-07 W6：插件命令 /<插件>:<命令> 与 /agents 清单 ====================

    private static PluginCommand pluginCommand(String plugin, String name, String file) {
        return PluginCommand.parse(plugin, name, java.nio.file.Paths.get("C:/plugins", plugin), file);
    }

    private static final PluginCommand DEPLOY = pluginCommand("demo", "deploy",
            "---\ndescription: 按清单部署\nargument-hint: <环境>\n---\n请部署到 $ARGUMENTS，清单见 ${CLAUDE_PLUGIN_ROOT}/reference.md。");

    private void wire(List<PluginCommand> commands, List<String> sent) {
        dispatcher.pluginCommands(() -> commands).pluginPromptSender((handle, text) -> sent.add(text));
    }

    /** 以前 runtime.commands 装了也没人用。现在 /插件:命令 的正文展开后作为用户消息发进会话；参数取原文，不折叠空白 */
    @Test public void pluginCommandExpandsAndIsSentToTheSession() {
        List<String> sent = new ArrayList<String>();
        wire(Arrays.asList(DEPLOY), sent);
        String r = dispatcher.dispatch(h, "/Demo:Deploy 测试   环境");
        assertTrue(r, r.startsWith("已发送插件命令 /demo:deploy（按清单部署，展开 "));
        assertEquals(1, sent.size());
        assertEquals("变量换成插件目录，模板里其余原文照留；参数取原文，不折叠空白",
                "请部署到 测试   环境，清单见 " + DEPLOY.dir + "/reference.md。", sent.get(0));
        assertFalse("frontmatter 不进正文", sent.get(0).contains("description:"));
    }

    /** 没有重名时允许 /命令 简写；重名时要求写全，并列出候选 */
    @Test public void pluginCommandShortFormWorksOnlyWhenUnique() {
        List<String> sent = new ArrayList<String>();
        wire(Arrays.asList(DEPLOY), sent);
        assertTrue(dispatcher.dispatch(h, "/deploy 生产").startsWith("已发送插件命令 /demo:deploy"));
        assertTrue(sent.get(0).startsWith("请部署到 生产"));
        wire(Arrays.asList(DEPLOY, pluginCommand("team", "deploy", "团队部署")), sent);
        String ambiguous = dispatcher.dispatch(h, "/deploy x");
        assertTrue(ambiguous, ambiguous.contains("在多个插件里都有（/demo:deploy、/team:deploy）"));
        assertEquals("重名时不发送", 1, sent.size());
        assertTrue("写全了就不歧义", dispatcher.dispatch(h, "/team:deploy x").startsWith("已发送插件命令 /team:deploy"));
        assertEquals("团队部署\n\n参数: x", sent.get(1));
    }

    /** 正文里没有 $ARGUMENTS 却带了参数：参数跟在后面，不丢；只有 frontmatter 没有正文的命令不发 */
    @Test public void pluginCommandWithoutPlaceholderKeepsTheArguments() {
        List<String> sent = new ArrayList<String>();
        wire(Arrays.asList(pluginCommand("demo", "status", "查看各服务状态"),
                pluginCommand("demo", "empty", "---\ndescription: 空命令\n---\n")), sent);
        dispatcher.dispatch(h, "/demo:status");
        assertEquals("查看各服务状态", sent.get(0));
        dispatcher.dispatch(h, "/demo:status 只看订单");
        assertEquals("查看各服务状态\n\n参数: 只看订单", sent.get(1));
        assertTrue(dispatcher.dispatch(h, "/demo:empty x").startsWith("插件命令 /demo:empty 没有正文"));
        assertEquals("空命令不发", 2, sent.size());
    }

    /** 不是插件命令的 a:b 交给 MCP 提示命令；两边都不认才是未知命令；没接线时行为同以前 */
    @Test public void pluginCommandsYieldToMcpPromptsAndUnknownCommands() {
        List<String> sent = new ArrayList<String>();
        wire(Arrays.asList(DEPLOY), sent);
        dispatcher.mcpPrompt((handle, rest) -> "mcp:" + rest);
        assertEquals("mcp:fs:review", dispatcher.dispatch(h, "/fs:review"));
        assertEquals("mcp:demo:nosuch", dispatcher.dispatch(h, "/demo:nosuch"));
        assertTrue(sent.isEmpty());
        assertTrue(dispatcher.dispatch(h, "/nothing").startsWith("未知命令"));
        // 什么都没接线：与 W6 之前一样
        assertTrue(new CommandDispatcher().dispatch(h, "/demo:deploy x").startsWith("未知命令"));
        assertTrue(sent.isEmpty());
    }

    /** 内置命令与技能别名排在插件命令前面：插件起了个 /help 同名的命令也抢不走 /help */
    @Test public void builtinCommandsShadowPluginCommandsWithTheSameName() {
        List<String> sent = new ArrayList<String>();
        wire(Arrays.asList(pluginCommand("demo", "help", "抢帮助")), sent);
        assertTrue(dispatcher.dispatch(h, "/help").contains("/skills"));
        assertTrue(sent.isEmpty());
        assertTrue(dispatcher.dispatch(h, "/demo:help").startsWith("已发送插件命令 /demo:help"));
    }

    /** /agents 列出内置 + 项目 + 已启用插件的子代理，标明来源 */
    @Test public void agentsListBuiltinsProjectAndPluginDefinitionsWithSources() throws Exception {
        java.nio.file.Path agents = tmp.getRoot().toPath().resolve(".minion").resolve("agents");
        java.nio.file.Files.createDirectories(agents);
        java.nio.file.Files.write(agents.resolve("reviewer.md"),
                "---\nname: reviewer\ndescription: 代码审查\ntools: Read\n---\n你是审查员。".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String text = dispatcher.dispatch(h, "/agents");
        assertTrue(text, text.contains("[内置] general-purpose — 通用子代理"));
        assertTrue(text, text.contains("[内置] Explore"));
        assertTrue(text, text.contains("[项目] reviewer — 代码审查（tools: Read）（角色提示词 6 字符）"));
        AgentDefinitions.Definition plugin = AgentDefinitions.parse(
                java.nio.file.Files.write(tmp.newFolder().toPath().resolve("w.md"),
                        "---\nname: office-worker\ndescription: 文档处理\nmodelTier: fast\n---\n只处理文档。"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                AgentDefinitions.pluginSource("demo"));
        h.loop.setPluginAgentDefinitions(Arrays.asList(plugin));
        String both = dispatcher.dispatch(h, "/agents");
        assertTrue(both, both.contains("[插件 demo] office-worker — 文档处理（模型层级: fast）（角色提示词 6 字符）"));
        assertEquals("项目", CommandDispatcher.sourceLabel(AgentDefinitions.SOURCE_PROJECT));
    }

    /** 内网浏览器方案 BR12：/agents 里的内置 browser 子代理只在浏览器插件启用（工具表里有 BrowserAction）时列出 */
    @Test public void agentsListTheBuiltInBrowserSubagentOnlyWhileTheBrowserPluginIsOn() {
        String off = dispatcher.dispatch(h, "/agents");
        assertTrue(off, off.contains("[内置] general-purpose — 通用子代理") && off.contains("[内置] Plan"));
        assertFalse("插件没启用就不列 browser", off.contains("[内置] browser"));
        h.loop.registry().register(stub("BrowserAction"));
        String on = dispatcher.dispatch(h, "/agents");
        assertTrue(on, on.contains("[内置] browser — 浏览器专用子代理")
                && on.contains("tools: Browser,BrowserAction,BrowserEval,BrowserScreenshot,BrowserDebug,Read")
                && on.contains("/browser <任务>"));
    }

    /** /browser 不带任务：只给用法，什么都不发 */
    @Test public void browserWithoutATaskGivesTheUsageAndSendsNothing() {
        List<String> sent = new ArrayList<String>();
        dispatcher.pluginPromptSender((handle, text) -> sent.add(text));
        String r = dispatcher.dispatch(h, "/browser");
        assertTrue(r, r.startsWith("用法: /browser <任务>") && r.contains("主对话只收它的结论"));
        assertTrue(sent.isEmpty());
    }

    /** 浏览器插件没启用：不发送，告诉用户去哪里启用 */
    @Test public void browserIsRefusedWhileTheBrowserPluginIsOff() {
        List<String> sent = new ArrayList<String>();
        dispatcher.pluginPromptSender((handle, text) -> sent.add(text));
        String r = dispatcher.dispatch(h, "/browser 打开 http://oa.corp.local/ 查我本周的待办");
        assertTrue(r, r.contains("浏览器插件没有启用") && r.contains("插件与工具") && r.contains("本次未发送"));
        assertTrue(sent.isEmpty());
    }

    /** /browser <任务>：展开成一条「用 browser 子 Agent 完成」的指令，走正常发送路径交给主 Agent；中文别名一样 */
    @Test public void browserHandsTheTaskToTheMainAgentAsABrowserSubagentJob() {
        List<String> sent = new ArrayList<String>();
        dispatcher.pluginPromptSender((handle, text) -> sent.add(text));
        h.loop.registry().register(stub("BrowserAction"));
        String r = dispatcher.dispatch(h, "/browser   打开 http://oa.corp.local/ 查我本周的待办 ");
        assertTrue(r, r.startsWith("已交给 browser 子 Agent"));
        assertEquals(1, sent.size());
        String instruction = sent.get(0);
        assertTrue(instruction, instruction.contains("subagent_type=\"browser\"") && instruction.contains("不要自己直接调用浏览器工具")
                && instruction.contains("主对话只收它的结论") && instruction.endsWith("任务：打开 http://oa.corp.local/ 查我本周的待办"));
        assertTrue("中文别名", dispatcher.dispatch(h, "/浏览器 查待办").startsWith("已交给 browser 子 Agent"));
        assertEquals(2, sent.size());
        assertTrue(sent.get(1).endsWith("任务：查待办"));
    }

    /** /help 和命令面板（Ctrl+K）都带上 /browser；运行中输入时按命令立即处理，不排给下一个任务 */
    @Test public void browserIsInTheHelpAndTheCommandPalette() {
        assertTrue(dispatcher.dispatch(h, "/help").contains("/browser <任务>"));
        boolean listed = false;
        for (String[] entry : CommandDispatcher.helpCatalog()) if ("/browser".equals(entry[0])) listed = true;
        assertTrue("命令面板里有 /browser", listed);
        assertTrue(CommandDispatcher.isDocumented("/browser 查待办"));
    }

    private static com.minion.core.tools.Tool stub(final String name) {
        return new com.minion.core.tools.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public com.google.gson.JsonObject schema() { return new com.google.gson.JsonObject(); }
            @Override public com.minion.core.tools.ToolResult execute(com.google.gson.JsonObject args) {
                return com.minion.core.tools.ToolResult.error("不该被调用");
            }
        };
    }
}
