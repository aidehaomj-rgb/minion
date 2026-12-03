package com.minion.core.tools;

import com.google.gson.JsonObject;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okio.BufferedSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 抓取 URL 并转为纯文本：剥离脚本/样式/标签，保留正文与链接。
 *  2026-11-29 重做读取与剥离：以前只读前 40KB 原始 HTML 再用正则剥标签——现代网页光头部脚本就几十到几百 KB，
 *  正文和搜索结果根本读不到，给模型的是半截脚本；模型只能自己 curl 下来用 sed/grep 抠字（实测 58 轮、9 分钟）。 */
public class WebFetchTool implements Tool {

    /** 输出文本上限（字符） */
    private static final int MAX_TEXT = 20000;
    /** 原始 HTML 读取上限（字节） */
    private static final int READ_LIMIT = 4 * 1024 * 1024;
    /** Content-Length 超过该阈值（字节）直接拒绝，避免无谓下载 */
    private static final long CONTENT_LENGTH_LIMIT = READ_LIMIT;
    /** 读取响应体的总时限（毫秒）：慢速站点到点即停，用手上已有的部分 */
    private static final long READ_DEADLINE_MILLIS = 20_000;
    private static final int READ_CHUNK = 8192;
    /** 正文收集到这个量就不再往后扫（最后仍按 MAX_TEXT 截断） */
    private static final int SCAN_LIMIT = MAX_TEXT * 2;
    /** charset 探测段长度(字节):只扫 HTML 头部声明 */
    private static final int CHARSET_PROBE_BYTES = 2048;
    /** meta charset / http-equiv 声明正则 */
    private static final Pattern META_CHARSET = Pattern.compile(
            "<meta[^>]+charset\\s*=\\s*[\"']?([\\w-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_EQUIV_CHARSET = Pattern.compile(
            "content\\s*=\\s*[\"'][^\"']*charset\\s*=\\s*([\\w-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEADER_CHARSET = Pattern.compile(
            "charset\\s*=\\s*[\"']?([\\w-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE = Pattern.compile("(?is)<title[^>]*>(.*?)</title>");

    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)   // §3.9 逐跳校验：自动跟随会绕过首跳 SSRF/白名单检查
            .build();

    /** true = 放行内网/回环地址（测试用）；默认 false 拦截（SSRF 防护） */
    private final boolean allowPrivateHosts;

    /** §3.9 内网白名单（null=未启用内网模式；内网地址须命中白名单） */
    private final IntranetWebFetchPolicy intranetPolicy;

    /** 重定向最大跳数（每跳独立过 SSRF/白名单） */
    private static final int MAX_REDIRECTS = 5;

    public WebFetchTool() { this(false); }

    public WebFetchTool(boolean allowPrivateHosts) {
        this(allowPrivateHosts, null);
    }

    public WebFetchTool(boolean allowPrivateHosts, IntranetWebFetchPolicy intranetPolicy) {
        this.allowPrivateHosts = allowPrivateHosts;
        this.intranetPolicy = intranetPolicy;
    }

    /** 请求头 User-Agent（tools.webfetch.userAgent，默认 minion/0.1）：个别站点对非浏览器 UA 返回 403，可配置成浏览器式 UA */
    private volatile String userAgent = "minion/0.1";
    public void setUserAgent(String userAgent) { if (userAgent != null && !userAgent.trim().isEmpty()) this.userAgent = userAgent.trim(); }
    public String userAgent() { return userAgent; }

    /** §3.9 单跳校验：SSRF 基线 + 内网白名单（白名单启用时内网地址须命中） */
    boolean hopAllowed(String url) {
        if (allowPrivateHosts) return true;
        if (!WebFetchTool.isPrivateHost(url)) return true;   // 公网：既有规则放行
        return intranetPolicy != null && intranetPolicy.allows(url);
    }

    @Override
    public String name() { return "WebFetch"; }

