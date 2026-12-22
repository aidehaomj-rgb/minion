package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.minion.core.diagnostics.SecretRedactor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 纯补丁匹配引擎（不直接读写文件）：对单个文件内容按 L0 精确、L1 行尾空白、L2 两端空白、L3 Unicode 标点
 * 四级逐级查找候选，前一级找到候选即停止降级；同一级候选数 ≥2 立即判歧义拒写。
 * 命中后仅用文件原行拼装上下文行、用补丁 + 行替换新增内容，保留原换行、BOM（由调用方处理）与尾行换行状态。
 */
public final class PatchMatchEngine {

    public static final String ERROR_JSON_PREFIX = "PATCH_ERROR_JSON: ";
    public static final String EOF_MARKER = "*** End of File";
    public static final double NEARBY_SIMILARITY_THRESHOLD = 0.45;
    public static final double EXACT_SNIPPET_SIMILARITY_THRESHOLD = 0.75;
    public static final int MAX_SNIPPET_CHARS = 2000;
    public static final int MAX_PREVIEW_CHARS = 80;

    public enum MatchLevel {
        L0_EXACT, L1_TRAILING_WS, L2_TRIM, L3_UNICODE
    }

    public static final class Options {
        public boolean fuzzyWhitespaceEnabled = true;
        public boolean unicodePunctuationEnabled = false;
    }

    public static final class Entry {
        public final char prefix;
        public final String text;
        public boolean noNewlineAfter;

        public Entry(char prefix, String text) {
            this.prefix = prefix;
            this.text = text;
        }
    }

    public static final class Hunk {
        public final String header;
        public final Integer expectedLine;
        public final List<Entry> entries = new ArrayList<Entry>();
        public boolean endsAtEof;

        public Hunk(String header, Integer expectedLine) {
            this.header = header == null ? "" : header;
            this.expectedLine = expectedLine;
        }

        public List<String> oldLines() {
            List<String> out = new ArrayList<String>();
            for (Entry e : entries) if (e.prefix == ' ' || e.prefix == '-') out.add(e.text);
            return out;
        }

        public static Hunk fromRaw(List<String> rawLines, String header) {
            Integer expected = parseExpectedLine(header);
            Hunk hunk = new Hunk(header, expected);
            for (String raw : rawLines) {
                if (raw == null) continue;
                if (raw.startsWith("\\ No newline")) {
                    if (!hunk.entries.isEmpty()) hunk.entries.get(hunk.entries.size() - 1).noNewlineAfter = true;
                    continue;
                }
                if (EOF_MARKER.equals(raw)) {
                    if (hunk.entries.isEmpty()) {
                        throw new IllegalArgumentException(EOF_MARKER + " 前面至少要有一行上下文");
                    }
                    hunk.endsAtEof = true;
                    continue;
                }
                char prefix = raw.isEmpty() ? ' ' : raw.charAt(0);
                if (prefix != ' ' && prefix != '-' && prefix != '+') {
                    throw new IllegalArgumentException("hunk 含非法行前缀: " + abbreviate(raw, 60));
                }
                String body = raw.isEmpty() ? "" : raw.substring(1);
                hunk.entries.add(new Entry(prefix, body));
            }
            return hunk;
        }

        private static Integer parseExpectedLine(String header) {
            if (header == null) return null;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("@@\\s*-(\\d+)").matcher(header);
            if (!m.find()) return null;
            try { return Integer.valueOf(Integer.parseInt(m.group(1))); }
            catch (NumberFormatException e) { return null; }
        }
    }

    public static final class Nearby {
        public final int line;
        public final double similarity;
        public final String preview;

        public Nearby(int line, double similarity, String preview) {
            this.line = line;
            this.similarity = similarity;
            this.preview = preview;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("line", line);
            o.addProperty("similarity", Math.round(similarity * 1000.0) / 1000.0);
            o.addProperty("preview", preview);
            return o;
        }
    }

