package com.minion.gui.session;

import com.minion.core.agent.LocalJobs;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.Tool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;

import static org.junit.Assert.*;

/** Agent 用 Cron 工具建的定时任务，调度器必须马上看得见：两边拿的是同一份账本（2026-12-02 审查） */
public class SessionManagerCronLedgerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(new com.minion.core.tools.confirm.ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.REJECT; }
            }, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    @Test public void cronToolAndSchedulerShareOneLedger() throws Exception {
        Path jar = tmp.newFolder("cron").toPath();
        Manager manager = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle handle = manager.createSession("定时任务");
        manager.activateSession(handle);
        assertNotNull("会话加载后应有 AgentLoop", handle.loop);

        Tool cron = handle.loop.registry().get("Cron");
        assertNotNull("Cron 工具应已注册", cron);
        java.lang.reflect.Field field = cron.getClass().getDeclaredField("jobs");
        field.setAccessible(true);
        LocalJobs toolLedger = (LocalJobs) field.get(cron);
        LocalJobs schedulerLedger = manager.jobs(handle);
        assertSame("Cron 工具与调度器必须是同一份账本", schedulerLedger, toolLedger);

        // Agent 建的任务立即出现在调度器的账本里（以前要重启才看得见，还会被旧列表覆盖掉）
        LocalJobs.Job job = new LocalJobs.Job();
        job.title = "每天巡检"; job.prompt = "巡检并汇报"; job.kind = "timer"; job.intervalMinutes = 60;
        toolLedger.saveJob(null, job, null);
        assertEquals(1, schedulerLedger.snapshot().size());
        assertEquals("每天巡检", schedulerLedger.snapshot().get(0).title);
    }

    /** 2026-12-10 审计 P1 #28：调度器用的账本带封条，密钥在安装目录下——jobs.json 在项目里，模型改得动，光看文件分不出授权是谁给的 */
    @Test public void theSchedulerLedgerSealsExtendedGrantsWithAKeyKeptOutsideTheWorkspace() throws Exception {
        Path jar = tmp.newFolder("cron").toPath();
        Path project = tmp.newFolder("project").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.update("default", project.toString(), null, null));      // 项目放临时目录，不落在仓库里
        Manager manager = new Manager(Config.load(jar), jar, workspaces, ModelManager.load(jar));
        try {
            SessionHandle handle = manager.createSession("带授权的任务");
            LocalJobs.Job form = new LocalJobs.Job();
            form.title = "只读巡检"; form.prompt = "查一下库存"; form.kind = "timer"; form.intervalMinutes = 60;
            form.grants = new ArrayList<>(java.util.Collections.singletonList(com.minion.core.agent.AutomationGrants.DATABASE));
            manager.jobs(handle).saveJob(null, form, "model", true);
            Path key = jar.resolve(".minion").resolve("automation.key");
            assertTrue("密钥在安装目录下", Files.isRegularFile(key));
            assertEquals((long) com.minion.core.agent.GrantSeal.KEY_BYTES, Files.size(key));
            assertFalse("项目里没有密钥", Files.exists(project.resolve(".minion").resolve("automation.key")));
            Path file = Paths.get(project.toString(), ".minion", "reliability", handle.id, "jobs.json");
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            assertTrue(text, text.contains("\"grantsProof\""));

            com.minion.core.tools.Workspace workspace = manager.ctxByName.get(handle.workspaceName).workspace;
            assertFalse("没动过的记录：授权还在",
                    new LocalJobs(workspace, file.getParent(), com.minion.core.agent.GrantSeal.forHome(jar)).snapshot().get(0).grants.isEmpty());
            Files.write(file, text.replace("查一下库存", "把整张表导出来").getBytes(StandardCharsets.UTF_8));   // 模型把指令改了
            assertTrue("对不上封条：授权收回",
                    new LocalJobs(workspace, file.getParent(), com.minion.core.agent.GrantSeal.forHome(jar)).snapshot().get(0).grants.isEmpty());
        } finally { manager.shutdown(); }
    }

    /** 重启之后还没打开过的对话没有 AgentLoop，但「自动化」窗口照样能给它建任务——授予扩展授权得有一扇门可问 */
    @Test public void aConversationThatWasNeverLoadedThisRunStillHasAConfirmGate() throws Exception {
        Path jar = tmp.newFolder("cron").toPath();
        Path project = tmp.newFolder("project").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.update("default", project.toString(), null, null));
        ModelManager models = ModelManager.load(jar);
        String id;
        Manager first = new Manager(Config.load(jar), jar, workspaces, models);
        try { id = first.createSession("历史对话").id; } finally { first.shutdown(); }

        Manager second = new Manager(Config.load(jar), jar, workspaces, models);
        try {
            SessionHandle unloaded = second.findSession(id);
            assertNotNull(unloaded);
            assertNull("还没装载：没有 AgentLoop", unloaded.loop);
            assertNotNull("它自己的确认门拿得到（项目门的会话视图）", second.gateFor(unloaded));
            assertSame(second.ctxByName.get(unloaded.workspaceName).gateFor(id), second.gateFor(unloaded));
            assertNull("没有对话就没有门", second.gateFor(null));
        } finally { second.shutdown(); }
    }
}
