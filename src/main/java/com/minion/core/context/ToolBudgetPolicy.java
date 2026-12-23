package com.minion.core.context;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.llm.Message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * P1-B 单次与批次工具结果预算：超限部分外置（或外置不可用时退回有界首尾折叠），
 * 截断回执内嵌可机读 JSON（omitted / offset / nextOffset / tailOffset / handle / errorCategory / tokenSource）。
 * 分配用整数水填充，保证每个结果不超过单次上限且整批字符数（与可选估算 token 数）不超过批次上限。
 */
public final class ToolBudgetPolicy {
    public static final String META_BEGIN = "<minion_tool_budget>";
    public static final String META_END = "</minion_tool_budget>";
    public static final int MIN_SINGLE_CHARS = 512;
    public static final int MIN_BATCH_CHARS = 512;
    public static final int MIN_TOKEN_CAP = 256;

    public boolean enabled = false;
    public int singleMaxChars = 12000;
    public int batchMaxChars = 60000;
    public int singleMaxTokens = 0;
    public int batchMaxTokens = 0;
    public String tier = "balanced";
    public boolean externalizeEnabled = true;

    public static ToolBudgetPolicy fromConfig(com.minion.core.config.SessionContextConfig cfg) {
        ToolBudgetPolicy p = new ToolBudgetPolicy();
        if (cfg != null) {
            p.enabled = cfg.toolBudgetEnabled;
            p.singleMaxChars = cfg.toolSingleMaxChars;
            p.batchMaxChars = cfg.toolBatchMaxChars;
            p.singleMaxTokens = cfg.toolSingleMaxTokens;
            p.batchMaxTokens = cfg.toolBatchMaxTokens;
            p.tier = cfg.tier();
            p.externalizeEnabled = cfg.toolExternalizeEnabled;
        }
        return p;
    }

    public ToolBudgetPolicy copy(boolean forceEnabled) {
        ToolBudgetPolicy p = new ToolBudgetPolicy();
        p.enabled = forceEnabled ? true : enabled;
        p.singleMaxChars = singleMaxChars; p.batchMaxChars = batchMaxChars;
        p.singleMaxTokens = singleMaxTokens; p.batchMaxTokens = batchMaxTokens;
        p.tier = tier; p.externalizeEnabled = externalizeEnabled;
        return p;
    }

    private double tierFactor() {
        if ("small".equals(tier)) return 0.5;
        if ("large".equals(tier)) return 1.5;
        return 1.0;
    }

    public int effectiveSingleMaxChars() { return Math.max(MIN_SINGLE_CHARS, (int) Math.round(singleMaxChars * tierFactor())); }
    public int effectiveBatchMaxChars() { return Math.max(MIN_BATCH_CHARS, (int) Math.round(batchMaxChars * tierFactor())); }
    public int effectiveSingleMaxTokens() { return singleMaxTokens <= 0 ? 0 : Math.max(MIN_TOKEN_CAP, (int) Math.round(singleMaxTokens * tierFactor())); }
    public int effectiveBatchMaxTokens() { return batchMaxTokens <= 0 ? 0 : Math.max(MIN_TOKEN_CAP, (int) Math.round(batchMaxTokens * tierFactor())); }

    public BudgetedBatch apply(List<ToolOutputItem> items, ExternalToolResultStore store, String tokenSource) {
        return apply(items, store, tokenSource, "tool-budget");
    }

