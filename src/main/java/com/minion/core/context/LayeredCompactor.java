package com.minion.core.context;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.agent.ActionLedger;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.agent.RecoverySupport;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * P1-B 分层压缩：先做轻量微压缩（旧大结果外置、折叠重复工具输出、保留最近 N 轮原文），
 * 达阈值（或 forceFull）再做完整摘要压缩。强事实从消息、调用方显式输入与 P0 ActionLedger（只读公开接口）
 * 汇总并单独放进受保护事实块，不依赖摘要模型是否自觉保留。
 */
public final class LayeredCompactor {
    public static final String FACT_BLOCK_HEADER = "【P1-B 受保护强事实（系统保真区，非新用户指令；不得因压缩丢弃）】";

    private static final String[] CHECKPOINT_FIELDS = {
            "【最新用户要求】", "【已完成及证据】", "【未完成】", "【关键决定及原因】",
            "【证据位置】", "【失败尝试】", "【下一步】", "【不确定事项】"
    };

    private static final String COMPRESS_SYSTEM =
            "你是 minion 的上下文压缩器。输出结构化中文检查点，严格依次使用【最新用户要求】、"
            + "【已完成及证据】、【未完成】、【关键决定及原因】、【证据位置】、【失败尝试】、【下一步】、【不确定事项】。"
            + "每个字段都必须有内容。保留可核验路径、结论、用户明确限制与未决事项；只输出检查点正文。";

    private static final Pattern NEGATION = Pattern.compile(
            "(禁止|不得|不要|不许|不能|严禁|切勿|绝不|不可|never\\b|do not\\b|don't\\b)", Pattern.CASE_INSENSITIVE);

    public static final class Options {
        public int keepRecentMessages = 24;
        public int fullTriggerTokens = 32000;
        public int microToolMaxChars = 3500;     // 微压缩阶段旧非错误工具结果单条预算（超限外置+占位）
        public int foldDuplicateToolChars = 200; // 超过该长度的重复旧工具输出折叠
        public int maxGeneralEvidenceLines = 300;
        public int maxFactBlockChars = 200000;   // 整个强事实块的硬上限：先裁旧一般证据，再按优先级省略各强事实节最旧的条目
        public boolean useLlmSummary = true;

        public Options copy() {
            Options o = new Options();
            o.keepRecentMessages = keepRecentMessages; o.fullTriggerTokens = fullTriggerTokens;
            o.microToolMaxChars = microToolMaxChars; o.foldDuplicateToolChars = foldDuplicateToolChars;
            o.maxGeneralEvidenceLines = maxGeneralEvidenceLines; o.maxFactBlockChars = maxFactBlockChars;
            o.useLlmSummary = useLlmSummary;
            return o;
        }
    }

    /** 调用方可直接注入的强事实（如界面/确认门收集的待确认审批），与自动抽取合并。
     *  以 {@link #CURRENT_STATE_MARK} 开头的条目是「压缩这一刻的现状」（权限模式、在等的确认），
     *  每次压缩按现状重写，不从上一代强事实块继承。 */
    public static final class LayeredFacts {
        public final Set<String> errors = new LinkedHashSet<String>();
        public final Set<String> pendingApprovals = new LinkedHashSet<String>();
        public final Set<String> unknownSideEffects = new LinkedHashSet<String>();
        public final Set<String> revokedAuthorizations = new LinkedHashSet<String>();
        public final Set<String> negativeConstraints = new LinkedHashSet<String>();
        public String latestUserRevision = "";

        public void mergeFrom(LayeredFacts other) {
            if (other == null) return;
            errors.addAll(other.errors);
            pendingApprovals.addAll(other.pendingApprovals);
            unknownSideEffects.addAll(other.unknownSideEffects);
            revokedAuthorizations.addAll(other.revokedAuthorizations);
            negativeConstraints.addAll(other.negativeConstraints);
            if (latestUserRevision == null || latestUserRevision.isEmpty()) latestUserRevision = other.latestUserRevision;
        }
    }

    /** 强事实里「当前状态」行的前缀：下一代压缩读到带这个前缀的行直接丢弃，由生产来源按现状重新给。 */
    public static final String CURRENT_STATE_MARK = "[当前状态]";

    public static final class Result {
        public List<Message> messages = new ArrayList<Message>();
        public String stage = "micro";           // micro | full
        public int compressedPrefixCount;
        public int beforeTokens, afterTokens;
        public int externalizedOldResults, foldedDuplicates;
        public int factCountsErrors, factCountsPending, factCountsUnknown, factCountsRevoked, factCountsNegative;
        public boolean usedLlmSummary;
    }

    private final LlmClient llm;
    private final ActionLedger ledger;            // 仅调用 latestByActionId / eventsForSession 公开只读接口
    private final String sessionId;
    private final ExternalToolResultStore store;  // 可空：无外置存储时退回首尾折叠

    public LayeredCompactor(LlmClient llm, ActionLedger ledger, String sessionId, ExternalToolResultStore store) {
        this.llm = llm; this.ledger = ledger;
        this.sessionId = sessionId == null ? "" : sessionId;
        this.store = store;
    }

    public Result microCompact(List<Message> input, Options options) {
        Options opts = options == null ? new Options() : options;
        Result r = new Result();
        r.stage = "micro";
        r.beforeTokens = TokenCounter.estimateMessages(input);
        List<Message> prepared = microPass(input, opts, r);
        // 微压缩不删链：仍做一次配对清洗以保证即使上游历史带半轮也不会产出孤儿 tool
        r.messages = ensureWireLegal(prepared);
        r.afterTokens = TokenCounter.estimateMessages(r.messages);
        r.compressedPrefixCount = Math.max(0, input.size() - r.messages.size());
        return r;
    }

