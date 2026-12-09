package com.minion.gui.session;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillPathActivation;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W3-1：SessionManager 的技能装配——没有顶层条件技能的工作区也要有路径激活器（以前是 null，
 * 嵌套 .minion/skills 永远发现不了）；Read 子目录文件后，那里的技能被发现、激活并提示模型。
 */
public class NestedSkillActivationWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path nestedSkill(Path work, String relativeSkillsDir, String name) throws Exception {
        Path file = work.resolve(relativeSkillsDir).resolve(name).resolve("SKILL.md");
        Files.createDirectories(file.getParent());
        Files.write(file, ("---\nname: " + name + "\ndescription: 子目录规范\n---\n\n先跑该模块的测试\n")
                .getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test public void activationIsAlwaysBuiltAndBoundedByTheWorkspace() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        SkillPathActivation none = SessionManager.skillActivation(Collections.<Skill>emptyList(), work.toString());
        assertNotNull("没有条件技能也要有激活器", none);
        assertEquals(work.toAbsolutePath().normalize(), none.workDir());
        assertTrue(none.dynamicSkills().isEmpty());

        Files.write(work.resolve(".gitignore"), "vendor/\n".getBytes(StandardCharsets.UTF_8));
        nestedSkill(work, "vendor/lib/.minion/skills", "vendored-rules");
        nestedSkill(work, "app/.minion/skills", "app-rules");
        assertTrue(SessionManager.skillActivation(Collections.<Skill>emptyList(), work.toString())
                .discoverNestedWithin(work.resolve("vendor").resolve("lib").resolve("x.java")).isEmpty());
        assertEquals("app-rules", SessionManager.skillActivation(Collections.<Skill>emptyList(), work.toString())
                .discoverNestedWithin(work.resolve("app").resolve("x.java")).get(0).name);

        // 条件技能照旧走 paths 激活
        Skill conditional = new Skill("db-rules", "数据库规范", "正文", "f.md", Skill.SOURCE_GLOBAL,
                null, null, null, null, null, null, false, true, "inline", null,
                Collections.singletonList("db/**"));
        SkillPathActivation withConditional = SessionManager.skillActivation(
                Collections.singletonList(conditional), work.toString());
        assertEquals(1, withConditional.onFileTouched(work.resolve("db").resolve("migrations").toString()).size());
    }

    /**
     * 2026-12-09 审计 P1 #8：切入 worktree 后，worktree 里的目录按 worktree 自己的 .gitignore 判。
     * worktree 建在主目录的 .minion/git-worktrees 下，项目又常把 .minion/ 写进 .gitignore——以前一律按主目录判，
     * worktree 里的嵌套技能永远发现不了。
     */
    @Test public void nestedSkillsInsideAWorktreeFollowTheWorktreesOwnGitignore() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        Files.write(work.resolve(".gitignore"), ".minion/\n".getBytes(StandardCharsets.UTF_8));
        nestedSkill(work, "app/.minion/skills", "main-rules");
        Path wt = Files.createDirectories(work.resolve(".minion").resolve("git-worktrees").resolve("feature"));
        nestedSkill(wt, ".minion/skills", "wt-rules");
        nestedSkill(wt, "app/.minion/skills", "wt-app-rules");
        nestedSkill(wt, "gen/.minion/skills", "generated-rules");
        Files.write(wt.resolve(".gitignore"), "gen/\n".getBytes(StandardCharsets.UTF_8));
        Path source = Files.write(Files.createDirectories(wt.resolve("app")).resolve("Main.java"),
                "class Main {}\n".getBytes(StandardCharsets.UTF_8));

        Workspace ws = new Workspace(work.toString());
        // 没切入：按主目录判，被忽略的 .minion 下什么也不发现；主目录自己的嵌套技能照常
        SkillPathActivation outside = ToolAssembler.skillActivation(
                Collections.<Skill>emptyList(), work.toString(), ToolAssembler.ignoreScope(ws));
        assertTrue(outside.discoverNestedWithin(source, work).isEmpty());
        assertEquals("main-rules", outside
                .discoverNestedWithin(work.resolve("app").resolve("Main.java"), work).get(0).name);

        // 切入后：worktree 里按它自己的 .gitignore 判
        ws.enterWorktree(wt);
        SkillPathActivation inside = ToolAssembler.skillActivation(
                Collections.<Skill>emptyList(), work.toString(), ToolAssembler.ignoreScope(ws));
        List<String> found = new ArrayList<String>();
        for (Skill s : inside.discoverNestedWithin(source, work)) found.add(s.name);
        assertEquals(Arrays.asList("wt-app-rules", "wt-rules"), found);
        assertTrue("worktree 自己的 .gitignore 照样生效",
                inside.discoverNestedWithin(wt.resolve("gen").resolve("X.java"), work).isEmpty());