    @Override
    public String description() { return "抓取网页并转为纯文本（已去掉脚本样式，保留正文和链接；读新闻、搜索结果页、文档页用它，不必再用 curl 抓 HTML 自己解析）"; }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.objectSchema("抓取网页",
                new String[]{"url"}, new String[]{"url"});
    }

    @Override
    public ToolResult execute(JsonObject args) throws Exception {
        if (!args.has("url")) return ToolResult.error("缺少 url 参数");
        String url = args.get("url").getAsString();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return ToolResult.error("URL 无效: " + url);
        }
        if (!hopAllowed(url)) {
            return ToolResult.error("SSRF 防护：该地址为内网/回环且不在内网白名单"
                    + "（tools.webfetch.intranet.allowlist）中");
        }
        // §3.9 手动逐跳跟随：每跳 Location 独立过 SSRF/白名单（自动跟随会绕过首跳检查）
        try (Response response = followWithValidation(url)) {
            if (response == null) return ToolResult.error("重定向超过 " + MAX_REDIRECTS + " 跳或被拒绝（见上方提示）");
            if (!response.isSuccessful()) {
                return ToolResult.error("HTTP " + response.code() + " 获取失败");
            }
            if (response.body() == null) return ToolResult.error("空响应");
            String contentType = response.header("Content-Type");
            if (contentType != null && !contentType.isEmpty()
                    && !contentType.toLowerCase().startsWith("text/")) {
                return ToolResult.error("非文本内容: " + contentType);
            }
            long contentLength = response.body().contentLength();
            if (contentLength > CONTENT_LENGTH_LIMIT) {
                return ToolResult.error("内容过大: " + contentLength + " 字节");
            }
            RawBody raw = readBody(response);
            Charset cs = detectCharset(contentType, raw.bytes);
            // 相对链接按最终地址（跟随重定向之后）补全
            String text = stripHtml(new String(raw.bytes, cs), response.request().url().toString());
            if (text.length() > MAX_TEXT || raw.cut) {
                text = clip(text, MAX_TEXT) + "\n... 内容过长已截断";
            }
            return ToolResult.success(text);
        } catch (SecurityException denied) {
            return ToolResult.error(denied.getMessage());
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null) msg = e.getClass().getSimpleName();
            return ToolResult.error("抓取失败: " + msg);
        }
    }

    /** 截到上限；不在代理对（生僻字）中间切开 */
    private static String clip(String text, int max) {
        if (text.length() <= max) return text;
        int end = max;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    /** 逐跳跟随重定向（≤MAX_REDIRECTS），每跳 Location 过 hopAllowed；违规抛 SecurityException */
    private Response followWithValidation(String startUrl) throws Exception {
        String current = startUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            Request request = new Request.Builder().url(current)
                    .header("User-Agent", userAgent)
                    .build();
            Response response = http.newCall(request).execute();
            int code = response.code();
            if (code < 300 || code > 399) return response;   // 终点（含 4xx/5xx，交上层报错）
            String location = response.header("Location");
            response.close();
            if (location == null || location.isEmpty())
                throw new IOException("重定向缺少 Location");
            current = new URL(new URL(current), location).toString();   // 相对 Location 解析
            if (!hopAllowed(current))
                throw new SecurityException("重定向到未授权地址已拒绝（第 " + (hop + 1) + " 跳）: "
                        + current);
        }
        return null;   // 超跳数
    }

    /** 分块读取响应体：累计到 READ_LIMIT 或超过总时限即停（关闭 source 即释放连接） */
    private static RawBody readBody(Response response) throws IOException {
        BufferedSource source = response.body().source();
        ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
        byte[] chunk = new byte[READ_CHUNK];
        long deadline = System.nanoTime() + READ_DEADLINE_MILLIS * 1_000_000L;
        boolean complete = false;
        while (out.size() < READ_LIMIT) {
            int n = source.read(chunk, 0, Math.min(chunk.length, READ_LIMIT - out.size()));
            if (n == -1) { complete = true; break; }
            out.write(chunk, 0, n);
            if (System.nanoTime() > deadline) break;
        }
        return new RawBody(out.toByteArray(), !complete);
    }

    /**
     * 解码字符集:Content-Type 头 charset 优先,其次 HTML meta 声明,均无回退 UTF-8。
     * GBK/GB2312/GB18030 统一映射 GBK。探测段按 ISO-8859-1 解码(字节↔字符 1:1,meta 检测不受解码影响)。
     */
    static Charset detectCharset(String contentType, byte[] head) {
        String cs = charsetFromHeader(contentType);
        if (cs == null) {
            String probe = new String(head, 0, Math.min(head.length, CHARSET_PROBE_BYTES),
                    StandardCharsets.ISO_8859_1);
            cs = charsetFromMeta(probe);
        }
        if (cs == null) return StandardCharsets.UTF_8;
        if (cs.equalsIgnoreCase("GBK") || cs.equalsIgnoreCase("GB2312")
                || cs.equalsIgnoreCase("GB18030")) {
            return charsetOrUtf8("GBK");
        }
        return charsetOrUtf8(cs);
    }

    private static String charsetFromHeader(String contentType) {
        if (contentType == null) return null;
        Matcher m = HEADER_CHARSET.matcher(contentType);
        return m.find() ? m.group(1) : null;
    }

    private static String charsetFromMeta(String head) {
        Matcher m1 = META_CHARSET.matcher(head);
        if (m1.find()) return m1.group(1);
        Matcher m2 = HTTP_EQUIV_CHARSET.matcher(head);
        return m2.find() ? m2.group(1) : null;
    }

    private static Charset charsetOrUtf8(String name) {
        try {
            return Charset.forName(name);
        } catch (Exception e) {
            return StandardCharsets.UTF_8;
        }
    }

    /**
     * SSRF 判定：阻断 loopback（127.0.0.0/8、::1）、link-local（169.254.0.0/16、fe80::/10，
     * 含 metadata 169.254.169.254）、私有网段（10/8、172.16/12、192.168/16）与 localhost 主机名。
     * 主机名解析仅发生在 IP 字面量或 localhost 判定上，正常外网主机名走 InetAddress 判定
     * （与随后 HTTP 请求同源解析，无额外暴露面）。
     */
    static boolean isPrivateHost(String url) {
        String host;
        try {
            host = new URL(url).getHost(); // 不含端口；IPv6 字面量形如 [::1]
        } catch (MalformedURLException e) {
            return false; // 交给后续 URL 校验/HTTP 层处理
        }
        if (host == null || host.isEmpty()) return false;
        if (host.startsWith("[")) host = host.substring(1, host.length() - 1); // 去 IPv6 方括号
        String h = host.toLowerCase();
        if (h.equals("localhost")) return true;
        try {
            InetAddress addr = InetAddress.getByName(h);
            return addr.isAnyLocalAddress() || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress() || addr.isSiteLocalAddress();
        } catch (UnknownHostException e) {
            return false; // 无法解析的主机名交由 HTTP 层自然失败
        }
    }

    /** 剥离 script/style/注释/标签，压缩空白（不补全链接的旧入口，单页剥离用） */
    static String stripHtml(String html) { return stripHtml(html, null); }

    /** 剥离 script/style/注释/标签，压缩空白；<a href> 输出成 [文字](地址)，相对地址按 baseUrl 补全 */
    static String stripHtml(String html, String baseUrl) {
        if (html == null || html.isEmpty()) return "";
        String title = "";
        Matcher m = TITLE.matcher(html);
        if (m.find()) title = HtmlText.decodeEntities(m.group(1)).trim();
        String body = new HtmlText(html, baseUrl, SCAN_LIMIT).text();
        return title.isEmpty() ? body : "标题: " + title + "\n\n" + body;
    }

    private static final class RawBody {
        final byte[] bytes;
        final boolean cut;
        RawBody(byte[] bytes, boolean cut) { this.bytes = bytes; this.cut = cut; }
    }
}