    public Result compact(List<Message> input, Options options, LayeredFacts extraFacts,
                          String taskState, String objective, boolean forceFull) {
        Options opts = options == null ? new Options() : options;
        List<Message> source = input == null ? Collections.<Message>emptyList() : input;
        Result micro = new Result();
        micro.beforeTokens = TokenCounter.estimateMessages(source);
        List<Message> microMessages = microPass(source, opts, micro);

        FactBundle facts = collectFacts(source, extraFacts);
        facts.generalEvidence.addAll(extractGeneralEvidence(source, opts));
        if (facts.generalEvidence.size() > opts.maxGeneralEvidenceLines) {
            List<String> all = new ArrayList<String>(facts.generalEvidence);
            facts.generalEvidence.clear();
            facts.generalEvidence.addAll(all.subList(all.size() - opts.maxGeneralEvidenceLines, all.size()));
        }

        int microTokens = TokenCounter.estimateMessages(microMessages);
        boolean full = forceFull || microTokens >= opts.fullTriggerTokens;

        Result out = micro;
        if (!full) {
            // 微压缩不删消息。上一代的强事实块已并入 facts，这里换成新的一份；控制块紧跟 system / 摘要，
            // 其余消息次序不动（首条用户指令的位置不变，控制块也不充当新的用户要求）
            List<Message> kept = new ArrayList<Message>();
            boolean hasSummary = false;
            for (Message m : microMessages) {
                if (m.content != null && m.content.startsWith(FACT_BLOCK_HEADER)) continue;
                if (m.summary) hasSummary = true;
                kept.add(m);
            }
            int systemCount = 0;
            while (systemCount < kept.size() && kept.get(systemCount).role == Message.Role.SYSTEM) systemCount++;
            int at = systemCount;
            while (at < kept.size() && kept.get(at).summary) at++;
            kept.add(at, renderFactBlock(facts, opts));
            if (!hasSummary) kept.add(systemCount, buildSummaryMessage(
                    microSummary(facts, micro.externalizedOldResults + micro.foldedDuplicates, latestUserText(facts, objective, source)),
                    objective, latestUserText(facts, objective, source)));
            out.messages = ensureWireLegal(kept);
            restoreLatestUserInstance(out.messages, source);
            out.stage = "micro";
            out.compressedPrefixCount = 0;
            out.afterTokens = TokenCounter.estimateMessages(out.messages);
            fillCounts(out, facts);
            return out;
        }

        // 完整摘要：切出压缩前缀与最近保留尾窗（切点避开 TOOL，保证不主动切断链）
        int keepCount = Math.max(4, Math.min(opts.keepRecentMessages, 24));
        int keepFrom = chainSafeKeepFrom(source, keepCount);
        List<Message> systemMessages = new ArrayList<Message>();
        List<Message> prefixToSummarize = new ArrayList<Message>();
        List<Message> protectedKeep = new ArrayList<Message>(); // 宿主事实块、显式 pinned 保持原文
        for (int i = 0; i < source.size(); i++) {
            Message m = source.get(i);
            if (m.role == Message.Role.SYSTEM) { systemMessages.add(m); continue; }
            if (m.pinned || (m.content != null && m.content.contains(RecoverySupport.HOST_FACTS_BEGIN))) {
                protectedKeep.add(m); continue;
            }
            if (m.summary || SkillResidency.isSkill(m) || SkillResidency.isReference(m)) continue;
            if (i < keepFrom) prefixToSummarize.add(m);
        }
        List<Message> tail = new ArrayList<Message>();
        for (int i = keepFrom; i < source.size(); i++) {
            Message m = source.get(i);
            if (m.role == Message.Role.SYSTEM || m.summary || m.pinned || SkillResidency.isSkill(m) || SkillResidency.isReference(m))
                continue;
            if (m.content != null && m.content.contains(RecoverySupport.HOST_FACTS_BEGIN)) continue; // 已在 protectedKeep
            tail.add(m);
        }

        String latest = latestUserText(facts, objective, source);
        Message summaryMessage = null;
        if (opts.useLlmSummary && llm != null && !prefixToSummarize.isEmpty()) {
            String candidate = tryLlmSummary(prefixToSummarize, objective, latest, taskState);
            if (candidate != null) {
                Message built = buildSummaryMessage(candidate, objective, latest);
                if (StructuredCheckpoint.validate(Collections.singletonList(built)) == null) {
                    summaryMessage = built; out.usedLlmSummary = true;
                }
            }
        }
        if (summaryMessage == null)
            summaryMessage = buildSummaryMessage(localSummary(facts, prefixToSummarize, objective, latest), objective, latest);

        Message factBlock = renderFactBlock(facts, opts);

        List<Message> assembled = new ArrayList<Message>();
        for (Message s : systemMessages) assembled.add(s);
        assembled.add(summaryMessage);
        assembled.add(factBlock);
        for (Message p : protectedKeep) if (!assembled.contains(p)) assembled.add(p);

        Message latestUserMsg = lastUserMessage(source);
        if (latestUserMsg != null) {
            boolean present = false;
            for (Message t : tail) if (sameMessage(t, latestUserMsg)) present = true;
            if (!present) tail.add(0, latestUserMsg);
        }
        assembled.addAll(tail);

        List<Message> legal = ensureWireLegal(assembled);
        restoreLatestUserInstance(legal, source);
        out.messages = legal;
        out.stage = "full";
        out.compressedPrefixCount = keepFrom;
        out.afterTokens = TokenCounter.estimateMessages(legal);
        fillCounts(out, facts);
        return out;
    }

    // ==================== 微压缩主步骤 ====================

