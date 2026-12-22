package com.minion.core.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Edit 精确匹配 0 命中后的保守回退：① 剥离 Read 行号前缀（仅当 oldString 非空行全部带行号前缀，
 * 且 newString 为空或非空行也全部带相同 ": " 行号格式时，对两者同时剥离）；② 弯直引号等价匹配。
 * 纯函数，返回在（已归一化为 LF 的）文件文本上的替换结果；不直接写文件，重验唯一性。
 */
public final class EditFuzzySupport {

    /** ReadTool 行号格式为 (i+1) + ": "；兼容模型在数字前多写的少量空格，冒号后要求恰好一个空格 */
    public static final Pattern READ_LINE_PREFIX = Pattern.compile("^(\\s*\\d{1,7}: )(.*)$");

    public static final class FallbackResult {
        public static final int NOT_FOUND = 0;
        public static final int APPLIED = 1;
        public static final int AMBIGUOUS = 2;

        public final int status;
        public final String updatedText;
        public final int replacements;
        public final String mode;

        private FallbackResult(int status, String updatedText, int replacements, String mode) {
            this.status = status;
            this.updatedText = updatedText;
            this.replacements = replacements;
            this.mode = mode;
        }

        static FallbackResult notFound() { return new FallbackResult(NOT_FOUND, null, 0, ""); }
        static FallbackResult applied(String text, int n, String mode) { return new FallbackResult(APPLIED, text, n, mode); }
        static FallbackResult ambiguous(String mode) { return new FallbackResult(AMBIGUOUS, null, 0, mode); }
    }

    private EditFuzzySupport() { }

    public static boolean canStripBoth(String matchOld, String matchNew) {
        if (matchOld == null || matchOld.isEmpty()) return false;
        String[] oldLines = matchOld.split("\n", -1);
        boolean sawNonEmptyOld = false;
        for (String line : oldLines) {
            if (line.isEmpty()) continue;
            sawNonEmptyOld = true;
            if (!READ_LINE_PREFIX.matcher(line).matches()) return false;
        }
        if (!sawNonEmptyOld) return false;
        if (matchNew == null || matchNew.isEmpty()) return true;
        for (String line : matchNew.split("\n", -1)) {
            if (line.isEmpty()) continue;
            if (!READ_LINE_PREFIX.matcher(line).matches()) return false;
        }
        return true;
    }

    public static String stripLineNumbers(String text) {
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            Matcher m = READ_LINE_PREFIX.matcher(lines[i]);
            sb.append(m.matches() ? m.group(2) : lines[i]);
            if (i + 1 < lines.length) sb.append('\n');
        }
        return sb.toString();
    }

    /** 弯单双引号一对一归一为直引号（长度不变，索引与原文一一对应） */
    public static String normalizeQuotes(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '‘' || c == '’') c = '\'';
            else if (c == '“' || c == '”') c = '"';
            sb.append(c);
        }
        return sb.toString();
    }

    private static final class Stage {
        final String oldText, newText, label;
        final boolean quoteNorm;
        Stage(String oldText, String newText, String label, boolean quoteNorm) {
            this.oldText = oldText;
            this.newText = newText;
            this.label = label;
            this.quoteNorm = quoteNorm;
        }
    }

    /** 按顺序尝试：剥行号精确 → 原 old 弯直引号 → 剥行号后弯直引号；某一步有命中即停（≥2 且非 replaceAll 直接判歧义）。 */
    public static FallbackResult fallback(String matchContent, String matchOld, String matchNew, boolean replaceAll) {
        boolean strip = canStripBoth(matchOld, matchNew);
        String strippedOld = strip ? stripLineNumbers(matchOld) : null;
        String strippedNew = strip ? (matchNew == null || matchNew.isEmpty() ? "" : stripLineNumbers(matchNew)) : null;
        List<Stage> stages = new ArrayList<Stage>();
        if (strip) stages.add(new Stage(strippedOld, strippedNew, "行号前缀剥离", false));
        stages.add(new Stage(matchOld, matchNew, "弯直引号归一", true));
        if (strip) stages.add(new Stage(strippedOld, strippedNew, "行号前缀剥离+弯直引号归一", true));

        for (Stage stage : stages) {
            if (stage.oldText.isEmpty()) continue;
            if (stage.quoteNorm) {
                String normContent = normalizeQuotes(matchContent);
                String normOld = normalizeQuotes(stage.oldText);
                FallbackResult r = replaceByNormalized(matchContent, normContent, normOld, stage.newText, replaceAll, stage.label);
                if (r.status != FallbackResult.NOT_FOUND) return r;
            } else {
                List<int[]> spans = findSpans(matchContent, stage.oldText);
                if (!spans.isEmpty()) return applySpans(matchContent, stage.oldText.length(), spans, stage.newText, replaceAll, stage.label);
            }
        }
        return FallbackResult.notFound();
    }

    private static FallbackResult replaceByNormalized(String original, String normContent, String normOld,
                                                      String newText, boolean replaceAll, String label) {
        List<int[]> spans = findSpans(normContent, normOld);
        if (spans.isEmpty()) return FallbackResult.notFound();
        return applySpans(original, normOld.length(), spans, newText, replaceAll, label);
    }

    private static FallbackResult applySpans(String content, int matchLen, List<int[]> spans,
                                             String newText, boolean replaceAll, String label) {
        if (spans.size() > 1 && !replaceAll) return FallbackResult.ambiguous(label);
        StringBuilder sb = new StringBuilder(content.length() + newText.length() * spans.size());
        int pos = 0;
        for (int[] span : spans) {
            sb.append(content, pos, span[0]).append(newText);
            pos = span[0] + matchLen;
        }
        sb.append(content, pos, content.length());
        return FallbackResult.applied(sb.toString(), spans.size(), label);
    }

    static List<int[]> findSpans(String content, String needle) {
        List<int[]> out = new ArrayList<int[]>();
        if (needle.isEmpty()) return out;
        int idx = 0;
        while ((idx = content.indexOf(needle, idx)) != -1) {
            out.add(new int[]{idx, idx + needle.length()});
            idx += needle.length();
        }
        return out;
    }
}