    public static final class PatchError {
        public String errorCategory;
        public String file = "";
        public int hunkIndex = -1;
        public String hunkHeader = "";
        public Integer expectedLine;
        public int candidateCount;
        public final List<Nearby> nearbyCandidates = new ArrayList<Nearby>();
        public String matchedLevel = "L0_EXACT";
        public String correctionHint = "";
        public String exactContextSnippet;
        public String message = "";

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("ok", false);
            o.addProperty("errorCategory", errorCategory);
            o.addProperty("file", file);
            o.addProperty("hunkIndex", hunkIndex);
            o.addProperty("hunkHeader", hunkHeader);
            if (expectedLine != null) o.addProperty("expectedLine", expectedLine);
            else o.add("expectedLine", JsonNull.INSTANCE);
            o.addProperty("candidateCount", candidateCount);
            JsonArray arr = new JsonArray();
            for (int i = 0; i < nearbyCandidates.size() && i < 3; i++) arr.add(nearbyCandidates.get(i).toJson());
            o.add("nearbyCandidates", arr);
            o.addProperty("matchedLevel", matchedLevel);
            o.addProperty("correctionHint", correctionHint);
            if (exactContextSnippet != null) o.addProperty("exactContextSnippet", exactContextSnippet);
            if (message != null) o.addProperty("message", message);
            return o;
        }

