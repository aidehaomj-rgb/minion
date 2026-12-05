package com.minion.core.agent;

import java.util.ArrayList;
import java.util.List;

/**
 * 裸文本里的本机路径（Win7 内网适配开发文档 T7）。模型常常直接写路径而不写成 Markdown 链接，以前就是纯文本：
 * 既不可点击，也不会被登记为成果。这里只做字符串识别，<b>不做任何 IO</b>（渲染线程上不能读盘），存在性留给
 * 点击时的 LocalFileLinks.open / reveal 校验；可执行文件不自动运行的判断也仍在那一边。
 *
 * <p>认（保守，宁漏勿误）：</p>
 * <ul>
 * <li>Windows 绝对路径：盘符开头，含盘符根目录 {@code E:\}。路径里的空格只在后面跟着分隔符或扩展名时才算路径的一部分，
 *     所以 {@code D:\My Docs\a.docx} 不会被截断，{@code D:\out\a.docx 请查收} 也不会把后半句吞进去；
 *     文件名中间的成对括号属于路径（季度(终稿).xlsx），路径末尾再拖一个括号组视为注释（a.docx(共3页)）</li>
 * <li>{@code file:///} URI</li>
 * <li>相对路径：含路径分隔符、以交付扩展名结尾（{@link DeliverableFormats}，不另建列表）</li>
 * <li>被引号 / 书名号包起来的绝对路径到配对的引号为止（允许空格与标点）</li>
 * </ul>
 * 不认：URL（含 ://）、域名样式的第一段、没有分隔符的文件名、代码块与行内代码、{@code 10:30} 这类时间。
 * 已是 Markdown 链接的片段由调用方保证不送进来。
 */
public final class BarePaths {
    /** 一次识别最多给出多少个：回复是不可信输出，不能让它变出无界的链接控件 */
    public static final int MAX_MATCHES = 128;
    private static final int MAX_QUOTED = 1024, MAX_EXT = 6;
    private static final char BACKSLASH = (char) 92;
    /** 引号 / 书名号：开与关一一对应 */
    private static final String OPENERS = "\"'“‘「『《【", CLOSERS = "\"'”’」』》】";
    private static final String GROUP_OPENERS = "([{“‘「『《【", GROUP_CLOSERS = ")]}”’」』》】";

    public static final class Match {
        /** 在原文本里的区间 [start, end) */
        public final int start, end;
        /** 链接目标：就是原文片段本身（不归一化、不解码） */
        public final String href;
        Match(int start, int end, String href) { this.start = start; this.end = end; this.href = href; }
    }

    private BarePaths() { }

    /** 快速判断：这段文本有没有可能含路径（没有分隔符和冒号就一定没有） */
    public static boolean couldContain(String text) {
        return text != null && (text.indexOf('/') >= 0 || text.indexOf(BACKSLASH) >= 0 || text.indexOf(':') >= 0);
    }

    public static List<Match> find(String text) {
        List<Match> out = new ArrayList<Match>();
        if (!couldContain(text)) return out;
        String masked = maskCode(text);
        int n = masked.length(), i = 0;
        while (i < n && out.size() < MAX_MATCHES) {
            char c = masked.charAt(i);
            if (OPENERS.indexOf(c) >= 0 && pathBodyStart(masked, i + 1) >= 0) {
                int close = closer(masked, i + 1, OPENERS.indexOf(c));
                if (close > 0) {
                    String path = masked.substring(i + 1, close).trim();
                    if (!path.isEmpty()) out.add(new Match(i + 1, close, path));
                    i = close + 1;
                    continue;
                }
            }
            int body = pathBodyStart(masked, i);
            if (body >= 0 && !insideToken(masked, i)) {
                int end = grow(masked, i, body);
                out.add(new Match(i, end, masked.substring(i, end)));
                i = Math.max(end, i + 1);
            } else if (isNameChar(c)) {
                int end = i;
                while (end < n && (isNameChar(masked.charAt(end)) || isSeparator(masked.charAt(end)))) end++;
                String run = trimTail(masked.substring(i, end));
                if (end - i > 1 && isRelative(run)) out.add(new Match(i, i + run.length(), run));
                i = end;
            } else i++;
        }
        return out;
    }