    private List<Message> microPass(List<Message> source, Options opts, Result stats) {
        List<Message> out = new ArrayList<Message>();
        int keepCount = Math.max(1, opts.keepRecentMessages);
        int keepFrom = chainSafeKeepFrom(source, keepCount);

        List<Integer> oldToolIndices = new ArrayList<Integer>();
        Map<String, Integer> seenHash = new HashMap<String, Integer>();
        for (int i = 0; i < source.size(); i++) {
            Message m = source.get(i);
            if (m.role == Message.Role.SYSTEM || m.summary || m.pinned || SkillResidency.isSkill(m) || SkillResidency.isReference(m)) {
                out.add(m); continue;
            }
            Message copy = m.copyForRequest();
            if (m.toolCalls != null) {
                List<ToolCall> calls = new ArrayList<ToolCall>();
                for (ToolCall c : m.toolCalls) {
                    ToolCall cc = new ToolCall(); cc.id = c.id; cc.name = c.name; cc.type = c.type; cc.arguments = c.arguments;
                    calls.add(cc);
                }
                copy.toolCalls = calls;
            }
            if (i < keepFrom && m.role == Message.Role.TOOL && !Boolean.FALSE.equals(m.toolSucceeded)) {
                String text = copy.content == null ? "" : copy.content;
                // 已是带句柄的预算外置回执占位：正文本身已有界且原文已在盘上，不重复外置
                if (ToolBudgetPolicy.parseReceipt(text) != null) { out.add(copy); continue; }
                String key = String.valueOf(m.name) + ':' + text.length() + ':' + text.hashCode();
                Integer firstAt = seenHash.get(key);
                if (text.length() >= opts.foldDuplicateToolChars && firstAt != null) {
                    copy.content = "[重复工具输出已折叠：与较早同源输出重复（长度 " + text.length() + " 字符）；错误与关键结论见强事实区]";
                    stats.foldedDuplicates++;
                } else {
                    seenHash.put(key, i);
                    if (text.length() > opts.microToolMaxChars) oldToolIndices.add(i);
                }
            }
            out.add(copy);
        }

        if (!oldToolIndices.isEmpty()) {
            List<ToolBudgetPolicy.ToolOutputItem> items = new ArrayList<ToolBudgetPolicy.ToolOutputItem>();
            for (int idx : oldToolIndices) {
                Message m = source.get(idx);
                items.add(new ToolBudgetPolicy.ToolOutputItem(m.toolCallId, m.name, m.content, m.toolSucceeded, null));
            }
            ToolBudgetPolicy p = new ToolBudgetPolicy();
            p.enabled = true;
            p.singleMaxChars = Math.max(512, opts.microToolMaxChars);
            p.batchMaxChars = Math.max(200000, p.singleMaxChars * (items.size() + 1));
            p.externalizeEnabled = store != null;
            ToolBudgetPolicy.BudgetedBatch b = p.apply(items, store, "estimated", "microcompact");
            for (int k = 0; k < oldToolIndices.size(); k++) {
                Message target = out.get(oldToolIndices.get(k));
                target.content = b.contents.get(k);
                if (b.receipts.get(k).truncated) stats.externalizedOldResults++;
            }
        }

        // 旧 assistant 长思考微压缩（正文保留）
        for (int i = 0; i < Math.min(keepFrom, out.size()); i++) {
            Message m = out.get(i);
            if (m.role == Message.Role.ASSISTANT && m.reasoningContent != null && m.reasoningContent.length() > 1200)
                m.reasoningContent = headTail(m.reasoningContent, 1200);
        }
        return out;
    }

    private static int chainSafeKeepFrom(List<Message> source, int keepCount) {
        int keepFrom = Math.max(0, source.size() - keepCount);
        // 起点不能是 TOOL（否则保留区首条是孤儿 tool 消息）
        while (keepFrom > 0 && keepFrom < source.size() && source.get(keepFrom).role == Message.Role.TOOL) keepFrom++;
        if (keepFrom >= source.size() && source.size() > 0) {
            // 全是 TOOL 或极端边界：退回 1 条链起点（向前找非 TOOL）
            keepFrom = Math.max(0, source.size() - keepCount);
            while (keepFrom > 0 && source.get(keepFrom).role == Message.Role.TOOL) keepFrom--;
        }
        return keepFrom;
    }

    // ==================== 强事实抽取（ActionLedger 只读） ====================

    private static final class FactBundle {
        final Set<String> errors = new LinkedHashSet<String>();
        final Set<String> pending = new LinkedHashSet<String>();
        final Set<String> unknown = new LinkedHashSet<String>();
        final Set<String> revoked = new LinkedHashSet<String>();
        final Set<String> negative = new LinkedHashSet<String>();
        final Set<String> generalEvidence = new LinkedHashSet<String>();
        String latestRevision = "";
    }

