package com.minion.core.tools.browser;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 地址里敏感参数值的脱敏（浏览器对标 P1-4，2026-12-25）。
 *
 * <p>只动查询串（? 后面、# 前面）里「参数名敏感」的那几项的值，换成 {@link #PLACEHOLDER}；协议、主机、端口、路径、不敏感的参数
 * （如 {@code view=sql}）、# 后面的片段都原样保留。参数名先按百分号编码解码再比（{@code %73essionid} 也认得出），名字本身按原样留在地址里；
 * 名字精确命中敏感表、或者去掉分隔符之后以 token / secret / password / sessionid 这类词结尾，都算敏感，大小写不敏感。
 * 不敏感的参数，值里却嵌着一条带敏感参数的地址（回跳地址之类）时，整段值不保留。</p>
 *
 * <p>纯字符串处理：不把地址解析成 URI、不联网、不抛异常。不是 http(s) 地址、没有查询串、百分号编码是坏的，都安全处理
 * （认不出的参数名原样留着）。只用 Java 8 就有的 API。</p>
 */
public final class BrowserUrlRedactor {
    /** 敏感值换成的占位 */
    public static final String PLACEHOLDER = "[REDACTED]";
    /** 占位的百分号编码写法：已经是它的值不再动 */
    private static final String PLACEHOLDER_ENCODED = "%5BREDACTED%5D";

