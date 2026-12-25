package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 浏览器动作审计（内网浏览器方案 BR8，2026-12-15）：浏览器工具每执行一次，往 {@code <程序目录>/.minion/browser/audit.jsonl} 追加一行
 * （时间、会话 id、站点、工具、动作、成没成、参数摘要），超过 2 MB 改名成 {@code audit.jsonl.1} 再从新文件写起。
 * {@code BrowserDebug audit} 能看最后 100 条。
 *
 * <p>只记必要的摘要（和 computeruse 审计一个口径）：输入的文字、执行的脚本、回执文字、令牌只记长度；选择器只记形状（引号里的内容不记）；
 * 地址里敏感的参数值（票据、口令、令牌……）打码、# 后面的不记。写不进去不抛——审计失败不能挡住工具结果，也不冒充记上了（{@link #record} 回 false）。</p>
 *
 * <p>文件位置由 BrowserPlugin 建工具时给（{@link BrowserManager#bindAudit}）；没绑、或者 {@code browser.auditEnabled=false}，就不记。</p>
 *
 * <p>地址里的敏感参数（浏览器对标 P1-4，2026-12-25）：工具的每一次调用都经 {@link #note} 进这里，没有别的写审计文件的地方——
 * 所以地址脱敏只做在这一处就全覆盖了（Browser / BrowserAction / BrowserEval / BrowserScreenshot / BrowserDebug 都不用自己拼）。
 * tools.json 的 {@code browser.auditUrlRedact=true}（默认）时，地址先过一遍 {@link BrowserUrlRedactor}：参数名按编码解码后认，
 * {@code %73essionid} 这种编码过的名字也认得出；之后再照旧 {@link #maskUrl}。关掉就只剩 2.4.40 的打码口径。</p>
 */
public final class BrowserAudit {
    /** 超过这么多就把当前文件改名留一份，再从新文件写起 */
    static final long ROTATE_BYTES = 2L * 1024L * 1024L;
    /** 最多给模型看最近这么多条 */
    static final int MAX_TAIL = 100;
    private static final Object LOCK = new Object();
    /** 参数名里带这些字样的，值一律不记（宁可多打码） */
    private static final Pattern SENSITIVE = Pattern.compile(
            "pass|pwd|secret|token|ticket|session|sid|auth|key|credential|cookie|sign|captcha|cert|code", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTED = Pattern.compile("\"[^\"]*\"|'[^']*'");
    /** 原样记的（都是短的枚举值 / 引用，不是用户内容） */
    private static final List<String> VERBATIM = Arrays.asList("action", "ref", "receiptFrame", "targetId", "opener", "key", "modifiers", "state", "resolution", "format");
    /** 选择器：记形状，不记引号里的内容 */
    private static final List<String> SELECTORS = Arrays.asList("selector", "frameSelector", "receiptSelector", "nextSelector", "rowSelector", "keySelector", "pageSelector");
    /** 工作区里的文件路径：上传了什么、导出到哪，是审计要的 */
    private static final List<String> PATHS = Arrays.asList("path", "outputPath");
    /** 这两个动作的 value 是地址 */
    private static final List<String> URL_VALUES = Arrays.asList("open", "new_tab");

    private final Path file;
    /** 记录时地址里敏感参数的值要不要先过一遍 {@link BrowserUrlRedactor}（tools.json 的 browser.auditUrlRedact）。
     *  直接调 {@link #record} 的按实例上的这个值（默认开，新加的写入方不必各自记这件事）；工具经 {@link #note} 进来的每次现看配置 */
    private volatile boolean urlRedact;

    /** @param file 审计文件的完整路径（目录可以还不存在，第一次写的时候建） */
    public BrowserAudit(Path file) { this(file, true); }

    /** @param urlRedact 记录时地址里敏感参数的值要不要先脱敏（false = 只用 2.4.40 的打码口径） */
    public BrowserAudit(Path file, boolean urlRedact) { this.file = file; this.urlRedact = urlRedact; }

    /** 换一份脱敏口径（同一个实例，改完下一条记录就按新的来） */
    public void setUrlRedact(boolean on) { this.urlRedact = on; }

    public Path file() { return file; }

    /**
     * 记一条。
     *
     * @param sessionId 哪个会话（ConfirmGate 的会话 id；没有就空串）
     * @param url       这次动作针对的地址：open / new_tab 是要打开的，其余是当前页面的；不知道就空串
     * @return 真的写进去了 = true；写不进去 = false（原因进诊断日志，不抛）
     */
    public boolean record(String sessionId, String url, String tool, JsonObject args, boolean ok) {
        return record(sessionId, url, tool, args, ok, urlRedact);
    }

    /** 同上，这一次按给定的脱敏口径记（{@code redactUrls=false} = 只用 2.4.40 的打码口径） */
    public boolean record(String sessionId, String url, String tool, JsonObject args, boolean ok, boolean redactUrls) {
        JsonObject summary = summary(args, redactUrls);
        JsonObject line = new JsonObject();
        line.addProperty("time", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").format(new Date()));
        line.addProperty("session", cut(sessionId == null ? "" : sessionId.trim(), 80));
        line.addProperty("origin", BrowserPolicy.none().origin(url));   // 源只有协议和主机端口，查询串不进来，不用脱敏
        line.addProperty("tool", cut(tool == null ? "" : tool, 40));
        line.addProperty("action", summary.has("action") ? summary.get("action").getAsString() : "");
        line.addProperty("ok", ok);
        line.add("args", summary);
        byte[] bytes = (line.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (LOCK) {
            try {
                Path parent = file.toAbsolutePath().getParent();
                if (parent != null) Files.createDirectories(parent);
                if (Files.isRegularFile(file) && Files.size(file) > ROTATE_BYTES)
                    Files.move(file, file.resolveSibling(file.getFileName().toString() + ".1"), StandardCopyOption.REPLACE_EXISTING);
                Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return true;
            } catch (IOException | RuntimeException failed) {
                DiagnosticLog.warn("browser", "审计写入失败: " + failed.getClass().getSimpleName() + " " + failed.getMessage());
                return false;
            }
        }
    }

    /** 最后 n 条（最多 {@link #MAX_TAIL}）；文件还没有 = 空 */
    public List<String> tail(int n) throws IOException {
        Path target = file;
        if (n <= 0 || !Files.isRegularFile(target)) return new ArrayList<String>();
        List<String> all = Files.readAllLines(target, StandardCharsets.UTF_8);
        List<String> kept = new ArrayList<String>();
        for (String line : all) if (!line.trim().isEmpty()) kept.add(line);
        int count = Math.min(n, MAX_TAIL);
        return new ArrayList<String>(kept.subList(Math.max(0, kept.size() - count), kept.size()));
    }

    /** 工具执行完调一次：没绑审计（或 browser.auditEnabled=false）什么都不做。地址按 tools.json 当时的 browser.auditUrlRedact 脱敏 */
    static void note(BrowserManager manager, ConfirmGate gate, String url, String tool, JsonObject args, boolean ok) {
        BrowserAudit audit = manager == null ? null : manager.audit();
        if (audit == null) return;
        audit.record(gate == null ? "" : gate.sessionId(), url, tool, args, ok, redactUrls(manager));
    }

    /** 这次记录要不要先脱敏地址：按配置现看（改了 tools.json 不用重建工具）；配置读不出来时按脱敏算 */
    static boolean redactUrls(BrowserManager manager) {
        try {
            return manager == null || manager.config() == null || manager.config().auditUrlRedact;
        } catch (RuntimeException unreadable) { return true; }
    }

    /** 地址里敏感参数的值先换掉；万一脱敏自己出了错，宁可整条地址不记（只剩长度），不让它原样落盘 */
    static String redacted(String url) {
        if (url == null || url.isEmpty()) return url;
        try {
            String redacted = BrowserUrlRedactor.redact(url);
            return redacted == null ? url : redacted;
        } catch (RuntimeException redactorBug) { return ""; }
    }

    // ===================== 参数摘要 =====================

    /** 参数摘要：数字 / 布尔原样；少数几个键原样；选择器记形状；地址打码；其余字符串只记长度；数组 / 对象只记「复杂值」 */
    static JsonObject summary(JsonObject args) {
        return summary(args, false);
    }

    /** 同上；{@code redactUrls=true} 时地址先过一遍 {@link BrowserUrlRedactor} 再打码 */
    static JsonObject summary(JsonObject args, boolean redactUrls) {
        JsonObject out = new JsonObject();
        if (args == null) return out;
        String action = args.has("action") && args.get("action").isJsonPrimitive() ? args.get("action").getAsString().trim().toLowerCase(java.util.Locale.ROOT) : "";
        for (java.util.Map.Entry<String, JsonElement> entry : args.entrySet()) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (value == null || value.isJsonNull()) continue;
            if (value.isJsonPrimitive()) {
                JsonPrimitive p = value.getAsJsonPrimitive();
                if (p.isNumber() || p.isBoolean()) out.add(key, p);
                else out.addProperty(key, describe(key, action, p.getAsString(), redactUrls));
            } else out.addProperty(key, "<complex>");
        }
        return out;
    }

    private static String describe(String key, String action, String value, boolean redactUrls) {
        if (VERBATIM.contains(key)) return cut(value, 60);
        if (SELECTORS.contains(key)) return cut(QUOTED.matcher(value).replaceAll("…"), 100);
        if ("url".equals(key) || "value".equals(key) && URL_VALUES.contains(action)) {
        // 先脱敏再打码：编码过的参数名脱敏这一步认得出，值换成 [REDACTED]（Java 8 的 URI 认得方括号，下面照常解析）；
        // 原始参数名敏感的，打码那一步照旧换成 ***
        return maskUrl(redactUrls ? redacted(value) : value);
    }
        if (PATHS.contains(key)) return cut(value, 200);
        return "<len:" + value.length() + ">";
    }

    /**
     * 地址打码：协议、主机、端口、路径、普通的参数值照记，参数名带敏感字样的值换成 ***，# 后面的整个不记。
     * 不是 http / https 地址（相对路径、别的协议）只记长度。
     */
    public static String maskUrl(String url) {
        String raw = url == null ? "" : url.trim();
        String origin = BrowserPolicy.none().origin(raw);
        if (origin.isEmpty()) return "<len:" + raw.length() + ">";
        URI uri;
        try { uri = new URI(raw); } catch (URISyntaxException | RuntimeException invalid) { return "<len:" + raw.length() + ">"; }
        StringBuilder out = new StringBuilder(origin);
        if (uri.getRawPath() != null) out.append(uri.getRawPath());
        String query = uri.getRawQuery();
        if (query != null && !query.isEmpty()) {
            out.append('?');
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                String name = eq < 0 ? pair : pair.substring(0, eq), value = eq < 0 ? "" : pair.substring(eq + 1);
                if (out.charAt(out.length() - 1) != '?') out.append('&');
                out.append(cut(name, 60));
                if (eq >= 0) out.append('=').append(SENSITIVE.matcher(name).find() ? "***" : cut(value, 100));
            }
        }
        if (uri.getRawFragment() != null) out.append("#***");
        return cut(out.toString(), 200);
    }

    private static String cut(String s, int max) { return s.length() <= max ? s : s.substring(0, max) + "…"; }
}
