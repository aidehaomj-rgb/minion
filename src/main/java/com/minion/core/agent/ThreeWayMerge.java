package com.minion.core.agent;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 行级三方合并（2026-12-03，开发说明《多子 Agent 长任务可靠性修复》§5；纯函数，不依赖 JavaFX）。
 *
 * <p>输入 base（派发时的目标）、ours（合并时主目录里的目标）、theirs（子 Agent 的产物），输出：
 * <ul>
 *   <li>base→ours 与 base→theirs 都没改：无需写入；</li>
 *   <li>只有一边改了：采用改过的那边（theirs 改了就采用 theirs，ours 改了就保留 ours）；</li>
 *   <li>两边都改但区域不重叠：自动合并非冲突区域；</li>
 *   <li>两边改了同一行或相邻区域：冲突，不生成可误提交的半成品——调用方拿到的 merged 文本只是带
 *       {@code <<<<<<< ours / ======= / >>>>>>> theirs} 标记的预览。</li>
 * </ul>
 * 保持编码（UTF-8 含 BOM / GBK）与换行风格（按 ours 的主换行）；解不了码或含 NUL 的二进制不做行合并，
 * 只在“一边没变”时整文件采用，否则按冲突处理。超大文本按整段冲突，不猜。
 */
public final class ThreeWayMerge {

    /** 行数超过这个规模不做逐行对齐（LCS 二次方开销），直接按冲突处理 */
    static final int MAX_LINES = 20000;

    public enum Status { NO_CHANGE, TAKE_THEIRS, KEEP_OURS, MERGED, CONFLICT, BINARY_CONFLICT }

    public static final class Result {
        public final Status status;
        /** 合并后的字节；CONFLICT 时是带冲突标记的预览，不得写入目标 */
        public final byte[] merged;
        /** 冲突块数 */
        public final int conflicts;
        /** 使用的字符集（二进制时为 null） */
        public final Charset charset;
        /** 一句话结论 */
        public final String summary;

        Result(Status status, byte[] merged, int conflicts, Charset charset, String summary) {
            this.status = status; this.merged = merged; this.conflicts = conflicts; this.charset = charset; this.summary = summary;
        }
    }

    private ThreeWayMerge() { }

    public static Result merge(byte[] base, byte[] ours, byte[] theirs) {
        String baseHash = hash(base), oursHash = hash(ours), theirsHash = hash(theirs);
        if (oursHash.equals(theirsHash)) return new Result(Status.NO_CHANGE, ours, 0, null, "目标与子Agent产物一致，无需写入");
        if (base != null && baseHash.equals(theirsHash)) return new Result(Status.KEEP_OURS, ours, 0, null, "子Agent没有改这个文件，保留主目录现状");
        if (base != null && baseHash.equals(oursHash)) return new Result(Status.TAKE_THEIRS, theirs, 0, null, "主目录没改，采用子Agent产物");
        if (base == null) {
            // 没有基线（非隔离输出目录 / 派发时不存在的新文件）：目标为空就采用产物；目标已有不同内容不能证明谁改了什么——不覆盖
            if (ours.length == 0) return new Result(Status.TAKE_THEIRS, theirs, 0, null, "目标原本为空，采用子Agent产物");
            return new Result(Status.CONFLICT, conflictPreview(ours, theirs, null, null), 1, null,
                    "没有派发基线，目标已有不同内容：不覆盖，需人工裁决（或先让子Agent基于最新目标重做）");
        }
        Text b = decode(base), o = decode(ours), t = decode(theirs);
        if (b.binary || o.binary || t.binary || b.charset == null || o.charset == null || t.charset == null)
            return new Result(Status.BINARY_CONFLICT, ours, 1, null, "二进制或无法解码的文件两边都改了：不做合并，保留主目录现状，需人工处理");
        List<String> bl = split(b.text), ol = split(o.text), tl = split(t.text);
        if (bl.size() > MAX_LINES || ol.size() > MAX_LINES || tl.size() > MAX_LINES)
            return new Result(Status.CONFLICT, ours, 1, o.charset, "文件过大（超过 " + MAX_LINES + " 行），两边都有改动：不做自动合并，需人工处理");
        List<Hunk> oursHunks = hunks(bl, ol), theirsHunks = hunks(bl, tl);
        StringBuilder out = new StringBuilder();
        int conflicts = 0, pos = 0, i = 0, j = 0;
        while (pos < bl.size() || i < oursHunks.size() || j < theirsHunks.size()) {
            Hunk oh = i < oursHunks.size() ? oursHunks.get(i) : null;
            Hunk th = j < theirsHunks.size() ? theirsHunks.get(j) : null;
            if (oh == null && th == null) { emit(out, bl, pos, bl.size()); pos = bl.size(); break; }
            if (oh != null && th != null) {
                boolean overlap = overlaps(oh, th);
                if (overlap) {
                    // 冲突区 = 两个块覆盖的 base 范围之并；再把紧挨着的后续块也吸进来（相邻改动同样算冲突）
                    int from = Math.min(oh.baseFrom, th.baseFrom), to = Math.max(oh.baseTo, th.baseTo);
                    int oi = i + 1, tj = j + 1;
                    while (true) {
                        boolean grew = false;
                        if (oi < oursHunks.size() && oursHunks.get(oi).baseFrom <= to) { to = Math.max(to, oursHunks.get(oi).baseTo); oi++; grew = true; }
                        if (tj < theirsHunks.size() && theirsHunks.get(tj).baseFrom <= to) { to = Math.max(to, theirsHunks.get(tj).baseTo); tj++; grew = true; }
                        if (!grew) break;
                    }
                    emit(out, bl, pos, from);
                    List<String> oursSide = side(ol, oursHunks, i, oi, bl, from, to);
                    List<String> theirsSide = side(tl, theirsHunks, j, tj, bl, from, to);
                    if (sameLines(oursSide, theirsSide)) {
                        out.append(join(oursSide));   // 两边改成了一样的内容：不算冲突
                    } else {
                        out.append("<<<<<<< ours（主目录当前）\n").append(join(oursSide));
                        out.append("=======\n").append(join(theirsSide));
                        out.append(">>>>>>> theirs（子Agent产物）\n");
                        conflicts++;
                    }
                    pos = to; i = oi; j = tj; continue;
                }
                }
            // 两边各改各的、互不重叠：先落 base 靠前的那个块
            if (oh != null && (th == null || oh.baseFrom <= th.baseFrom)) {
                emit(out, bl, pos, oh.baseFrom); out.append(join(ol.subList(oh.otherFrom, oh.otherTo)));
                pos = oh.baseTo; i++; continue;
            }
            emit(out, bl, pos, th.baseFrom); out.append(join(tl.subList(th.otherFrom, th.otherTo)));
            pos = th.baseTo; j++;
        }
        if (conflicts > 0)
            return new Result(Status.CONFLICT, encode(out.toString(), o, true), conflicts, o.charset,
                    conflicts + " 处冲突（两边改了同一行或相邻区域）：不自动覆盖，需人工裁决");
        return new Result(Status.MERGED, encode(out.toString(), o, false), 0, o.charset, "两边改了不同区域：已自动合并，仍需联合验证");
    }