    public BudgetedBatch apply(List<ToolOutputItem> items, ExternalToolResultStore store, String tokenSource, String scopeTag) {
        List<ToolOutputItem> safeItems = items == null ? Collections.<ToolOutputItem>emptyList() : items;
        int n = safeItems.size();
        String tokenSrc = tokenSource == null || tokenSource.isEmpty() ? "estimated" : tokenSource;
        BudgetedBatch batch = new BudgetedBatch();
        batch.tokenSource = tokenSrc;
        if (!enabled || n == 0) {
            for (ToolOutputItem item : safeItems) {
                String c = item.content == null ? "" : item.content;
                batch.contents.add(c);
                batch.receipts.add(Receipt.unchanged(c.length()));
            }
            return batch;
        }

        final int singleCap = effectiveSingleMaxChars();
        final int batchCap = effectiveBatchMaxChars();
        final int singleTokCap = effectiveSingleMaxTokens();
        final int batchTokCap = effectiveBatchMaxTokens();
        String scope = scopeTag == null ? "tool-budget" : scopeTag;

        String[] full = new String[n];
        String[] errCat = new String[n];
        ExternalToolResultStore.ExternalResult[] ext = new ExternalToolResultStore.ExternalResult[n];
        int[] singleMaxAllowed = new int[n];
        int[] minChars = new int[n], minTokens = new int[n], minNormalChars = new int[n];

        for (int i = 0; i < n; i++) {
            ToolOutputItem item = safeItems.get(i);
            full[i] = item.content == null ? "" : item.content;
            errCat[i] = item.errorCategory != null ? item.errorCategory
                    : Boolean.FALSE.equals(item.succeeded) ? "TOOL_ERROR" : null;
            boolean overSingle = full[i].length() > singleCap
                    || (singleTokCap > 0 && TokenCounter.estimate(full[i]) > singleTokCap);
            singleMaxAllowed[i] = overSingle ? singleCap : full[i].length();
            if (overSingle && externalizeEnabled) ext[i] = externalize(store, full[i], item.name);
            String minBlock = build(full[i], ext[i], errCat[i], scope, tokenSrc, 0);
            minNormalChars[i] = minBlock.length();
            minChars[i] = Math.min(minBlock.length(), singleMaxAllowed[i]);
            minTokens[i] = TokenCounter.estimate(minBlock);
        }

        boolean tightBatch = false;
        long sumMin = 0;
        for (int v : minChars) sumMin += v;
        if (sumMin > batchCap) {
            tightBatch = true;
            // 保底长度按「只留句柄的最小回执」算：完整回执放不下时逐级精简到分配到的字符数，整批字符数仍不超上限
            for (int i = 0; i < n; i++) {
                String smallest = minCompact(ext[i]);
                minChars[i] = smallest.length();
                minTokens[i] = TokenCounter.estimate(smallest);
            }
        }

        int[] allocChars = waterFill(minChars, singleMaxAllowed, batchCap);
        String[] rendered = new String[n];
        for (int i = 0; i < n; i++) {
            int tokCap = singleTokCap > 0 ? singleTokCap : 0;
            if (tightBatch && allocChars[i] < minNormalChars[i]) {
                String bare = full[i].length() <= allocChars[i] ? full[i] : bareReceipt(full[i], ext[i], errCat[i], scope, tokenSrc);
                rendered[i] = bare != null && bare.length() <= allocChars[i] ? bare
                        : buildCompact(full[i], ext[i], errCat[i], scope, tokenSrc, allocChars[i]);
            } else {
                rendered[i] = full[i].length() <= allocChars[i] && (tokCap <= 0 || TokenCounter.estimate(full[i]) <= tokCap)
                        ? full[i] : renderCapped(full[i], ext[i], errCat[i], scope, tokenSrc, allocChars[i], tokCap);
            }
        }

        if (batchTokCap > 0) {
            int[] maxTokArr = new int[n], minTokArr = new int[n];
            for (int i = 0; i < n; i++) {
                maxTokArr[i] = Math.min(singleTokCap > 0 ? singleTokCap : Integer.MAX_VALUE, TokenCounter.estimate(rendered[i]));
                minTokArr[i] = Math.min(minTokens[i], maxTokArr[i]);
            }
            int[] allocTok = waterFill(minTokArr, maxTokArr, batchTokCap);
            for (int i = 0; i < n; i++) {
                String r = renderCapped(full[i], ext[i], errCat[i], scope, tokenSrc, allocChars[i], allocTok[i]);
                if (r.length() <= allocChars[i] && TokenCounter.estimate(r) <= allocTok[i])
                    rendered[i] = r;
            }
        }

        long sumChars = 0, sumTokens = 0;
        for (int i = 0; i < n; i++) {
            String content = rendered[i];
            batch.contents.add(content);
            JsonObject meta = parseReceipt(content);
            Receipt r = new Receipt();
            r.omitted = meta != null && meta.has("omitted") ? meta.get("omitted").getAsLong() : 0L;
            r.truncated = meta != null;
            r.offset = meta != null && meta.has("offset") ? meta.get("offset").getAsInt() : 0;
            r.nextOffset = meta != null && meta.has("nextOffset") ? meta.get("nextOffset").getAsInt() : 0;
            r.tailOffset = meta != null && meta.has("tailOffset") ? meta.get("tailOffset").getAsInt() : 0;
            r.handle = meta != null && meta.has("handle") ? meta.get("handle").getAsString() : "";
            // 回执里的 totalChars 是按句柄读得回的长度：外置落盘时被单文件上限截断的，按实际落盘长度算
            r.totalChars = meta != null && meta.has("totalChars") ? meta.get("totalChars").getAsInt() : full[i].length();
            r.originalChars = meta != null && meta.has("originalChars") ? meta.get("originalChars").getAsInt() : full[i].length();
            r.storedTruncated = meta != null && meta.has("storedTruncated") && meta.get("storedTruncated").getAsBoolean();
            r.contextChars = content.length();
            r.errorCategory = meta != null && meta.has("errorCategory") && !meta.get("errorCategory").isJsonNull()
                    ? meta.get("errorCategory").getAsString() : null;
            r.budgetScope = meta != null && meta.has("budgetScope") ? meta.get("budgetScope").getAsString() : scope;
            r.tokenSource = tokenSrc;
            batch.receipts.add(r);
            sumChars += content.length();
            sumTokens += TokenCounter.estimate(content);
        }
        batch.totalChars = sumChars;
        batch.estimatedTokens = sumTokens;
        return batch;
    }

