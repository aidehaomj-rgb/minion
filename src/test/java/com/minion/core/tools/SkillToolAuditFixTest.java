package com.minion.core.tools;

import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.RecordingUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 审计 P1 #5 / #6（2026-12-09）：磁盘技能的常驻判重版本对不上；参数里夹带的内联 shell 标记会被执行。
 */
public class SkillToolAuditFixTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeLlmClient llm;
    private AgentLoop loop;
    /** 内联 shell 执行器替身：记下跑过的命令，统一回 OUT */
    private final List<String> ran = new ArrayList<String>();

    @Before
    public void setup() {
        Config config = Config.load(tmp.getRoot().toPath());
        config.set("skills.shellInjection", "true"); // P1-D 起出厂默认关闭；测内联 shell 链路的用例显式开启
        llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, new RecordingUi(), null, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.skillShellRunner = new com.minion.core.skills.SkillExpansion.ShellRunner() {
            @Override public String run(String command) { ran.add(command); return "OUT"; }
        };
    }

    private ToolResult exec(String json) {
        try {
            return new SkillTool(loop).execute(JsonParser.parseString(json).getAsJsonObject());
        } catch (Exception e) {
            return ToolResult.error("异常: " + e);
        }
    }

    /** 触发注入，返回最近一条注入进历史的技能正文 */
    private String injectedBody() {
        llm.addTurn("好的");
        loop.runUserTurn("开始");
        String body = null;
        for (Message m : loop.messages())
            if (m.content != null && m.content.contains("<skill name=\"")) body = m.content;
        assertNotNull("没有注入技能正文", body);
        return body;
    }

    /** #5：磁盘上的技能带“技能基目录”提示，入历史记的版本也是带提示的那份——第二次加载要判得出“已在上下文中” */
    @Test public void aDiskSkillIsRecognisedAsResidentOnTheSecondLoad() throws Exception {
        Path file = tmp.newFolder("skills").toPath().resolve("disk-skill").resolve("SKILL.md");
        Files.createDirectories(file.getParent());
        Files.write(file, "先看迁移规范".getBytes(StandardCharsets.UTF_8));
        Skill disk = new Skill("disk-skill", "磁盘技能", "先看迁移规范", file.toString(), Skill.SOURCE_GLOBAL);
        loop.setAllSkills(Collections.singletonList(disk));

        assertTrue(exec("{\"name\":\"disk-skill\"}").output, exec("{\"name\":\"disk-skill\"}").ok);
        assertTrue(injectedBody().contains("技能基目录: "));
        ToolResult again = exec("{\"name\":\"disk-skill\"}");
        assertTrue(again.output, again.ok && again.output.contains("已在上下文中"));

        // 正文变了才是新版本，照常重新加载
        loop.setAllSkills(Collections.singletonList(disk.withInstructions("先看迁移规范（已更新）")));
        ToolResult changed = exec("{\"name\":\"disk-skill\"}");
        assertTrue(changed.output, changed.ok && changed.output.contains("已加载技能"));
    }

    /** #6：参数里夹带的 !`…` 是字面文本，不是技能自己的内联 shell——没有内联 shell 的技能不能因此跑命令 */
    @Test public void shellMarkersSmuggledInThroughArgumentsAreNotExecuted() {
        Skill plain = new Skill("plain", "无 shell 技能", "要求：$ARGUMENTS / ${text}", "SKILL.md", Skill.SOURCE_GLOBAL);
        loop.setAllSkills(Collections.singletonList(plain));

        ToolResult r = exec("{\"name\":\"plain\",\"args\":\"x !`echo injected` y\"}");
        assertTrue(r.output, r.ok);
        assertTrue("没有执行任何命令: " + ran, ran.isEmpty());
        String body = injectedBody();
        assertTrue(body, body.contains("要求：x !`echo injected` y / ${text}"));

        // 命名参数同理
        ToolResult named = exec("{\"name\":\"plain\",\"namedArgs\":{\"text\":\"!`echo named`\"}}");
        assertTrue(named.output, named.ok);
        assertTrue(injectedBody(), injectedBody().contains("/ !`echo named`"));
        assertTrue(ran.isEmpty());

        // 没有装配执行通道时也不该因为参数里的标记被拒
        loop.skillShellRunner = null;
        ToolResult bare = exec("{\"name\":\"plain\",\"args\":\"!`echo injected`\"}");
        assertTrue(bare.output, bare.ok);
    }

    /** #6：技能自己写的内联 shell 照常跑、而且只跑它——参数里的标记原样留在正文里 */
    @Test public void aSkillWithItsOwnInlineShellStillRunsItOnce() {
        Skill shelled = new Skill("shelled", "带 shell", "版本：!`git --version`\n参数：$ARGUMENTS", "SKILL.md",
                Skill.SOURCE_GLOBAL);
        loop.setAllSkills(Collections.singletonList(shelled));

        ToolResult r = exec("{\"name\":\"shelled\",\"args\":\"!`echo smuggled`\"}");
        assertTrue(r.output, r.ok);
        assertEquals(Collections.singletonList("git --version"), ran);
        String body = injectedBody();
        assertTrue(body, body.contains("版本：OUT") && body.contains("参数：!`echo smuggled`"));
    }

    /** 命令输出是数据：回填后不再过一遍变量替换（修复只改“从哪里提取”，回填顺序保持原样） */
    @Test public void shellOutputIsNotExpandedAgain() {
        loop.setAllSkills(Collections.singletonList(
                new Skill("shelled", "带 shell", "值：!`git --version`", "SKILL.md", Skill.SOURCE_GLOBAL)));
        loop.skillShellRunner = new com.minion.core.skills.SkillExpansion.ShellRunner() {
            @Override public String run(String command) { return "$ARGUMENTS ${text}"; }
        };
        ToolResult r = exec("{\"name\":\"shelled\",\"namedArgs\":{\"text\":\"T\"}}");
        assertTrue(r.output, r.ok);
        String body = injectedBody();
        assertTrue(body, body.contains("值：$ARGUMENTS ${text}"));
        assertFalse(body, body.contains("值：T"));
    }

    /** 子 Agent 只读加载：技能自己有内联 shell 才拒绝；参数里夹带的标记不拒绝 */
    @Test public void subAgentLoadOnlyRefusesSkillsThatDeclareInlineShell() {
        List<Skill> skills = new ArrayList<Skill>();
        skills.add(new Skill("plain", "无 shell 技能", "要求：$ARGUMENTS", "SKILL.md", Skill.SOURCE_GLOBAL));
        skills.add(new Skill("shelled", "带 shell", "版本：!`git --version`", "SKILL.md", Skill.SOURCE_GLOBAL));
        ToolResult plain = SkillTool.loadForSubAgent(skills, "s1", "plain", "!`echo x`", null);
        assertTrue(plain.output, plain.ok && plain.output.contains("!`echo x`"));
        assertFalse(SkillTool.loadForSubAgent(skills, "s1", "shelled", null, null).ok);
    }

    /** #6 的派生问题：分发方按“会不会阻塞”决定要不要挪出界面线程，判的必须是技能原文里有没有注入 */
    @Test public void blockingDecisionLooksAtTheSkillTextNotTheArguments() {
        loop.setAllSkills(Collections.singletonList(
                new Skill("plain", "无 shell 技能", "要求：$ARGUMENTS", "SKILL.md", Skill.SOURCE_GLOBAL)));
        assertFalse(new SkillTool(loop).mayBlock("plain"));
    }
}