    // ==================== 内部 ====================

    private static final class Hunk {
        final int baseFrom, baseTo, otherFrom, otherTo;
        Hunk(int bf, int bt, int of, int ot) { baseFrom = bf; baseTo = bt; otherFrom = of; otherTo = ot; }
    }

    private static boolean overlaps(Hunk a, Hunk b) {
        // 相邻（中间没有未改动的 base 行隔开）也算重叠：两边的插入落在同一点时无法判断先后
        return a.baseFrom <= b.baseTo && b.baseFrom <= a.baseTo;
    }

    /** base[lo, hi) 之前到该块为止，取 other 侧对应的行：块覆盖的范围 [from,to) 内各 hunk 的替换行 + 未改的 base 行 */
    private static List<String> side(List<String> other, List<Hunk> hunks, int fromIdx, int toIdx, List<String> base, int from, int to) {
        List<String> out = new ArrayList<String>();
        int pos = from;
        for (int k = fromIdx; k < toIdx; k++) {
            Hunk h = hunks.get(k);
            for (int p = pos; p < Math.min(h.baseFrom, to); p++) out.add(base.get(p));
            out.addAll(other.subList(h.otherFrom, h.otherTo));
            pos = Math.max(pos, Math.min(h.baseTo, to));
        }
        for (int p = pos; p < to; p++) out.add(base.get(p));
        return out;
    }

    private static void emit(StringBuilder out, List<String> lines, int from, int to) {
        for (int i = from; i < to && i < lines.size(); i++) out.append(lines.get(i));
    }

    private static String join(List<String> lines) { StringBuilder b = new StringBuilder(); for (String s : lines) b.append(s); return b.toString(); }

    private static boolean sameLines(List<String> a, List<String> b) { return a.equals(b); }