    private FactBundle collectFacts(List<Message> source, LayeredFacts extra) {
        FactBundle f = new FactBundle();
        if (extra != null) {
            f.errors.addAll(sanitizeAll(extra.errors));
            f.pending.addAll(sanitizeAll(extra.pendingApprovals));
            f.unknown.addAll(sanitizeAll(extra.unknownSideEffects));
            f.revoked.addAll(sanitizeAll(extra.revokedAuthorizations));
            f.negative.addAll(sanitizeAll(extra.negativeConstraints));
            if (extra.latestUserRevision != null) f.latestRevision = extra.latestUserRevision;
            // 调用方直接给的最新修订不在历史消息里，其中的否定要求也要抽出来（下一代从块里读回时同样会抽）
            if (extra.latestUserRevision != null && !extra.latestUserRevision.isEmpty())
                f.negative.addAll(negativeClauses(extra.latestUserRevision));
        }

        Message lastUser = lastUserMessage(source);
        if ((f.latestRevision == null || f.latestRevision.isEmpty()) && lastUser != null)
            f.latestRevision = lastUser.content == null ? "" : lastUser.content;

        for (Message m : source) {
            String c = m.content;
            if (c == null || c.isEmpty()) continue;
            if (c.startsWith(FACT_BLOCK_HEADER)) { parsePriorFactBlock(c, f); continue; }
            if (Boolean.FALSE.equals(m.toolSucceeded)) {
                if (c.length() <= 4000) f.errors.add(c);
                else {
                    f.errors.add(headTail(c, 2000));
                    for (String line : c.split("\\r?\\n")) {
                        String l = line.trim();
                        if (l.isEmpty()) continue;
                        String low = l.toLowerCase(Locale.ROOT);
                        if (low.contains("error") || low.contains("exception") || low.contains("failed")
                                || l.contains("错误") || l.contains("失败")) f.errors.add(boundLine(l, 2000));
                    }
                }
            }
            if (m.isUserInstruction()) {
                for (String clause : c.split("[\\n。；;！？!?]+")) {
                    String s = clause.trim();
                    if (!s.isEmpty() && NEGATION.matcher(s).find()) f.negative.add(boundLine(s, 2000));
                }
            }
            for (String rawLine : c.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty()) continue;
                if (line.contains("PENDING_APPROVAL") || line.contains("approvalPending=true")
                        || line.contains("待用户确认") || line.contains("审批待确认"))
                    f.pending.add(boundLine(line, 2000));
                if (line.contains("AUTH_REVOKED") || line.contains("授权已撤回") || line.contains("审批已撤回")
                        || line.contains("已撤回授权") || line.contains("授权被撤销") || line.contains("审批撤回")
                        || line.contains("approvalRevoked=true") || line.contains("authRevoked=true"))
                    f.revoked.add(boundLine(line, 2000));
            }
        }