    public List<Message> applyToMessages(List<Message> toolMessages, ExternalToolResultStore store, String tokenSource) {
        if (toolMessages == null) return null;
        List<ToolOutputItem> items = new ArrayList<ToolOutputItem>();
        for (Message m : toolMessages) {
            if (m != null) items.add(new ToolOutputItem(m.toolCallId, m.name, m.content, m.toolSucceeded, null));
        }
        BudgetedBatch b = apply(items, store, tokenSource);
        List<Message> out = new ArrayList<Message>();
        int idx = 0;
        for (Message m : toolMessages) {
            if (m == null) continue;
            Message copy = m.copyForRequest();
            copy.content = b.contents.get(idx++);
            out.add(copy);
        }
        return out;
    }

    private String renderCapped(String full, ExternalToolResultStore.ExternalResult ext, String errCat,
                                String scope, String tokenSrc, int charBudget, int tokenBudget) {
        if (full.length() <= charBudget && (tokenBudget <= 0 || TokenCounter.estimate(full) <= tokenBudget)) return full;
        int preview = maxPreview(charBudget, full, ext, errCat, scope, tokenSrc, tokenBudget);
        String r = build(full, ext, errCat, scope, tokenSrc, preview);
        if (r.length() > charBudget || (tokenBudget > 0 && TokenCounter.estimate(r) > tokenBudget)) {
            // 保底回执（元数据 + 读回提示）放不下，多是 token 上限卡在这里：有句柄的先去掉读回提示，字段一个不少
            String bare = bareReceipt(full, ext, errCat, scope, tokenSrc);
            if (bare != null && bare.length() <= charBudget
                    && (tokenBudget <= 0 || TokenCounter.estimate(bare) <= tokenBudget)) return bare;
            return buildCompact(full, ext, errCat, scope, tokenSrc);
        }
        return r;
    }

    /** 不带读回提示的保底回执（字段一个不少）；没有句柄时为 null。只在保底回执放不下、逐步精简时当第一级用。 */
    private static String bareReceipt(String full, ExternalToolResultStore.ExternalResult ext, String errCat, String scope, String tokenSrc) {
        return ext != null && ext.ok ? build(full, ext, errCat, scope, tokenSrc, 0, TokenCounter.estimate(full), false) : null;
    }