    // ---------- 起点 ----------

    /** at 处是不是一个绝对路径的开头（盘符 / file:）；是则返回路径主体的起点，不是返回 -1 */
    private static int pathBodyStart(String text, int at) {
        if (at >= text.length()) return -1;
        if (text.regionMatches(true, at, "file:", 0, 5)) {
            int slashes = at + 5, k = 0;
            while (slashes < text.length() && text.charAt(slashes) == '/') { k++; slashes++; }
            // file:///D:/… 里盘符后面那个冒号是路径的一部分
            if (k >= 1 && k <= 3 && slashes + 2 < text.length() && isAsciiLetter(text.charAt(slashes))
                    && text.charAt(slashes + 1) == ':' && isSeparator(text.charAt(slashes + 2))) slashes += 2;
            return k >= 1 && k <= 3 && slashes < text.length() && isPathChar(text.charAt(slashes)) ? slashes : -1;
        }
        return at + 2 < text.length() && isAsciiLetter(text.charAt(at)) && text.charAt(at + 1) == ':' && isSeparator(text.charAt(at + 2))
                ? at + 3 : -1;
    }

    /** 盘符 / file: 前面不能紧挨着单词字符或分隔符：挡住 https:// 里的 s://、host:8080 这类 */
    private static boolean insideToken(String text, int at) {
        if (at == 0) return false;
        char p = text.charAt(at - 1);
        return Character.isLetterOrDigit(p) || isSeparator(p) || ".:@-_".indexOf(p) >= 0;
    }

    private static int closer(String text, int from, int openerIndex) {
        int at = text.indexOf(CLOSERS.charAt(openerIndex), from);
        if (at < 0 || at - from > MAX_QUOTED) return -1;
        return text.substring(from, at).indexOf('\n') < 0 ? at : -1;   // 引号不能跨行
    }

    // ---------- 绝对路径：空格后面那一段带分隔符、或者给路径补上扩展名，才算是路径的一部分 ----------

    private static int grow(String text, int start, int body) {
        int end = runEnd(text, body);
        for (int guard = 0; guard < 64 && end < text.length() && text.charAt(end) == ' '; guard++) {
            int segStart = end + 1, segEnd = runEnd(text, segStart);
            if (segEnd == segStart) break;
            boolean continues = firstSeparator(text.substring(segStart, segEnd)) >= 0;
            boolean completes = !endsWithExtension(text, end) && endsWithExtension(text, segEnd)
                    && (segEnd >= text.length() || !isPathChar(text.charAt(segEnd)));
            if (continues || completes) end = segEnd;
            else break;
        }
        return trimEnd(text, start, end);
    }

    private static boolean endsWithExtension(String text, int end) {
        int dot = end - 1, digits = 0;
        while (dot >= 0 && isAlnum(text.charAt(dot)) && ++digits <= MAX_EXT) dot--;
        return digits > 0 && digits <= MAX_EXT && dot >= 0 && text.charAt(dot) == '.' && dot > 0
                && isAsciiLetter(text.charAt(dot + 1)) && !isSeparator(text.charAt(dot - 1));
    }

    /** 拖在“名字.扩展名”后面的括号组是注释，不属于路径：a.docx(共 3 页)、a.docx(终稿)。
     *  文件名中间的括号（季度(终稿).xlsx）前面没有扩展名，不受影响 */
    private static int dropTrailingNote(String text, int start, int end) {
        for (int open = end - 1; open > start; open--) {
            char c = text.charAt(open);
            if (isSeparator(c)) break;                       // 括号在别的路径段里，不是最后这一段的
            if (c == '(' && endsWithExtension(text, open)) return open;
        }
        return end;
    }

    /** 结尾的句点、没有配对的右括号 / 右引号，都不属于路径 */
    private static int trimEnd(String text, int start, int end) {
        end = dropTrailingNote(text, start, end);
        while (end > start) {
            char c = text.charAt(end - 1);
            int kind = GROUP_CLOSERS.indexOf(c);
            if (c != '.' && c != ';' && kind < 0) break;
            if (kind < 0 || count(text, start, end, GROUP_OPENERS.charAt(kind)) < count(text, start, end, c)) end--;
            else break;
        }
        return end;
    }

