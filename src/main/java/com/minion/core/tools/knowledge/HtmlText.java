package com.minion.core.tools.knowledge;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 网页 → 纯文本的最小抽取（路线图 T19）：去 script / style / 注释，块级标签换行，解常见实体，抽标题与链接。
 *  正则实现、零依赖——内网 OA 与制度页面都是结构简单的 HTML，不值得为此引入解析库。 */
final class HtmlText {
    private HtmlText() { }

    private static final Pattern DROP = Pattern.compile("(?is)<(script|style|noscript|title)[^>]*>.*?</\\1>|<!--.*?-->"),
            TITLE = Pattern.compile("(?is)<title[^>]*>(.*?)</title>"),
            BLOCK_END = Pattern.compile("(?is)<br\\s*/?>|</(?:p|h[1-6]|li|tr|div|table|section|article|header|footer|ul|ol|dl|pre|blockquote)>"),
            TAG = Pattern.compile("(?s)<[^>]*>"),
            LINK = Pattern.compile("(?is)<a\\s[^>]*?href\\s*=\\s*[\"']?([^\"'\\s>]+)"),
            NUMERIC = Pattern.compile("&#(x[0-9a-f]+|[0-9]+);", Pattern.CASE_INSENSITIVE),
            META_CHARSET = Pattern.compile("(?is)<meta[^>]+charset\\s*=\\s*[\"']?([\\w-]+)"),
            HEADER_CHARSET = Pattern.compile("(?is)charset\\s*=\\s*[\"']?([\\w-]+)");

    static String title(String html) {
        Matcher m = TITLE.matcher(html);
        return m.find() ? flat(entities(m.group(1))) : "";
    }

    /** 正文：块级边界换成换行，其余空白压平。 */
    static String text(String html) {
        String s = BLOCK_END.matcher(DROP.matcher(html).replaceAll(" ")).replaceAll("\n");
        s = entities(TAG.matcher(s).replaceAll(" "));
        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) {
            String flat = flat(line);
            if (!flat.isEmpty()) { if (out.length() > 0) out.append('\n'); out.append(flat); }
        }
        return out.toString();
    }

    /** 页面里全部链接的 href（原样，未解析、未去重）。 */
    static List<String> links(String html) {
        List<String> out = new ArrayList<String>();
        Matcher m = LINK.matcher(DROP.matcher(html).replaceAll(" "));
        while (m.find()) out.add(entities(m.group(1)).trim());
        return out;
    }

    /** 声明的字符集：HTTP 头优先，其次 HTML 头部的 meta。都没有返回 null，交给内容探测。 */
    static String declaredCharset(String contentType, byte[] head) {
        if (contentType != null) {
            Matcher header = HEADER_CHARSET.matcher(contentType);
            if (header.find()) return header.group(1);
        }
        Matcher meta = META_CHARSET.matcher(new String(head, 0, Math.min(head.length, 4096), StandardCharsets.ISO_8859_1));
        return meta.find() ? meta.group(1) : null;
    }

    /** 编码优先级（B2）：声明的字符集 → UTF-8 严格 → GB18030 兜底（GBK 的超集）。声明解码失败就当没声明。 */
    static String decode(String contentType, byte[] bytes) throws CharacterCodingException {
        String declared = declaredCharset(contentType, bytes);
        if (declared != null) {
            try { return strict(bytes, Charset.forName(declared.trim())); }
            catch (CharacterCodingException | RuntimeException unusable) { /* 声明不可信，继续按内容探测 */ }
        }
        try { return strict(bytes, StandardCharsets.UTF_8); }
        catch (CharacterCodingException notUtf8) { return strict(bytes, Charset.forName("GB18030")); }
    }

    private static String strict(byte[] bytes, Charset charset) throws CharacterCodingException {
        return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    }

    private static String entities(String s) {
        Matcher m = NUMERIC.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String body = m.group(1);
            int code;
            try { code = body.charAt(0) == 'x' || body.charAt(0) == 'X' ? Integer.parseInt(body.substring(1), 16) : Integer.parseInt(body); }
            catch (NumberFormatException absurd) { code = -1; }
            m.appendReplacement(out, Matcher.quoteReplacement(code >= 0 && code <= 0x10FFFF ? new String(Character.toChars(code)) : " "));
        }
        m.appendTail(out);
        return out.toString().replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&");
    }

    private static String flat(String s) {
        return s.replaceAll("[\\s\\u00a0\\u3000]+", " ").trim();
    }
}
