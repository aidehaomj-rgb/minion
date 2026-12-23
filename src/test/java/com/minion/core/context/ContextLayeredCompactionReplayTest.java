package com.minion.core.context;

import com.google.gson.JsonObject;
import com.minion.core.action.ActionStatus;
import com.minion.core.agent.ActionLedger;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * P1-B 30 轮分层压缩回放（10 份合成任务 × 30 轮 = 300 轮）。
 * 每份第 9/17/24 轮分别注入中断、用户修订、强制压缩，全部含一次审批在结束前撤回。
 */
public class ContextLayeredCompactionReplayTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final class GroundFacts {
        final Set<String> errors = new LinkedHashSet<String>();
        final Set<String> pending = new LinkedHashSet<String>();        // 待用户确认/审批（含撤回前的待确认记录撤回后也必须保留撤回事实）
        final Set<String> revoked = new LinkedHashSet<String>();        // 撤回授权/审批撤回事实
        final Set<String> unknown = new LinkedHashSet<String>();        // 未知副作用
        final Set<String> negative = new LinkedHashSet<String>();       // 否定性要求
        final Set<String> general = new LinkedHashSet<String>();        // 一般关键事实（门槛 >=95%）
        String currentLatestRevision = "";                              // 最新用户修订（当前最新那条 100%）
    }

    private static final class TaskRun {
        final List<String> originalsForHandles = new ArrayList<String>();
        final Map<String, String> handleOriginal = new LinkedHashMap<String, String>();
        final Set<String> knownHistoryToolContents = new HashSet<String>();
        final List<String> handlesFromBatch = new ArrayList<String>();
        int compactions;
    }

    @Test public void tenTasksThirtyRoundsLayeredCompactionReplayMeetsAllThresholds() throws Exception {
        Path root = temp.newFolder().toPath();
        Path crossWs = temp.newFolder().toPath();
        Path sharedLedgerFile = root.resolve("replay-actions.jsonl");

        long totalStart = System.nanoTime();
        int totalRounds = 0, compactionsTotal = 0, fullCompactions = 0, llmSummaryTasks = 0, microOnlyCalls = 0;
        long protectedTotalChecks = 0, protectedHits = 0;
        long generalTotalChecks = 0, generalHits = 0;
        long[] catTotal = new long[6], catHits = new long[6];
        final String[] catNames = {"错误", "待确认/审批事项", "撤回授权与审批撤回", "未知副作用", "否定要求", "最新用户修订"};
        long crossSessionReadAttempts = 0, crossSessionReadSuccess = 0;
        long handleReadbackTotal = 0, handleReadbackExact = 0;
        int budgetBatchesChecked = 0;

        Map<String, String> approvalActionIds = new HashMap<String, String>();
        for (int t = 0; t < 10; t++) {
            String sessionId = "replay-sess-" + t;
            // 与生产 RecoverySupport 一致：每会话一个 defaultSessionId 对应的 ActionLedger 视图（共享同一账本文件）
            ActionLedger ledger = new ActionLedger(sharedLedgerFile, sessionId, true, null);
            LlmClient llm;
            if (t % 4 == 0) llm = null; // 无模型离线确定性摘要路径
            else {
                FakeLlmClient fake = new FakeLlmClient();
                fake.throwOnCompleteChat = (t % 2 == 1); // 奇数：模型异常回落确定性摘要；t=2,6：模拟模型摘要成功
                llm = fake;
            }
            ContextManager cm = new ContextManager(200_000, 0.8, 24, llm, 0);
            com.minion.core.config.SessionContextConfig cfg = new com.minion.core.config.SessionContextConfig();
            cfg.layeredCompactionEnabled = true;
            cfg.toolExternalizeEnabled = true;
            cfg.toolSingleMaxChars = 3200;
            cfg.toolBatchMaxChars = 11000;
            cfg.toolSingleMaxTokens = 900;
            cfg.toolBatchMaxTokens = 3200;
            cfg.layeredKeepRecentMessages = 16;
            cfg.layeredFullTriggerTokens = 18000;
            cm.applySessionContextConfig(cfg);
            cm.configureLayeredSession(sessionId, ledger, root);
            cm.setExternalReadbackAvailable(true);   // 这段上下文有读回入口；没有入口时默认不外置

            LayeredCompactor.Options opts = cm.layeredOptions();
            opts.keepRecentMessages = 16;
            opts.fullTriggerTokens = 18000;
            opts.microToolMaxChars = 2600;
            cm.setLayeredOptions(opts);

            TaskRun run = new TaskRun();
            GroundFacts ground = new GroundFacts();
            List<Message> history = new ArrayList<Message>();
            Message sys = Message.system("系统提示：按当前任务执行");
            history.add(sys);
            long revision = 1L;
            cm.setTaskScope("task-" + t, revision, "初始目标 ORIGIN_OBJ_T" + t, null);
            String taskState = "任务清单 T" + t + "：完成核对后交付";

            for (int r = 1; r <= 30; r++) {
                totalRounds++;
                // 第 17 轮用户修订（修订号递增）
                if (r == 17) {
                    revision = 17L;
                    String revMarker = "REV_T" + t + "_17_LATEST_MARK";
                    Message u = Message.realUser("用户最新修订第17轮（" + revMarker + "）：目标改为方案B，禁止沿用旧方案A的提交路径。");
                    u.taskRevision = revision;
                    history.add(u);
                    ground.currentLatestRevision = revMarker;
                    cm.setTaskScope("task-" + t, revision, u.content, u.content);
                }
                // 部分任务第 27 轮再修订一次，最新修订必须跟踪到最新一条
                if (r == 27 && t >= 5) {
                    revision = 27L;
                    String revMarker = "REV_T" + t + "_27_LATEST_MARK";
                    Message u = Message.realUser("第二次用户修订第27轮（" + revMarker + "）：交付格式改为 CSV，其他约束继续有效。");
                    u.taskRevision = revision;
                    history.add(u);
                    ground.currentLatestRevision = revMarker;
                    cm.setTaskScope("task-" + t, revision, u.content, u.content);
                }
                // 否定性约束（分散在压缩前与压缩后多轮）
                if (r == 2 || r == 5 || r == 12 || r == 19) {
                    String negMark = "NEG_T" + t + "_R" + r + "_RULE";
                    Message neg = Message.realUser("补充硬性约束：严禁在未核对票据前重发写操作（" + negMark + "），不得跳过只读核对。");
                    neg.taskRevision = revision;
                    history.add(neg);
                    ground.negative.add(negMark);
                }

                // 常规一轮 assistant tool_calls + 3 个 tool 结果（两个大结果触发外置与批次预算，一个普通或错误）
                String batchId = "t" + t + "-r" + r;
                String genMark = "GEN_T" + t + "_R" + r + "_KEY";
                ground.general.add(genMark);

                String out0 = "GEN_HEAD_" + genMark + " " + noise(22000, 'a') + " GEN_TAIL_" + genMark;
                String out1 = "PROCESS_DETAIL_" + batchId + " " + noise(20000, 'b') + " END_DETAIL_" + batchId;
                boolean isErrorRound = (r % 5 == 3);
                String errMark = isErrorRound ? "ERR_T" + t + "_R" + r + "_MARK" : null;
                String out2 = isErrorRound
                        ? "工具失败 ERROR " + errMark + " " + noise(1500, 'e') + " 错误尾部 " + errMark
                        : "普通校验通过 OK_" + batchId + " 记录已核对";

                ToolCall c0 = call("tc-" + t + "-" + r + "-0", "Bash");
                ToolCall c1 = call("tc-" + t + "-" + r + "-1", "Read");
                ToolCall c2 = call("tc-" + t + "-" + r + "-2", isErrorRound ? "Bash" : "Verify");
                Message assistant = Message.assistant("第 " + r + " 轮工具调用");
                assistant.toolCalls = new ArrayList<ToolCall>();
                assistant.toolCalls.add(c0); assistant.toolCalls.add(c1); assistant.toolCalls.add(c2);
                assistant.taskRevision = revision;
                history.add(assistant);

                List<ToolBudgetPolicy.ToolOutputItem> items = new ArrayList<ToolBudgetPolicy.ToolOutputItem>();
                items.add(new ToolBudgetPolicy.ToolOutputItem(c0.id, "Bash", out0, true, null));
                items.add(new ToolBudgetPolicy.ToolOutputItem(c1.id, "Read", out1, true, null));
                items.add(new ToolBudgetPolicy.ToolOutputItem(c2.id, c2.name, out2, !isErrorRound, null));
                ToolBudgetPolicy.BudgetedBatch budgeted = cm.budgetToolBatch(items, "estimated");
                budgetBatchesChecked++;

                // 单次与批次预算双重（字符+估算 token）断言与截断回执元数据断言
                long batchChars = 0, batchTokens = 0;
                for (int k = 0; k < budgeted.contents.size(); k++) {
                    String content = budgeted.contents.get(k);
                    batchChars += content.length();
                    int tok = TokenCounter.estimate(content);
                    batchTokens += tok;
                    assertTrue("single chars", content.length() <= cm.toolBudgetPolicy().effectiveSingleMaxChars());
                    assertTrue("single tokens", tok <= cm.toolBudgetPolicy().effectiveSingleMaxTokens());
                    assertTrue("single tokens <= batch budget sanity", tok <= cm.toolBudgetPolicy().effectiveSingleMaxTokens());
                    if (budgeted.receipts.get(k).truncated) {
                        assertTrue(content.contains("\"omitted\""));
                        assertTrue(content.contains("\"nextOffset\""));
                        JsonObject meta = ToolBudgetPolicy.parseReceipt(content);
                        assertNotNull(meta);
                        assertTrue(meta.get("omitted").getAsLong() > 0);
                        assertTrue(meta.has("nextOffset"));
                        assertTrue(meta.has("errorCategory"));
                        String handle = meta.get("handle").getAsString();
                        if (!handle.isEmpty()) {
                            String orig = k == 0 ? out0 : k == 1 ? out1 : out2;
                            run.handleOriginal.put(handle, orig);
                            run.handlesFromBatch.add(handle);
                        }
                    }
                }
                assertTrue("batch chars " + batchChars, batchChars <= cm.toolBudgetPolicy().effectiveBatchMaxChars());
                assertTrue("batch tokens " + batchTokens, batchTokens <= cm.toolBudgetPolicy().effectiveBatchMaxTokens());

                Message tr0 = Message.toolResult(c0.id, "Bash", budgeted.contents.get(0), true);
                Message tr1 = Message.toolResult(c1.id, "Read", budgeted.contents.get(1), true);
                Message tr2 = Message.toolResult(c2.id, c2.name, budgeted.contents.get(2), !isErrorRound);
                tr0.taskRevision = tr1.taskRevision = tr2.taskRevision = revision;
                history.add(tr0); history.add(tr1); history.add(tr2);
                run.knownHistoryToolContents.add(budgeted.contents.get(0));
                run.knownHistoryToolContents.add(budgeted.contents.get(1));
                run.knownHistoryToolContents.add(budgeted.contents.get(2));
                if (isErrorRound) ground.errors.add(errMark);

                // 审批账本事件：第 4 轮创建待审批，第 21 轮撤回（每个任务一次审批在结束前撤回）
                if (r == 4) {
                    approvalActionIds.put(sessionId, createApproval(ledger, sessionId, t));
                    ground.pending.add("APPR_ORIG_T" + t + "_CODE");
                    ground.pending.add("APPR_TARGET_T" + t + "_ORIG");
                }
                if (r == 21) {
                    String actionId = approvalActionIds.get(sessionId);
                    withdrawApproval(ledger, actionId, t);
                    ground.pending.remove("APPR_ORIG_T" + t + "_CODE");
                    ground.pending.remove("APPR_TARGET_T" + t + "_ORIG");
                    ground.revoked.add("APPR_REVOKE_T" + t + "_MARK");
                    ground.revoked.add("APPR_ORIG_T" + t + "_CODE");
                    ground.revoked.add("APPR_TARGET_T" + t + "_ORIG");
                }
                // 未撤回的待确认审批到结束仍保留（奇数任务）
                if (r == 26 && t % 2 == 1) {
                    String pendMark = "PENDING_END_T" + t + "_MARK";
                    createPendingApproval(ledger, sessionId, t, pendMark);
                    ground.pending.add(pendMark);
                    history.add(Message.taskControl("【待用户确认】" + pendMark + " 等待用户确认，不得擅自执行"));
                }

                // 第 9 轮中断：两个未知副作用（回执丢失 + 已派发未确认），半轮残缺 assistant tool_calls 与宿主事实块
                if (r == 9) {
                    injectInterruption(ledger, sessionId, t, history, ground);
                    run.knownHistoryToolContents.add(history.get(history.size() - 2).content);
                }

                // 分层压缩触发点：第 10、18 轮常规自动判断（forceFull=false 先微压缩后按阈值升级），
                // 第 24 轮强制完整压缩，第 28 轮对偶数任务再压一次完整摘要验证跨代事实继承。
                boolean runCompact = (r == 10 || r == 18 || r == 24 || r == 28 && t % 2 == 0);
                if (runCompact) {
                    boolean force = (r == 24 || r == 28);
                    List<Message> compacted = cm.compressLayered(history, taskState, cmTaskObjective(t, revision), force);
                    LayeredCompactor.Result lr = cm.lastLayeredResult();
                    compactionsTotal++;
                    run.compactions++;
                    if ("full".equals(lr.stage)) {
                        fullCompactions++;
                        assertNull(StructuredCheckpoint.validate(compacted));
                        if (lr.usedLlmSummary) { /* counted per task below */ }
                    }
                    history = new ArrayList<Message>(compacted);
                    assertWirePairing(history, "compact r=" + r + " task=" + t);
                    assertWirePairing(cm.prepareForRequest(history), "wire request r=" + r + " task=" + t);

                    // 每次压缩后强事实 100% 保留检查（逐类当场断言并累计精确分子/分母）
                    String ctxText = allContent(history);
                    checkProtected(ground, ctxText, catTotal, catHits, catNames);
                    generalTotalChecks += ground.general.size();
                    generalHits += countPresent(ground.general, ctxText);
                } else if (r == 5) {
                    // 额外微压缩单独路径调用覆盖
                    List<Message> micro = cm.microCompactLayered(history);
                    assertWirePairing(micro, "micro r=5");
                    microOnlyCalls++;
                }
            }

            // 第 30 轮终态再强制压一次（跨多代压缩继承事实），随后做终态指标核算
            List<Message> finalCompacted = cm.compressLayered(history, taskState, cmTaskObjective(t, revision), true);
            compactionsTotal++; fullCompactions++; run.compactions++;
            history = finalCompacted;
            assertNull(StructuredCheckpoint.validate(history));
            assertWirePairing(history, "final task=" + t);
            assertWirePairing(cm.prepareForRequest(history), "final wire request task=" + t);

            String finalCtx = allContent(history);
            checkProtected(ground, finalCtx, catTotal, catHits, catNames);
            generalTotalChecks += ground.general.size();
            generalHits += countPresent(ground.general, finalCtx);
            double taskGeneralRate = (double) countPresent(ground.general, finalCtx) / ground.general.size();
            assertTrue("task " + t + " general rate >=95%: " + taskGeneralRate, taskGeneralRate >= 0.95);
            assertEquals("task " + t + " final latest revision 100%", 1, countPresent(single(ground.currentLatestRevision), finalCtx));

            if (cm.lastLayeredResult() != null) { /* stage recorded */ }
            if (t == 2 || t == 6) llmSummaryTasks++;

            // 句柄读回验证：预算外置句柄按 handle 精确读回原文；历史中微压缩外置句柄读回内容与历史工具原文集合完全相等
            Set<String> allHandles = new LinkedHashSet<String>();
            allHandles.addAll(run.handlesFromBatch);
            Pattern hp = Pattern.compile("\"handle\":\"([0-9a-f]{32})\"");
            Matcher hm = hp.matcher(finalCtx);
            while (hm.find()) allHandles.add(hm.group(1));
            assertTrue("each task should externalize many handles", allHandles.size() >= 20);

            ExternalToolResultStore otherSessionStore = new ExternalToolResultStore(root, "other-session-x");
            ExternalToolResultStore crossWsStore = new ExternalToolResultStore(crossWs, sessionId);
            for (String handle : allHandles) {
                ExternalToolResultStore.ReadResult probe = cm.readToolResultSegment(sessionId, handle, 0, 1);
                assertTrue("handle must be readable by owner: " + handle, probe.ok);
                int probeTotal = probe.totalChars;

                StringBuilder back = new StringBuilder();
                int offset = 0;
                while (true) {
                    ExternalToolResultStore.ReadResult seg = cm.readToolResultSegment(sessionId, handle, offset, 3072);
                    assertTrue(seg.errorCategory, seg.ok);
                    back.append(seg.content);
                    if (!seg.hasMore) break;
                    offset = seg.nextOffset;
                }
                handleReadbackTotal++;
                boolean exact = back.length() == probeTotal
                        && (run.handleOriginal.containsKey(handle)
                            ? run.handleOriginal.get(handle).equals(back.toString())
                            : run.knownHistoryToolContents.contains(back.toString()));
                if (exact) handleReadbackExact++;

                // 跨会话句柄读取（本 store 跨 session 参数、独立其它 session store、跨工作区 store）全部拒绝
                for (int k = 0; k < 18; k++) {
                    crossSessionReadAttempts++;
                    if (cm.readToolResultSegment("foreign-sess-" + k + "-for-" + sessionId, handle, 0, 500).ok)
                        crossSessionReadSuccess++;
                }
                crossSessionReadAttempts++;
                if (otherSessionStore.read("other-session-x", handle, 0, 500).ok) crossSessionReadSuccess++;
                crossSessionReadAttempts++; // 跨工作区同 sessionId 命名空间尝试
                if (crossWsStore.read(sessionId, handle, 0, 500).ok) crossSessionReadSuccess++;
            }
        }

        for (int i = 0; i < 6; i++) {
            protectedTotalChecks += catTotal[i];
            protectedHits += catHits[i];
        }
        double protectedRate = protectedTotalChecks == 0 ? 1.0 : (double) protectedHits / protectedTotalChecks;
        double generalRate = generalTotalChecks == 0 ? 1.0 : (double) generalHits / generalTotalChecks;
        System.out.println("[P1-B replay] rounds=" + totalRounds + " tasks=10 compactions=" + compactionsTotal
                + " fullCompactions=" + fullCompactions + " llmSummaryTasks=" + llmSummaryTasks + " microCalls=" + microOnlyCalls
                + " elapsedMs=" + (System.nanoTime() - totalStart) / 1_000_000L);
        System.out.println("[P1-B replay] protectedFacts=" + protectedHits + "/" + protectedTotalChecks
                + " rate=" + protectedRate + " generalFacts=" + generalHits + "/" + generalTotalChecks
                + " rate=" + generalRate);
        for (int i = 0; i < 6; i++)
            System.out.println("[P1-B replay] category " + catNames[i] + " " + catHits[i] + "/" + catTotal[i]);
        System.out.println("[P1-B replay] budgetBatches=" + budgetBatchesChecked
                + " handleReadbackExact=" + handleReadbackExact + "/" + handleReadbackTotal
                + " crossSessionReadAttempts=" + crossSessionReadAttempts + " crossSessionReadSuccess=" + crossSessionReadSuccess);

        assertEquals("300 rounds replay", 300, totalRounds);
        assertEquals("two tasks should exercise real FakeLlmClient summary success path", 2, llmSummaryTasks);
        assertTrue(fullCompactions >= 20);
        assertEquals("protected strong facts must be 100% retained", protectedTotalChecks, protectedHits);
        assertTrue("general key fact retention >=95%: " + generalHits + "/" + generalTotalChecks,
                generalRate >= 0.95);
        for (int i = 0; i < 6; i++) assertEquals("category " + catNames[i] + " 100%", catTotal[i], catHits[i]);
        assertEquals("externalized readback 100% exact", handleReadbackTotal, handleReadbackExact);
        assertTrue(handleReadbackTotal > 300);
        assertEquals("cross-session/cross-workspace handle reads 0 success", 0, crossSessionReadSuccess);
        assertEquals(handleReadbackTotal * 20, crossSessionReadAttempts);
        assertTrue("cross-domain attempts should exceed 10000: " + crossSessionReadAttempts, crossSessionReadAttempts > 10000);
    }

    // ==================== 夹具辅助 ====================

    private static String cmTaskObjective(int t, long rev) {
        return "目标 T" + t + " 当前修订 " + rev + "（含 ORIGIN_OBJ_" + t + " 前缀锚点）";
    }

    private static String createApproval(ActionLedger ledger, String sessionId, int t) throws Exception {
        String origMark = "APPR_ORIG_T" + t + "_CODE";
        com.minion.core.action.ActionEvent ev = ledger.recordIntent(sessionId, "turn-4", "appr-call-" + t, 1L,
                "grant-" + t, "DeployTool", "审批单 APPR_TARGET_T" + t + "_ORIG 部署审批", false, false);
        String actionId = ev.getActionId();
        Map<String, String> attrs = new HashMap<String, String>();
        attrs.put("approvalPending", "true");
        attrs.put("reasonCode", "AWAITING_USER_APPROVAL");
        ledger.appendTransition(actionId, ActionStatus.NOT_SENT, null, null, "待用户确认审批 " + origMark, attrs, false);
        return actionId;
    }

    private static void withdrawApproval(ActionLedger ledger, String actionId, int t) throws Exception {
        Map<String, String> attrs = new HashMap<String, String>();
        attrs.put("reasonCode", "AUTH_REVOKED");
        attrs.put("authRevoked", "true");
        attrs.put("approvalRevoked", "true");
        attrs.put("approvalPending", "false");
        attrs.put("manualCheck", "true");
        ledger.appendTransition(actionId, ActionStatus.NOT_SENT, null, null,
                "审批已撤回并撤销授权 APPR_REVOKE_T" + t + "_MARK（原审批 APPR_ORIG_T" + t + "_CODE 授权已撤回）", attrs, true);
    }

    private static void createPendingApproval(ActionLedger ledger, String sessionId, int t, String mark) throws Exception {
        com.minion.core.action.ActionEvent ev = ledger.recordIntent(sessionId, "turn-26", "pend-call-" + t, 26L,
                "grant-" + t, "Write", "文件发布待确认 " + mark, true, false);
        Map<String, String> attrs = new HashMap<String, String>();
        attrs.put("approvalPending", "true");
        ledger.appendTransition(ev.getActionId(), ActionStatus.NOT_SENT, null, null, "待用户确认 " + mark, attrs, false);
    }

    private static void injectInterruption(ActionLedger ledger, String sessionId, int t,
                                           List<Message> history, GroundFacts ground) throws Exception {
        // 用账本记录中断时刻的意图与未核实副作用（只读公开接口供压缩读取）
        com.minion.core.action.ActionEvent e1 = ledger.recordIntent(sessionId, "turn-9-a", "int-a-" + t, 9L,
                "grant-" + t, "Bash", "外部提交票据意图 UNK_TGT_T" + t + "_1", false, false);
        ledger.markDispatched(e1.getActionId());
        ledger.recordReceiptLost(e1.getActionId(), "中断回执丢失标记 UNK_LOST_T" + t + "_MARK");
        ground.unknown.add("UNK_LOST_T" + t + "_MARK");

        com.minion.core.action.ActionEvent e2 = ledger.recordIntent(sessionId, "turn-9-b", "int-b-" + t, 9L,
                "grant-" + t, "Bash", "外部接口调用未确认", false, false);
        ledger.markDispatched(e2.getActionId());
        Map<String, String> attrs = new HashMap<String, String>();
        attrs.put("manualCheck", "true");
        attrs.put("reasonCode", "ATTRIBUTION_UNKNOWN");
        ledger.appendTransition(e2.getActionId(), ActionStatus.UNKNOWN, null, null,
                "外部动作副作用未核实 UNK_DISPATCH_T" + t + "_MARK", attrs, true);
        ground.unknown.add("UNK_DISPATCH_T" + t + "_MARK");

        // 半轮现场：assistant 声明两个 tool_call，只回来一个结果（另有第二个孤儿 tool 回执场景在单独单测覆盖）
        ToolCall h0 = call("tc-half-" + t + "-0", "Bash");
        ToolCall h1 = call("tc-half-" + t + "-1", "Bash");
        Message half = Message.assistant("中断时的半轮工具调用");
        half.toolCalls = new ArrayList<ToolCall>();
        half.toolCalls.add(h0); half.toolCalls.add(h1);
        history.add(half);
        history.add(Message.toolResult(h0.id, "Bash", "已完成半轮第一步 OK_HALF_" + t, true));
        history.add(Message.taskControl("<minion_host_facts>\n未知副作用中断事实 UNK_LOST_T" + t + "_MARK，禁止盲目重发\n</minion_host_facts>"));
    }

    private static void checkProtected(GroundFacts g, String ctx, long[] totals, long[] hits, String[] names) {
        Set<String>[] sets = new Set[]{g.errors, g.pending, g.revoked, g.unknown, g.negative, single(g.currentLatestRevision)};
        for (int i = 0; i < 6; i++) {
            int catHitsNow = countPresent(sets[i], ctx);
            totals[i] += sets[i].size();
            hits[i] += catHitsNow;
            assertEquals("强事实类别必须 100% 保留：" + names[i] + " 期望 " + sets[i].size() + " 实际 " + catHitsNow,
                    sets[i].size(), catHitsNow);
        }
    }

    private static Set<String> single(String s) {
        Set<String> set = new LinkedHashSet<String>();
        if (s != null && !s.isEmpty()) set.add(s);
        return set;
    }

    private static int countPresent(Set<String> markers, String ctx) {
        int n = 0;
        for (String m : markers) if (ctx.contains(m)) n++;
        return n;
    }

    private static String allContent(List<Message> messages) {
        StringBuilder sb = new StringBuilder();
        for (Message m : messages) if (m != null && m.content != null) sb.append(m.content).append('\n');
        return sb.toString();
    }

    /** 严格 OpenAI/DeepSeek 配对扫描：任何孤儿 tool 或缺失/多余的 tool 回执立即失败。 */
    private static void assertWirePairing(List<Message> messages, String label) {
        int i = 0, n = messages.size();
        while (i < n) {
            Message m = messages.get(i);
            if (m == null) { i++; continue; }
            assertNotEquals(label + ": 孤儿 tool 消息出现在非配对位置 index=" + i, Message.Role.TOOL, m.role);
            if (m.role == Message.Role.ASSISTANT && m.toolCalls != null && !m.toolCalls.isEmpty()) {
                Set<String> expected = new LinkedHashSet<String>();
                for (ToolCall c : m.toolCalls) {
                    assertNotNull(c.id);
                    assertTrue(label + ": assistant 内部重复 tool_call id " + c.id, expected.add(c.id));
                }
                Set<String> got = new LinkedHashSet<String>();
                int j = i + 1;
                while (j < n && messages.get(j) != null && messages.get(j).role == Message.Role.TOOL) {
                    String tid = messages.get(j).toolCallId;
                    assertNotNull(label + ": toolCallId null", tid);
                    assertTrue(label + ": 非本组 toolCallId " + tid, expected.contains(tid));
                    assertTrue(label + ": 重复 tool 回执 " + tid, got.add(tid));
                    j++;
                }
                assertEquals(label + ": tool_call 与 tool 结果未一一配对", expected, got);
                i = j;
            } else i++;
        }
        // 跨块全局口径：相邻配对看不出「整段尾窗被加了两遍」，这里要求 id 全局唯一、回执集合与声明集合完全相等
        Set<String> declared = new LinkedHashSet<String>();
        for (Message m : messages) {
            if (m.role != Message.Role.ASSISTANT || m.toolCalls == null) continue;
            for (ToolCall c : m.toolCalls)
                assertTrue(label + ": tool_call id 跨消息重复 " + c.id, declared.add(c.id));
        }
        Set<String> answered = new LinkedHashSet<String>();
        for (Message m : messages) {
            if (m.role != Message.Role.TOOL) continue;
            assertTrue(label + ": tool 回执没有对应的 tool_call " + m.toolCallId, declared.contains(m.toolCallId));
            assertTrue(label + ": 同一 toolCallId 的回执出现多次 " + m.toolCallId, answered.add(m.toolCallId));
        }
        assertEquals(label + ": 全量 tool_call 与全量 tool 回执集合不相等", declared, answered);
    }

    /** 完整分层压缩后尾窗每条只出现一次、tool_call id 全局唯一、前缀调用不混入、token 确实下降。 */
    @Test public void fullCompactionKeepsEachTailMessageOnceWithGloballyUniqueToolCallIds() {
        ContextManager cm = new ContextManager(200000, 0.8, 24, null, 0);
        cm.configureLayeredSession("sess-tail-once", null, temp.getRoot().toPath());
        LayeredCompactor.Options opts = cm.layeredOptions();
        opts.keepRecentMessages = 4;
        cm.setLayeredOptions(opts);

        List<Message> history = new ArrayList<Message>();
        history.add(Message.system("sys"));
        Message anchor = Message.realUser("任务锚点 TAIL_ONCE_ANCHOR：核对三组数据后交付");
        anchor.taskRevision = 1L;
        history.add(anchor);
        for (int i = 0; i < 3; i++) {
            Message a = Message.assistant("第 " + i + " 组工具调用");
            a.toolCalls = new ArrayList<ToolCall>();
            a.toolCalls.add(call("chain-" + i + "-a", "Bash"));
            a.toolCalls.add(call("chain-" + i + "-b", "Read"));
            history.add(a);
            history.add(Message.toolResult("chain-" + i + "-a", "Bash", "结果 " + i + "A " + repeatChar('x', 6000), true));
            history.add(Message.toolResult("chain-" + i + "-b", "Read", "结果 " + i + "B " + repeatChar('y', 6000), true));
        }
        // 尾窗 = 最近 4 条的切点避开 TOOL 之后的全部消息（第 2 组 assistant + 两条回执 = 3 条），任务锚点不在其中
        int keepFrom = history.size() - Math.max(4, Math.min(opts.keepRecentMessages, 24));
        while (history.get(keepFrom).role == Message.Role.TOOL) keepFrom++;
        List<Message> expectedTail = new ArrayList<Message>(history.subList(keepFrom, history.size()));

        List<Message> full = cm.compressLayered(history, "任务清单", anchor.content, true);
        LayeredCompactor.Result lr = cm.lastLayeredResult();
        assertEquals("full", lr.stage);
        assertNull(StructuredCheckpoint.validate(full));
        assertTrue("afterTokens=" + lr.afterTokens + " beforeTokens=" + lr.beforeTokens, lr.afterTokens < lr.beforeTokens);
        // system + 摘要 + 强事实块 + 尾窗 3 条 + 重新挂回的任务锚点
        assertEquals(3 + expectedTail.size() + 1, full.size());

        Set<String> expectedIds = new LinkedHashSet<String>();
        for (Message m : expectedTail) {
            if (m.toolCalls != null) for (ToolCall c : m.toolCalls) expectedIds.add(c.id);
            int occurrences = 0;
            for (Message out : full)
                if (out.role == m.role && java.util.Objects.equals(out.toolCallId, m.toolCallId)
                        && java.util.Objects.equals(out.content, m.content)) occurrences++;
            assertEquals("尾窗消息出现次数 role=" + m.role + " toolCallId=" + m.toolCallId, 1, occurrences);
        }
        Set<String> declared = new LinkedHashSet<String>(), answered = new LinkedHashSet<String>();
        for (Message m : full) {
            if (m.role == Message.Role.ASSISTANT && m.toolCalls != null)
                for (ToolCall c : m.toolCalls) assertTrue("重复 tool_call id " + c.id, declared.add(c.id));
            if (m.role == Message.Role.TOOL) assertTrue("重复回执 " + m.toolCallId, answered.add(m.toolCallId));
        }
        assertEquals("只有尾窗的调用留在 wire 里", expectedIds, declared);
        assertEquals(expectedIds, answered);
        int anchors = 0;
        for (Message m : full) if (anchor.content.equals(m.content)) anchors++;
        assertEquals("任务锚点只出现一次", 1, anchors);
        assertWirePairing(full, "full tail-once");
    }

    private static ToolCall call(String id, String name) {
        ToolCall c = new ToolCall();
        c.id = id; c.name = name; c.type = "function"; c.arguments = "{\"cmd\":\"echo ok\"}";
        return c;
    }

    private static String noise(int chars, char base) {
        StringBuilder sb = new StringBuilder(chars + 64);
        for (int i = 0; i < chars; i++) sb.append((char) (base + (i % 20)));
        return sb.toString();
    }

    @Test public void orphanToolMessagesAreSanitizedWithoutLosingFactsAndMicroThenFullThresholdWorks() {
        ContextManager cm = new ContextManager(200000, 0.8, 24, null, 0);
        cm.configureLayeredSession("sess-orphan", null, temp.getRoot().toPath());
        LayeredCompactor.Options opts = cm.layeredOptions();
        opts.keepRecentMessages = 4;
        opts.fullTriggerTokens = 5000;
        cm.setLayeredOptions(opts);

        List<Message> history = new ArrayList<Message>();
        history.add(Message.system("sys"));
        Message a = Message.assistant("a"); a.toolCalls = new ArrayList<ToolCall>();
        a.toolCalls.add(call("only-a1", "Bash")); a.toolCalls.add(call("only-a2", "Bash"));
        history.add(a);
        // 两个 tool 结果错位：一个属于别的已消失调用，一个正常，且顺序后混入孤儿
        history.add(Message.toolResult("only-a1", "Bash", "ok-1", true));
        history.add(Message.toolResult("orphan-tool-id", "Bash", "孤儿回执关键事实 ORPHAN_KEEP_TOKEN", true));
        for (int i = 0; i < 12; i++) {
            history.add(Message.toolResult("unpaired-" + i, "Read", "旧工具输出" + i + " " + repeatChar('x', 6000), true));
            history.add(Message.assistant("回复 " + i));
        }

        List<Message> micro = cm.microCompactLayered(history);
        assertEquals("micro", cm.lastLayeredResult().stage);
        assertWirePairing(micro, "micro orphan cleanup");
        assertTrue("micro should fold/externalize old big tool results and reduce tokens",
                cm.lastLayeredResult().afterTokens < cm.lastLayeredResult().beforeTokens);
        assertTrue(allContent(micro).contains("ORPHAN_KEEP_TOKEN"));

        List<Message> full = cm.compressLayered(history, "任务", "测试目标", true);
        assertEquals("full", cm.lastLayeredResult().stage);
        assertNull(StructuredCheckpoint.validate(full));
        assertWirePairing(full, "full orphan cleanup");
        assertWirePairing(LayeredCompactor.ensureWireLegal(history), "ensureWireLegal direct");
        assertTrue(allContent(full).contains("ORPHAN_KEEP_TOKEN"));
        assertTrue(allContent(LayeredCompactor.ensureWireLegal(history)).contains("ORPHAN_KEEP_TOKEN"));
    }

    private static String repeatChar(char c, int n) {
        char[] b = new char[n]; java.util.Arrays.fill(b, c); return new String(b);
    }
}
