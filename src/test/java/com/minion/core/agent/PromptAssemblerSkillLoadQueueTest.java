package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.*;

/** 2026-12-10 审计 P2：技能加载队列入队和取走要锁同一把（agentLoop）。队列是普通 ArrayList，两边的锁不一样就会撞 */
public class PromptAssemblerSkillLoadQueueTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private AgentLoop loop() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        return new AgentLoop(llm, new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi(),
                new ContextManager(100000, 0.8, 2, llm, 0), new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
    }

    /** 取队列的那一边（drainPendingSkillLoads）正拿着 agentLoop 的锁：这时另一个线程入队要等着，不能同时动这个 ArrayList */
    @Test public void offeringASkillLoadWaitsWhileTheLoopIsDrainingTheQueue() throws Exception {
        final AgentLoop loop = loop();
        try {
            final Skill skill = new Skill("deploy", "部署", "按发布单逐步执行", "deploy/SKILL.md");
            final CountDownLatch offering = new CountDownLatch(1), offered = new CountDownLatch(1);
            Thread other = new Thread(new Runnable() {
                @Override public void run() {
                    offering.countDown();
                    loop.promptAssembler.offerSkillLoad(skill, "--dry-run");
                    offered.countDown();
                }
            }, "skill-offerer");
            synchronized (loop) {
                other.start();
                assertTrue("入队线程没有起步", offering.await(10, TimeUnit.SECONDS));
                other.join(500);
                assertTrue("循环正拿着锁取队列：入队要等着，不能同时写这个 ArrayList", other.isAlive());
            }
            assertTrue("锁放开了就该入队", offered.await(10, TimeUnit.SECONDS));
            assertEquals(1, loop.pendingSkillLoads.size());
            assertEquals("--dry-run", loop.pendingSkillLoads.get(0).args);
        } finally { loop.shutdown(); }
    }

    /** 同名去重照常：同名不同参数连调，第二次跳过（参数以第一次为准） */
    @Test public void theSameSkillIsQueuedOnlyOnce() throws Exception {
        AgentLoop loop = loop();
        try {
            Skill first = new Skill("deploy", "部署", "按发布单逐步执行", "deploy/SKILL.md");
            Skill again = new Skill("deploy", "部署", "按发布单逐步执行（改过）", "deploy/SKILL.md");
            loop.promptAssembler.offerSkillLoad(first, "--dry-run");
            loop.promptAssembler.offerSkillLoad(again, "--prod");
            assertEquals(1, loop.pendingSkillLoads.size());
            assertEquals("--dry-run", loop.pendingSkillLoads.get(0).args);
        } finally { loop.shutdown(); }
    }
}
