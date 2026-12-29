package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.dev.ArtifactVerifier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 虚拟滚动 / 动态列表的证据化采集（规格 35 的 A1）：{@code BrowserAction action=paginate} 带 {@code virtualScroll=true}、且 tools.json 的
 * {@code browser.virtualScrollHarvest=true} 时，由 {@link BrowserActionTool#paginate} 交到这里。
 *
 * <p>虚拟列表只把当前窗口里的行挂在 DOM 上，离屏的行会被销毁、节点被回收复用，所以「当前 DOM 里的行」不是数据集的全部。这里一批一批地采：
 * 每批只滚 {@code selector} 唯一匹配到的那个滚动容器（不点击、不按坐标滚、不动别的元素），把每批的行按<b>业务键</b>并入已有记录——
 * 键已存在的不重复计入，键相同而文字变了的记成 changed_record（不悄悄当成新记录）。连续两批没有新键、并且容器已经到了下界
 * （或者站点给出了结束标记）才算采完；到不了下界、或者只能按行文字的哈希认记录时，一律只报 partial。</p>
 *
 * <p>行、表头、记录的形状与翻页采集（{@link PaginationEvidence}）相同，CSV 合并也走 {@link PaginationEvidence#csvTable}。
 * 页面脚本都是纯 ES5。页面的读写都经由 {@link PageSource}，循环逻辑（{@link #drive}）不依赖浏览器，可以脱开 Chrome 测。</p>
 */
final class BrowserVirtualHarvest {
    private BrowserVirtualHarvest() { }

    static final int DEFAULT_MAX_BATCHES = 20, MAX_BATCHES = 100;
    static final int DEFAULT_MAX_ROWS = 5000, MAX_ROWS = 10000;
    /** 采下来的记录文字的总字符上限（调用方用 maxChars 指定，0 = 默认） */
    static final int DEFAULT_MAX_CHARS = 2000000, MAX_CHARS = 8000000;
    /** 连续几批没有新键算停滞 */
    static final int MAX_NO_PROGRESS = 2;
    /** 滚不动时容器下面最多还剩多少像素仍算到了下界（scrollTop 在缩放下是小数） */
    static final int SUB_PIXEL_SLACK = 8;
    /** 键相同而文字变了的记录最多容许多少条，超过说明数据在采的过程中持续变化，这一份不可靠 */
    static final int DEFAULT_MAX_CHANGED = 200;
    /** 观测到的页面 JSON 总量的上限（与翻页采集的 8MB 一致） */
    static final long MAX_OBSERVED_BYTES = 8L * 1024 * 1024;
    /** 到了下界之后、以及两次探测之间等页面追上来的时间 */
    static final int SETTLE_MS = 250, PROBE_INTERVAL_MS = 100;
    static final String BUSINESS_KEY = "business_key", TEXT_HASH = "text_hash";

    /** 一次采集的参数：选择器和各项上限 */
    static final class Params {
        final String container, row, key, attribute, marker, frame;
        final int maxBatches, maxRows, maxChars, maxChanged, expectedRecords, settleWindowMs;
        final long budgetMs;

        Params(String container, String row, String key, String attribute, String marker, String frame,
               int maxBatches, int maxRows, int maxChars, int maxChanged, int expectedRecords, int settleWindowMs, long budgetMs) {
            this.container = container; this.row = row; this.key = key; this.attribute = attribute;
            this.marker = marker; this.frame = frame;
            this.maxBatches = maxBatches; this.maxRows = maxRows; this.maxChars = maxChars; this.maxChanged = maxChanged;
            this.expectedRecords = expectedRecords; this.settleWindowMs = settleWindowMs; this.budgetMs = budgetMs;
        }

        boolean keyed() { return !key.isEmpty() || !attribute.isEmpty(); }
    }

    /** 页面这一侧的三个动作：采一批、滚一屏、探测内容有没有变（探测比采集轻，轮询时用） */
    interface PageSource {
        JsonObject capture() throws IOException;
        JsonObject scroll() throws IOException;
        String probe() throws IOException;
        void pause(int ms) throws IOException;
    }

    /** 采集过程的检查点：随时可以拿去向人说明「采到哪了、为什么停」 */
    static final class Checkpoint {
        final String containerRef, anchorKey, status, reason, nextAction, identity;
        final int observedBatches, uniqueRecords, noProgressPasses, maxRows, changedRecords;
        final long observedBytes;
        final Set<String> rowFingerprints;

        private Checkpoint(String containerRef, String anchorKey, String status, String reason, String nextAction, String identity,
                           int observedBatches, int uniqueRecords, int noProgressPasses, int maxRows, int changedRecords,
                           long observedBytes, Set<String> rowFingerprints) {
            this.containerRef = containerRef; this.anchorKey = anchorKey; this.status = status; this.reason = reason;
            this.nextAction = nextAction; this.identity = identity;
            this.observedBatches = observedBatches; this.uniqueRecords = uniqueRecords; this.noProgressPasses = noProgressPasses;
            this.maxRows = maxRows; this.changedRecords = changedRecords; this.observedBytes = observedBytes;
            this.rowFingerprints = Collections.unmodifiableSet(new LinkedHashSet<String>(rowFingerprints));
        }

        JsonObject toJson() {
            JsonObject out = new JsonObject();
            out.addProperty("containerRef", containerRef);
            out.addProperty("anchorKey", anchorKey);
            out.addProperty("status", status);
            out.addProperty("reason", reason);
            out.addProperty("nextAction", nextAction);
            out.addProperty("identity", identity);
            out.addProperty("observedBatches", observedBatches);
            out.addProperty("uniqueRecords", uniqueRecords);
            out.addProperty("noProgressPasses", noProgressPasses);
            out.addProperty("maxRows", maxRows);
            out.addProperty("changedRecords", changedRecords);
            out.addProperty("observedBytes", observedBytes);
            out.addProperty("rowFingerprintCount", rowFingerprints.size());
            return out;
        }
    }

    /** 一批一批并进来的记录与各批的元数据；只认业务键，不认节点 */
    static final class Harvest {
        private final Params p;
        private final Map<String, String> texts = new LinkedHashMap<String, String>();
        final Map<String, JsonObject> records = new LinkedHashMap<String, JsonObject>();
        private final List<String> changedKeys = new ArrayList<String>();
        private final JsonArray pages = new JsonArray();
        private int batches, lastNew, repeats, textChars;
        int changed;
        private int noProgress;
        private long observedBytes;
        private String firstKey = "", lastKey = "", limit = "", failure = "";
        private boolean exhausted;

        Harvest(Params p) { this.p = p; }

        String identity() { return p.keyed() ? BUSINESS_KEY : TEXT_HASH; }

        /** 这一行归到哪个键：有业务键用业务键；没有就用规范化后的行文字的 SHA-256 */
        String keyOf(JsonObject row) throws IOException {
            if (p.keyed()) return BrowserReliability.text(row, "key");
            return textHash(BrowserReliability.text(row, "text"));
        }

        /** 并入一批；返回 true = 碰到了硬上限，循环该停了 */
        boolean accept(JsonObject page) throws IOException {
            JsonArray rows = page.getAsJsonArray("rows");
            if (rows == null) throw new IOException("采集脚本没有返回 rows");
            batches++;
            observedBytes += page.toString().length();
            if (observedBytes > MAX_OBSERVED_BYTES) { limit = "byte_limit"; return true; }
            int fresh = 0;
            String dataSha;
            try { dataSha = PaginationEvidence.fingerprint(page); }
            catch (Exception problem) { throw new IOException("SHA-256 不可用", problem); }
            Set<String> seenInBatch = new LinkedHashSet<String>();
            JsonArray header = page.has("header") && page.get("header").isJsonArray() ? page.getAsJsonArray("header") : new JsonArray();
            for (JsonElement item : rows) {
                JsonObject row = item.getAsJsonObject();
                String key = keyOf(row);
                if (key.trim().isEmpty()) { failure = "missing_unique_key"; continue; }
                String text = BrowserReliability.text(row, "text").replaceAll("\\s+", " ").trim();
                String before = texts.get(key);
                if (before == null) {
                    if (records.size() >= p.maxRows) { limit = "max_rows"; break; }
                    if (textChars + text.length() > p.maxChars) { limit = "max_chars"; break; }
                    texts.put(key, text);
                    JsonObject record = row.deepCopy();
                    record.addProperty("key", key);
                    record.add("header", header);
                    records.put(key, record);
                    textChars += text.length();
                    fresh++;
                    if (firstKey.isEmpty()) firstKey = key;
                    lastKey = key;
                } else if (!before.equals(text)) {
                    changed++;
                    if (!changedKeys.contains(key)) changedKeys.add(key);
                    if (changed > p.maxChanged) { limit = "changed_record_limit"; break; }
                } else if (!seenInBatch.add(key)) repeats++;
            }
            lastNew = fresh;
            if (fresh == 0) noProgress++; else noProgress = 0;
            JsonObject meta = page.deepCopy();
            meta.remove("rows");
            meta.addProperty("batch", batches);
            meta.addProperty("dataSha256", dataSha);
            meta.addProperty("rowCount", rows.size());
            meta.addProperty("newKeys", fresh);
            pages.add(meta);
            return !limit.isEmpty();
        }

        /** 容器下面还剩多少像素没看 */
        boolean belowWithin(JsonObject page, double slack) {
            JsonObject scroll = page.getAsJsonObject("scroll");
            if (scroll == null) return false;
            return num(scroll, "height") - num(scroll, "top") - num(scroll, "client") <= slack;
        }

        boolean atLowerBound(JsonObject page) {
            JsonObject scroll = page.getAsJsonObject("scroll");
            if (scroll == null) return false;
            double top = num(scroll, "top"), height = num(scroll, "height"), client = num(scroll, "client");
            return height > client + 1 && height - top - client <= 2;
        }

        /** 容器自己能不能滚（scrollHeight 大过 clientHeight 才算）；不能滚的容器不一定是数据集的滚动容器，不能据此说采完了 */
        static boolean scrollable(JsonObject page) {
            JsonObject scroll = page.getAsJsonObject("scroll");
            return scroll != null && num(scroll, "height") > num(scroll, "client") + 1;
        }

        String signature(JsonObject page) {
            JsonArray rows = page.getAsJsonArray("rows");
            JsonObject scroll = page.getAsJsonObject("scroll");
            String first = rows == null || rows.size() == 0 ? "" : BrowserReliability.text(rows.get(0).getAsJsonObject(), "text");
            String last = rows == null || rows.size() == 0 ? "" : BrowserReliability.text(rows.get(rows.size() - 1).getAsJsonObject(), "text");
            return (rows == null ? 0 : rows.size()) + "|" + first + "|" + last + "|" + (scroll == null ? "" : String.valueOf((long) num(scroll, "height")));
        }

        private static double num(JsonObject o, String k) {
            return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsDouble() : 0;
        }

        Checkpoint checkpoint(String status, String reason, String nextAction) {
            return new Checkpoint(p.container, firstKey, status, reason, nextAction, identity(), batches, records.size(),
                    noProgress, p.maxRows, changed, observedBytes, texts.keySet());
        }

        /** 采集结论，形状与 {@link PaginationEvidence#report} 对齐，多出虚拟滚动自己的说明 */
        JsonObject report(boolean interrupted, String detail) {
            String status, reason = limit, nextAction;
            if (interrupted) {
                status = records.isEmpty() ? "failed" : "partial";
                reason = "interrupted";
                nextAction = "采集中途被打断（" + detail + "）：已采到的记录保留，但不是全量；处理完页面上的情况后重新采集";
            } else if (!failure.isEmpty()) {
                status = "failed"; reason = failure;
                nextAction = "有行取不到业务键（keySelector / keyAttribute 没有唯一命中），覆盖范围说不清；换一个每行都有的键再采";
            } else if (!exhausted) {
                status = records.isEmpty() ? "failed" : "partial";
                nextAction = nextActionFor(limit);
            } else if (!p.keyed()) {
                status = "partial"; reason = TEXT_HASH + "_identity";
                nextAction = "容器已到下界，但记录是按行文字的哈希认的：文字相同的两行会被并成一条，不能据此说全量；带上每行都有的 keySelector 再采才算核验过";
            } else if (p.expectedRecords >= 0 && p.expectedRecords != records.size()) {
                status = "failed"; reason = "record_count_mismatch";
                nextAction = "容器已到下界，但记录数 " + records.size() + " 与 expectedRecords=" + p.expectedRecords + " 对不上；不要当作全量交付";
            } else {
                status = "passed"; reason = "";
                nextAction = "容器已到下界，记录按业务键核验过唯一，可以交付";
            }
            JsonObject out = new JsonObject();
            out.addProperty("status", status);
            out.addProperty("reason", reason);
            out.addProperty("mode", "virtual_scroll");
            out.addProperty("identity", identity());
            out.addProperty("exhausted", exhausted);
            out.addProperty("expectedRecords", p.expectedRecords);
            out.addProperty("observedBatches", batches);
            out.addProperty("uniqueRecords", records.size());
            out.addProperty("changedRecords", changed);
            out.addProperty("repeatedRowsInBatch", repeats);
            out.addProperty("container", p.container);
            out.addProperty("firstKey", firstKey);
            out.addProperty("lastKey", lastKey);
            out.addProperty("coverage", "passed".equals(status) ? "asserted_range_observed" : "not_proven_complete");
            out.add("checkpoint", checkpoint(status, reason, nextAction).toJson());
            out.add("pages", pages);
            out.add("changedKeys", strings(changedKeys));
            JsonArray list = new JsonArray();
            for (JsonObject record : records.values()) list.add(record);
            out.add("records", list);
            return out;
        }

        private static String nextActionFor(String why) {
            if ("no_progress".equals(why)) return "连续 " + MAX_NO_PROGRESS + " 批没有新记录，但容器还没到下界：不要当作全量；确认 selector 指的是真正的滚动容器后，从 firstKey 之后继续采";
            if ("no_rows".equals(why)) return "容器里没有匹配 rowSelector 的行，容器自己也不能滚动：页面可能还没加载出来，或者 selector / rowSelector 不对；核对后重新采集";
            if ("container_not_scrollable".equals(why)) return "selector 匹配到的容器自己不能滚动：它可能只是列表的外框，滚动的是别的元素（或整个页面）；换成真正的滚动容器再采";
            if ("max_batches".equals(why)) return "已到批次上限（maxBatches），容器还没到下界：不要当作全量；调大 maxBatches 后从 firstKey 之后继续采";
            if ("max_rows".equals(why)) return "已到记录数上限（maxRows）：不要当作全量；调大 maxRows 后继续采";
            if ("max_chars".equals(why)) return "已到文字上限（maxChars）：不要当作全量；调大 maxChars 后继续采";
            if ("changed_record_limit".equals(why)) return "同一个键的文字在采集过程中不断变化（超过 " + DEFAULT_MAX_CHANGED + " 条）：数据在采的时候还在变，这一份不可靠；等页面稳定后再采";
            if ("container_moved".equals(why)) return "滚动之后容器落到的位置和请求的不一样（页面自己挪动了它，常见的是滚动锚定）：中间的行可能没采到，不要当作全量；给滚动容器加 overflow-anchor:none 后重新采集";
            if ("byte_limit".equals(why)) return "观测到的页面数据超过 8MB 上限：不要当作全量；缩小范围或分几次采";
            return "采集没有做完（" + why + "）：不要当作全量";
        }

        int unique() { return records.size(); }
    }

    /**
     * 采集循环：采一批 → 到下界就等一等再采（异步追加可能把容器撑高），没到就滚一屏、等内容变了再采。
     * 每一批只按业务键并入；停下的原因写在 {@code limit} 里。
     */
    static Harvest drive(PageSource src, Params p) throws IOException {
        Harvest h = new Harvest(p);
        drive(h, src, p);
        return h;
    }

    static void drive(Harvest h, PageSource src, Params p) throws IOException {
        JsonObject page = src.capture();
        if (h.accept(page)) return;
        if (h.unique() == 0 && h.pages.get(0).getAsJsonObject().get("rowCount").getAsInt() == 0 && !Harvest.scrollable(page)) { h.limit = "no_rows"; return; }
        long end = System.nanoTime() + p.budgetMs * 1000000L;
        boolean forcedBottom = false;
        double expectedTop = -1;   // 上一次滚动请求落到的位置；页面异步挪动容器要到下一批才看得出来
        for (;;) {
            if (h.limit.length() > 0) return;
            boolean atBottom = forcedBottom || h.atLowerBound(page);
            // 结束标记只在整份都看得见的时候算数（已经到下界，或者容器根本不能滚）：列表还在往上长时标记可能先出来
            if (endMarkerPresent(page, p.marker) && (atBottom || !Harvest.scrollable(page))) { h.exhausted = true; return; }
            if (h.noProgress >= MAX_NO_PROGRESS) {
                if (atBottom) h.exhausted = true; else h.limit = "no_progress";
                return;
            }
            if (h.batches >= p.maxBatches) { h.limit = "max_batches"; return; }
            if (System.nanoTime() >= end) { h.limit = "timeout"; return; }
            if (!atBottom) {
                if (!Harvest.scrollable(page)) { h.limit = "container_not_scrollable"; return; }
                JsonObject moved = src.scroll();
                if (!BrowserReliability.bool(moved, "moved")) {
                    if (h.belowWithin(page, SUB_PIXEL_SLACK)) {
                        // 滚不动是因为只差几个亚像素（缩放下 scrollTop 可以是小数）：按到了下界处理
                        forcedBottom = true;
                    } else {
                        // 度量说下面还有一大截、却滚不动：不是到了下界的证据（异步列表还没加载出来时就是这样），按停滞报 partial
                        h.limit = "no_progress";
                        return;
                    }
                } else if (movedElsewhere(moved)) {
                    // 滚完落到的位置和请求的不一样：页面自己挪动了容器（常见的是滚动锚定），中间的行可能没采到
                    h.limit = "container_moved";
                    return;
                } else {
                    if (moved.has("after")) expectedTop = moved.get("after").getAsDouble();
                    String before = h.signature(page);
                    long settleEnd = System.nanoTime() + p.settleWindowMs * 1000000L;
                    while (System.nanoTime() < settleEnd) {
                        src.pause(PROBE_INTERVAL_MS);
                        if (!before.equals(src.probe())) break;
                    }
                }
            } else {
                src.pause(SETTLE_MS);
            }
            page = src.capture();
            JsonObject scrolled = page == null ? null : page.getAsJsonObject("scroll");
            if (expectedTop >= 0 && scrolled != null && Math.abs(number(scrolled, "top") - expectedTop) > 1) {
                // 请求的位置和下一批看到的对不上：滚动之后页面又把容器挪走了（异步的锚定修正、别的脚本）
                h.limit = "container_moved";
                return;
            }
            if (h.accept(page)) return;
        }
    }

    /**
     * 滚动之后容器没有落在请求的位置上：比请求的还远、或者往回退了，是页面自己把它挪走的（滚动锚定、回到顶部的脚本）。
     * 没滚满一步不算——那是到了下界被浏览器截住。假的页面源不带这几个数时不算
     */
    static boolean movedElsewhere(JsonObject moved) {
        if (!moved.has("step") || !moved.has("before") || !moved.has("after")) return false;
        double before = moved.get("before").getAsDouble(), after = moved.get("after").getAsDouble();
        return after > before + moved.get("step").getAsDouble() + 1 || after < before - 1;
    }

    private static double number(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsDouble() : 0;
    }

    /** 结束标记：pageSelector 唯一命中且文字非空（「没有更多了」「共 N 条」之类），由调用方指定，不猜 */
    static boolean endMarkerPresent(JsonObject page, String marker) {
        return marker != null && !marker.isEmpty() && !BrowserReliability.text(page, "marker").isEmpty();
    }

    /**
     * 在真实会话上采一遍。第一批都没采到就把原始错误原样抛出去（容器不唯一、页面在跳转、要人处理登录等）；
     * 采到一批之后被打断的，已采到的记录保留在一份 partial 结论里，不重放任何页面动作。
     */
    static JsonObject collect(BrowserSession session, Params p) throws IOException {
        JsonObject report = driveWithInterruption(new SessionSource(session, p), p);
        if ("interrupted".equals(BrowserReliability.text(report, "reason"))) report.add("automation", session.automationState());
        return report;
    }

    static JsonObject driveWithInterruption(PageSource src, Params p) throws IOException {
        Harvest h = new Harvest(p);
        try {
            drive(h, src, p);
            return h.report(false, "");
        } catch (IOException interrupted) {
            if (h.batches == 0) throw interrupted;
            return h.report(true, interrupted.getMessage() == null ? interrupted.toString() : interrupted.getMessage());
        }
    }

    static String textHash(String text) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.replaceAll("\\s+", " ").trim().getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : hash) out.append(String.format("%02x", b & 255));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException("SHA-256 不可用", e); }
    }

    private static JsonArray strings(List<String> values) {
        JsonArray out = new JsonArray();
        for (String v : values) out.add(v);
        return out;
    }

    // ==================== 页面脚本（纯 ES5） ====================

    /** 采一批：行、键、表头、结束标记，外加容器此刻的滚动位置 */
    static String captureScript(Params p) {
        String keyJs = p.key.isEmpty() ? "[r]" : "deepQueryAll(r," + BrowserReliability.js(p.key) + ")";
        String keyValue = p.attribute.isEmpty() ? "(kk[0].innerText||kk[0].textContent||'')" : "(kk[0].getAttribute(" + BrowserReliability.js(p.attribute) + ")||'')";
        return "(function(){" + BrowserReliability.documentScript(p.frame)
                + "var cs=deepQueryAll(d," + js(p.container) + ");if(cs.length!==1)throw Error('容器必须唯一');var c=cs[0];"
                + "var rr=deepQueryAll(c," + js(p.row) + ");if(rr.length>10000)throw Error('单批超过10000行');"
                + "var strict=" + (p.keyed() ? "true" : "false") + ";"
                + "var rows=Array.prototype.map.call(rr,function(r){var kk=" + keyJs + ";if(strict&&kk.length!==1)throw Error('行主键必须唯一匹配');"
                + "return {key:kk.length?String(" + keyValue + ").trim():'',text:String(r.innerText||r.textContent||'').trim(),"
                + "cells:Array.prototype.map.call(deepQueryAll(r,'th,td'),function(x){return (x.innerText||'').trim()})}});"
                + "var hh=Array.prototype.map.call(deepQueryAll(c,'tr th'),function(x){return (x.innerText||'').trim()});"
                + "var mm=" + (p.marker.isEmpty() ? "[]" : "deepQueryAll(d," + js(p.marker) + ")") + ";if(mm.length>1)throw Error('页标识必须唯一');"
                + "return {url:d.location.href,marker:mm.length?String(mm[0].innerText||mm[0].textContent||'').trim():'',header:hh,rows:rows,"
                + "scroll:{top:c.scrollTop,height:c.scrollHeight,client:c.clientHeight}};})()";
    }

    /** 把容器往下滚一屏（不超过它的下界）；回执说明这次到底动没动 */
    static String scrollScript(Params p) {
        return "(function(){" + BrowserReliability.documentScript(p.frame)
                + "var cs=deepQueryAll(d," + js(p.container) + ");if(cs.length!==1)throw Error('容器必须唯一');var c=cs[0];"
                + "var before=c.scrollTop;c.scrollTop=before+Math.max(40,Math.floor(c.clientHeight*0.9));"
                + "return {before:before,after:c.scrollTop,step:Math.max(40,Math.floor(c.clientHeight*0.9)),moved:(c.scrollTop>before+1)};})()";
    }

    /** 探测：行数、首末行文字、容器高度拼成的签名，变了才值得再采一批 */
    static String probeScript(Params p) {
        return "(function(){" + BrowserReliability.documentScript(p.frame)
                + "var cs=deepQueryAll(d," + js(p.container) + ");if(cs.length!==1)throw Error('容器必须唯一');var c=cs[0];"
                + "var rr=deepQueryAll(c," + js(p.row) + ");"
                + "function tx(x){return x?String(x.innerText||x.textContent||'').trim():'';}"
                + "return {sig:String(rr.length)+'|'+tx(rr[0])+'|'+tx(rr[rr.length-1])+'|'+String(c.scrollHeight)};})()";
    }

    private static String js(String s) { return BrowserReliability.js(s); }

    /** 真实浏览器上的页面动作 */
    static final class SessionSource implements PageSource {
        private final BrowserSession session;
        private final String capture, scroll, probe;

        SessionSource(BrowserSession session, Params p) {
            this.session = session;
            capture = captureScript(p); scroll = scrollScript(p); probe = probeScript(p);
        }

        @Override public JsonObject capture() throws IOException { return BrowserReliability.object(session.inspect(capture)); }
        @Override public JsonObject scroll() throws IOException { return BrowserReliability.object(session.inspect(scroll)); }
        @Override public String probe() throws IOException { return BrowserReliability.text(BrowserReliability.object(session.inspect(probe)), "sig"); }
        @Override public void pause(int ms) throws IOException { ArtifactVerifier.pause(ms); }
    }
}
