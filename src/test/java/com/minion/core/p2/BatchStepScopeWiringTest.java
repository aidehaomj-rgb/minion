package com.minion.core.p2;

import com.minion.core.agent.ActionLedger;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.agent.TaskState;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

/** 批次工具的账本作用域靠账本的 pendingBridge 反射找到宿主 AgentLoop。这条生产路径原先没有测试：链一旦断了不会报错，
 *  只是无声回退成绑定时的会话号和 revision=1（P2-1 的原症状）。这里用真实装配出来的账本守住它。 */
public class BatchStepScopeWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static AgentLoop newLoop(Path root) {
        Config cfg = Config.load(root.resolve("cfg"));
        ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        return new AgentLoop(new FakeLlmClient(), new ToolRegistry(),
                new SystemPromptBuilder(root.resolve("p.md").toString()), gate, new AgentUi() { }, null,
                new Workspace(root.toString()), Session.create(root.toString(), "test-model"));
    }

    @Test public void productionLedgerResolvesToItsHostLoopAndReadsLiveTaskValues() throws Exception {
        AgentLoop loop = newLoop(tmp.newFolder().toPath());
        try {
            ActionLedger ledger = loop.actionLedger();   // 生产装配创建的账本：带 RecoverySupport 挂上的 PendingBridge
            assertNotNull(ledger);
            BatchStepSupport.LedgerScope scope = BatchStepSupport.dynamicScope(ledger, "fallback-sid", 7L);

            assertEquals("解析到宿主循环：会话号是当前的，不是绑定时的回退值", loop.session().id, scope.sessionId());
            assertSame("账本跟着宿主循环走", loop.actionLedger(), scope.ledger());

            TaskState task = loop.session().taskState;
            assertEquals(task.revision(), scope.revision());
            task.addGuidance("补充一条新的要求");   // 同一任务里的新指令：修订号往前走
            assertEquals(task.revision(), scope.revision());
            String taskBefore = task.id;
            task.begin("换一个目标", true);
            assertNotEquals(taskBefore, task.id);
            assertEquals(task.revision(), scope.revision());
            assertEquals(loop.session().id, scope.sessionId());
        } finally {
            loop.shutdown();
        }
    }
}