    /** base → other 的变更块（LCS） */
    static List<Hunk> hunks(List<String> base, List<String> other) {
        int n = base.size(), m = other.size();
        if ((long) n * m > 4_000_000L) {
            // 规模过大：整段视为一个块（调用方已按 MAX_LINES 拦截，这里只是兜底）
            List<Hunk> one = new ArrayList<Hunk>();
            if (n > 0 || m > 0) one.add(new Hunk(0, n, 0, m));
            return one;
        }
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) for (int j = m - 1; j >= 0; j--)
            lcs[i][j] = base.get(i).equals(other.get(j)) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
        List<Hunk> hunks = new ArrayList<Hunk>();
        int i = 0, j = 0;
        while (i < n || j < m) {
            if (i < n && j < m && base.get(i).equals(other.get(j))) { i++; j++; continue; }
            int bi = i, bj = j;
            while (i < n || j < m) {
                if (i < n && j < m && base.get(i).equals(other.get(j))) break;
                if (j < m && (i >= n || lcs[i][j + 1] >= lcs[i + 1][j])) j++; else i++;
            }
            // 把紧随其后的纯删除/纯插入合并进同一块，避免相邻块交替造成误判
            hunks.add(new Hunk(bi, i, bj, j));
        }
        return mergeAdjacent(hunks);
    }

    /** 相邻（中间无未改动行）的块合成一块 */
    private static List<Hunk> mergeAdjacent(List<Hunk> hunks) {
        List<Hunk> out = new ArrayList<Hunk>();
        for (Hunk h : hunks) {
            if (!out.isEmpty()) {
                Hunk last = out.get(out.size() - 1);
                if (h.baseFrom <= last.baseTo && h.otherFrom <= last.otherTo) {
                    out.set(out.size() - 1, new Hunk(last.baseFrom, Math.max(last.baseTo, h.baseTo), last.otherFrom, Math.max(last.otherTo, h.otherTo)));
                    continue;
                }
            }
            out.add(h);
        }
        return out;
    }

    private static final class Text { String text; Charset charset; boolean binary; boolean bom; }

    private static Text decode(byte[] bytes) {
        Text t = new Text();
        if (bytes == null) bytes = new byte[0];
        if (hasNul(bytes)) { t.binary = true; return t; }
        if (startsWithBom(bytes)) { t.charset = StandardCharsets.UTF_8; t.bom = true; t.text = new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8); return t; }
        try {
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(bytes);
            java.nio.charset.CodingErrorAction REPORT = java.nio.charset.CodingErrorAction.REPORT;
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT).decode(in).toString();
            t.charset = StandardCharsets.UTF_8; t.text = new String(bytes, StandardCharsets.UTF_8); return t;
        } catch (java.nio.charset.CharacterCodingException notUtf8) { /* 再试 GBK */ }
        try {
            java.nio.charset.Charset gbk = Charset.forName("GBK");
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(bytes);
            java.nio.charset.CodingErrorAction REPORT = java.nio.charset.CodingErrorAction.REPORT;
            gbk.newDecoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT).decode(in).toString();
            t.charset = gbk; t.text = new String(bytes, gbk); return t;
        } catch (java.nio.charset.CharacterCodingException notGbk) { t.binary = true; return t; }
    }

    /** 按字节比较的哈希（base/ours/theirs 为 null 时按空） */
    private static String hash(byte[] b) {
        if (b == null) return "";
        StringBuilder out = new StringBuilder();
        try { for (byte v : java.security.MessageDigest.getInstance("SHA-256").digest(b)) out.append(String.format("%02x", v & 255)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        return out.toString();
    }

    /** 输出时按 ours 的换行风格统一；冲突预览里的标记行也用同一种换行 */
    private static byte[] encode(String text, Text ours, boolean preview) {
        String eol = dominantEol(ours.text);
        String unified = text.replace("\r\n", "\n");
        if (!"\n".equals(eol)) unified = unified.replace("\n", eol);
        byte[] body = unified.getBytes(ours.charset);
        if (!ours.bom) return body;
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF; withBom[1] = (byte) 0xBB; withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        return withBom;
    }

    private static String dominantEol(String text) {
        int crlf = 0, lf = 0;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') { if (i > 0 && text.charAt(i - 1) == '\r') crlf++; else lf++; }
        return crlf > lf ? "\r\n" : "\n";
    }

    /** 按行切分并保留每行自己的换行；没有 BOM 处理（BOM 在 decode 时已剥离，输出时由 ours 的开头补回） */
    private static List<String> split(String text) {
        List<String> lines = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') { lines.add(text.substring(start, i + 1)); start = i + 1; }
            else if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') { /* 下一个循环处理 \n */ }
            else if (c == '\r') { lines.add(text.substring(start, i + 1)); start = i + 1; }
        }
        if (start < text.length()) lines.add(text.substring(start));
        return lines;
    }

    private static byte[] conflictPreview(byte[] ours, byte[] theirs, byte[] base, Charset charset) {
        Text o = decode(ours), t = decode(theirs);
        if (o.binary || t.binary) return ours;
        if (o.charset == null) return ours;
        String text = "<<<<<<< ours（主目录当前）\n" + o.text + ("\n".equals(dominantEol(o.text)) ? "\n" : "\r\n")
                + "=======\n" + t.text + ("\n".equals(dominantEol(t.text)) ? "\n" : "\r\n")
                + ">>>>>>> theirs（子Agent产物）\n";
        return encode(text, o, true);
    }

    private static boolean hasNul(byte[] b) { for (byte x : b) if (x == 0) return true; return false; }
    private static boolean startsWithBom(byte[] b) { return b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF; }
}