    private int maxPreview(int charBudget, String full, ExternalToolResultStore.ExternalResult ext, String errCat,
                           String scope, String tokenSrc, int tokenBudget) {
        int originalTokens = TokenCounter.estimate(full);
        int lo = 0, hi = Math.max(0, charBudget);
        int best = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            String s = build(full, ext, errCat, scope, tokenSrc, mid, originalTokens);
            boolean fits = s.length() <= charBudget - 4 && (tokenBudget <= 0 || TokenCounter.estimate(s) <= tokenBudget);
            if (fits) { best = mid; lo = mid + 1; } else hi = mid - 1;
        }
        String b = build(full, ext, errCat, scope, tokenSrc, best, originalTokens);
        while (best > 0 && (b.length() > charBudget || (tokenBudget > 0 && TokenCounter.estimate(b) > tokenBudget))) {
            best = Math.max(0, best - Math.max(8, best / 16));
            b = build(full, ext, errCat, scope, tokenSrc, best, originalTokens);
        }
        return best;
    }

    private static String buildCompact(String full, ExternalToolResultStore.ExternalResult ext, String errCat,
                                       String scope, String tokenSrc) {
        return buildCompact(full, ext, errCat, scope, tokenSrc, Integer.MAX_VALUE);
    }

    /** 不带正文的回执。charBudget 放不下完整字段时逐级精简：先去掉定位与来源字段，再只留句柄，最后只剩空壳；
     *  句柄留到最后是因为它是读回原文的唯一线索。返回的长度一定不超过 charBudget。 */
    private static String buildCompact(String full, ExternalToolResultStore.ExternalResult ext, String errCat,
                                       String scope, String tokenSrc, int charBudget) {
        String handle = ext != null && ext.ok ? ext.handle : "";
        boolean storedCut = ext != null && ext.ok && ext.storedTruncated;
        int readable = readableChars(full, ext);

        JsonObject meta = new JsonObject();
        meta.addProperty("handle", handle);
        meta.addProperty("totalChars", readable);
        meta.addProperty("omitted", readable);
        meta.addProperty("offset", 0);
        meta.addProperty("nextOffset", 0);
        meta.addProperty("tailOffset", full.length());
        meta.addProperty("truncated", true);
        if (errCat == null) meta.add("errorCategory", null); else meta.addProperty("errorCategory", errCat);
        meta.addProperty("budgetScope", scope);
        meta.addProperty("tokenSource", tokenSrc);
        noteStoredCut(meta, full, ext);
        String whole = receipt(meta) + (handle.isEmpty() ? "\n" + NO_READBACK_NOTE.trim() : "");
        if (whole.length() <= charBudget) return whole;

        JsonObject slim = new JsonObject();
        slim.addProperty("handle", handle);
        slim.addProperty("totalChars", readable);
        slim.addProperty("omitted", readable);
        slim.addProperty("nextOffset", 0);
        slim.addProperty("truncated", true);
        noteStoredCut(slim, full, ext);
        String slimForm = receipt(slim);
        if (slimForm.length() <= charBudget) return slimForm;

        JsonObject handleOnly = new JsonObject();
        handleOnly.addProperty("handle", handle);
        String handleForm = receipt(handleOnly);
        if (handleForm.length() <= charBudget) return handleForm;

        String empty = receipt(new JsonObject());
        return empty.length() <= charBudget ? empty : "";
    }

    /** 只留句柄的最小回执（整批预算吃紧时的保底长度）。 */
    private static String minCompact(ExternalToolResultStore.ExternalResult ext) {
        JsonObject handleOnly = new JsonObject();
        handleOnly.addProperty("handle", ext != null && ext.ok ? ext.handle : "");
        return receipt(handleOnly);
    }

    private static String receipt(JsonObject meta) {
        return META_BEGIN + meta.toString() + META_END;
    }

    /** 按句柄读得回的长度：外置落盘时被单文件上限截断的，按实际落盘长度算。 */
    private static int readableChars(String full, ExternalToolResultStore.ExternalResult ext) {
        return ext != null && ext.ok && ext.storedTruncated ? ext.totalChars : full.length();
    }

    /** 落盘时被截断的外置：回执记下原文长度并标 storedTruncated，模型不会按原文长度读到一半提前遇到 EOF。 */
    private static void noteStoredCut(JsonObject meta, String full, ExternalToolResultStore.ExternalResult ext) {
        if (ext == null || !ext.ok || !ext.storedTruncated) return;
        meta.addProperty("originalChars", full.length());
        meta.addProperty("storedTruncated", true);
    }

    private static String build(String full, ExternalToolResultStore.ExternalResult ext, String errCat,
                                String scope, String tokenSrc, int previewChars) {
        return build(full, ext, errCat, scope, tokenSrc, previewChars, TokenCounter.estimate(full));
    }

    private static String build(String full, ExternalToolResultStore.ExternalResult ext, String errCat,
                                String scope, String tokenSrc, int previewChars, int originalTokens) {
        return build(full, ext, errCat, scope, tokenSrc, previewChars, originalTokens, true);
    }

    /** restHint=false 是降级的第一级：预算放不下读回提示时，回执退回不带提示的写法，字段一个不少。 */
    private static String build(String full, ExternalToolResultStore.ExternalResult ext, String errCat,
                                String scope, String tokenSrc, int previewChars, int originalTokens, boolean restHint) {
        int total = full.length();
        String headText = headPart(full, previewChars * 6 / 10);
        String tailText = tailPart(full, Math.min(total - headText.length(), previewChars - headText.length()));
        int head = headText.length(), tail = tailText.length();
        int tailOffset = total - tail;
        boolean storedCut = ext != null && ext.ok && ext.storedTruncated;
        int readable = readableChars(full, ext);
        // 落盘时被截断的外置读不回结尾那段：没读到的只算落盘部分里还没显示的
        int omitted = storedCut ? Math.max(0, readable - head) : Math.max(0, total - head - tail);

        JsonObject meta = new JsonObject();
        meta.addProperty("handle", ext != null && ext.ok ? ext.handle : "");
        meta.addProperty("totalChars", readable);
        meta.addProperty("omitted", omitted);
        meta.addProperty("offset", head);
        meta.addProperty("nextOffset", head);
        meta.addProperty("tailOffset", tailOffset);
        meta.addProperty("truncated", true);
        if (errCat == null) meta.add("errorCategory", null); else meta.addProperty("errorCategory", errCat);
        meta.addProperty("budgetScope", scope);
        meta.addProperty("tokenSource", tokenSrc);
        meta.addProperty("originalEstimatedTokens", originalTokens);
        noteStoredCut(meta, full, ext);

        StringBuilder sb = new StringBuilder(META_BEGIN.length() + 320 + head + tail + 32);
        sb.append(META_BEGIN).append(meta.toString()).append(META_END).append('\n');
        if (storedCut) sb.append("[落盘时已按单文件上限截断：按句柄可读 ").append(readable).append(" 字符，原文 ").append(total).append(" 字符]\n");
        boolean hasHandle = ext != null && ext.ok;
        boolean cut = omitted > 0;
        // 没有句柄、又没有「头尾之间」可以夹提示时单独写一行：模型不会以为还能读回
        if (!hasHandle && tail == 0) sb.append(NO_READBACK_NOTE);
        if (head > 0) sb.append(headText);
        // 预览被预算挤窄时头尾不全：有句柄又确有省略的，不管省略的是中间、后面还是前面，都写明怎么读回
        if (tail > 0) {
            if (head > 0) sb.append(hasHandle ? READBACK_HINT : NO_READBACK_HINT);
            else if (cut && hasHandle) sb.append(READBACK_LEAD);
            sb.append(tailText);
        } else if (cut && hasHandle && restHint) {
            sb.append(READBACK_REST);
        }
        return sb.toString();
    }

    /** 没有句柄时的两种写法（当前上下文没有读回入口，或外置失败）：头尾之间夹一句，或没有预览时单独一行。 */
    static final String NO_READBACK_HINT = "\n[...中间省略（原文未能外置，读不回）...]\n";
    static final String NO_READBACK_NOTE = "[原文未能外置，读不回]\n";

    /** 回执里给模型的读回指引：只有外置成功（有句柄）的回执才写。 */
    static final String READBACK_HINT =
            "\n[...中间省略；原文已外置，用 Memory 工具 action=read_tool_result（id=上面的 handle，offset=nextOffset，limit=每次最多字符数）分段读回...]\n";
    /** 预览只剩开头（没有尾巴）时接在末尾：省略的是后文，不是中间。 */
    static final String READBACK_REST = READBACK_HINT.replace("中间省略", "后面省略");
    /** 预览只剩结尾（没有开头）时写在前面：省略的是前文。 */
    static final String READBACK_LEAD = READBACK_HINT.replace("中间省略", "前面省略");

    private static String headPart(String s, int max) {
        if (max <= 0) return "";
        int end = Math.min(max, s.length());
        if (end < s.length() && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    private static String tailPart(String s, int max) {
        if (max <= 0) return "";
        int start = Math.max(0, s.length() - max);
        if (start > 0 && Character.isLowSurrogate(s.charAt(start))) start++;
        return s.substring(start);
    }

    private static ExternalToolResultStore.ExternalResult externalize(ExternalToolResultStore store, String full, String name) {
        if (store == null) return null;
        ExternalToolResultStore.ExternalResult r = store.externalize(full, name);
        return r.ok ? r : null;
    }

    private static int[] waterFill(int[] floor, int[] max, long budget) {
        int n = floor.length;
        int[] alloc = new int[n];
        long rem = budget;
        for (int i = 0; i < n; i++) {
            alloc[i] = Math.min(max[i], Math.max(0, floor[i]));
            rem -= alloc[i];
        }
        if (rem < 0) {
            // 总保底超过预算时按 max 比例等比压到不超过 budget（极小预算兜底）
            long totalMax = 0; for (int v : max) totalMax += v;
            long assigned = 0;
            for (int i = 0; i < n; i++) {
                alloc[i] = totalMax <= 0 ? 0 : (int) ((long) max[i] * Math.max(0L, budget) / totalMax);
                assigned += alloc[i];
            }
            long left = Math.max(0L, budget) - assigned;
            for (int i = 0; i < n && left > 0; i++, left--) if (alloc[i] < max[i]) alloc[i]++;
            return alloc;
        }
        boolean[] frozen = new boolean[n];
        while (rem > 0) {
            int active = 0;
            for (int i = 0; i < n; i++) if (!frozen[i] && alloc[i] < max[i]) active++;
            if (active == 0) break;
            long share = rem / active;
            if (share <= 0) {
                for (int i = 0; i < n && rem > 0; i++) {
                    if (!frozen[i] && alloc[i] < max[i]) { alloc[i]++; rem--; }
                }
                continue;
            }
            long used = 0;
            for (int i = 0; i < n; i++) {
                if (frozen[i] || alloc[i] >= max[i]) continue;
                long add = Math.min((long) (max[i] - alloc[i]), share);
                alloc[i] += add; used += add;
                if (alloc[i] >= max[i]) frozen[i] = true;
            }
            rem -= used;
            if (used == 0) break;
        }
        return alloc;
    }

    public static JsonObject parseReceipt(String content) {
        if (content == null || !content.startsWith(META_BEGIN)) return null;
        int end = content.indexOf(META_END);
        if (end < 0) return null;
        try { return new JsonParser().parse(content.substring(META_BEGIN.length(), end)).getAsJsonObject(); }
        catch (RuntimeException e) { return null; }
    }

    public static final class ToolOutputItem {
        public final String toolCallId, name, content, errorCategory;
        public final Boolean succeeded;
        public ToolOutputItem(String toolCallId, String name, String content, Boolean succeeded, String errorCategory) {
            this.toolCallId = toolCallId; this.name = name; this.content = content;
            this.succeeded = succeeded; this.errorCategory = errorCategory;
        }
    }

    public static final class Receipt {
        public boolean truncated;
        public long omitted;
        public int offset, nextOffset, tailOffset, totalChars, contextChars;
        /** 外置落盘时被单文件上限截断：originalChars 是原文长度，totalChars 是按句柄读得回的长度 */
        public int originalChars;
        public boolean storedTruncated;
        public String handle = "", errorCategory, budgetScope, tokenSource;
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("truncated", truncated); o.addProperty("omitted", omitted);
            o.addProperty("offset", offset); o.addProperty("nextOffset", nextOffset);
            o.addProperty("tailOffset", tailOffset); o.addProperty("totalChars", totalChars);
            o.addProperty("contextChars", contextChars); o.addProperty("handle", handle);
            o.addProperty("originalChars", originalChars); o.addProperty("storedTruncated", storedTruncated);
            if (errorCategory == null) o.add("errorCategory", null); else o.addProperty("errorCategory", errorCategory);
            o.addProperty("budgetScope", budgetScope); o.addProperty("tokenSource", tokenSource);
            return o;
        }
        static Receipt unchanged(int chars) {
            Receipt r = new Receipt(); r.omitted = 0; r.totalChars = chars; r.contextChars = chars; r.originalChars = chars;
            r.errorCategory = null; r.budgetScope = ""; r.tokenSource = ""; return r;
        }
    }

    public static final class BudgetedBatch {
        public final List<String> contents = new ArrayList<String>();
        public final List<Receipt> receipts = new ArrayList<Receipt>();
        public long totalChars, estimatedTokens;
        public String tokenSource = "estimated";
    }
}
