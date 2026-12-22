package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StopReviewResponse;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.Usage;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * A4：fake SFM 录制回放（严禁真实 SFM）：sfm-agent + auto 走 LOCAL_FACT / MANUAL_CHECK 且 0 次 reviewStop；
 * 显式 isolatedReview=true 走 ISOLATED_REVIEW（非流式 OpenAI 格式回放 / model.role.review 非 SFM 模型）；
 * routing.enabled=false 完全回退 2.4.32 旧路径；另覆盖账本 VERIFIED 回执的 provesCurrentRevision 修订 fence。
 */
public class StopGateCapabilityRoutingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static DeepSeekClient sfmClient(String url) {
        return new DeepSeekClient(url + "/sfm/v1/chat/completions", "fake-sfm-key", "fake-sfm-model",
                false, null, "sfm-agent", 1024, "sfm-gateway-session-001");
    }

    private static JsonObject facts(long revision) {
        JsonObject f = new JsonObject();
        f.addProperty("instructionRevision", revision);
        return f;
    }

    private static long nonStreamSfmCount(ReplayModelServer server) {
        long n = 0;
        for (ReplayModelServer.RecordedRequest r : server.getSfmRequests()) {
            if (r.getBody().contains("\"stream\":false") || r.getPath().toLowerCase().contains("review")) n++;
        }
        return n;
    }

    private static final class CountingLlmClient implements LlmClient {
        final LlmClient delegate;
        int reviewStopCalls;
        CountingLlmClient(LlmClient delegate) { this.delegate = delegate; }
        @Override public void streamChat(List<Message> m, List<JsonObject> t, StreamHandler h) throws LlmException {
            delegate.streamChat(m, t, h);
        }
        @Override public String completeChat(List<Message> m, String s) throws LlmException {
            return delegate.completeChat(m, s);
        }
        @Override public StopReviewResponse reviewStop(String input, String sys) throws LlmException {
            reviewStopCalls++;
            return delegate.reviewStop(input, sys);
        }
        @Override public String providerName() { return delegate.providerName(); }
    }

    private static String openAiJsonBody(String content) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "assistant");
        msg.addProperty("content", content);
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.addProperty("finish_reason", "stop");
        choice.add("message", msg);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject root = new JsonObject();
        root.addProperty("id", "fake-review-resp");
        root.addProperty("object", "chat.completion");
        root.add("choices", choices);
        return root.toString();
    }

    private static String reviewerJson(StopGate.Snapshot s, String status, String kind) {
        JsonObject o = new JsonObject();
        o.addProperty("taskId", s.id);
        o.addProperty("ticket", s.ticket);
        o.addProperty("version", s.version);
        o.addProperty("status", status);
        o.addProperty("kind", kind);
        o.addProperty("reason", "fake-sfm 隔离复核结论");
        o.addProperty("nextStep", "continue".equals(status) ? "补齐指定缺项" : "无");
        JsonArray ev = new JsonArray();
        ev.add("reply");
        o.add("evidence", ev);
        return o.toString();
    }

    @Test public void sfmMainStreamProtocolReplaysAndBaselineReviewStopThrowsLocally() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            DeepSeekClient client = sfmClient(server.baseUrl());
            server.enqueueSfmContent("SFM远端Agent执行完成");
            final StringBuilder content = new StringBuilder();
            final String[] finish = new String[1];
            client.streamChat(Collections.singletonList(Message.user("在远端执行报表任务")),
                    Collections.<JsonObject>emptyList(), new StreamHandler() {
                        @Override public void onContent(String delta) { content.append(delta); }
                        @Override public void onFinish(String reason, Usage usage, List<com.minion.core.llm.ToolCall> calls) {
                            finish[0] = reason;
                        }
                    });
            assertEquals("SFM远端Agent执行完成", content.toString());
            assertEquals(1L, server.getSfmRequestCount());
            assertFalse("SFM 主会话请求不应带本地 tools", server.getSfmRequests().get(0).hasTools());
            assertTrue(server.getSfmRequests().get(0).getBody().contains("\"sessionId\":\"sfm-gateway-session-001\""));

            try {
                client.reviewStop("{}", "sys");
                fail("2.4.32 基线 sfm-agent reviewStop 必须本地抛 BAD_REQUEST");
            } catch (LlmException e) {
                assertTrue(e.getMessage().contains("SFM远程Agent不支持隔离结束检查"));
            }
            assertEquals("基线 reviewStop 是本地硬抛，不发网络请求", 1L, server.getSfmRequestCount());
            client.close();
        }
    }

    @Test public void case1SfmAutoRoutesLocalFactAndManualCheckWithoutCallingReviewStop() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            DeepSeekClient sfm = sfmClient(server.baseUrl());
            CountingLlmClient counter = new CountingLlmClient(sfm);

            // 1a. 本地强证据满足 -> LOCAL_FACT 直接放行，0 次 reviewStop，0 次 SFM 隔离 HTTP
            StopGate.Receipt write = new StopGate.Receipt("r1", "Write", "{\"path\":\"report-a.txt\"}",
                    ToolResult.success("已写入 report-a.txt"), Boolean.TRUE);
            write.revision = 5L;
            StopGate.Snapshot strong = new StopGate.Snapshot("task-sfm-local", "生成报告文件 report-a.txt",
                    Collections.<String>emptyList(), facts(5L), Collections.singletonList(write),
                    "report-a.txt 已生成并核验。", "", Collections.singletonList("r1"));
            StopGateCapabilitySupport.RoutingInput in1 = new StopGateCapabilitySupport.RoutingInput();
            in1.provider = "sfm-agent";
            in1.isolatedReviewMode = "auto";
            in1.isolatedReviewer = counter;
            in1.snapshot(strong, "report-a.txt 已生成并核验。");
            StopGateCapabilitySupport.RouteResult r1 = StopGateCapabilitySupport.route(in1);
            assertEquals(StopGateCapabilitySupport.LOCAL_FACT, r1.route);
            assertEquals("completed", r1.decision.status);
            assertTrue(r1.decision.reason.contains("LOCAL_FACT"));
            assertEquals(0, counter.reviewStopCalls);
            assertEquals(0L, nonStreamSfmCount(server));

            // 1b. 纯回答且 deliverablesSatisfied -> 本地兜底完成（不送远端 reviewer）
            StopGate.Snapshot pureQa = new StopGate.Snapshot("task-sfm-qa", "解释什么是回执丢失",
                    Collections.<String>emptyList(), facts(1L), Collections.<StopGate.Receipt>emptyList(),
                    "回执丢失是动作已执行但响应未到达客户端的现象。", "");
            StopGateCapabilitySupport.RoutingInput inQa = new StopGateCapabilitySupport.RoutingInput();
            inQa.provider = "sfm-agent";
            inQa.isolatedReviewMode = "auto";
            inQa.isolatedReviewer = counter;
            inQa.childDeliveryConfirmed = true;
            inQa.snapshot(pureQa, "回执丢失是动作已执行但响应未到达客户端的现象。");
            StopGateCapabilitySupport.RouteResult rQa = StopGateCapabilitySupport.route(inQa);
            assertEquals(StopGateCapabilitySupport.LOCAL_FACT, rQa.route);
            assertEquals("completed", rQa.decision.status);
            assertEquals("answer", rQa.decision.kind);
            assertEquals(0, counter.reviewStopCalls);

            // 1c. 本地证据不足（缺 report-x.txt 写入回执、动过文件）-> MANUAL_CHECK 给具体缺项，不报 completed
            StopGate.Snapshot weak = new StopGate.Snapshot("task-sfm-manual", "生成文件 report-x.txt",
                    Collections.<String>emptyList(), facts(3L), Collections.<StopGate.Receipt>emptyList(),
                    "我已经改好了 report-x.txt", "");
            assertTrue(weak.contract.mutation);
            StopGateCapabilitySupport.RoutingInput in2 = new StopGateCapabilitySupport.RoutingInput();
            in2.provider = "sfm-agent";
            in2.isolatedReviewMode = "auto";
            in2.isolatedReviewer = counter;
            in2.snapshot(weak, "我已经改好了 report-x.txt");
            StopGateCapabilitySupport.RouteResult r2 = StopGateCapabilitySupport.route(in2);
            assertEquals(StopGateCapabilitySupport.MANUAL_CHECK, r2.route);
            assertNotEquals("completed", r2.decision.status);
            assertEquals("unknown", r2.decision.status);
            assertEquals("manual_capability_unsupported", r2.decision.source);
            assertEquals("manual_capability_unsupported", r2.reasonCode);
            assertTrue(r2.decision.reason.contains("MANUAL_CHECK"));
            assertTrue(r2.decision.reason.contains("manual_capability_unsupported"));
            assertTrue("缺项要点名缺失文件 report-x.txt 与写入回执: " + r2.decision.reason,
                    r2.decision.reason.contains("report-x.txt") && r2.decision.reason.contains("写入回执"));
            assertTrue(r2.decision.reason.contains("不支持隔离复核"));
            assertTrue(r2.decision.reason.contains("人工核对"));
            assertFalse(r2.decision.recoverableReviewFailure);
            assertFalse(r2.decision.reviewUnavailable);
            assertEquals("SFM auto 全程 0 次 reviewStop 调用", 0, counter.reviewStopCalls);
            assertEquals(0L, nonStreamSfmCount(server));

            // 1d. 账本 VERIFIED 回执接入本地事实，但严格受 provesCurrentRevision 修订 fence 约束
            Path ledgerDir = tmp.newFolder("sg-ledger").toPath();
            ActionLedger ledger = new ActionLedger(ledgerDir, "sess-sg");
            ledger.recordIntentWithId("sess-sg", "ledger-act-1", 5L, "g", "form_submit", "f", false, false, "tc1", "t1");
            ledger.recordVerified("ledger-act-1", "T-ledger-1", "dig", "票据 T-ledger-1 已核实",
                    Collections.singletonMap("mutation", "true"));
            StopGate.Snapshot withRevMatch = new StopGate.Snapshot("task-sg-1", "执行数据导出任务",
                    Collections.<String>emptyList(), facts(5L), Collections.<StopGate.Receipt>emptyList(),
                    "数据导出已完成，票据 T-ledger-1 已核对。", "");
            assertTrue(withRevMatch.contract.action && withRevMatch.contract.mutation);
            StopGateCapabilitySupport.RoutingInput inLedger = new StopGateCapabilitySupport.RoutingInput();
            inLedger.provider = "sfm-agent";
            inLedger.isolatedReviewMode = "auto";
            inLedger.ledger = ledger;
            inLedger.sessionId = "sess-sg";
            inLedger.isolatedReviewer = counter;
            inLedger.snapshot(withRevMatch, "数据导出已完成，票据 T-ledger-1 已核对。");
            StopGateCapabilitySupport.RouteResult rLedger = StopGateCapabilitySupport.route(inLedger);
            assertEquals("账本 VERIFIED 证据应走本地事实而非纯回答兜底: " + rLedger.routeReason,
                    StopGateCapabilitySupport.LOCAL_FACT, rLedger.route);
            assertEquals("completed", rLedger.decision.status);
            assertEquals("local_evidence", rLedger.decision.source);

            // 同账本回执是修订 5 的，但当前快照 instructionRevision=9（旧修订单独不能证明新修订）
            StopGate.Snapshot staleSnap = new StopGate.Snapshot("task-sg-1", "执行数据导出任务",
                    Collections.<String>emptyList(), facts(9L), Collections.<StopGate.Receipt>emptyList(),
                    "数据导出已完成，票据 T-ledger-1 已核对。", "");
            inLedger.snapshot(staleSnap, "数据导出已完成，票据 T-ledger-1 已核对。");
            StopGateCapabilitySupport.RouteResult rStale = StopGateCapabilitySupport.route(inLedger);
            assertEquals("旧修订 VERIFIED 账本记录不得冒充当前修订放行", StopGateCapabilitySupport.MANUAL_CHECK, rStale.route);
            assertNotEquals("completed", rStale.decision.status);
            assertEquals(0, counter.reviewStopCalls);
            sfm.close();
        }
    }

    @Test public void case1EndToEndAgentLoopSfmManualCheckExitsReviewUnknownWithSpecificGaps() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            server.enqueueSfmContent("我已经把 report-goal.txt 写好了，任务完成。");
            server.enqueueSfmContent("备用回复");
            Path wsDir = tmp.newFolder("sfm-loop-ws").toPath();
            Path cfgDir = tmp.newFolder("sfm-loop-cfg").toPath();
            DeepSeekClient sfm = sfmClient(server.baseUrl());
            AgentLoop loop = new AgentLoop(sfm, new ToolRegistry(), new SystemPromptBuilder(null),
                    new ConfirmGate(Config.load(cfgDir), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                    new AgentUi() { }, null, new Workspace(wsDir.toString()),
                    Session.create(wsDir.toString(), "fake-sfm"));
            try {
                loop.requestExecutionMode(ExecutionMode.GOAL);
                loop.runUserTurn("生成文件 report-goal.txt 并保存");
                assertFalse("SFM 本地证据不足时不得误报 lastTurnSucceeded", loop.lastTurnSucceeded());
                assertNotNull(loop.session().taskState.stopDecision);
                String reason = loop.session().taskState.stopDecision.reason;
                assertTrue("exit 原因须带 MANUAL_CHECK 与具体缺项: " + reason,
                        reason.contains("MANUAL_CHECK") && reason.contains("report-goal.txt"));
                assertEquals("SFM 端点收到 0 个隔离复核（非流式）HTTP 请求", 0L, nonStreamSfmCount(server));
                assertTrue("主会话请求都是 SFM 流式协议", server.getSfmRequestCount() >= 1L);
                for (ReplayModelServer.RecordedRequest r : server.getSfmRequests()) {
                    assertTrue(r.getBody().contains("\"stream\":true"));
                }
            } finally {
                loop.shutdown();
                sfm.close();
            }
        }
    }

    @Test public void case2SfmExplicitTrueRunsIsolatedReviewOverHttpAndRoleReviewModel() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            server.setSfmCapability(ReplayModelServer.SfmCapability.ISOLATED_SUPPORTED);
            // 2a: sfmIsolatedUrl 指向 SFM 网关支持非流式 OpenAI 隔离请求的端点（E0 ISOLATED_SUPPORTED 格式）
            final AtomicInteger isolatedHits = new AtomicInteger();
            server.setSfmHandler(req -> {
                if (req.getBody().contains("\"stream\":true")) return null; // 主会话交给默认 SFM SSE
                isolatedHits.incrementAndGet();
                // 解析 reviewStop 发出的 messages 中 user 消息里的 input JSON
                com.google.gson.JsonObject body = com.google.gson.JsonParser.parseString(req.getBody()).getAsJsonObject();
                com.google.gson.JsonObject o = body.getAsJsonArray("messages").get(1).getAsJsonObject();
                com.google.gson.JsonObject input = com.google.gson.JsonParser.parseString(o.get("content").getAsString())
                        .getAsJsonObject();
                JsonObject r = new JsonObject();
                r.addProperty("taskId", input.get("taskId").getAsString());
                r.addProperty("ticket", input.get("ticket").getAsString());
                r.addProperty("version", input.get("version").getAsString());
                r.addProperty("status", "completed");
                r.addProperty("kind", "answer");
                r.addProperty("reason", "SFM 网关隔离适配端点复核通过");
                r.addProperty("nextStep", "无");
                JsonArray ev = new JsonArray(); ev.add("reply"); r.add("evidence", ev);
                return ReplayModelServer.ModelResponse.json(200, openAiJsonBody(r.toString()));
            });
            StopGate.Snapshot s = new StopGate.Snapshot("task-sfm-iso", "用一句话解释什么是幂等",
                    Collections.<String>emptyList(), facts(1L), Collections.<StopGate.Receipt>emptyList(),
                    "幂等指同一操作执行一次或多次效果相同。", "");

            DeepSeekClient sfm = sfmClient(server.baseUrl());
            StopGateCapabilitySupport.RoutingInput in = new StopGateCapabilitySupport.RoutingInput();
            in.provider = "sfm-agent";
            in.isolatedReviewMode = "true";
            in.sfmIsolatedUrl = server.url("/sfm/isolated-review");
            in.sfmReviewTimeoutMs = 5000L;
            in.snapshot(s, "幂等指同一操作执行一次或多次效果相同。");
            StopGateCapabilitySupport.RouteResult r = StopGateCapabilitySupport.route(in);
            assertEquals(StopGateCapabilitySupport.ISOLATED_REVIEW, r.route);
            assertEquals("completed", r.decision.status);
            assertEquals("reviewer", r.decision.source);
            assertTrue(r.decision.reason.contains("ISOLATED_REVIEW"));
            assertEquals(1, isolatedHits.get());
            assertEquals(1L, nonStreamSfmCount(server));
            sfm.close();

            // 2b: 通过 model.role.review 非 SFM 隔离 reviewer 模型（OpenAI 兼容非流式路径）
            ReplayModelServer.ModelResponse queued;
            StopGate.Snapshot s2 = new StopGate.Snapshot("task-role-rev", "用一句话解释什么是幂等",
                    Collections.<String>emptyList(), facts(1L), Collections.<StopGate.Receipt>emptyList(),
                    "幂等指同一操作执行一次或多次效果相同。", "");
            server.enqueueResponse(ReplayModelServer.ModelResponse.json(200,
                    openAiJsonBody(reviewerJson(s2, "completed", "answer"))));
            DeepSeekClient reviewModel = new DeepSeekClient(server.baseUrl() + "/v1", "fake-key", "review-model",
                    false, null, "deepseek", 1024);
            reviewModel.setStopReviewTimeoutMs(5000L);
            StopGateCapabilitySupport.RoutingInput in2 = new StopGateCapabilitySupport.RoutingInput();
            in2.provider = "sfm-agent";
            in2.isolatedReviewMode = "true";
            in2.defaultReviewClient = reviewModel;
            in2.snapshot(s2, "幂等指同一操作执行一次或多次效果相同。");
            StopGateCapabilitySupport.RouteResult r2 = StopGateCapabilitySupport.route(in2);
            assertEquals(StopGateCapabilitySupport.ISOLATED_REVIEW, r2.route);
            assertEquals("completed", r2.decision.status);
            assertEquals(1L, server.getModelRequests().size());
            assertTrue(server.getModelRequests().get(0).getBody().contains("\"stream\":false"));
            reviewModel.close();
        }
    }

    @Test public void case3RoutingDisabledRevertsExactlyToLegacy2432StopPath() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            DeepSeekClient sfm = sfmClient(server.baseUrl());
            StopGate.Snapshot s = new StopGate.Snapshot("task-legacy", "生成文件 old-path.txt",
                    Collections.<String>emptyList(), facts(1L), Collections.<StopGate.Receipt>emptyList(),
                    "还没写好 old-path.txt", "");

            // 直接旧 StopGate.evaluate 基线
            StopGate.Decision baseline = StopGate.evaluate(sfm, s, null, () -> false);
            assertEquals("unknown", baseline.status);
            assertTrue(baseline.reason.contains("SFM远程Agent不支持隔离结束检查"));

            Path cfgDir = tmp.newFolder("legacy-cfg").toPath();
            Config cfg = Config.load(cfgDir);
            cfg.set("stopgate.capability.routing.enabled", "false");
            Path wsDir = tmp.newFolder("legacy-ws").toPath();
            AgentLoop loop = new AgentLoop(sfm, new ToolRegistry(), new SystemPromptBuilder(null),
                    new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                    new AgentUi() { }, null, new Workspace(wsDir.toString()),
                    Session.create(wsDir.toString(), "sfm-agent"));
            try {
                // AgentLoop.llm 是 sfm，但包内 evaluateStop 用的是 turnDriver -> 挂载点读 routing.enabled=false 返回 null -> 走旧 StopGate.evaluate
                StopGate.Decision viaLoop = loop.evaluateStop(s);
                assertEquals(baseline.status, viaLoop.status);
                assertEquals(baseline.reason, viaLoop.reason);
                assertFalse(viaLoop.reason.contains("MANUAL_CHECK"));
                assertFalse(viaLoop.reason.contains("LOCAL_FACT"));
            } finally {
                loop.shutdown();
            }

            // TurnDriver 挂载在 auto 默认下对 SFM 也直接拦截（routeRootReview 返回 MANUAL_CHECK）
            StopGateCapabilitySupport.RoutingInput legacyIn = new StopGateCapabilitySupport.RoutingInput();
            legacyIn.provider = "sfm-agent";
            legacyIn.routingEnabled = false;
            legacyIn.isolatedReviewMode = "auto";
            legacyIn.snapshot(s, "还没写好 old-path.txt");
            StopGateCapabilitySupport.RouteResult rOff = StopGateCapabilitySupport.route(legacyIn);
            assertEquals(StopGateCapabilitySupport.LEGACY, rOff.route);
            assertNull(rOff.decision);
            sfm.close();
        }
    }
}
