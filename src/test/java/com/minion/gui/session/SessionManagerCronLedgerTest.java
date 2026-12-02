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

import java.nio.file.Path;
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
}
