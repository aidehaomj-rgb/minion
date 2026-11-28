package com.minion.core.tools;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 网页转纯文本：一遍线性扫描（不用回溯正则，几 MB 的页面也是毫秒级）。
 *  跳过脚本/样式/注释与标签，块级元素处换行，&lt;a href&gt; 输出成 [文字](地址)。 */
final class HtmlText {
    /** 整块跳过的元素（nav 是语义上的导航）；没有闭合标签就跳到结尾（读到半截的脚本不会漏进正文） */
    private static final Set<String> SKIPPED = new HashSet<String>(Arrays.asList(
            "script", "style", "template", "svg", "title", "textarea", "nav"));
    /** 前后各换一行的元素 */
    private static final Set<String> BLOCK = new HashSet<String>(Arrays.asList(
            "p", "div", "li", "ul", "ol", "dl", "dt", "dd", "tr", "table", "thead", "tbody", "tfoot", "caption",
            "h1", "h2", "h3", "h4", "h5", "h6",
            "section", "article", "header", "footer", "nav", "aside", "main", "form", "fieldset", "blockquote",
            "pre", "figure", "figcaption", "address", "details", "summary", "center", "body", "html", "option"));
    private static final Pattern HREF = Pattern.compile("(?<![\\w-])href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Pattern ALT = Pattern.compile("(?<![\\w-])alt\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Pattern MDURL = Pattern.compile("(?<![\\w-])data-mdurl\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    /** 纯英文标识符式的图片说明（search-icon、logo）：是图标名，不是给人看的说明 */
    private static final Pattern ICON_NAME = Pattern.compile("^[A-Za-z0-9_.\\-]*$");
    private static final Pattern ENTITY = Pattern.compile("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z][a-zA-Z0-9]{1,31});");
    private static final Pattern SPACES = Pattern.compile("[ \\t\\x0B\\f\\r\\u00a0]+");
    private static final Pattern LINE_LEAD = Pattern.compile("(?m)^[ ]+");
    private static final Pattern LINE_TAIL = Pattern.compile("(?m)[ ]+$");
    private static final Pattern NEWLINES = Pattern.compile("\\n{2,}");
    private static final Pattern ANY_SPACE = Pattern.compile("\\s+");
    private static final Map<String, String> NAMED = new HashMap<String, String>();
    /** 最多保留这么多链接，再多只留文字：导航繁多的页面不至于把正文挤出上限 */
    private static final int MAX_LINKS = 200;
    static {
        NAMED.put("nbsp", " "); NAMED.put("amp", "&"); NAMED.put("lt", "<"); NAMED.put("gt", ">");
        NAMED.put("quot", "\""); NAMED.put("apos", "'"); NAMED.put("ldquo", "\u201c"); NAMED.put("rdquo", "\u201d");
        NAMED.put("lsquo", "\u2018"); NAMED.put("rsquo", "\u2019"); NAMED.put("hellip", "\u2026");
        NAMED.put("mdash", "\u2014"); NAMED.put("ndash", "\u2013"); NAMED.put("middot", "\u00b7");
        NAMED.put("copy", "\u00a9"); NAMED.put("reg", "\u00ae"); NAMED.put("trade", "\u2122");
        NAMED.put("ensp", " "); NAMED.put("emsp", " "); NAMED.put("thinsp", " ");
        NAMED.put("times", "\u00d7"); NAMED.put("rarr", "\u2192"); NAMED.put("larr", "\u2190");
        NAMED.put("deg", "\u00b0"); NAMED.put("laquo", "\u00ab"); NAMED.put("raquo", "\u00bb");
        NAMED.put("bull", "\u2022"); NAMED.put("euro", "\u20ac"); NAMED.put("yen", "\u00a5"); NAMED.put("permil", "\u2030");
    }

    private final String html;
    private final String low;
    private String base;
    private final int scanLimit;
    private final StringBuilder out = new StringBuilder();
    /** 正在收集文字的链接：文字起点在 out 里的位置；遇到 </a> 再回过头包成 [文字](地址) */
    private int linkStart = -1;
    private String linkHref;
    private boolean linkBroke;
    private int links;

    /** scanLimit：正文收集到这个量就不再往后扫 */
    HtmlText(String html, String baseUrl, int scanLimit) {
        this.html = html;
        this.low = html.toLowerCase(Locale.ROOT);
        this.base = baseUrl;
        this.scanLimit = scanLimit;
    }

    String text() {
        int n = html.length();
        int i = 0;
        while (i < n) {
            if (html.charAt(i) != '<') {
                int next = html.indexOf('<', i);
                if (next < 0) next = n;
                // 文字在追加时解码实体：标签之间不会再有真标签，解码不会制造出新标签；每段只解码一次
                out.append(decodeEntities(html.substring(i, next)));
                i = next;
            } else {
                i = tag(i);
            }
            if (out.length() > scanLimit) break;
        }
        flushLink();
        return trimNavigation(tidy(out.toString()));
    }

    /** 处理 i 处的一个标签（或被当成标签的小于号），返回标签之后的位置 */
    private int tag(int i) {
        int n = html.length();
        if (low.startsWith("<!--", i)) {                                  // 注释
            int end = html.indexOf("-->", i + 4);
            return end < 0 ? n : end + 3;
        }
        char after = i + 1 < n ? html.charAt(i + 1) : ' ';
        boolean closing = after == '/';
        if (!closing && !Character.isLetter(after)) {
            if (after == '!' || after == '?') {                           // <!DOCTYPE …>、<?xml …>
                int end = html.indexOf('>', i + 1);
                return end < 0 ? n : end + 1;
            }
            out.append('<');                                               // a < b 之类的小于号
            return i + 1;
        }
        int nameStart = closing ? i + 2 : i + 1;
        int nameEnd = nameStart;
        while (nameEnd < n && isNameChar(html.charAt(nameEnd))) nameEnd++;
        String name = low.substring(nameStart, nameEnd);
        int tagEnd = tagEnd(nameEnd);
        if (closing) {
            if (name.equals("a")) flushLink();
            else if (BLOCK.contains(name)) breakLine();
            else if (name.equals("td") || name.equals("th")) out.append(" | ");
        } else if (SKIPPED.contains(name)) {
            return skipElement(name, tagEnd);
        } else if (name.equals("a")) {
            flushLink();                                                   // 上一个没闭合的链接先收掉
            if (links < MAX_LINKS) {
                String tag = html.substring(nameStart, tagEnd);
                // 搜索引擎结果页常在 data-mdurl 里给出真实地址（href 是两百字符的跳转链接）：有就优先用它
                String real = attribute(tag, MDURL);
                linkHref = real != null ? real : attribute(tag, HREF);
                linkStart = out.length();
            }
        } else if (name.equals("base")) {
            String target = absoluteUrl(attribute(html.substring(nameStart, tagEnd), HREF));
            if (target != null) base = target;
        } else if (name.equals("img") && linkStart >= 0) {
            // 图片链接：用图片的说明文字当链接文字（没有说明文字的图片链接在 flushLink 里略过）
            String alt = attribute(html.substring(nameStart, tagEnd), ALT);
            if (alt != null && !ICON_NAME.matcher(alt).matches()) out.append(alt);   // "search-icon"这类图标名不算说明文字
        } else if (BLOCK.contains(name) || name.equals("br")) breakLine();
        else if (name.equals("td") || name.equals("th")) out.append(' ');
        return tagEnd;
    }

    private void breakLine() {
        out.append('\n');
        if (linkStart >= 0) linkBroke = true;
    }

    /** 把收集到的链接文字包成 [文字](地址)；没有可用地址就只留文字 */
    private void flushLink() {
        if (linkStart < 0) return;
        String text = ANY_SPACE.matcher(out.substring(linkStart)).replaceAll(" ").trim();
        out.setLength(linkStart);
        String href = absoluteUrl(linkHref);
        boolean broke = linkBroke;
        linkStart = -1;
        linkHref = null;
        linkBroke = false;
        if (text.isEmpty()) {
            // 没有文字也没有图片说明的链接（缩略图、图标）：对只读文字的模型没有信息量，连地址一起略过
        } else if (href == null) {
            out.append(text);
        } else if (text.equals(href)) {
            out.append(href).append(' ');
        } else {
            links++;
            boolean wrap = href.indexOf(' ') >= 0 || href.indexOf('(') >= 0 || href.indexOf(')') >= 0;
            out.append('[').append(text).append("](");
            if (wrap) out.append('<');
            out.append(href);
            if (wrap) out.append('>');
            out.append(") ");                                         // 与紧随其后的文字/下一个链接隔开
        }
        if (broke) out.append('\n');
    }

    /** 链接地址：纯锚点与 javascript: 丢弃（返回 null），相对地址按页面地址补全 */
    private String absoluteUrl(String href) {
        if (href == null) return null;
        String h = href.trim();
        if (h.isEmpty() || h.startsWith("#") || h.regionMatches(true, 0, "javascript:", 0, 11)) return null;
        if (base == null || h.regionMatches(true, 0, "http:", 0, 5) || h.regionMatches(true, 0, "https:", 0, 6)) return h;
        try {
            return new URL(new URL(base), h).toString();
        } catch (MalformedURLException e) {
            return h;
        }
    }

    /** 跳到元素结束（含闭合标签）；没有闭合标签就跳到结尾 */
    private int skipElement(String name, int from) {
        int close = low.indexOf("</" + name, from);
        if (close < 0) return html.length();
        int end = html.indexOf('>', close);
        return end < 0 ? html.length() : end + 1;
    }

    /** 标签结束位置（'>' 之后）：引号里的 '>' 不算 */
    private int tagEnd(int from) {
        char quote = 0;
        for (int k = from; k < html.length(); k++) {
            char c = html.charAt(k);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return k + 1;
            }
        }
        return html.length();
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == ':';
    }

    /** 标签里的某个属性值（已解码实体、去掉首尾空白）；没有返回 null。
     *  属性名前面的字符不能是字母/数字/-，避免把 data-href 当成 href */
    private static String attribute(String tag, Pattern pattern) {
        Matcher m = pattern.matcher(tag);
        if (!m.find()) return null;
        String value = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        value = decodeEntities(value).trim();
        return value.isEmpty() ? null : value;
    }

    private static String tidy(String s) {
        s = SPACES.matcher(s).replaceAll(" ");
        s = LINE_LEAD.matcher(s).replaceAll("");
        s = LINE_TAIL.matcher(s).replaceAll("");
        s = NEWLINES.matcher(s).replaceAll("\n");
        return s.trim();
    }

    /** 页首导航块至少有这么多行才当成导航去掉 */
    private static final int MIN_NAV_LINES = 6;

    /** 去掉两类对只读文字没有信息量的行：
     *  ① 页首的导航块——开头连续的短链接行/短文字行（搜索页、新闻站的顶部导航，每条地址动辄两百字符）。
     *     后面确实还有正文时才去；整页都是这种行的门户首页不动。
     *  ② 链接堆——一整行只有 4 个以上短链接（"相关搜索""相关机构"），实测一个搜索页里有一万多字符是这种。 */
    static String trimNavigation(String text) {
        String[] lines = text.split("\n", -1);
        int start = 0, links = 0, labels = 0;
        while (start < lines.length && isNavigation(lines[start])) {
            links += countLinks(normalize(lines[start]));
            if (isLabel(lines[start])) labels++;
            start++;
        }
        // 确实像站点顶栏才去：行数够、链接够、中间夹着"登录""设置"这类一两个词的栏目名，后面还有正文。
        // 文档首页那种整页都是章节链接的，没有这些栏目名，也不会被当成导航
        if (start >= MIN_NAV_LINES && links >= 4 && labels >= 2 && start < lines.length && hasProse(lines, start))
            lines = Arrays.copyOfRange(lines, start, lines.length);
        StringBuilder sb = new StringBuilder(text.length());
        for (String line : lines) {
            if (isLinkFarm(line)) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    private static boolean hasProse(String[] lines, int from) {
        for (int i = from; i < lines.length; i++)
            if (!isNavigation(lines[i]) && lines[i].length() >= 20) return true;
        return false;
    }

    /** 导航行：空行；或只有不超过 6 个字的短文字；或者由链接和零星几个字混排、每个链接文字都不超过 8 个字（顶部导航的样子） */
    private static boolean isNavigation(String line) {
        if (line.isEmpty()) return true;
        line = normalize(line);
        int plain = 0;                      // 链接以外的文字总长度
        boolean anyLink = false;
        int n = line.length();
        int i = 0;
        while (i < n) {
            if (line.charAt(i) == '[') {
                int bracket = line.indexOf(']', i);
                if (bracket < 0 || !line.startsWith("](", bracket) || bracket - i - 1 > 8) return false;
                int end = line.indexOf(')', bracket);          // 不带尖括号的地址里不会有 ')'，带的一定以 '>' 收尾
                int wrapped = line.indexOf('>', bracket);
                if (wrapped >= 0 && wrapped < end) end = wrapped + 1;
                if (end < 0) return false;
                i = end + 1;
                anyLink = true;
            } else {
                int next = line.indexOf('[', i);
                if (next < 0) next = n;
                plain += line.substring(i, next).trim().length();
                i = next;
            }
            if (i < n && line.charAt(i) == ' ') i++;
        }
        return plain <= 6 && (anyLink || n <= 6);
    }

    /** 不含链接的一两个词（"登录""设置""国内版"） */
    private static boolean isLabel(String line) {
        line = normalize(line);
        return !line.isEmpty() && line.length() <= 6
                && line.indexOf('[') < 0 && line.indexOf("http://") < 0 && line.indexOf("https://") < 0;
    }

    /** 表格单元格分隔符与连续空格统一成一个空格 */
    private static String normalize(String line) {
        return SPACES.matcher(line.replace('|', ' ')).replaceAll(" ").trim();
    }

    private static boolean isLinkFarm(String line) {
        line = normalize(line);
        if (!isLinkOnly(line)) return false;
        int links = countLinks(line);
        int[] lengths = linkTextLengths(line);              // {总长, 最长}
        return links >= 4 && lengths[0] <= 8 * links && lengths[1] <= 16;
    }

    /** 行里的链接个数（[文字](地址) 与裸地址） */
    private static int countLinks(String line) {
        int n = 0;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == '[') n++;
            else if (line.charAt(i) == 'h' && (line.startsWith("http://", i) || line.startsWith("https://", i))
                    && !(i > 0 && line.charAt(i - 1) == '(')) n++;
        }
        return n;
    }

    /** 链接文字的 {总长, 最长}（裸地址不算） */
    private static int[] linkTextLengths(String line) {
        int[] out = {0, 0};
        for (int i = line.indexOf('['); i >= 0; i = line.indexOf('[', i + 1)) {
            int close = line.indexOf(']', i);
            if (close < 0) break;
            int length = close - i - 1;
            out[0] += length;
            out[1] = Math.max(out[1], length);
        }
        return out;
    }

    /** 整行只由 [文字](地址)、[文字](<地址>) 或裸地址组成（彼此用一个空格隔开，本类输出的格式） */
    private static boolean isLinkOnly(String line) {
        line = normalize(line);
        int n = line.length();
        int i = 0;
        while (i < n) {
            if (line.charAt(i) == '[') {
                int bracket = line.indexOf(']', i);
                if (bracket < 0 || !line.startsWith("](", bracket)) return false;
                i = bracket + 2;
                int end = i < n && line.charAt(i) == '<' ? line.indexOf('>', i) + 1 : line.indexOf(')', i);
                if (end < i || end >= n || line.charAt(end) != ')') return false;
                i = end + 1;
            } else if (line.startsWith("http://", i) || line.startsWith("https://", i)) {
                int end = line.indexOf(' ', i);
                i = end < 0 ? n : end;
            } else {
                return false;
            }
            if (i < n) {
                if (line.charAt(i) != ' ') return false;
                i++;
            }
        }
        return n > 0;
    }

    /** 常用命名实体与数字实体；认不出的原样保留 */
    static String decodeEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        Matcher m = ENTITY.matcher(s);
        if (!m.find()) return s;
        StringBuffer sb = new StringBuffer(s.length());
        do {
            String body = m.group(1);
            String value = null;
            if (body.charAt(0) == '#') {
                try {
                    int code = body.charAt(1) == 'x' || body.charAt(1) == 'X'
                            ? Integer.parseInt(body.substring(2), 16) : Integer.parseInt(body.substring(1));
                    if (code == 0x0b) value = " ";        // 垂直制表符：输出里按空白处理
                    else if (Character.isValidCodePoint(code) && !(code >= 0xd800 && code <= 0xdfff))
                        value = new String(Character.toChars(code));
                } catch (NumberFormatException ignored) { }
            } else {
                value = NAMED.get(body);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(value != null ? value : m.group()));
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }
}
