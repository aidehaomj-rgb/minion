package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.replay.ReplayModelServer;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * P2-4：不手工喂 RoutingInput，直接走生产 loop.evaluateStop -> TurnDriver.evaluateStop -> routeRootReview 装配入口，
 * 验证 SFM auto 下本地兜底不会绕过 uncertainSteps、失败回执与子交付确认守卫，也不调用 SFM reviewStop。
 */
public class StopGateProductionWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static DeepSeekClient sfmClient(String url) {
        return new DeepSeekClient(url + "/sfm/v1/chat/completions", "fake-sfm-key", "fake-sfm-model",
                false, null, "sfm-agent", 1024, "sfm-wiring-session");
    }

    private AgentLoop newSfmLoop(DeepSeekClient sfm, Path dir) throws Exception {
        Path cfgDir = new java.io.File(dir.toFile(), "cfg-" + System.nanoTime()).toPath();
        Config cfg = Config.load(cfgDir);
        cfg.set("stopgate.capability.routing.enabled", "true");
        cfg.set("stopgate.capability.isolatedReview", "auto");
        return new AgentLoop(sfm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() { }, null, new Workspace(dir.toString()),
                Session.create(dir.toString(), "sfm-agent"));
    }

    private static long nonStreamHits(ReplayModelServer server) {
        long n = 0;
        for (ReplayModelServer.RecordedRequest r : server.getSfmRequests()) {
            if (r.getBody().contains("\"stream\":false") || r.getPath().toLowerCase().contains("review")) n++;
        }
        return n;
    }

    @Test public void uncertainStepsWithLocalProofDoNotCompleteThroughLoopEvaluateStop() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            DeepSeekClient sfm = sfmClient(server.baseUrl());
            Path ws = tmp.newFolder("ws-uncertain").toPath();
            AgentLoop loop = newSfmLoop(sfm, ws);
            try {
                StopGate.Receipt write = new StopGate.Receipt("r1", "Write", "{\"path\":\"report-a.txt\"}",
                        ToolResult.success("已写入 report-a.txt"), Boolean.TRUE);
                write.revision = 5L;
                JsonObject facts = new JsonObject();
                facts.addProperty("instructionRevision", 5L);
                JsonArray uncertain = new JsonArray();
                uncertain.add("步骤 s-uncertain 结果未确认");
                facts.add("uncertainSteps", uncertain);
                StopGate.Snapshot snap = new StopGate.Snapshot("t-unc", "生成文件 report-a.txt",
                        Collections.<String>emptyList(), facts, Collections.singletonList(write),
                        "report-a.txt 已生成并核验。", "", Collections.singletonList("r1"));

                StopGate.Decision d = loop.evaluateStop(snap);
                assertNotNull(d);
                assertNotEquals("uncertainSteps 非空时即便 localProof 非空也不得本地 completed: " + d.reason,
                        "completed", d.status);
                assertEquals("manual_capability_unsupported", d.source);
                assertEquals(0L, nonStreamHits(server));

                // 无 uncertainSteps 但 finish 非 stop（isStopFinish=false）同样不走本地 completed
                JsonObject cleanFacts = new JsonObject();
                cleanFacts.addProperty("instructionRevision", 5L);
                StopGate.Snapshot cleanSnap = new StopGate.Snapshot("t-unc", "生成文件 report-a.txt",
                        Collections.<String>emptyList(), cleanFacts, Collections.singletonList(write),
                        "report-a.txt 已生成并核验。", "", Collections.singletonList("r1"));
                loop.p0IsStopFinish = Boolean.FALSE;
                StopGate.Decision notStopFinish = loop.evaluateStop(cleanSnap);
                assertNotEquals("completed", notStopFinish.status);
            } finally {
                loop.shutdown();
                sfm.close();
            }
        }
    }

    @Test public void failedTurnReceiptDoesNotPureAnswerCompleteThroughLoopEvaluateStop() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            DeepSeekClient sfm = sfmClient(server.baseUrl());
            Path ws = tmp.newFolder("ws-fail-receipt").toPath();
            AgentLoop loop = newSfmLoop(sfm, ws);
            try {
                StopGate.Receipt failed = new StopGate.Receipt("rf", "Read", "{\"path\":\"a.txt\"}",
                        ToolResult.error("读取失败：权限不足"), Boolean.FALSE);
                failed.revision = 1L;
                java.util.List<StopGate.Receipt> turnReceipts = Collections.singletonList(failed);
                // 生产装配经 p0TurnReceipts 传本轮回执；快照里也带上回执以核对回退口径
                loop.p0TurnReceipts = turnReceipts;
                loop.p0PrematureMidRunNarration = Boolean.FALSE;
                loop.p0ChildDeliveryConfirmed = Boolean.TRUE;
                loop.p0IsStopFinish = Boolean.TRUE;
                JsonObject facts = new JsonObject();
                facts.addProperty("instructionRevision", 1L);
                StopGate.Snapshot snap = new StopGate.Snapshot("t-fail", "解释什么是回执丢失",
                        Collections.<String>emptyList(), facts, turnReceipts,
                        "回执丢失是动作已执行但响应未到达客户端的现象。", "");

                StopGate.Decision d = loop.evaluateStop(snap);
                assertNotEquals("本轮含失败回执时不得按纯回答本地 completed: " + d.reason, "completed", d.status);
                assertEquals("manual_capability_unsupported", d.source);
                assertEquals(0L, nonStreamHits(server));

                // 不经预置字段（直接构造快照调 evaluateStop）时也要从快照回执里看到失败回执
                loop.p0TurnReceipts = null;
                loop.p0PrematureMidRunNarration = null;
                loop.p0ChildDeliveryConfirmed = null;
                loop.p0IsStopFinish = null;
                StopGate.Decision dFallback = loop.evaluateStop(snap);
                assertNotEquals("completed", dFallback.status);
            } finally {
                loop.shutdown();
                sfm.close();
            }
        }
    }

    @Test public void unconfirmedChildDeliveryDoesNotPureAnswerCompleteThroughLoopEvaluateStop() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            DeepSeekClient sfm = sfmClient(server.baseUrl());
            Path ws = tmp.newFolder("ws-child").toPath();
            AgentLoop loop = newSfmLoop(sfm, ws);
            try {
                JsonObject facts = new JsonObject();
                facts.addProperty("instructionRevision", 2L);
                facts.addProperty("reviewedChildren", 1);
                loop.p0TurnReceipts = Collections.<StopGate.Receipt>emptyList();
                loop.p0PrematureMidRunNarration = Boolean.FALSE;
                loop.p0ChildDeliveryConfirmed = Boolean.FALSE;
                loop.p0IsStopFinish = Boolean.TRUE;
                StopGate.Snapshot snap = new StopGate.Snapshot("t-child", "解释什么是回执丢失",
                        Collections.<String>emptyList(), facts, Collections.<StopGate.Receipt>emptyList(),
                        "子任务结果已汇总：回执丢失是响应未到达客户端。", "");

                StopGate.Decision d = loop.evaluateStop(snap);
                assertNotEquals("子 Agent 交付未确认时不得本地 completed: " + d.reason, "completed", d.status);
                assertEquals("manual_capability_unsupported", d.source);
                assertEquals(0L, nonStreamHits(server));

                // 正面对照：真实守卫全部满足时纯回答仍按 LOCAL_FACT 本地完成，证明守卫值确实传进了 route
                loop.p0ChildDeliveryConfirmed = Boolean.TRUE;
                StopGate.Snapshot okSnap = new StopGate.Snapshot("t-child-ok", "解释什么是回执丢失",
                        Collections.<String>emptyList(), new JsonObject(),
                        Collections.<StopGate.Receipt>emptyList(),
                        "回执丢失是动作已执行但响应未到达客户端的现象。", "");
                StopGate.Decision ok = loop.evaluateStop(okSnap);
                assertEquals("纯回答守卫全满足仍应本地完成: " + ok.reason, "completed", ok.status);
                assertEquals("answer", ok.kind);
                assertEquals(0L, nonStreamHits(server));
            } finally {
                loop.shutdown();
                sfm.close();
            }
        }
    }
}
