package com.minion.core.security;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 启动参数里的凭据认法（2026-12-13 WP3 给 {@code McpStore} 找敏感格用；2026-12-17 审计把名单和几种写法收到这一处，
 * 旧信任记录里的展示摘要也按它清理）。只认「写明白」的凭据，不猜内容：
 * <ul>
 * <li>名单里的凭据选项：{@code --api-key}、{@code --token} 这一类（{@link #secretOption}）。值可以跟在等号后面，也可以跟在冒号后面
 *     （{@code --api-key:值}），或者放在下一个参数里；</li>
 * <li>值是「头的名字: 值」的选项（{@code --header}、{@code --headers}）：头的名字是凭据类的才收（{@link #headerValueStart}）；</li>
 * <li>{@code --auth}、{@code --authorization}：后面是凭据才收，是认证方式（none、oauth、basic 这类）的不动
 *     （{@link #authOption}、{@link #isAuthMode}）；</li>
 * <li>带口令 / 密钥参数的地址（{@link #redactUrl}），和 {@code Password=…;}、{@code password=…} 这样的连接串（{@link #redactPairs}）。</li>
 * </ul>
 * 名字的比较形态不分大小写，短横线和下划线都不算（{@link #squash}）：api-key、API_KEY、apiKey 是同一个名字。
 */
public final class ArgSecrets {

    private ArgSecrets() { }

    /** 启动参数里算凭据的选项名。整个名字比：--key、--keyring、--keyboard、--private-key-file、--token-file 这些普通参数里有 key、有 token 也不动 */
    private static final Map<String, String> SECRET_OPTIONS = named(
            "api-key", "apikey", "token", "access-token", "auth-token", "bearer-token", "secret", "password", "passwd");

    /** 后面可能跟凭据、也可能跟认证方式的选项：按值再判一次（{@link #isAuthMode}） */
    private static final Map<String, String> AUTH_OPTIONS = named("auth", "authorization");

    /** 值是「头的名字: 值」的选项 */
    private static final Map<String, String> HEADER_OPTIONS = named("header", "headers");

    /** 地址查询串里算凭据的参数名（同一套比法） */
    private static final Map<String, String> SECRET_QUERY = named(
            "api-key", "apikey", "access-token", "auth-token", "token", "secret", "client-secret",
            "password", "passwd", "sig", "signature");

    /** 连接串里算凭据的键（{@code 键=值;} 或 {@code 键=值 键=值}，同一套比法） */
    private static final Map<String, String> SECRET_PAIRS = named(
            "password", "passwd", "pwd", "secret", "client-secret", "secret-key", "secret-access-key",
            "aws-secret-access-key", "access-key", "account-key", "api-key", "token", "access-token", "auth-token",
            "refresh-token", "private-key", "credential", "credentials");

    /** {@code --auth} 后面是这些词时是认证方式 / 方案名，不是凭据 */
    private static final Map<String, String> AUTH_MODES = named(
            "none", "oauth", "oauth2", "oidc", "basic", "digest", "ntlm", "negotiate", "kerberos", "sso",
            "bearer", "token", "browser", "device", "cli", "auto", "silent", "interactive", "passthrough",
            "required", "optional", "on", "off", "true", "false", "yes", "no", "default", "env", "url", "code");

    /** 地址 / 连接串的开头：scheme://，允许 jdbc:mysql:// 这类「前缀:」套在前面 */
    private static final Pattern SCHEME = Pattern.compile(
            "^[A-Za-z][A-Za-z0-9+.-]*(?::[A-Za-z][A-Za-z0-9+.-]*)*://");

    /** 「头的名字:」：RFC 7230 的 token 字符（不含 = : 和空白） */
    private static final Pattern HEADER_HEAD = Pattern.compile("^([A-Za-z0-9!#$%&'*+.^_`|~-]+)[ \\t]*:");

    /** 名单：去掉短横线和下划线后的名字 -> 名单里的写法 */
    private static Map<String, String> named(String... names) {
        Map<String, String> out = new HashMap<String, String>();
        for (String name : names) if (!out.containsKey(squash(name))) out.put(squash(name), name);
        return out;
    }

    /** 名字的比较形态：不分大小写，短横线和下划线都不算 */
    static String squash(String name) {
        return name.trim().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    }

    // ==================== 选项 ====================

    /** 选项名后面第一个 = 或 : 的位置；都没有返回 -1 */
    public static int separator(String text) {
        int eq = text.indexOf('='), colon = text.indexOf(':');
        if (eq < 0) return colon;
        return colon < 0 ? eq : Math.min(eq, colon);
    }

    /** 选项在名单里的名字（去掉短横线、截到第一个 = 或 :）；不是选项返回 null */
    private static String optionKey(String text) {
        if (text == null) return null;
        String value = text.trim();
        if (!value.startsWith("-")) return null;
        int sep = separator(value);
        return squash(sep < 0 ? value : value.substring(0, sep));
    }

    /** 名单里的凭据选项：--api-key、--api-key=值、--api-key:值、--token …；不是名单里的返回 null */
    public static String secretOption(String text) {
        String key = optionKey(text);
        return key == null ? null : SECRET_OPTIONS.get(key);
    }

    /** --auth、--authorization（带不带值都算）；不是返回 null。后面是不是凭据要再看 {@link #isAuthMode} */
    public static String authOption(String text) {
        String key = optionKey(text);
        return key == null ? null : AUTH_OPTIONS.get(key);
    }

    /** --header、--headers；不是返回 null */
    public static String headerOption(String text) {
        String key = optionKey(text);
        return key == null ? null : HEADER_OPTIONS.get(key);
    }

    static boolean isHeaderOption(String option) { return option != null && HEADER_OPTIONS.containsValue(option); }

    static boolean isAuthOption(String option) { return option != null && AUTH_OPTIONS.containsValue(option); }

    /** --auth 后面是这个值时是认证方式 / 方案名，不是凭据。带空白的整个值一起比：Bearer abc 不算方式名 */
    public static boolean isAuthMode(String value) {
        if (value == null) return false;
        String text = value.trim();
        if (text.isEmpty() || text.indexOf(' ') >= 0 || text.indexOf('\t') >= 0) return false;
        return AUTH_MODES.containsKey(squash(text));
    }

    // ==================== 头 ====================

    /** 这个头的名字算凭据：鉴权头（含 Proxy-Authorization）、名字里带 token / secret / key / password 的（{@link SecretRef#isSecretKey}），和 Cookie */
    public static boolean secretHeader(String name) {
        if (name == null) return false;
        String squashed = squash(name);
        return squashed.endsWith("authorization") || squashed.contains("cookie") || SecretRef.isSecretKey(name);
    }

    /**
     * 文本是不是「凭据类的头: 值」：是则返回值的起点（冒号后面的空白跳过），不是返回 -1。
     * {@code Authorization: Bearer abc} 返回 {@code Bearer} 的位置；{@code X-Tenant: acme} 这种不是凭据的头返回 -1
     */
    public static int headerValueStart(String text) {
        if (text == null) return -1;
        Matcher head = HEADER_HEAD.matcher(text);
        if (!head.find() || !secretHeader(head.group(1))) return -1;
        int at = head.end();
        while (at < text.length() && (text.charAt(at) == ' ' || text.charAt(at) == '\t')) at++;
        return at;
    }

    // ==================== 地址、连接串 ====================

    /**
     * 地址 / 连接串里带着凭据时返回打码后的样子（口令、密钥参数的值换成 ***），没有凭据返回 null。
     * {@code scheme://user:pass@host/path?api_key=…#frag}
     */
    public static String redactUrl(String text) {
        if (text == null) return null;
        String value = text.trim();
        Matcher head = SCHEME.matcher(value);
        if (!head.find()) return null;   // 不是 scheme://… 的样子（jdbc:mysql:// 这类带前缀的也算）
        int scheme = head.end() - 3;
        int authorityStart = scheme + 3;
        int authorityEnd = value.length();
        for (int i = authorityStart; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '?' || c == '#') { authorityEnd = i; break; }
        }
        List<int[]> ranges = new ArrayList<int[]>();   // 要打码的区间 [start, end)，都在原文上
        String authority = value.substring(authorityStart, authorityEnd);
        int at = authority.lastIndexOf('@');
        int colon = authority.indexOf(':');
        if (at > 0 && colon >= 0 && colon < at && colon + 1 < at)
            ranges.add(new int[]{authorityStart + colon + 1, authorityStart + at});   // user:pass@
        int query = value.indexOf('?', authorityEnd);
        if (query >= 0) {
            int fragment = value.indexOf('#', query + 1);
            if (fragment < 0) fragment = value.length();
            int start = query + 1;
            while (start < fragment) {
                int amp = value.indexOf('&', start);
                if (amp < 0 || amp > fragment) amp = fragment;
                int eq = value.indexOf('=', start);
                if (eq >= 0 && eq < amp && eq + 1 < amp && SECRET_QUERY.containsKey(squash(value.substring(start, eq))))
                    ranges.add(new int[]{eq + 1, amp});
                start = amp + 1;
            }
        }
        return masked(value, ranges);
    }

    /**
     * {@code 键=值} 的连接串里带凭据时返回打码后的样子（凭据的值换成 ***），没有返回 null。
     * 两种写法都认：分号隔开的 {@code Host=h;User Id=u;Password=pw;}（键里可以有空格，值可以用引号括起来）和
     * 空白隔开的 {@code host=h user=u password=pw}。键在 {@link #SECRET_PAIRS} 名单里、值不为空才算
     */
    public static String redactPairs(String text) {
        if (text == null) return null;
        String value = text.trim();
        boolean semicolons = value.indexOf(';') >= 0;
        List<int[]> ranges = new ArrayList<int[]>();
        int e = 0;
        while ((e = value.indexOf('=', e)) >= 0) {
            int keyStart = e;
            while (keyStart > 0 && isKeyChar(value.charAt(keyStart - 1), semicolons)) keyStart--;
            // 键要从头开始，或者前面就是分隔符；--password=pw 这种是选项，不在这里认
            if (keyStart > 0 && !isPairBoundary(value.charAt(keyStart - 1))) { e++; continue; }
            if (keyStart == e || value.charAt(keyStart) == '-'
                    || !SECRET_PAIRS.containsKey(squash(value.substring(keyStart, e)))) { e++; continue; }
            int vStart = e + 1, vEnd = vStart;
            if (vStart < value.length() && (value.charAt(vStart) == '"' || value.charAt(vStart) == '\'')) {
                // 值用引号括起来：引号留着，只打码里面；引号里是空的按空值算
                char quote = value.charAt(vStart);
                int close = value.indexOf(quote, vStart + 1);
                vEnd = close < 0 ? value.length() : close + 1;
                if (close == vStart + 1) { e = vEnd; continue; }
                ranges.add(new int[]{vStart + 1, close < 0 ? value.length() : close});
                e = vEnd;
                continue;
            } else {
                while (vEnd < value.length() && value.charAt(vEnd) != ';' && !Character.isWhitespace(value.charAt(vEnd))) vEnd++;
            }
            if (vEnd <= vStart) { e++; continue; }   // 空值不算
            ranges.add(new int[]{vStart, vEnd});
            e = vEnd;
        }
        return masked(value, ranges);
    }

    private static boolean isKeyChar(char c, boolean semicolons) {
        return c == '_' || c == '-' || c == '.' || (semicolons && c == ' ')
                || Character.isLetterOrDigit(c);
    }

    private static boolean isPairBoundary(char c) {
        return c == ';' || c == '"' || c == '\'' || Character.isWhitespace(c);
    }

    /** 没有要打码的区间返回 null；有就返回从右往左替换好的样子（前面的区间不会串位） */
    private static String masked(String value, List<int[]> ranges) {
        if (ranges.isEmpty()) return null;
        StringBuilder out = new StringBuilder(value);
        for (int i = ranges.size() - 1; i >= 0; i--)
            out.replace(ranges.get(i)[0], ranges.get(i)[1], "***");
        return out.toString();
    }

    // ==================== 在一串参数里找 ====================

    /** 一串启动参数里的一处凭据：值在第 {@link #index} 个参数里、从 {@link #from} 起到这个参数的末尾；
     *  由名单里的选项带出来的记下选项在名单里的写法（{@link #option}），地址和连接串的为 null */
    public static final class Spot {
        public final int index;
        public final int from;
        public final String option;

        Spot(int index, int from, String option) {
            this.index = index;
            this.from = from;
            this.option = option;
        }
    }

    /**
     * 从第 from 个参数起往后找第一处凭据，没有返回 null。和 {@code McpStore} 找敏感格是同一份认法：
     * 名单里的选项带出来的值（同一个参数里，或者下一个参数）、本身是引用的参数、带凭据的地址 / 连接串。
     * 下一个参数像又一个选项时，说明前一个选项没有给值，不把它当密钥。空串在这里不算（它不是凭据，只是占位）
     */
    public static Spot find(List<String> args, int from) {
        if (args == null) return null;
        for (int i = Math.max(0, from); i < args.size(); i++) {
            String element = args.get(i);
            if (element == null) continue;
            String option = secretOption(element);
            if (option == null) option = headerOption(element);
            if (option == null) option = authOption(element);
            if (option != null) {
                int sep = separator(element);
                boolean same = sep >= 0;                     // 值在同一个参数里：= 或 : 后面
                int valueIndex = i, valueFrom = same ? sep + 1 : 0;
                String value = same ? element.substring(sep + 1) : null;
                if (!same) {
                    String next = i + 1 < args.size() ? args.get(i + 1) : null;
                    if (next == null || looksLikeOption(next)) continue;
                    value = next;
                    valueIndex = i + 1;
                }
                if (isHeaderOption(option)) {
                    int at = headerValueStart(value);
                    if (at < 0) continue;                    // 不是凭据类的头：整个参数不动
                    return new Spot(valueIndex, same ? valueFrom + at : at, option);
                }
                if (isAuthOption(option) && isAuthMode(value)) continue;   // 认证方式 / 方案名，不是凭据：整个参数不动
                return new Spot(valueIndex, valueFrom, option);
            }
            if (SecretRef.parse(element) != null) return new Spot(i, 0, null);   // 已经是引用：留着的占位
            if (redactUrl(element) != null || redactPairs(element) != null) return new Spot(i, 0, null);
            int residue = headerValueStart(element);
            // 头的值解不开时内存里剩下「名字: 」：按原来那一格认，落盘时把占位带回去
            if (residue >= 0 && element.substring(residue).trim().isEmpty()) return new Spot(i, residue, "header");
        }
        return null;
    }

    /** 下一个参数像不像又一个选项（--verbose、-y）：像选项的说明上一个选项没有给值，不把它当密钥收 */
    static boolean looksLikeOption(String value) {
        String text = value.trim();
        return text.length() > 1 && text.charAt(0) == '-' && !Character.isDigit(text.charAt(1));
    }

    // ==================== 展示摘要里的一个词 ====================

    /**
     * 按空格切开的展示摘要里，这一个词起是不是带着凭据：名单里的选项（--api-key=v、--api-key:v、--token、--auth）、
     * 凭据类的头的名字（{@code Authorization:}）、带凭据的地址、{@code 键=值} 的凭据。只给旧信任记录清理摘要用——
     * 摘要里的参数是按空格拼起来的，带空格的参数已经分不开，所以从这一个词起往后一律算
     */
    public static boolean carriesSecret(String token) {
        if (token == null || token.trim().isEmpty()) return false;
        String text = token.trim();
        return secretOption(text) != null || authOption(text) != null || headerValueStart(text) >= 0
                || redactUrl(text) != null || redactPairs(text) != null;
    }
}
