package com.minion.gui.session;

import com.minion.core.agent.AgentDefinitions;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.PluginRuntimeSnapshot;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpStore;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 审计 P1 #16（2026-12-09）：插件快照对会话生效时的一致性——会话跟的是自己所在的空间；
 * 一轮开始前的刷新从同一份快照里取技能与子代理定义；装配到一半来了重载的会话第一轮补刷；并发生效时版本号不丢。
 */
public class PluginSnapshotConsistencyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class Manager extends SessionManager {
        final FakeLlmClient llm = new FakeLlmClient();
        /** 装配会话中途（技能已读、子代理定义还没读）要做的事；用来把一次重载“安排”在装配期间 */
        volatile Runnable duringAssembly;
        Manager(Path jar, WorkspaceManager ws, McpManager mcp) {
            super(new ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.APPROVE; }
            }, Config.load(jar), jar, ws, ModelManager.load(jar), new ArrayList<Skill>(), null, mcp);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return llm; }
        @Override String outputStyleBody() {
            Runnable hook = duringAssembly;
            if (hook != null) hook.run();
            return super.outputStyleBody();
        }
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 工作区目录：.minion/skills/<skill>（skill 为 null 时只有空的 skills 目录） */
    private Path workspace(String name, String skill) throws Exception {
        Path work = tmp.newFolder(name).toPath();
        Path skills = work.resolve(".minion").resolve("skills");
        Files.createDirectories(skills);
        if (skill != null)
            write(skills.resolve(skill).resolve("SKILL.md"),
                    "---\nname: " + skill + "\ndescription: " + skill + " 的规范\n---\n正文\n");
        return work;
    }

    private static WorkspaceManager workspaces(Path jar, String name, Path work) throws Exception {
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add(name, work.toString(), null, ".minion/skills"));
        assertTrue(workspaces.setCurrent(name));
        return workspaces;
    }

    private static boolean hasSkill(SessionHandle h, String name) {
        for (Skill s : h.loop.allSkills()) if (s.name.equals(name)) return true;
        return false;
    }

    private static List<String> names(SessionHandle h) {
        List<String> out = new ArrayList<String>();
        for (AgentDefinitions.Definition d : h.loop.pluginAgentDefinitions()) out.add(d.name);
        return out;
    }

    /** 跑一轮（模型直接收尾）：一轮开始前会按当前插件快照刷新本会话 */
    private static void turn(Manager manager, SessionHandle h) throws Exception {
        manager.llm.addTurn("好的。" + AgentLoop.TASK_COMPLETE_MARKER);
        manager.dispatchCommand(h, "继续");
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(60);
        while (h.running && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertFalse("这一轮应在 60 秒内结束", h.running);
    }

    private static Skill pluginSkill(String name) {
        return new Skill(name, "插件技能", "正文", name + ".md", Skill.SOURCE_PLUGIN);
    }

    private static AgentDefinitions.Definition agent(Path dir, String name) throws Exception {
        return AgentDefinitions.parse(Files.write(dir.resolve(name + ".md"),
                ("---\nname: " + name + "\ndescription: 测试\ntools: Read\n---\n正文").getBytes(StandardCharsets.UTF_8)),
                AgentDefinitions.pluginSource("demo"));
    }

    /** 一次重载生效（PluginCenter.applyPlugins 的后半段）：分项字段换成新的、技能缓存作废、快照换版本 */
    private static void reloadLands(Manager manager, Skill skill, AgentDefinitions.Definition definition) {
        manager.pluginSkills = Collections.singletonList(skill);
        manager.pluginAgents = new ArrayList<AgentDefinitions.Definition>(Collections.singletonList(definition));
        manager.skillCache.clear();
        manager.pluginSnapshot.updateAndGet(previous -> new PluginRuntimeSnapshot(previous.version + 1,
                Collections.singletonList(skill), Collections.singletonList(definition)));
    }

    @Test public void aSessionKeepsItsOwnWorkspaceSkillsAfterTheUserSwitchesWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path a = workspace("ws-a", "a-rules"), b = workspace("ws-b", "b-rules");
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws-a", a.toString(), null, ".minion/skills"));
        assertTrue(workspaces.add("ws-b", b.toString(), null, ".minion/skills"));
        assertTrue(workspaces.setCurrent("ws-a"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        Manager manager = new Manager(jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("空间 A 的会话");
            manager.activateSession(h);
            assertEquals("ws-a", h.workspaceName);
            assertTrue(hasSkill(h, "a-rules"));
            assertFalse(hasSkill(h, "b-rules"));

            // 用户切到空间 B，之后插件重载了一次（快照换版）
            assertTrue(manager.switchWorkspace("ws-b"));
            manager.pluginCommand(new String[]{"/plugin", "reload"});
            turn(manager, h);

            assertTrue("还是空间 A 自己的技能", hasSkill(h, "a-rules"));
            assertFalse("不能被换成空间 B 的技能", hasSkill(h, "b-rules"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    @Test public void aRefreshTakesSkillsAndAgentsFromTheSameSnapshot() throws Exception {
        Path jar = tmp.newFolder("jar2").toPath();
        WorkspaceManager workspaces = workspaces(jar, "ws", workspace("ws", null));
        McpManager mcp = new McpManager(McpStore.load(jar));
        Manager manager = new Manager(jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("快照一致性");
            Skill stale = pluginSkill("stale-skill"), fresh = pluginSkill("fresh-skill");
            AgentDefinitions.Definition staleAgent = agent(tmp.newFolder("agents-stale").toPath(), "stale-agent");
            AgentDefinitions.Definition freshAgent = agent(tmp.newFolder("agents-fresh").toPath(), "fresh-agent");
            // 模拟“两次读之间正好换了一版”：分项字段还是旧的，快照已经是新的
            manager.pluginSkills = Collections.singletonList(stale);
            manager.pluginAgents = new ArrayList<AgentDefinitions.Definition>(Collections.singletonList(staleAgent));
            manager.pluginSnapshot.updateAndGet(previous -> new PluginRuntimeSnapshot(previous.version + 1,
                    Collections.singletonList(fresh), Collections.singletonList(freshAgent)));

            turn(manager, h);

            assertTrue("技能取自快照", hasSkill(h, "fresh-skill"));
            assertFalse("不能取分项字段里的旧技能", hasSkill(h, "stale-skill"));
            assertEquals(Collections.singletonList("fresh-agent"), names(h));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    @Test public void aSessionBeingCreatedWhenAReloadLandsIsRefreshedOnItsFirstTurn() throws Exception {
        Path jar = tmp.newFolder("jar3").toPath();
        WorkspaceManager workspaces = workspaces(jar, "ws3", workspace("ws3", null));
        McpManager mcp = new McpManager(McpStore.load(jar));
        Manager manager = new Manager(jar, workspaces, mcp);
        try {
            final long before = manager.pluginSnapshot.get().version;
            final Skill late = pluginSkill("late-skill");
            final AgentDefinitions.Definition lateAgent = agent(tmp.newFolder("agents-late").toPath(), "late-agent");
            manager.duringAssembly = () -> reloadLands(manager, late, lateAgent);
            SessionHandle h = manager.createSession("装配到一半来了重载");
            manager.activateSession(h);
            assertEquals("重载落在装配期间", before + 1, manager.pluginSnapshot.get().version);
            // 装配时技能已经读走了（旧的）、子代理定义是之后才读的（新的）：这个会话是混合版本
            assertFalse(hasSkill(h, "late-skill"));
            assertEquals(Collections.singletonList("late-agent"), names(h));

            turn(manager, h);

            assertTrue("第一轮开始前要补刷到当前快照，不能一直停在旧技能上", hasSkill(h, "late-skill"));
            assertEquals(Collections.singletonList("late-agent"), names(h));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    @Test public void aSessionBeingRestoredWhenAReloadLandsIsRefreshedOnItsFirstTurn() throws Exception {
        Path jar = tmp.newFolder("jar4").toPath();
        WorkspaceManager workspaces = workspaces(jar, "ws4", workspace("ws4", null));
        McpManager mcp = new McpManager(McpStore.load(jar));
        String id;
        Manager first = new Manager(jar, workspaces, mcp);
        try {
            id = first.createSession("要恢复的会话").id;
        } finally {
            first.shutdown();
        }
        Manager restored = new Manager(jar, workspaces, mcp);
        try {
            SessionHandle h = restored.findSession(id);
            assertNotNull(h);
            final long before = restored.pluginSnapshot.get().version;
            final Skill late = pluginSkill("late-skill");
            final AgentDefinitions.Definition lateAgent = agent(tmp.newFolder("agents-late").toPath(), "late-agent");
            restored.duringAssembly = () -> reloadLands(restored, late, lateAgent);
            assertTrue(restored.ensureLoaded(h));
            restored.activateSession(h);
            assertEquals("重载落在装配期间", before + 1, restored.pluginSnapshot.get().version);
            assertFalse(hasSkill(h, "late-skill"));
            assertEquals(Collections.singletonList("late-agent"), names(h));

            turn(restored, h);

            assertTrue("第一轮开始前要补刷到当前快照", hasSkill(h, "late-skill"));
            assertEquals(Collections.singletonList("late-agent"), names(h));
        } finally {
            restored.shutdown();
            mcp.shutdown();
        }
    }

    /** 命令线程、后台批准线程、界面线程可能同时生效：版本号每次都要真的加一，否则会话察觉不到那一次生效 */
    @Test(timeout = 120_000) public void concurrentAppliesAdvanceTheVersionByExactlyTheirNumber() throws Exception {
        Path jar = tmp.newFolder("jar5").toPath();
        WorkspaceManager workspaces = workspaces(jar, "ws5", workspace("ws5", null));
        McpManager mcp = new McpManager(McpStore.load(jar));
        Manager manager = new Manager(jar, workspaces, mcp);
        try {
            final SessionManager.PluginLoad load = manager.readPlugins();
            final long before = manager.pluginSnapshot.get().version;
            final int threads = 6, each = 40;
            final CyclicBarrier start = new CyclicBarrier(threads);
            final AtomicInteger failures = new AtomicInteger();
            Thread[] workers = new Thread[threads];
            for (int i = 0; i < threads; i++) {
                workers[i] = new Thread(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        for (int k = 0; k < each; k++) manager.applyPlugins(load);
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    }
                }, "minion-plugin-apply-test-" + i);
                workers[i].start();
            }
            for (Thread worker : workers) worker.join(TimeUnit.SECONDS.toMillis(90));
            assertEquals("生效过程中不该抛异常", 0, failures.get());
            assertEquals("每次生效版本号加一，一次都不能丢", before + threads * each,
                    manager.pluginSnapshot.get().version);
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }
}