        public String formatBlock() {
            return ERROR_JSON_PREFIX + toJson().toString();
        }
    }

    public static final class FileResult {
        public final boolean ok;
        public final String nextText;
        public final PatchError error;
        public final List<String> matchedLevels = new ArrayList<String>();

        private FileResult(boolean ok, String nextText, PatchError error, List<String> levels) {
            this.ok = ok;
            this.nextText = nextText;
            this.error = error;
            if (levels != null) this.matchedLevels.addAll(levels);
        }

        static FileResult success(String nextText, List<String> levels) {
            return new FileResult(true, nextText, null, levels);
        }
        static FileResult failure(PatchError error) { return new FileResult(false, null, error, null); }
    }

    private static final class PhysLine {
        final String content;
        String terminator;
        boolean explicitNoNewline;

        PhysLine(String content, String terminator) {
            this.content = content;
            this.terminator = terminator;
        }
    }

    private static final class Span {
        final int start, end;
        final Hunk hunk;

        Span(int start, int end, Hunk hunk) {
            this.start = start;
            this.end = end;
            this.hunk = hunk;
        }
    }

    private static final class CandidateScore {
        final int start;
        final double score;

        CandidateScore(int start, double score) {
            this.start = start;
            this.score = score;
        }
    }

    private PatchMatchEngine() { }

    public static List<Hunk> toHunks(List<List<String>> rawHunks, List<String> headers) {
        List<Hunk> out = new ArrayList<Hunk>();
        for (int i = 0; i < rawHunks.size(); i++) {
            String header = headers != null && i < headers.size() ? headers.get(i) : "";
            out.add(Hunk.fromRaw(rawHunks.get(i), header));
        }
        return out;
    }

    /** 纯匹配并拼装新文本：任一 hunk 失败返回带 PatchError 的 FileResult，不写任何文件。 */
    public static FileResult apply(String content, List<Hunk> hunks, Options options, String file) {
        Options opts = options == null ? new Options() : options;
        String rel = file == null ? "" : file;
        List<PhysLine> lines = splitPhysical(content);
        String nl = dominantNewline(content);
        List<Span> spans = new ArrayList<Span>();
        int searchFrom = 0;
        List<String> matchedLevels = new ArrayList<String>();

        for (int h = 0; h < hunks.size(); h++) {
            Hunk hk = hunks.get(h);
            List<String> oldLines = hk.oldLines();
            int oldCount = oldLines.size();
            if (oldCount == 0) {
                return FileResult.failure(invalidHunkError(rel, h + 1, hk,
                        "hunk " + (h + 1) + " 不能只有新增行而缺少定位上下文",
                        "请为该 hunk 补充至少一行以空格开头的定位上下文行后重发。"));
            }
            List<MatchLevel> levels = new ArrayList<MatchLevel>();
            levels.add(MatchLevel.L0_EXACT);
            if (opts.fuzzyWhitespaceEnabled) {
                levels.add(MatchLevel.L1_TRAILING_WS);
                levels.add(MatchLevel.L2_TRIM);
            }
            if (opts.unicodePunctuationEnabled) levels.add(MatchLevel.L3_UNICODE);

            int found = -1;
            String lastAttempted = MatchLevel.L0_EXACT.name();
            PatchError ambiguous = null;
            for (MatchLevel level : levels) {
                lastAttempted = level.name();
                List<Integer> candidates = findAll(lines, oldLines, searchFrom, level, hk.endsAtEof);
                if (candidates.isEmpty()) continue;
                if (candidates.size() >= 2) {
                    ambiguous = buildAmbiguousError(rel, h + 1, hk, candidates, level, lines, oldLines);
                    break;
                }
                found = candidates.get(0);
                matchedLevels.add(level.name());
                break;
            }
            if (ambiguous != null) return FileResult.failure(ambiguous);
            if (found < 0) {
                PatchError nf = buildNotFoundError(rel, h + 1, hk, lastAttempted, lines, oldLines, searchFrom);
                return FileResult.failure(nf);
            }
            int end = found + oldCount;
            spans.add(new Span(found, end, hk));
            searchFrom = end;
        }

        String next = buildNextText(lines, nl, spans);
        return FileResult.success(next, matchedLevels);
    }

    private static PatchError invalidHunkError(String file, int hunkIndex, Hunk hk, String message, String hint) {
        PatchError e = new PatchError();
        e.errorCategory = "INVALID_PATCH";
        e.file = file;
        e.hunkIndex = hunkIndex;
        e.hunkHeader = hk.header;
        e.expectedLine = hk.expectedLine;
        e.matchedLevel = "L0_EXACT";
        e.message = message;
        e.correctionHint = hint;
        return e;
    }

    private static PatchError buildAmbiguousError(String file, int hunkIndex, Hunk hk, List<Integer> candidates,
                                                 MatchLevel level, List<PhysLine> lines, List<String> oldLines) {
        PatchError e = new PatchError();
        e.errorCategory = "AMBIGUOUS_MATCH";
        e.file = file;
        e.hunkIndex = hunkIndex;
        e.hunkHeader = hk.header;
        e.expectedLine = hk.expectedLine;
        e.candidateCount = candidates.size();
        e.matchedLevel = level.name();
        for (int i = 0; i < candidates.size() && i < 3; i++) {
            int c = candidates.get(i);
            e.nearbyCandidates.add(new Nearby(c + 1, windowSimilarity(lines, oldLines, c, level), previewOf(lines, c)));
        }
        StringBuilder linesText = new StringBuilder();
        for (int i = 0; i < e.nearbyCandidates.size(); i++) {
            if (i > 0) linesText.append("、");
            linesText.append("第 ").append(e.nearbyCandidates.get(i).line).append(" 行");
        }
        e.message = "hunk " + hunkIndex + " 在 " + level.name() + " 找到 " + candidates.size() + " 处候选位置，拒绝歧义写入";
        e.correctionHint = (level == MatchLevel.L0_EXACT
                ? "找到 " + candidates.size() + " 处完全相同候选（首处位于" + linesText + "），请增加唯一上下文"
                : "上下文在 " + level.name() + " 级别有 " + candidates.size() + " 处相似候选（首处位于" + linesText + "），"
                  + "存在 N 处相似上下文，请扩大前后各 2-3 行唯一上下文")
                + "（加入该位置独有的前后行），或重新 Read 文件确认唯一目标后再重发 hunk。";
        return e;
    }

    private static PatchError buildNotFoundError(String file, int hunkIndex, Hunk hk, String lastAttempted,
                                                List<PhysLine> lines, List<String> oldLines, int searchFrom) {
        PatchError e = new PatchError();
        e.errorCategory = "CONTEXT_NOT_FOUND";
        e.file = file;
        e.hunkIndex = hunkIndex;
        e.hunkHeader = hk.header;
        e.expectedLine = hk.expectedLine;
        e.matchedLevel = lastAttempted;
        e.candidateCount = 0;
        int oldCount = oldLines.size();
        List<CandidateScore> scored = new ArrayList<CandidateScore>();
        int maxStart = lines.size() - oldCount;
        int limitStart = Math.min(maxStart, Math.max(searchFrom, 0) + 50000);
        for (int start = Math.max(0, searchFrom); start <= limitStart; start++) {
            if (hk.endsAtEof && start + oldCount != lines.size()) continue;
            double s = plainWindowSimilarity(lines, oldLines, start);
            if (s >= NEARBY_SIMILARITY_THRESHOLD) scored.add(new CandidateScore(start, s));
        }
        Collections.sort(scored, new Comparator<CandidateScore>() {
            @Override public int compare(CandidateScore a, CandidateScore b) {
                if (Math.abs(a.score - b.score) > 1e-9) return a.score > b.score ? -1 : 1;
                return a.start - b.start;
            }
        });
        for (int i = 0; i < scored.size() && i < 3; i++) {
            CandidateScore cs = scored.get(i);
            e.nearbyCandidates.add(new Nearby(cs.start + 1, cs.score, previewOf(lines, cs.start)));
        }
        if (!scored.isEmpty() && scored.get(0).score >= EXACT_SNIPPET_SIMILARITY_THRESHOLD) {
            CandidateScore best = scored.get(0);
            e.exactContextSnippet = exactSnippet(lines, best.start, oldCount);
            e.correctionHint = "请 Read 第 " + (best.start + 1) + "-" + (best.start + oldCount)
                    + " 行获取精确原文后重发 hunk；已附带该候选区间的精确原文片段 exactContextSnippet，可直接用它替换原 hunk 的上下文与删除行。";
        } else if (!e.nearbyCandidates.isEmpty()) {
            e.correctionHint = "请 Read 候选行（如第 " + e.nearbyCandidates.get(0).line + " 行）附近 " + oldCount
                    + " 行获取精确原文后重发 hunk；相似度未达到唯一自动建议阈值，请扩大唯一上下文。";
        } else {
            e.correctionHint = "请 Read 目标文件确认目标区域当前精确原文后重发 hunk（未找到相似度 ≥0.45 的候选段，目标可能已被并发修改或上下文已过期）。";
        }
        if (hk.endsAtEof) {
            e.message = "hunk " + hunkIndex + " 标了 " + EOF_MARKER + "，但它的上下文不在文件末尾";
        } else {
            e.message = "找不到 hunk " + hunkIndex + " 的上下文";
        }
        return e;
    }

    /** 基于回执 JSON 与当前文件行生成一次确定性修正上下文（不读取测试预设答案，不写文件）。 */
    public static List<String> suggestCorrection(JsonObject receipt, List<String> currentFileLines) {
        if (receipt != null && receipt.has("exactContextSnippet") && receipt.get("exactContextSnippet").isJsonPrimitive()) {
            String snippet = receipt.get("exactContextSnippet").getAsString();
            if (!snippet.isEmpty()) return new ArrayList<String>(java.util.Arrays.asList(snippet.split("\n", -1)));
        }
        List<String> out = new ArrayList<String>();
        if (currentFileLines == null || receipt == null) return out;
        int lineNumber = -1;
        if (receipt.has("nearbyCandidates") && receipt.get("nearbyCandidates").isJsonArray()
                && receipt.getAsJsonArray("nearbyCandidates").size() > 0) {
            JsonObject first = receipt.getAsJsonArray("nearbyCandidates").get(0).getAsJsonObject();
            if (first.has("line")) lineNumber = first.get("line").getAsInt();
        } else if (receipt.has("expectedLine") && receipt.get("expectedLine").isJsonPrimitive()) {
            lineNumber = receipt.get("expectedLine").getAsInt();
        }
        if (lineNumber < 1) return out;
        int from = lineNumber - 1;
        for (int i = from; i < currentFileLines.size() && out.size() < 8; i++) out.add(currentFileLines.get(i));
        return out;
    }

    private static List<Integer> findAll(List<PhysLine> lines, List<String> target, int from, MatchLevel level, boolean endsAtEof) {
        List<Integer> out = new ArrayList<Integer>();
        for (int start = Math.max(0, from); start + target.size() <= lines.size(); start++) {
            if (endsAtEof && start + target.size() != lines.size()) continue;
            boolean match = true;
            for (int i = 0; i < target.size(); i++) {
                if (!lineMatches(lines.get(start + i).content, target.get(i), level)) { match = false; break; }
            }
            if (match) out.add(start);
        }
        return out;
    }

    private static boolean lineMatches(String fileLine, String pattern, MatchLevel level) {
        switch (level) {
            case L0_EXACT: return fileLine.equals(pattern);
            case L1_TRAILING_WS: return stripTrailing(fileLine).equals(stripTrailing(pattern));
            case L2_TRIM: return fileLine.trim().equals(pattern.trim());
            case L3_UNICODE: return normalizePunctuation(fileLine.trim()).equals(normalizePunctuation(pattern.trim()));
            default: return false;
        }
    }

    private static String stripTrailing(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    /** 严格字符一对一映射：不改变字符数、不合并行。 */
    static String normalizePunctuation(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) sb.append(normalizePunctuationChar(s.charAt(i)));
        return sb.toString();
    }

    private static char normalizePunctuationChar(char c) {
        switch (c) {
            case '\u2018': case '\u2019': case '\u201a': case '\u201b': case '\u2032': case '\uFF07': return '\'';
            case '\u201c': case '\u201d': case '\u201e': case '\u201f': case '\u2033': case '\uFF02': return '"';
            case '\u2010': case '\u2011': case '\u2012': case '\u2013': case '\u2014': case '\u2015': case '\u2212': return '-';
            case '\uFF0c': return ',';
            case '\u3002': case '\uFF0e': return '.';
            case '\uFF1a': return ':';
            case '\uFF1b': return ';';
            case '\uFF08': return '(';
            case '\uFF09': return ')';
            case '\u3010': return '[';
            case '\u3011': return ']';
            case '\uFF5b': return '{';
            case '\uFF5d': return '}';
            case '\uFF01': return '!';
            case '\uFF1f': return '?';
            default: return c;
        }
    }

    private static double windowSimilarity(List<PhysLine> lines, List<String> oldLines, int start, MatchLevel level) {
        int same = 0;
        for (int i = 0; i < oldLines.size(); i++) {
            if (lineMatches(lines.get(start + i).content, oldLines.get(i), level)) same++;
        }
        return oldLines.isEmpty() ? 0.0 : (double) same / oldLines.size();
    }

    private static double plainWindowSimilarity(List<PhysLine> lines, List<String> oldLines, int start) {
        if (oldLines.isEmpty()) return 0;
        double sum = 0;
        for (int i = 0; i < oldLines.size(); i++) sum += singleLineSimilarity(lines.get(start + i).content, oldLines.get(i));
        return sum / oldLines.size();
    }

    private static double singleLineSimilarity(String a, String b) {
        if (a.equals(b)) return 1.0;
        String left = a.length() > 300 ? a.substring(0, 300) : a;
        String right = b.length() > 300 ? b.substring(0, 300) : b;
        int n = left.length(), m = right.length();
        int maxLen = Math.max(n, m);
        if (maxLen == 0) return 1.0;
        int[] prev = new int[m + 1];
        int[] cur = new int[m + 1];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            for (int j = 1; j <= m; j++) {
                int cost = left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        return Math.max(0.0, 1.0 - (double) prev[m] / maxLen);
    }

    private static String exactSnippet(List<PhysLine> lines, int start, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            String line = lines.get(start + i).content;
            int added = line.length() + (i > 0 ? 1 : 0);
            if (sb.length() + added > MAX_SNIPPET_CHARS) break;
            if (i > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    private static String previewOf(List<PhysLine> lines, int start) {
        String raw = start >= 0 && start < lines.size() ? lines.get(start).content : "";
        String redacted;
        try { redacted = SecretRedactor.redact(raw); } catch (RuntimeException e) { redacted = raw; }
        String one = redacted.replace('\r', ' ').replace('\n', ' ').trim();
        return one.length() > MAX_PREVIEW_CHARS ? one.substring(0, MAX_PREVIEW_CHARS) : one;
    }

    private static String buildNextText(List<PhysLine> original, String nl, List<Span> spans) {
        List<PhysLine> out = new ArrayList<PhysLine>();
        int cursor = 0;
        for (Span span : spans) {
            while (cursor < span.start) out.add(original.get(cursor++));
            int oldCursor = span.start;
            for (Entry e : span.hunk.entries) {
                if (e.prefix == ' ') {
                    PhysLine orig = original.get(oldCursor++);
                    out.add(new PhysLine(orig.content, orig.terminator));
                } else if (e.prefix == '-') {
                    oldCursor++;
                } else {
                    out.add(new PhysLine(e.text, nl));
                }
                if (e.noNewlineAfter && !out.isEmpty()) {
                    PhysLine last = out.get(out.size() - 1);
                    last.explicitNoNewline = true;
                    last.terminator = "";
                }
            }
            cursor = span.end;
        }
        while (cursor < original.size()) out.add(original.get(cursor++));

        for (int i = 0; i + 1 < out.size(); i++) {
            PhysLine l = out.get(i);
            if (!l.explicitNoNewline && l.terminator.isEmpty()) l.terminator = nl;
        }
        boolean originalEndsWithNewline = original.isEmpty() || !original.get(original.size() - 1).terminator.isEmpty();
        boolean lastOriginalTouched = !original.isEmpty() && !spans.isEmpty()
                && spans.get(spans.size() - 1).end == original.size();
        if (!out.isEmpty() && (lastOriginalTouched || out.get(out.size() - 1).explicitNoNewline)) {
            PhysLine last = out.get(out.size() - 1);
            last.terminator = last.explicitNoNewline ? "" : (originalEndsWithNewline ? nl : "");
        }
        StringBuilder sb = new StringBuilder();
        for (PhysLine l : out) sb.append(l.content).append(l.terminator);
        return sb.toString();
    }

    private static List<PhysLine> splitPhysical(String text) {
        List<PhysLine> out = new ArrayList<PhysLine>();
        int pos = 0;
        while (pos < text.length()) {
            int nlIdx = text.indexOf('\n', pos);
            if (nlIdx < 0) {
                String tail = text.substring(pos);
                if (tail.endsWith("\r")) out.add(new PhysLine(tail.substring(0, tail.length() - 1), "\r"));
                else out.add(new PhysLine(tail, ""));
                pos = text.length();
            } else {
                String seg = text.substring(pos, nlIdx);
                boolean cr = seg.endsWith("\r");
                out.add(new PhysLine(cr ? seg.substring(0, seg.length() - 1) : seg, cr ? "\r\n" : "\n"));
                pos = nlIdx + 1;
            }
        }
        return out;
    }

    static String dominantNewline(String text) {
        int crlf = 0, lf = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                if (i > 0 && text.charAt(i - 1) == '\r') crlf++; else lf++;
            }
        }
        return crlf > lf ? "\r\n" : "\n";
    }

    static String abbreviate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max) + "...");
    }
}