    private static int runEnd(String text, int from) {
        int i = from;
        while (i < text.length() && isPathChar(text.charAt(i))) i++;
        return i;
    }

    // ---------- 相对路径 ----------

    private static boolean isRelative(String run) {
        int firstSep = firstSeparator(run);
        if (firstSep < 0 || run.contains("://")) return false;
        String first = run.substring(0, firstSep);
        // 第一段带点的（www.example.com/a.docx）像域名；./ 与 ../ 例外
        if (!first.equals(".") && !first.equals("..") && first.indexOf('.') >= 0) return false;
        return DeliverableFormats.isDeliverable(run);
    }

    private static int firstSeparator(String run) {
        int slash = run.indexOf('/'), back = run.indexOf(BACKSLASH);
        return slash < 0 ? back : back < 0 ? slash : Math.min(slash, back);
    }

    /** 结尾的句点、连接符不属于文件名 */
    private static String trimTail(String run) {
        int end = run.length();
        while (end > 0 && "._-~+".indexOf(run.charAt(end - 1)) >= 0) end--;
        return run.substring(0, end);
    }

    // ---------- 字符类 ----------

    private static boolean isSeparator(char c) { return c == '/' || c == BACKSLASH; }
    private static boolean isAsciiLetter(char c) { return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z'; }
    private static boolean isAlnum(char c) { return isAsciiLetter(c) || c >= '0' && c <= '9'; }

    /** 相对路径里的字符：字母数字（含中文）、_.~+- 与分隔符 */
    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '~' || c == '+' || c == '-';
    }

    /** 绝对路径里的字符：除了空白、Windows 文件名不允许的字符和标点之外都算 */
    private static boolean isPathChar(char c) {
        if (Character.isWhitespace(c)) return false;
        if ("<>\":|?*`;,!?'}".indexOf(c) >= 0) return false;
        return "，。；：！？、）】》」』”’".indexOf(c) < 0;
    }

    private static int count(String text, int from, int to, char c) {
        int n = 0;
        for (int i = from; i < to; i++) if (text.charAt(i) == c) n++;
        return n;
    }

    // ---------- 代码不参与识别 ----------

    /** 把代码块（``` / ~~~ 围栏）与行内代码换成等长的空格：下标不变，里面的路径不识别 */
    static String maskCode(String text) {
        char[] chars = text.toCharArray();
        int n = chars.length, i = 0;
        String fence = null;
        while (i < n) {
            int lineEnd = text.indexOf('\n', i);
            if (lineEnd < 0) lineEnd = n;
            String trimmed = text.substring(i, lineEnd).trim();
            if (fence == null && (trimmed.startsWith("```") || trimmed.startsWith("~~~"))) {
                fence = trimmed.substring(0, 3);
                mask(chars, i, lineEnd);
            } else if (fence != null) {
                mask(chars, i, lineEnd);
                if (trimmed.startsWith(fence)) fence = null;
            } else maskInline(chars, i, lineEnd);
            i = lineEnd + 1;
        }
        return new String(chars);
    }

    /** 行内代码：同一种反引号成对出现才算（`x`、``x``） */
    private static void maskInline(char[] chars, int from, int to) {
        int i = from;
        while (i < to) {
            if (chars[i] != '`') { i++; continue; }
            int ticks = 0;
            while (i + ticks < to && chars[i + ticks] == '`') ticks++;
            StringBuilder run = new StringBuilder();
            for (int k = 0; k < ticks; k++) run.append('`');
            int close = new String(chars, i + ticks, to - i - ticks).indexOf(run.toString());
            if (close >= 0) { mask(chars, i, i + ticks + close + ticks); i += ticks + close + ticks; }
            else i += ticks;
        }
    }

    private static void mask(char[] chars, int from, int to) {
        for (int i = from; i < to; i++) if (chars[i] != '\n') chars[i] = ' ';
    }
}