        if (ledger != null && !sessionId.isEmpty() && ledger.isEnabled()) {
            try {
                Map<String, ActionEvent> latestByAction = ledger.latestByActionId(sessionId);
                for (Map.Entry<String, ActionEvent> e : latestByAction.entrySet()) {
                    ActionEvent ev = e.getValue();
                    if (ev == null) continue;
                    Map<String, String> attrs = ev.getAttributes();
                    boolean revokedEvent = "AUTH_REVOKED".equals(attrs.get("reasonCode"))
                            || "true".equals(attrs.get("authRevoked")) || "true".equals(attrs.get("approvalRevoked"))
                            || "true".equals(attrs.get("grantRevoked"));
                    boolean pendingEvent = ("true".equals(attrs.get("approvalPending"))
                            || "true".equals(attrs.get("pendingApproval"))) && !revokedEvent;
                    String line = formatLedgerEvent(ev);
                    // 只读调用没有副作用可言：它的 UNKNOWN / 待人工核对不进「未知副作用」，写类与外部动作才进
                    boolean readOnlyCall = !revokedEvent && !pendingEvent && readOnlyCall(ev.getToolName(), ev.getTarget());
                    if (revokedEvent) f.revoked.add(line);
                    else if (pendingEvent) f.pending.add(line);
                    else if (!readOnlyCall && ev.getStatus() == ActionStatus.UNKNOWN) f.unknown.add(line);
                    else if (!readOnlyCall && ev.getStatus() == ActionStatus.NOT_SENT
                            && "true".equals(attrs.get("manualCheck"))) f.unknown.add(line);
                }
                // 撤回事件事后可能又有新状态，额外扫一次全量历史里带撤回标记的事件确保撤回事实永不漏
                for (ActionEvent ev : ledger.eventsForSession(sessionId)) {
                    if (ev == null) continue;
                    Map<String, String> attrs = ev.getAttributes();
                    if ("AUTH_REVOKED".equals(attrs.get("reasonCode")) || "true".equals(attrs.get("authRevoked"))
                            || "true".equals(attrs.get("approvalRevoked"))) f.revoked.add(formatLedgerEvent(ev));
                }
            } catch (IOException | RuntimeException ledgerError) {
                // 账本读取异常不阻断压缩：消息与显式 facts 通道仍生效，并记录一条未核实提示（不伪造无风险）
                f.unknown.add("ActionLedger 只读查询异常（未决外部动作状态以人工核对为准）: " + ledgerError.getMessage());
            }
        }
        return f;
    }

    private static void parsePriorFactBlock(String content, FactBundle f) {
        String body = content.substring(FACT_BLOCK_HEADER.length());
        List<String> titles = new ArrayList<String>();
        List<Integer> headStarts = new ArrayList<Integer>(), bodyStarts = new ArrayList<Integer>();
        java.util.regex.Matcher m = Pattern.compile("(?m)^§[^\\n]+\\n").matcher(body);
        while (m.find()) {
            titles.add(m.group().trim());
            headStarts.add(m.start());
            bodyStarts.add(m.end());
        }
        for (int i = 0; i < titles.size(); i++) {
            String title = titles.get(i);
            int end = i + 1 < titles.size() ? headStarts.get(i + 1) : body.length();
            String sectionBody = body.substring(bodyStarts.get(i), Math.max(bodyStarts.get(i), end));
            if (title.startsWith("§最新用户修订")) {
                String v = sectionBody.trim().replace("\\n", "\n");
                if (!v.isEmpty() && !"（无）".equals(v)) f.negative.addAll(negativeClauses(v));
                if ((f.latestRevision == null || f.latestRevision.isEmpty()) && !v.isEmpty() && !"（无）".equals(v))
                    f.latestRevision = v;
            } else if (title.startsWith("§关键事实与已完成证据")) {
                for (String line : sectionBody.split("\\r?\\n")) {
                    String s = bulletValue(line);
                    if (s != null) f.generalEvidence.add(s);
                }
            } else {
                for (String line : sectionBody.split("\\r?\\n")) {
                    String s = bulletValue(line);
                    // 「当前状态」行是上一代压缩那一刻的快照，不继承
                    if (s == null || s.startsWith(CURRENT_STATE_MARK)) continue;
                    if (title.startsWith("§否定性约束")) f.negative.add(s);
                    else if (title.startsWith("§错误与失败信息")) f.errors.add(s);
                    else if (title.startsWith("§待用户确认与审批事项")) f.pending.add(s);
                    else if (title.startsWith("§被撤回的授权与审批")) f.revoked.add(s);
                    else if (title.startsWith("§未知副作用与未核实外部动作")) f.unknown.add(s);
                }
            }
        }
    }

    /** 从一段用户原文里抽出带否定 / 禁止意思的分句（生产方把任务状态里的要求交给强事实区时用）。 */
    public static Set<String> negativeClauses(String text) {
        Set<String> out = new LinkedHashSet<String>();
        if (text == null) return out;
        for (String clause : text.split("[\\n。；;！？!?]+")) {
            String s = clause.trim();
            if (!s.isEmpty() && NEGATION.matcher(s).find()) out.add(boundLine(s, 2000));
        }
        return out;
    }

    /** 账本事件是不是一次只读调用：按执行守卫的只读口径认（工具名 + 参数里的 action）；参数读不出或被截断就按非只读算。 */
    static boolean readOnlyCall(String toolName, String target) {
        if (toolName == null || toolName.isEmpty()) return false;
        JsonObject args = new JsonObject();
        if (target != null && target.trim().startsWith("{")) {
            try {
                JsonElement parsed = new JsonParser().parse(target);
                if (!parsed.isJsonObject()) return false;
                args = parsed.getAsJsonObject();
            } catch (RuntimeException clipped) {
                return false;
            }
        }
        try {
            return ToolExecutionGuard.readOnly(toolName, args);
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static String bulletValue(String line) {
        if (line == null || !line.startsWith("- ")) return null;
        String v = line.substring(2).replace("\\n", "\n");
        return v.isEmpty() ? null : v;
    }

    private static String formatLedgerEvent(ActionEvent ev) {
        return boundLine("actionId=" + ev.getActionId() + " status=" + ev.getStatus().getWire()
                + " tool=" + ev.getToolName() + " target=" + ev.getTarget()
                + " summary=" + ev.getSummary() + " attrs=" + ev.getAttributes().toString(), 2000);
    }

    private static List<String> extractGeneralEvidence(List<Message> source, Options opts) {
        List<String> out = new ArrayList<String>();
        int n = 0;
        for (Message m : source) {
            if (m.summary || m.role == Message.Role.SYSTEM || Boolean.FALSE.equals(m.toolSucceeded)) continue;
            String c = m.content;
            if (c == null || c.trim().isEmpty()) continue;
            if (m.role == Message.Role.USER && m.isUserInstruction()) {
                out.add("[用户要求@" + (m.taskRevision == null ? 0 : m.taskRevision) + "] " + headTail(c.trim(), 700));
                n++;
            } else if (m.role == Message.Role.TOOL) {
                out.add("[工具:" + (m.name == null ? "" : m.name) + "] " + headTail(c.trim(), 480));
                n++;
            } else if (m.role == Message.Role.ASSISTANT && (m.toolCalls == null || m.toolCalls.isEmpty())) {
                out.add("[助手进展] " + headTail(c.trim(), 320));
                n++;
            }
        }
        if (out.size() > opts.maxGeneralEvidenceLines) {
            // 保留最近的 maxGeneralEvidenceLines 条一般证据（强事实另存，不受此上限影响）
            return new ArrayList<String>(out.subList(out.size() - opts.maxGeneralEvidenceLines, out.size()));
        }
        return out;
    }

    /** 强事实区超预算时的省略顺序（先省略排在前面的节，节内从最旧的条目省起）：错误 → 未知副作用 → 待确认 → 否定要求 → 撤回。 */
    private static final String[] EVICTABLE_TITLES = {
            "§错误与失败信息", "§未知副作用与未核实外部动作", "§待用户确认与审批事项", "§否定性约束", "§被撤回的授权与审批"};
    /** 第一轮省略时每个可省略的节尽量保住的最近条数（第二轮才整节清空） */
    private static final int KEEP_RECENT_STRONG = 3;
    /** 给「超块预算省略」说明预留的字符数 */
    private static final int OMIT_MARKER_RESERVE = 400;

    private static Message renderFactBlock(FactBundle f, Options opts) {
        final int cap = Math.max(1000, opts.maxFactBlockChars);
        StringBuilder sb = new StringBuilder();
        sb.append(FACT_BLOCK_HEADER).append('\n');
        String latest = f.latestRevision == null || f.latestRevision.isEmpty() ? "（无）" : f.latestRevision;
        // 最新修订折成一行：正文里的换行不能在强事实块里伪造出小节
        sb.append("§最新用户修订\n").append(singleLine(boundLine(latest, Math.max(1000, Math.min(12000, cap / 2))))).append('\n');

        List<List<String>> lines = new ArrayList<List<String>>();
        for (Set<String> items : java.util.Arrays.asList(f.errors, f.unknown, f.pending, f.negative, f.revoked)) {
            List<String> rendered = new ArrayList<String>();
            for (String item : items) rendered.add("- " + singleLine(item) + "\n");
            lines.add(rendered);
        }
        long total = 0;
        for (int s = 0; s < lines.size(); s++) {
            total += EVICTABLE_TITLES[s].length() + 1;
            if (lines.get(s).isEmpty()) total += "（无）\n".length();
            for (String line : lines.get(s)) total += line.length();
        }
        int[] dropped = new int[lines.size()];
        // 整块硬上限：扣掉表头、最新修订、给一般证据留的份额和省略说明之后，剩下的才是这五节能用的
        long budget = (long) cap - sb.length() - Math.min(4000, cap / 5) - OMIT_MARKER_RESERVE;
        for (int round = 0; round < 2 && total > budget; round++)
            for (int s = 0; s < lines.size() && total > budget; s++) {
                int floor = round == 0 ? Math.max(0, lines.get(s).size() - KEEP_RECENT_STRONG) : 0;
                while (total > budget && dropped[s] < floor) total -= lines.get(s).get(dropped[s]++).length();
            }
        appendSection(sb, "§否定性约束", lines.get(3), dropped[3]);
        appendSection(sb, "§错误与失败信息", lines.get(0), dropped[0]);
        appendSection(sb, "§待用户确认与审批事项", lines.get(2), dropped[2]);
        appendSection(sb, "§被撤回的授权与审批", lines.get(4), dropped[4]);
        appendSection(sb, "§未知副作用与未核实外部动作", lines.get(1), dropped[1]);
        boolean omitted = false;
        for (int d : dropped) omitted |= d > 0;
        if (omitted) {
            sb.append("§超块预算省略（强事实区达到整块上限 ").append(cap)
                    .append(" 字符；省略的都是各节最旧的条目，原文见会话归档与动作账本）\n");
            for (int s = 0; s < dropped.length; s++)
                if (dropped[s] > 0) sb.append("- ").append(EVICTABLE_TITLES[s]).append(" 省略 ").append(dropped[s]).append(" 条\n");
        }

        StringBuilder general = new StringBuilder("\n§关键事实与已完成证据（超块预算时先裁本节旧一般证据）\n");
        if (f.generalEvidence.isEmpty()) general.append("（无）\n");
        else for (String s : f.generalEvidence) general.append("- ").append(singleLine(s)).append('\n');
        // 一般证据用整块剩下的额度，从最旧的开始裁；强事实区已经在上面按优先级省略到给本节留出份额
        int budgetLeft = (int) Math.max(0, (long) cap - sb.length());
        String g = general.toString();
        if (g.length() > budgetLeft) {
            List<String> ordered = new ArrayList<String>(f.generalEvidence);
            List<String> kept = new ArrayList<String>();
            long used = 20;
            for (int i = ordered.size() - 1; i >= 0; i--) {
                String line = "- " + singleLine(ordered.get(i)) + "\n";
                if (used + line.length() > budgetLeft) break;
                kept.add(0, line); used += line.length();
            }
            StringBuilder trimmed = new StringBuilder("\n§关键事实与已完成证据（超块预算，旧一般证据已优先裁剪，原文见归档）\n");
            for (String s : kept) trimmed.append(s);
            if (kept.isEmpty()) trimmed.append("（详见会话归档）\n");
            g = trimmed.toString();
        }
        sb.append(g);
        Message m = Message.taskControl(sb.toString());
        m.pinned = false;
        return m;
    }

    private static void appendSection(StringBuilder sb, String title, List<String> lines, int dropped) {
        sb.append(title).append('\n');
        if (lines.isEmpty()) { sb.append("（无）\n"); return; }
        if (dropped >= lines.size()) { sb.append("（本节 ").append(dropped).append(" 条全部因超块预算省略）\n"); return; }
        for (int i = dropped; i < lines.size(); i++) sb.append(lines.get(i));
    }

    /** 折成一行：换行（含回车与 Unicode 行分隔符）转成字面的反斜杠 n，其余控制符换成空格。 */
    static String singleLine(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') continue;
            if (c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029') out.append("\\n");
            else if (c < 0x20 || c == 0x7f || c >= 0x202A && c <= 0x202E || c >= 0x2066 && c <= 0x2069) out.append(' ');
            else out.append(c);
        }
        return out.toString();
    }

    // ==================== 完整摘要生成 ====================

    private String tryLlmSummary(List<Message> prefix, String objective, String latest, String taskState) {
        StringBuilder batch = new StringBuilder();
        batch.append("【当前目标参考】").append(objective == null ? "" : objective).append('\n');
        batch.append("【最新用户要求参考】").append(latest == null ? "" : latest).append('\n');
        if (taskState != null && !taskState.isEmpty()) batch.append("【任务清单参考】").append(headTail(taskState, 4000)).append('\n');
        for (Message m : prefix) {
            batch.append('[').append(m.role).append(']');
            if (m.name != null) batch.append('(').append(m.name).append(')');
            if (Boolean.FALSE.equals(m.toolSucceeded)) batch.append("[失败工具回执]");
            if (m.content != null) batch.append(' ').append(headTail(m.content, 3000));
            if (m.toolCalls != null) for (ToolCall c : m.toolCalls) batch.append(" [call:").append(c.name).append(' ');
            batch.append('\n');
            if (TokenCounter.estimate(batch.toString()) > 30000) {
                batch.append("[更早部分因单批预算略去，关键事实另由宿主强事实区保留]\n");
                break;
            }
        }
        try {
            String raw = llm.completeChat(Collections.singletonList(Message.taskControl(batch.toString())), COMPRESS_SYSTEM);
            if (raw == null || raw.trim().isEmpty()) return null;
            String t = raw.trim();
            for (String field : CHECKPOINT_FIELDS) if (!t.contains(field)) return null;
            return t;
        } catch (Exception e) {
            return null;
        }
    }

    /** 离线/模型失败时的确定性本地结构化摘要，八字段齐全且过 StructuredCheckpoint.validate。 */
    private String localSummary(FactBundle facts, List<Message> prefix, String objective, String latest) {
        StringBuilder s = new StringBuilder();
        s.append(CHECKPOINT_FIELDS[0]).append('\n').append(emptyFallback(latest)).append('\n');
        s.append(CHECKPOINT_FIELDS[1]).append('\n');
        int n = 0;
        for (String line : facts.generalEvidence) {
            if (n++ >= 80) break;
            s.append("- ").append(sanitizeValue(line.replace("\n", " "))).append('\n');
        }
        if (n == 0) s.append("已处理 ").append(prefix.size()).append(" 条历史消息，原文已归档。\n");
        s.append(CHECKPOINT_FIELDS[2]).append('\n').append(openItems(facts));
        s.append(CHECKPOINT_FIELDS[3]).append('\n');
        s.append("采用分层压缩与强事实保护；冲突要求以最新用户修订为准，被撤回授权不得恢复。\n");
        s.append(CHECKPOINT_FIELDS[4]).append('\n');
        s.append("外置工具结果句柄见上下文内 ").append(ToolBudgetPolicy.META_BEGIN).append(" 回执；原始历史已归档于会话记录。\n");
        s.append(CHECKPOINT_FIELDS[5]).append('\n').append(failedAttempts(facts));
        s.append(CHECKPOINT_FIELDS[6]).append('\n');
        s.append("继续执行最新用户修订，先只读核对未知副作用与待确认事项，不盲目重放已发出动作。\n");
        s.append(CHECKPOINT_FIELDS[7]).append('\n');
        s.append("外部业务系统最终效果以只读票据/人工核对为准，不凭进程退出推断成功。\n");
        String result = s.toString();
        if (StructuredCheckpoint.validate(Collections.singletonList(summaryPreview(result, objective, latest))) != null)
            return s.toString();
        return result;
    }

    /** 微压缩阶段的确定性八字段摘要：不删历史消息，只交代本次外置 / 折叠了多少条，供采纳闸的结构化检查点校验。 */
    private String microSummary(FactBundle facts, int reducedCount, String latest) {
        StringBuilder s = new StringBuilder();
        s.append(CHECKPOINT_FIELDS[0]).append('\n').append(emptyFallback(latest)).append('\n');
        s.append(CHECKPOINT_FIELDS[1]).append('\n');
        s.append("历史消息全部保留在上下文中（微压缩不删消息）；已完成证据见强事实区「关键事实与已完成证据」。\n");
        s.append(CHECKPOINT_FIELDS[2]).append('\n').append(openItems(facts));
        s.append(CHECKPOINT_FIELDS[3]).append('\n');
        s.append("本次只做微压缩：").append(reducedCount).append(" 条旧的大体积 / 重复工具结果已外置为句柄或折叠，")
                .append("外置的原文可按句柄分段读回；冲突要求以最新用户修订为准，被撤回授权不得恢复。\n");
        s.append(CHECKPOINT_FIELDS[4]).append('\n');
        s.append("外置工具结果句柄见上下文内 ").append(ToolBudgetPolicy.META_BEGIN).append(" 回执；被外置的原文同时归档于会话记录。\n");
        s.append(CHECKPOINT_FIELDS[5]).append('\n').append(failedAttempts(facts));
        s.append(CHECKPOINT_FIELDS[6]).append('\n');
        s.append("继续执行最新用户修订，先只读核对未知副作用与待确认事项，不盲目重放已发出动作。\n");
        s.append(CHECKPOINT_FIELDS[7]).append('\n');
        s.append("外部业务系统最终效果以只读票据/人工核对为准，不凭进程退出推断成功。\n");
        return s.toString();
    }

    private static String openItems(FactBundle facts) {
        StringBuilder s = new StringBuilder();
        if (facts.pending.isEmpty() && facts.unknown.isEmpty()) s.append("按最新用户要求继续推进；无显式未决审批。\n");
        s.append(newest(facts.pending, "- 待确认/审批: "));
        s.append(newest(facts.unknown, "- 未核实外部动作: "));
        return s.toString();
    }

    /** 摘要里同一类最多列最近 {@value} 条、每条截到 600 字符：摘要本身不能跟着账本条数无限变长。 */
    private static final int SUMMARY_ITEMS = 20;

    private static String newest(Set<String> items, String label) {
        StringBuilder s = new StringBuilder();
        List<String> all = new ArrayList<String>(items);
        int from = Math.max(0, all.size() - SUMMARY_ITEMS);
        if (from > 0) s.append("- 另有更早的 ").append(from).append(" 条未列出（见强事实区与动作账本）\n");
        for (int i = from; i < all.size(); i++)
            s.append(label).append(sanitizeValue(boundLine(all.get(i).replace("\n", " "), 600))).append('\n');
        return s.toString();
    }

    private static String failedAttempts(FactBundle facts) {
        StringBuilder s = new StringBuilder();
        if (facts.errors.isEmpty()) {
            s.append("无（或见强事实错误区）。\n");
        } else {
            int i = 0;
            for (String e : facts.errors) { if (i++ >= 20) break; s.append("- ").append(sanitizeValue(e.replace("\n", " "))).append('\n'); }
        }
        return s.toString();
    }

    private static Message summaryPreview(String body, String objective, String latest) {
        return buildSummaryMessage(body, objective, latest);
    }

    private static Message buildSummaryMessage(String body, String objective, String latest) {
        StringBuilder out = new StringBuilder("【历史对话摘要】\n");
        String task = objective != null && !objective.trim().isEmpty() ? objective.trim() : latest;
        if (task != null && !task.trim().isEmpty())
            out.append("【当前任务原文】\n").append(sanitizeValue(headTail(task, 12000))).append("\n【历史背景】\n");
        out.append(body);
        Message m = Message.user(out.toString());
        m.summary = true;
        m.origin = Message.Origin.COMPACT_SUMMARY;
        return m;
    }

    // ==================== Wire 合法性（tool_call ↔ tool 严格配对） ====================

    /**
     * 保证返回列表满足 OpenAI/DeepSeek 规则：每个带 tool_calls 的 assistant 后紧跟数量与 id 完全对应的 tool 消息，
     * 列表其它位置不再出现任何孤儿 tool 消息。无法配对的 tool 内容转为 taskControl 归档摘要（保留正文线索，不丢事实）。
     */
    public static List<Message> ensureWireLegal(List<Message> input) {
        List<Message> out = new ArrayList<Message>();
        if (input == null || input.isEmpty()) return out;
        int i = 0, n = input.size();
        while (i < n) {
            Message m = input.get(i);
            if (m == null) { i++; continue; }
            if (m.role == Message.Role.ASSISTANT && m.toolCalls != null && !m.toolCalls.isEmpty()) {
                List<ToolCall> uniqueCalls = new ArrayList<ToolCall>();
                Set<String> ids = new LinkedHashSet<String>();
                for (ToolCall c : m.toolCalls) {
                    if (c == null || c.id == null || c.id.isEmpty() || ids.contains(c.id)) continue;
                    ids.add(c.id); uniqueCalls.add(c);
                }
                Message aCopy = m.copyForRequest();
                List<ToolCall> copiedCalls = new ArrayList<ToolCall>();
                for (ToolCall c : uniqueCalls) {
                    ToolCall cc = new ToolCall(); cc.id = c.id; cc.name = c.name; cc.type = c.type; cc.arguments = c.arguments;
                    copiedCalls.add(cc);
                }
                aCopy.toolCalls = copiedCalls.isEmpty() ? null : copiedCalls;

                // 收集紧随其后连续的 TOOL 消息
                Map<String, Message> followingTools = new LinkedHashMap<String, Message>();
                List<Message> orphanInBlock = new ArrayList<Message>();
                int j = i + 1;
                while (j < n && input.get(j) != null && input.get(j).role == Message.Role.TOOL) {
                    Message tm = input.get(j);
                    String tid = tm.toolCallId;
                    if (tid != null && ids.contains(tid) && !followingTools.containsKey(tid)) followingTools.put(tid, tm);
                    else orphanInBlock.add(tm);
                    j++;
                }
                if (copiedCalls.isEmpty()) {
                    if (m.content == null || m.content.trim().isEmpty()) { i = j; continue; }
                    aCopy.toolCalls = null; out.add(aCopy);
                } else {
                    out.add(aCopy);
                    for (ToolCall c : copiedCalls) {
                        Message tm = followingTools.get(c.id);
                        if (tm != null) {
                            Message tCopy = tm.copyForRequest();
                            tCopy.toolCallId = c.id;
                            out.add(tCopy);
                        } else {
                            Message placeholder = Message.toolResult(c.id, c.name == null ? "tool" : c.name,
                                    "[工具结果已在分层压缩中归档/外置；详见强事实区或句柄回执，不要据此推断未执行]", true);
                            out.add(placeholder);
                        }
                    }
                }
                for (Message orphan : orphanInBlock) {
                    out.add(Message.taskControl("[归档工具回执（非当前调用配对，仅作资料）]\n"
                            + headTail(orphan.content == null ? "" : orphan.content, 2000)));
                }
                i = j;
            } else if (m.role == Message.Role.TOOL) {
                // 不在 assistant tool_calls 紧邻块内的 tool 消息一律转为非 tool 角色归档资料，杜绝孤儿 tool 触发 400
                out.add(Message.taskControl("[归档工具回执（压缩重排后非直接配对，仅作资料）]\n"
                        + headTail(m.content == null ? "" : m.content, 2000)));
                i++;
            } else {
                out.add(m.copyForRequest());
                i++;
            }
        }
        return out;
    }

    // ==================== 辅助 ====================

    /** adoptCompaction 按「同一个对象」判断最新用户原话还在不在；wire 清洗得到的是副本，换回原对象免得原话被再挂一份。 */
    private static void restoreLatestUserInstance(List<Message> messages, List<Message> source) {
        Message latest = lastUserMessage(source);
        if (latest == null) return;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m.role == latest.role && !m.summary && java.util.Objects.equals(m.content, latest.content)
                    && java.util.Objects.equals(m.eventId, latest.eventId)
                    && java.util.Objects.equals(m.taskRevision, latest.taskRevision)) {
                messages.set(i, latest);
                return;
            }
        }
    }

    private static Set<String> sanitizeAll(Set<String> in) {
        Set<String> out = new LinkedHashSet<String>();
        for (String s : in) out.add(sanitizeValue(s));
        return out;
    }

    private static void fillCounts(Result r, FactBundle f) {
        r.factCountsErrors = f.errors.size(); r.factCountsPending = f.pending.size();
        r.factCountsUnknown = f.unknown.size(); r.factCountsRevoked = f.revoked.size();
        r.factCountsNegative = f.negative.size();
    }

    private static String latestUserText(FactBundle facts, String objective, List<Message> source) {
        if (facts.latestRevision != null && !facts.latestRevision.trim().isEmpty()) return facts.latestRevision;
        Message m = lastUserMessage(source);
        if (m != null && m.content != null) return m.content;
        return objective != null ? objective : "";
    }

    private static Message lastUserMessage(List<Message> source) {
        Message best = null;
        long bestRev = -1L;
        for (Message m : source) {
            if (!m.isUserInstruction()) continue;
            long rev = m.revision();
            if (best == null || rev >= bestRev) { best = m; bestRev = rev; }
        }
        return best;
    }

    private static boolean sameMessage(Message a, Message b) {
        if (a == b) return true;
        if (a.eventId != null && a.eventId.equals(b.eventId)) return true;
        return a.role == b.role && a.ts == b.ts && java.util.Objects.equals(a.content, b.content);
    }

    private static String headTail(String text, int limit) {
        if (text == null) return "";
        if (text.length() <= limit) return text;
        int head = limit * 2 / 3, tail = limit - head;
        return text.substring(0, head) + "\n[...省略 " + (text.length() - limit) + " 字符...]\n" + text.substring(text.length() - tail);
    }

    private static String boundLine(String s, int max) {
        return s == null ? "" : s.length() <= max ? s : headTail(s, max);
    }

    private static String emptyFallback(String s) { return s == null || s.trim().isEmpty() ? "（未指定）" : sanitizeValue(s); }

    private static String sanitizeValue(String s) {
        String t = s;
        for (String f : CHECKPOINT_FIELDS) t = t.replace(f, f.replace("【", "［").replace("】", "］"));
        return t;
    }
}