    /** 参数名（百分号解码、去掉分隔符、转小写之后）精确等于这些的 */
    private static final Set<String> SENSITIVE_NAMES = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "accesstoken", "idtoken", "refreshtoken", "clientsecret", "apikey", "token", "password", "passwd", "pwd",
            "sessionid", "jsessionid", "phpsessid", "csrftoken", "castoken", "ticket",
            "auth", "authorization", "jwt", "bearer", "credential", "cookie", "signature", "sig", "session", "sid")));
    /** ……或者以这些词结尾的（x-auth-token、user_password、myapikey、cas_ticket 之类） */
    private static final List<String> SENSITIVE_SUFFIXES = Collections.unmodifiableList(Arrays.asList(
            "token", "secret", "password", "passwd", "pwd", "sessionid", "sessid", "apikey", "ticket"));

    /** 参数值里嵌着的地址自带的参数（?x= / &x= / ;x=） */
    private static final Pattern EMBEDDED_PARAMETER = Pattern.compile("[?&;]([^=?&;#]+)=");
    /** 一段文字里的地址：从 http(s):// 起，到空白、引号、尖括号为止 */
    private static final Pattern ADDRESS_RUN = Pattern.compile("(?i)https?://[^\\s\"'<>\\x00-\\x1f\\x7f]+");
    /** 地址后面紧跟的标点不算地址的一部分 */
    private static final String TRAILING = ")]},;.!?'\"。」，；：！？】〉》…";
    /** 正规处理万一抛了异常时的兜底：按原始参数名（不解码）里有没有这些字样，做一遍保守替换 */
    private static final String[] CONSERVATIVE_WORDS = {
            "token", "secret", "passw", "pwd", "sess", "auth", "jwt", "bearer", "credential", "cookie", "sig", "apikey", "ticket"};

    private BrowserUrlRedactor() { }

    /**
     * 把地址查询串里敏感参数的值换成 {@link #PLACEHOLDER}；没有要换的原样返回（同一个对象）。
     * 不是 http(s) 地址、没有查询串、认不出参数名：原样返回，不抛异常。
     */
    public static String redact(String url) {
        if (url == null) return null;
        try {
            if (!isHttp(url)) return url;
            int queryAt = url.indexOf('?'), hashAt = url.indexOf('#');
            if (queryAt < 0 || queryAt == url.length() - 1 || hashAt >= 0 && hashAt < queryAt) return url;   // 没有查询串（# 在 ? 前面的那段是片段）
            int fragmentAt = hashAt;
            String query = fragmentAt < 0 ? url.substring(queryAt + 1) : url.substring(queryAt + 1, fragmentAt);
            String redacted = redactQuery(query);
            if (redacted.equals(query)) return url;
            return url.substring(0, queryAt + 1) + redacted + (fragmentAt < 0 ? "" : url.substring(fragmentAt));
        } catch (RuntimeException unexpected) {
            return conservative(url);
        }
    }

    /**
     * 一段文字（调试输出、日志行）里的每一条 http(s) 地址都按 {@link #redact} 处理，其余文字不动；
     * 没有要换的原样返回。不是地址的内容不会被改写。
     */
    public static String redactInText(String text) {
        if (text == null || text.indexOf("://") < 0) return text;
        try {
            Matcher runs = ADDRESS_RUN.matcher(text);
            StringBuffer out = new StringBuffer(text.length() + 32);   // Java 8 的 appendReplacement 只收 StringBuffer
            boolean changed = false;
            while (runs.find()) {
                String run = runs.group();
                int end = run.length();
                while (end > 0 && TRAILING.indexOf(run.charAt(end - 1)) >= 0) end--;
                String address = run.substring(0, end), redacted = redact(address);
                if (!redacted.equals(address)) changed = true;
                runs.appendReplacement(out, Matcher.quoteReplacement(redacted + run.substring(end)));
            }
            if (!changed) return text;
            runs.appendTail(out);
            return out.toString();
        } catch (RuntimeException unexpected) {
            return conservative(text);
        }
    }

    /** 这个参数名算不算敏感：百分号解码、去掉分隔符、转小写之后，精确命中敏感表或者以敏感词结尾 */
    public static boolean isSensitiveName(String name) {
        String normalized = normalize(name);
        if (normalized.isEmpty()) return false;
        if (SENSITIVE_NAMES.contains(normalized)) return true;
        for (String suffix : SENSITIVE_SUFFIXES) if (normalized.endsWith(suffix)) return true;
        return false;
    }

    private static boolean isHttp(String url) {
        return url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8);
    }

    private static String redactQuery(String query) {
        StringBuilder out = new StringBuilder(query.length() + 16);
        int from = 0, length = query.length();
        while (from <= length) {
            // & 和 ; 都当参数分隔符（有的服务端用 ;），换回去时分隔符原样保留
            int ampersand = query.indexOf('&', from), semicolon = query.indexOf(';', from);
            int end = ampersand < 0 ? semicolon : semicolon < 0 ? ampersand : Math.min(ampersand, semicolon);
            if (end < 0) end = length;
            out.append(redactPair(query.substring(from, end)));
            if (end >= length) break;
            out.append(query.charAt(end));
            from = end + 1;
        }
        return out.toString();
    }

    private static String redactPair(String pair) {
        int equals = pair.indexOf('=');
        if (equals <= 0) return pair;
        String name = pair.substring(0, equals), value = pair.substring(equals + 1);
        if (value.isEmpty() || isPlaceholder(value)) return pair;
        if (isSensitiveName(name) || hidesSensitiveAddress(value)) return name + "=" + PLACEHOLDER;
        return pair;
    }

    private static boolean isPlaceholder(String value) {
        return PLACEHOLDER.equals(value) || PLACEHOLDER_ENCODED.equalsIgnoreCase(value) || PLACEHOLDER.equals(lenientDecode(value));
    }

    private static boolean hidesSensitiveAddress(String value) {
        String decoded = lenientDecode(value);
        if (decoded.indexOf('?') < 0 && decoded.indexOf('&') < 0 && decoded.indexOf(';') < 0) return false;
        Matcher embedded = EMBEDDED_PARAMETER.matcher(decoded);
        while (embedded.find()) if (isSensitiveName(embedded.group(1))) return true;
        return false;
    }

    private static String normalize(String rawName) {
        if (rawName == null) return "";
        String decoded = lenientDecode(rawName);
        StringBuilder out = new StringBuilder(decoded.length());
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (Character.isLetterOrDigit(c)) out.append(Character.toLowerCase(c));
        }
        return out.toString();
    }

    /** 百分号解码，坏的编码（% 后面不是两位十六进制）原样留着；+ 当空格。只为认参数名，不还原多字节的字符 */
    static String lenientDecode(String raw) {
        int length = raw.length();
        StringBuilder out = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            char c = raw.charAt(i);
            if (c == '%' && i + 2 < length) {
                int high = Character.digit(raw.charAt(i + 1), 16), low = Character.digit(raw.charAt(i + 2), 16);
                if (high >= 0 && low >= 0) {
                    int value = (high << 4) | low;
                    out.append(value < 0x80 ? (char) value : '\ufffd');
                    i += 2;
                    continue;
                }
            }
            out.append(c == '+' ? ' ' : c);
        }
        return out.toString();
    }

    /** 线性扫描，不靠正则回溯 */
    private static String conservative(String text) {
        try {
            StringBuilder out = new StringBuilder(text.length() + 16);
            int i = 0, length = text.length();
            boolean changed = false;
            while (i < length) {
                char c = text.charAt(i);
                if (c == '?' || c == '&' || c == ';') {
                    int start = i + 1, end = start;
                    while (end < length && isNameChar(text.charAt(end))) end++;
                    if (end > start && end < length && text.charAt(end) == '=') {
                        String name = text.substring(start, end).toLowerCase(Locale.ROOT);
                        boolean sensitive = false;
                        for (String word : CONSERVATIVE_WORDS) if (name.contains(word)) { sensitive = true; break; }
                        if (sensitive) {
                            int valueEnd = end + 1;
                            while (valueEnd < length && text.charAt(valueEnd) != '&' && text.charAt(valueEnd) != '#') valueEnd++;
                            out.append(text, i, end + 1).append(PLACEHOLDER);
                            i = valueEnd;
                            changed = true;
                            continue;
                        }
                    }
                }
                out.append(c);
                i++;
            }
            return changed ? out.toString() : text;
        } catch (RuntimeException evenThisFailed) {
            return "";
        }
    }

    private static boolean isNameChar(char c) {
        return c < 0x80 && (Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-' || c == '[' || c == ']');
    }
}
