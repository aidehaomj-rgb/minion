package com.minion.gui.session;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillManager;
import com.minion.core.skills.SkillSet;
import com.minion.core.tools.ReadTool;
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
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 审计 P1 #4（2026-12-09）：带 paths 的条件技能只在触碰匹配文件时激活。
 * 向上发现嵌套技能会一路扫到工作区根的 .minion/skills，读任意文件不能把那里的条件技能“发现”出来。
 */
public class ConditionalSkillGatingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private void conditionalSkillOnDisk(Path work) throws Exception {
        Path file = work.resolve(".minion").resolve("skills").resolve("db-rules").resolve("SKILL.md");
        Files.createDirectories(file.getParent());
        Files.write(file, ("---\nname: db-rules\ndescription: 数据库规范\npaths: db/**\n---\n\n改数据库之前先看迁移规范\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private List<Skill> conditionalSkills(Path work) {
        List<Skill> conditional = new ArrayList<Skill>();
        for (Skill s : SkillManager.scanTree(work.resolve(".minion").resolve("skills"),
                SkillSet.MAX_SCAN_DEPTH, 32).skills)
            if (s.isConditional()) conditional.add(s);
        return conditional;
    }

    private AgentLoop loopFor(Path work) throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        Workspace ws = new Workspace(work.toString());
        ToolRegistry tools = new ToolRegistry();
        AgentLoop loop = new AgentLoop(llm, tools, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, ws, Session.create(work.toString(), "model"));
        tools.register(new ReadTool(ws));
        // 与 SessionManager.applySkillEnhancements 同样的装配：带 paths 的技能进条件表
        loop.skillPathActivation = SessionManager.skillActivation(conditionalSkills(work), work.toString());
        return loop;
    }

    private static void read(AgentLoop loop, String path) throws Exception {
        FakeLlmClient llm = (FakeLlmClient) loop.llmClient();
        ToolCall read = new ToolCall();
        read.id = "read-" + System.nanoTime();
        read.name = "Read";
        read.arguments = "{\"path\":\"" + path + "\"}";
        llm.addTurnWithTools(Collections.singletonList(read), null);
        llm.addTurn("读完了。" + AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("看一下 " + path);
        assertTrue(loop.lastTurnSucceeded());
    }

    private static boolean advertised(AgentLoop loop, String name) {
        for (Message m : loop.messages())
            if (m.content != null && m.content.contains("[技能激活]") && m.content.contains(name)) return true;
        return false;
    }

    private static boolean available(AgentLoop loop, String name) {
        for (Skill s : loop.allSkills()) if (s.name.equals(name)) return true;
        return false;
    }

    @Test public void readingAnUnrelatedFileDoesNotDiscoverAConditionalSkill() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        conditionalSkillOnDisk(work);
        assertEquals("磁盘上的条件技能进了条件表", 1, conditionalSkills(work).size());
        Files.write(work.resolve("notes.txt"), "x".getBytes(StandardCharsets.UTF_8));
        Path migration = work.resolve("db").resolve("migrations").resolve("1.sql");
        Files.createDirectories(migration.getParent());
        Files.write(migration, "select 1".getBytes(StandardCharsets.UTF_8));
        AgentLoop loop = loopFor(work);
        try {
            read(loop, "notes.txt");
            assertFalse("读不相关的文件，条件技能不该进可用清单", available(loop, "db-rules"));
            assertFalse("也不该提示模型去加载", advertised(loop, "db-rules"));

            read(loop, "db/migrations/1.sql");
            assertTrue("触碰 db/ 下的文件才激活", available(loop, "db-rules"));
            assertTrue(advertised(loop, "db-rules"));
        } finally { loop.shutdown(); }
    }
}