        // 退出后回到主目录口径
        ws.exitWorktree();
        assertTrue(inside.discoverNestedWithin(source, work).isEmpty());
    }

    /** 真实接线 + 读文件：会话切入 worktree 后，Read worktree 里的文件，那里的嵌套技能被发现并提示 */
    @Test public void readingInsideAWorktreeActivatesItsNestedSkills() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path work = tmp.newFolder("managed").toPath();
        Files.write(work.resolve(".gitignore"), ".minion/\n".getBytes(StandardCharsets.UTF_8));
        Path wt = Files.createDirectories(work.resolve(".minion").resolve("git-worktrees").resolve("feature"));
        nestedSkill(wt, ".minion/skills", "wt-rules");
        Files.write(Files.createDirectories(wt.resolve("app")).resolve("Main.java"),
                "class Main {}\n".getBytes(StandardCharsets.UTF_8));

        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("wt-ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("wt-ws"));
        final FakeLlmClient llm = new FakeLlmClient();
        final class Manager extends SessionManager {
            Manager() {
                super(new ConfirmUi() {
                    @Override public Decision ask(String message) { return Decision.APPROVE; }
                }, Config.load(jar), jar, workspaces, ModelManager.load(jar),
                        Collections.<Skill>emptyList(), null, null);
            }
            @Override public LlmClient newLlm(ModelConfig mc) { return llm; }
        }
        Manager manager = new Manager();
        try {
            SessionHandle handle = manager.createSession("worktree 技能");
            AgentLoop loop = handle.loop;
            assertNotNull(loop.workspace().enterWorktree(wt));

            ToolCall read = new ToolCall();
            read.id = "read-1"; read.name = "Read";
            read.arguments = "{\"path\":\"app/Main.java\"}";
            llm.addTurnWithTools(Collections.singletonList(read), null);
            llm.addTurn("读完了。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("看一下 Main.java");
            assertTrue(loop.lastTurnSucceeded());
            assertTrue("worktree 里的嵌套技能进入会话清单",
                    loop.allSkills().stream().anyMatch(s -> s.name.equals("wt-rules")));
            assertTrue("下一轮请求带技能激活提示", loop.messages().stream().anyMatch(m ->
                    m.content != null && m.content.contains("[技能激活]") && m.content.contains("wt-rules")));
        } finally { manager.shutdown(); }
    }

    /** 端到端：没有条件技能的工作区，Read 子目录文件 → 子目录 .minion/skills/<name>/SKILL.md 被发现并激活 */
    @Test public void readingASubdirectoryFileActivatesItsNestedSkill() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        nestedSkill(work, "sub/pkg/.minion/skills", "pkg-rules");
        nestedSkill(work, "outside/.minion/skills", "not-mine");
        Path source = work.resolve("sub").resolve("pkg").resolve("Main.java");
        Files.createDirectories(source.getParent());
        Files.write(source, "class Main {}\n".getBytes(StandardCharsets.UTF_8));

        FakeLlmClient llm = new FakeLlmClient();
        Workspace ws = new Workspace(work.toString());
        ToolRegistry tools = new ToolRegistry();
        AgentLoop loop = new AgentLoop(llm, tools, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, ws, Session.create(work.toString(), "model"));
        try {
            tools.register(new ReadTool(ws));
            // 与 SessionManager.applySkillEnhancements 同样的装配：没有条件技能
            loop.skillPathActivation = SessionManager.skillActivation(Collections.<Skill>emptyList(), work.toString());
            assertTrue("装配前清单是空的", loop.allSkills().isEmpty());

            ToolCall read = new ToolCall();
            read.id = "read-1"; read.name = "Read";
            read.arguments = "{\"path\":\"sub/pkg/Main.java\"}";
            llm.addTurnWithTools(Collections.singletonList(read), null);
            llm.addTurn("读完了。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("看一下 Main.java");
            assertTrue(loop.lastTurnSucceeded());

            assertTrue("嵌套技能应进入可用技能清单",
                    loop.allSkills().stream().anyMatch(s -> s.name.equals("pkg-rules")));
            assertTrue("下一轮请求应带技能激活提示", loop.messages().stream().anyMatch(m ->
                    m.content != null && m.content.contains("[技能激活]") && m.content.contains("pkg-rules")));
            assertTrue("工作区另一处的技能不会被带出来",
                    loop.allSkills().stream().noneMatch(s -> s.name.equals("not-mine")));
        } finally { loop.shutdown(); }
    }

    /** disable-model-invocation 的嵌套技能收进清单供用户 /skill 调用，但不提示模型去加载 */
    @Test public void nestedSkillHiddenFromTheModelIsAdoptedButNotAdvertised() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        Path file = nestedSkill(work, "sub/.minion/skills", "user-only");
        Files.write(file, ("---\nname: user-only\ndescription: 只许用户调用\ndisable-model-invocation: true\n---\n\n正文\n")
                .getBytes(StandardCharsets.UTF_8));
        FakeLlmClient llm = new FakeLlmClient();
        Workspace ws = new Workspace(work.toString());
        ToolRegistry tools = new ToolRegistry();
        AgentLoop loop = new AgentLoop(llm, tools, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, ws, Session.create(work.toString(), "model"));
        try {
            tools.register(new ReadTool(ws));
            loop.skillPathActivation = SessionManager.skillActivation(Collections.<Skill>emptyList(), work.toString());
            ToolCall read = new ToolCall();
            read.id = "read-1"; read.name = "Read"; read.arguments = "{\"path\":\"sub/a.txt\"}";
            Files.write(work.resolve("sub").resolve("a.txt"), "x".getBytes(StandardCharsets.UTF_8));
            llm.addTurnWithTools(Collections.singletonList(read), null);
            llm.addTurn("读完了。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("读 a.txt");
            assertTrue(loop.lastTurnSucceeded());
            assertTrue("用户 /skill 能找到它", loop.allSkills().stream().anyMatch(s -> s.name.equals("user-only")));
            assertTrue("不提示模型加载", loop.messages().stream().noneMatch(m ->
                    m.content != null && m.content.contains("[技能激活]") && m.content.contains("user-only")));
        } finally { loop.shutdown(); }
    }

    /**
     * 真实接线：会话由 SessionManager.createSession 装配（applySkillEnhancements 那一行）。上面两条用例是手工装配的
     * 循环，盖不到它——以前没有条件技能时那里把激活器置 null，嵌套技能永远发现不了。
     */
    @Test public void sessionsAssembledByTheManagerDiscoverNestedSkillsWithoutConditionalSkills() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path work = tmp.newFolder("managed").toPath();
        nestedSkill(work, "sub/pkg/.minion/skills", "pkg-rules");
        Path source = work.resolve("sub").resolve("pkg").resolve("Main.java");
        Files.createDirectories(source.getParent());
        Files.write(source, "class Main {}\n".getBytes(StandardCharsets.UTF_8));

        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("nested-ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("nested-ws"));
        final FakeLlmClient llm = new FakeLlmClient();
        final class Manager extends SessionManager {
            Manager() {
                super(new ConfirmUi() {
                    @Override public Decision ask(String message) { return Decision.APPROVE; }
                }, Config.load(jar), jar, workspaces, ModelManager.load(jar),
                        Collections.<Skill>emptyList(), null, null);
            }
            @Override public LlmClient newLlm(ModelConfig mc) { return llm; }
        }
        Manager manager = new Manager();
        try {
            SessionHandle handle = manager.createSession("嵌套技能");
            AgentLoop loop = handle.loop;
            assertNotNull("没有条件技能的会话也要有路径激活器", loop.skillPathActivation);
            assertEquals(work.toAbsolutePath().normalize(), loop.skillPathActivation.workDir());
            assertTrue("顶层没有技能", loop.allSkills().isEmpty());

            ToolCall read = new ToolCall();
            read.id = "read-1"; read.name = "Read";
            read.arguments = "{\"path\":\"sub/pkg/Main.java\"}";
            llm.addTurnWithTools(Collections.singletonList(read), null);
            llm.addTurn("读完了。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("看一下 Main.java");
            assertTrue(loop.lastTurnSucceeded());
            assertTrue("Read 子目录文件后嵌套技能进入会话清单",
                    loop.allSkills().stream().anyMatch(s -> s.name.equals("pkg-rules")));
            assertTrue("下一轮请求带技能激活提示", loop.messages().stream().anyMatch(m ->
                    m.content != null && m.content.contains("[技能激活]") && m.content.contains("pkg-rules")));
        } finally { manager.shutdown(); }
    }
}
