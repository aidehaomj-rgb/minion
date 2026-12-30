package com.minion.core.tools.dev;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.TextFiles;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * LSP 客户端工具（开发说明 v2.4 §3.1，lsp.enabled 默认 false）——纯 JSON-RPC over stdio
 * 直写 LSP 协议（Content-Length 帧），零外部依赖（lsp4j POC 门控解除前的自持实现）。
 *
 * <p>操作：goToDefinition/findReferences/hover/documentSymbol/workspaceSymbol/goToImplementation/
 * incomingCalls/outgoingCalls；filePath+line+character（1-based）。被动诊断缓存仅供显式查询；
 * 编辑后先失效旧缓存，绝不把修复前诊断冒充当前证据。
 * server 由配置声明（lsp.servers.&lt;lang&gt;=command args，带空格的路径可以加引号）；握手失败或中途断掉的
 * server 在本会话里禁用并明确提示，不影响 Minion 启动。
 *
 * <p>W15（按 LSP 3.17 修协议）：textDocument 传 {"uri": …}；文档先 didOpen 才能查，磁盘上的内容变了发 didChange；
 * 响应按 id 精确匹配（迟到的、编号对不上的答复丢掉；result:null 是合法答复，不是超时）；调用层级先
 * textDocument/prepareCallHierarchy 再 callHierarchy/incomingCalls 或 outgoingCalls；服务端反过来发的请求要答。
 *
 * <p>能力补齐 WP9（拿真实语言服务器实跑之后补的）：文档 URI 按 RFC 3986 编码（JDK 8 在 Windows 上 toUri() 不转义中文）；
 * 给模型看的结果里位置换成和入参一致的 1-based，文件 URI 旁边带解码后的 path；请求超时放弃后发 $/cancelRequest；
 * 启动失败的 server 在本会话里不再重试，原因直达调用方。
 */
public final class LspTool implements Tool {

    /** 调用层级：prepareCallHierarchy 在一个位置上可能返回几个条目（重载），最多逐个往下查这么多 */
    static final int MAX_CALL_HIERARCHY_ITEMS = 8;

    /** 会话级 LSP 会话（按语言缓存；进程生命周期随会话） */
    public static final class LanguageSession {
        final Process process;
        final BufferedWriter stdin;
        /** 服务端输出由专门的读帧线程读取，请求线程只带超时地取结果（见 {@link FrameReader}） */
        final FrameReader reader;
        /** 进程已挂进 Job Object（宿主禁止嵌套 Job 时为否）：Minion 被杀掉时整棵进程树跟着收；收尾后要 release */
        final boolean tracked;
        /** 服务端 stderr 的最后一段：起不来 / 中途死掉时写进诊断日志（有上限，不进模型上下文） */
        private final StringBuilder stderrTail = new StringBuilder();
        volatile boolean healthy = true;
        int nextId = 1;
        /** initialize 应答里的 capabilities：没声明的能力不发对应的请求 */
        JsonObject capabilities = new JsonObject();
        /** 打开过的文档（uri → 服务端手上的全文与版本号） */
        final java.util.Map<String, OpenDocument> openDocuments =
                new java.util.concurrent.ConcurrentHashMap<String, OpenDocument>();

        LanguageSession(Process process, boolean tracked) {
            this.process = process;
            this.tracked = tracked;
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            this.reader = new FrameReader(new java.io.BufferedInputStream(process.getInputStream(), 64 * 1024));
            this.reader.start();
            drainStderr(process);
        }

        /** stderr 专门起线程排空（2026-12-10 审计 P1 #30）：没人读的话，话多的 server 写满管道就卡死在 write 上，
         *  再也不读 stdin，表现成握手 / 请求超时。按块读、只留最后一段，一行再长也占不了多少内存 */
        private void drainStderr(Process process) {
            Thread drain = new Thread(() -> {
                byte[] block = new byte[4096];
                try (java.io.InputStream err = process.getErrorStream()) {
                    int read;
                    while ((read = err.read(block)) > 0) {
                        synchronized (stderrTail) {
                            stderrTail.append(new String(block, 0, read, java.nio.charset.Charset.defaultCharset()));
                            int overflow = stderrTail.length() - STDERR_TAIL_CHARS;
                            if (overflow > 0) stderrTail.delete(0, overflow);
                        }
                    }
                } catch (java.io.IOException closed) { }
            }, "minion-lsp-stderr");
            drain.setDaemon(true);
            drain.start();
        }

        /** stderr 的最后一段（没有就返回空串） */
        String stderrTail() {
            synchronized (stderrTail) { return stderrTail.toString().trim(); }
        }
    }

    /** 一个打开过的文档。LSP 规定打开的文档以客户端发来的全文为准（服务端不去读磁盘）：所以磁盘内容变了要告诉它 */
    static final class OpenDocument {
        String text;
        int version = 1;
        OpenDocument(String text) { this.text = text; }
    }

    /** 服务端对某一次请求回了错误对象（JSON-RPC error）：这一次请求没成，连接还是好的 */
    static final class LspErrorException extends IllegalStateException {
        LspErrorException(String message) { super(message); }
    }

    /** 某一段请求等不到答复。多段协议（调用层级）里超时要说成超时，不能落到“这里没有符号 / 没有调用”上 */
    static final class LspTimeoutException extends IllegalStateException {
        LspTimeoutException(String method) { super(method); }
    }

    /** 读帧线程的结束标记（EOF 或流已关闭） */
    static final Object EOF = new Object();

    /**
     * 服务端输出的读帧线程。2026-12-01 审查：以前请求线程自己用 BufferedReader 读——Content-Length 是
     * 字节数却按“字符数”读正文，响应里有中文时字节数大于字符数，读取会一直等永远不会来的字符；
     * 而且 deadline 只在两次 read 之间检查，服务端不回话时请求线程无限阻塞。
     * 现在按字节读满 Content-Length 再按 UTF-8 解码；阻塞读只发生在这个守护线程上。
     */
    static final class FrameReader extends Thread {
        private final java.io.InputStream in;
        private final java.util.concurrent.LinkedBlockingQueue<Object> frames = new java.util.concurrent.LinkedBlockingQueue<Object>();
        private volatile boolean closed;

        FrameReader(java.io.InputStream in) {
            super("minion-lsp-reader");
            this.in = in;
            setDaemon(true);
        }

        @Override public void run() {
            try {
                JsonObject frame;
                while (!closed && (frame = readFrame(in)) != null) frames.offer(frame);
            } catch (Exception failed) {
                if (!closed) frames.offer(failed);
            } finally {
                frames.offer(EOF);
            }
        }

        /** 取下一帧；超时返回 null；连接结束返回 {@link #EOF}；读取出错返回那个异常对象 */
        Object poll(long timeoutMs) throws InterruptedException {
            return frames.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }

        void close() {
            closed = true;
            try { in.close(); } catch (Exception ignored) { }
        }
    }

    private final java.util.Map<String, LanguageSession> sessions =
            new java.util.concurrent.ConcurrentHashMap<String, LanguageSession>();
    private final String workDir;
    private final java.util.Map<String, String> serverCommands;   // 语言 → 启动命令
    /** §10.9 持续信任闸门（可空=不复核：单测/旧装配）；server 命令变化须重新批准才启动子进程 */
    private final com.minion.core.security.TrustGate trustGate;
    /** 最近的 publishDiagnostics（per filePath）——被动通道 */
    private final java.util.Map<String, JsonArray> cachedDiagnostics =
            new java.util.concurrent.ConcurrentHashMap<String, JsonArray>();
    /** 每个路径收到过几次 publishDiagnostics（与 cachedDiagnostics 同一套路径 key）：编辑后诊断靠它分辨「这次的新诊断」和旧缓存 */
    private final java.util.Map<String, Long> diagSeq =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();
    /** 最近一次 publishDiagnostics 自带的文档版本号；服务端没带 version 的不放进来 */
    private final java.util.Map<String, Integer> lastDiagVersion =
            new java.util.concurrent.ConcurrentHashMap<String, Integer>();
    private final Object diagLock = new Object();
    /** 编辑后等新版本诊断的默认时限（毫秒） */
    static final long EDIT_DIAG_TIMEOUT_MS = 2000L;
    /** 本会话里启动失败的 server（语言 → 原因）。失败的不再重试：以前握手失败不记，下一次调用又拉起一个、又白等一轮握手超时
     *  （能力补齐 WP9；开发说明的验收项「不会每次调用都重新拉起失败服务器并长时间空等」）。原因直达调用方，stderr 的那一段只进诊断日志 */
    private final java.util.Map<String, String> startupFailures =
            new java.util.concurrent.ConcurrentHashMap<String, String>();

    /** initialize 握手的时限；非 final 只为让测试把它调短 */
    static int initTimeoutMs = 15000;
    /** 单次请求等答复的时限；非 final 只为让测试把它调短 */
    static int requestTimeoutMs = 10000;
    /** 收尾时等服务端回 shutdown、等它自己退出的时限，各算一次 */
    private static final int SHUTDOWN_TIMEOUT_MS = 1000;
    /** 交给服务端的文档上限：整个文件要全文发过去（didOpen / didChange），太大了不发，直接说明原因 */
    static final int MAX_DOCUMENT_BYTES = 4 * 1024 * 1024;
    /** 留下来的 stderr 最后一段的字符数上限 */
    static final int STDERR_TAIL_CHARS = 2000;

    public LspTool(String workDir, java.util.Map<String, String> serverCommands) {
        this(workDir, serverCommands, null);
    }

    public LspTool(String workDir, java.util.Map<String, String> serverCommands,
            com.minion.core.security.TrustGate trustGate) {
        this.workDir = workDir;
        this.serverCommands = serverCommands == null
                ? java.util.Collections.<String, String>emptyMap() : serverCommands;
        this.trustGate = trustGate;
    }

    @Override public String name() { return "LSP"; }

    @Override public String description() {
        return "语言服务器查询（goToDefinition/findReferences/hover/documentSymbol/workspaceSymbol/"
                + "goToImplementation/incomingCalls/outgoingCalls）；line/character 1-based（入参和结果里的 line/character 都是 1-based，"
                + "character 按 UTF-16 码元计）；结果里的文件 URI 旁边带一份解码后的 path；"
                + "incomingCalls/outgoingCalls 的 line/character 要落在函数或方法名上";
    }

    @Override public JsonObject schema() {
        return SchemaGenerator.objectSchema("LSP 查询",
                new String[]{"operation", "filePath", "line", "character", "query"},
                new String[]{"operation", "filePath"});
    }

    @Override public boolean isReadOnly(JsonObject args) { return true; }
    @Override public boolean isConcurrencySafe(JsonObject args) { return false; }   // 同一 server 进程串行
    @Override public boolean isEnabled() { return !serverCommands.isEmpty(); }

    /** 被动诊断通道：编辑工具成功后注入下一轮的附件数据 */
    public JsonArray diagnosticsOf(String filePath) {
        JsonArray cached = cachedDiagnostics.get(Paths.get(filePath).toAbsolutePath().normalize().toString());
        return cached == null ? new JsonArray() : cached;
    }
    public void invalidate(String filePath){
        if(filePath!=null)cachedDiagnostics.remove(Paths.get(filePath).toAbsolutePath().normalize().toString());
    }

    /** 编辑成功后取这份文件的新版本诊断（默认时限 {@link #EDIT_DIAG_TIMEOUT_MS}）；见 {@link #diagnosticsAfterEdit(Path, long)} */
    public String diagnosticsAfterEdit(java.nio.file.Path file) {
        return diagnosticsAfterEdit(file, EDIT_DIAG_TIMEOUT_MS);
    }

    /** 编辑成功后：把磁盘上的新内容同步给<b>已经在运行</b>的 server，等它针对新版本推来的诊断，格式化成给模型看的几行。
     *  只用现成且健康的会话——不为诊断拉起 server、不走信任审批；拿不到新版本诊断就返回空串或一句「状态未确认」，
     *  旧缓存不当作当前的证据。任何意外都不往外抛：编辑本身已经成功，诊断只是附带信息 */
    public String diagnosticsAfterEdit(java.nio.file.Path file, long timeoutMs) {
        try {
            return waitForFreshDiagnostics(file, timeoutMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception failed) {   // 连接断了、文件读不了……都只是这一次没有诊断
            DiagnosticLog.warn("lsp", "编辑后诊断没有取到（" + failed.getClass().getSimpleName() + "）: " + failed.getMessage());
            return "";
        }
    }

    private String waitForFreshDiagnostics(java.nio.file.Path file, long timeoutMs) throws Exception {
        if (file == null || serverCommands.isEmpty()) return "";
        String language = languageOf(file);
        if (language == null || language.trim().isEmpty() || !serverCommands.containsKey(language)) return "";
        LanguageSession session = sessions.get(language);
        if (session == null || !session.healthy) return "";
        java.nio.file.Path absolute = file.toAbsolutePath().normalize();
        // 与 LSP 工具同一道边界：工作区外的文件、太大的文件不交给 server；读不了的文件只是跳过诊断
        if (!PathsGuard.inside(workDir, absolute) || !Files.isRegularFile(absolute)
                || Files.size(absolute) > MAX_DOCUMENT_BYTES) return "";
        String text = TextFiles.decode(Files.readAllBytes(absolute)).text;
        String uri = fileUri(absolute);
        // 路径 key 按 dispatchNotification 的同一个换算得出（URI → 路径），两边才是同一个串
        String pathKey = Paths.get(new java.net.URI(uri)).toAbsolutePath().normalize().toString();
        // 必须在同步文档之前记下序号：之后到的才算这次编辑的诊断
        long beforeSeq = seqOf(pathKey);
        int versionBefore = versionOf(session, uri);
        syncDocument(session, uri, language, text);
        int expectedVersion = versionOf(session, uri);
        // 服务端手上的文本和磁盘一样时 syncDocument 不发 didChange、版本不变，服务端不会再推诊断：没有新东西可等
        if (expectedVersion < 0 || expectedVersion == versionBefore) return "";
        long started = System.nanoTime();
        long budget = TimeUnit.MILLISECONDS.toNanos(Math.max(100L, Math.min(10000L, timeoutMs)));
        String outcome = "未收到新版本诊断";
        while (true) {
            JsonArray fresh = freshDiagnostics(pathKey, beforeSeq, expectedVersion);
            if (fresh != null) return formatDiagnostics(language, absolute.getFileName().toString(), fresh, expectedVersion);
            long remaining = budget - (System.nanoTime() - started);
            if (remaining <= 0) break;
            // 没有请求在等答复时，读帧线程收到的通知只会留在队列里（dispatchNotification 平时由 roundTrip 调用）：
            // 这里自己把队列里的帧取出来分发，诊断才会进缓存。一小段一小段地等，别的线程取走了帧也不会错过
            Object incoming = session.reader.poll(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(Math.min(remaining, POLL_SLICE_NANOS))));
            if (incoming == null) continue;
            if (incoming == EOF) { outcome = "语言服务器连接已断开"; break; }
            if (incoming instanceof Exception) { outcome = "语言服务器连接出错"; break; }
            JsonObject frame = (JsonObject) incoming;
            if (frame.has("id") && !frame.get("id").isJsonNull()) {
                if (frame.has("method")) answer(session, frame);   // 服务端反过来发的请求必须答，否则它会卡住
                continue;                                          // 迟到的旧答复与这次无关
            }
            if (frame.has("method")) dispatchNotification(frame);
        }
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        return "LSP [" + language + "] " + absolute.getFileName() + "：编辑后 " + waited + "ms 内" + outcome
                + "（状态未确认，文件已正常编辑）";
    }

    /** 取帧等待的分段长度：留出余量让 diagLock 上的唤醒也能被及时看到 */
    private static final long POLL_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);

    private long seqOf(String pathKey) {
        synchronized (diagLock) {
            Long seq = diagSeq.get(pathKey);
            return seq == null ? 0L : seq;
        }
    }

    /** 服务端手上这份文档的版本号；还没打开过返回 -1 */
    private static int versionOf(LanguageSession session, String uri) {
        synchronized (session) {
            OpenDocument open = session.openDocuments.get(uri);
            return open == null ? -1 : open.version;
        }
    }

    /** 这次编辑之后到的那份诊断：序号比编辑前新，并且（服务端带了版本号时）对得上编辑后的文档版本。还不是就返回 null */
    private JsonArray freshDiagnostics(String pathKey, long beforeSeq, int expectedVersion) {
        synchronized (diagLock) {
            Long seq = diagSeq.get(pathKey);
            if (seq == null || seq <= beforeSeq) return null;
            Integer publishedVersion = lastDiagVersion.get(pathKey);
            if (publishedVersion != null && publishedVersion != expectedVersion) return null;   // 迟到的旧版本诊断
            JsonArray diagnostics = cachedDiagnostics.get(pathKey);
            return diagnostics == null ? new JsonArray() : diagnostics;
        }
    }

    /** 给模型看的几行：错误在前，最多 5 条，每条一行；其余只报数量 */
    static String formatDiagnostics(String language, String fileName, JsonArray diagnostics, int version) {
        String head = "LSP [" + language + "] " + fileName;
        List<JsonObject> ordered = new ArrayList<JsonObject>();
        for (JsonElement element : diagnostics) if (element.isJsonObject()) ordered.add(element.getAsJsonObject());
        java.util.Collections.sort(ordered, (a, b) -> Integer.compare(severityOf(a), severityOf(b)));
        if (ordered.isEmpty()) return head + "：无错误（v" + version + "）";
        StringBuilder out = new StringBuilder(head).append(" 当前诊断：");
        int shown = Math.min(EDIT_DIAG_MAX_ITEMS, ordered.size());
        for (int i = 0; i < shown; i++) {
            JsonObject diagnostic = ordered.get(i);
            int line = 1, character = 1;
            if (diagnostic.has("range") && diagnostic.get("range").isJsonObject()) {
                JsonObject range = diagnostic.getAsJsonObject("range");
                if (range.has("start") && range.get("start").isJsonObject()) {
                    line = intOf(range.getAsJsonObject("start"), "line", 0) + 1;
                    character = intOf(range.getAsJsonObject("start"), "character", 0) + 1;
                }
            }
            out.append("\n").append(line).append(":").append(character).append(" [").append(severityName(severityOf(diagnostic)))
                    .append("] ").append(oneLine(text(diagnostic, "message")));
        }
        if (ordered.size() > shown) out.append("\n…另 ").append(ordered.size() - shown).append(" 条");
        return out.toString();
    }

    private static final int EDIT_DIAG_MAX_ITEMS = 5;
    /** 诊断 severity：1 Error · 2 Warning · 3 Information · 4 Hint；没写按规范的默认值 1（Error） */
    private static int severityOf(JsonObject diagnostic) { return intOf(diagnostic, "severity", 1); }

    private static String severityName(int severity) {
        switch (severity) {
            case 2: return "Warning";
            case 3: return "Information";
            case 4: return "Hint";
            default: return "Error";
        }
    }

    /** 诊断 message 压成一行并截断：多行、带堆栈的 message 不占模型上下文 */
    private static String oneLine(String message) {
        String flat = message.replaceAll("\\s+", " ").trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    @Override public ToolResult execute(JsonObject args) throws Exception {
        String operation = text(args, "operation");
        String filePath = text(args, "filePath");
        if (operation.isEmpty()) return ToolResult.errorWithoutSideEffects("缺少 operation");
        // 操作名预校验（session 启动前——避免无效操作白白拉起 server 进程）
        if (!java.util.Arrays.asList("goToDefinition", "findReferences", "hover", "documentSymbol",
                "workspaceSymbol", "goToImplementation", "incomingCalls", "outgoingCalls").contains(operation))
            return ToolResult.errorWithoutSideEffects("未知 operation: " + operation
                    + "（支持 goToDefinition/findReferences/hover/documentSymbol/workspaceSymbol/"
                    + "goToImplementation/incomingCalls/outgoingCalls）");
        if (filePath.isEmpty()) return ToolResult.errorWithoutSideEffects("缺少 filePath");
        Path file = Paths.get(filePath);
        // 相对路径按工作区算。以前按进程的当前目录解析——界面里那不是工作区，相对路径一律“文件不存在”
        if (!file.isAbsolute()) file = Paths.get(workDir).resolve(filePath);
        // 这份文件能不能交给 server（越界、太大、不存在）：都是文件自己的问题，不动 server
        String problem = fileProblem(file, filePath);
        if (problem != null) return ToolResult.errorWithoutSideEffects(problem);
        String language = languageOf(file);
        String serverCommand = serverCommands.get(language);
        if (serverCommand == null)
            return ToolResult.errorWithoutSideEffects("语言 " + language
                    + " 未配置 LSP server（lsp.servers." + language + "=<command>）");
        // 文件在拉起 server 之前读：读不了只是这一次查询不成（文件被占用、刚被删……）。以前读文件也在“连接故障”那个
        // try 里，一次读不出来就把这门语言整个禁用掉（2026-12-10 审计 P1 #30）
        String text = null;
        if (needsDocument(operation)) {
            try { text = TextFiles.decode(Files.readAllBytes(file)).text; }
            catch (IOException | RuntimeException unreadable) {
                return ToolResult.errorWithoutSideEffects("读取文件失败（没有发给 LSP server）: " + unreadable.getMessage());
            }
        }
        LanguageSession session = sessionOf(language, serverCommand);
        if (session == null || !session.healthy)
            return ToolResult.errorWithoutSideEffects(unavailable(language));
        // 服务端在 initialize 里没声明的能力不发请求（LSP：缺省就是不支持），省一个来回，也免得换来一个错误答复
        if (!supports(session.capabilities, operation))
            return ToolResult.errorWithoutSideEffects("LSP server（" + language + "）没有提供 " + operation
                    + "（initialize 应答的 capabilities 里没有 " + providerOf(operation) + "）");
        try {
            String uri = fileUri(file);
            if (needsDocument(operation)) syncDocument(session, uri, language, text);
            JsonElement reply = "incomingCalls".equals(operation) || "outgoingCalls".equals(operation)
                    ? callHierarchy(session, operation, uri, args)
                    : request(session, lspRequest(operation, uri, args), requestTimeoutMs);
            if (reply == null) return ToolResult.error("LSP 响应超时（" + requestTimeoutMs + "ms）: " + operation);
            return reply(operation, reply);
        } catch (LspErrorException failed) {   // 服务端明确回了错误：只是这一次请求没成，server 还是好的
            return ToolResult.error("LSP 查询失败: " + failed.getMessage());
        } catch (LspTimeoutException timedOut) {   // 调用层级分两段：哪一段没等到都说成超时
            return ToolResult.error("LSP 响应超时（" + requestTimeoutMs + "ms）: " + operation
                    + "（等 " + timedOut.getMessage() + " 的答复）");
        } catch (Exception failed) {           // 连接层面的故障：本会话不再用它
            session.healthy = false;
            close(session);
            DiagnosticLog.warn("lsp", "server 连接故障（" + operation + "）: " + failed.getMessage() + stderrOf(session));
            return ToolResult.error("LSP 查询失败（该 server 本会话禁用）: " + failed.getMessage());
        }
    }

    /** 这份文件能不能交给 LSP server：不能就返回原因。LSP 是只读工具、不设确认——所以读取范围要在这里挡住，
     *  不能比 Read 工具宽（以前给个绝对路径就能打开工作区之外的任何文件，内容全文发给 server，查询结果再带回来） */
    private String fileProblem(Path file, String shown) {
        if (!PathsGuard.inside(workDir, file)) return "文件不在工作区内，LSP 不打开它: " + shown;
        if (!Files.isRegularFile(file)) return "文件不存在: " + shown;
        try {
            if (Files.size(file) > MAX_DOCUMENT_BYTES)
                return "文件太大（超过 " + (MAX_DOCUMENT_BYTES / 1024 / 1024) + " MB），LSP 不打开它: " + shown;
        } catch (IOException missing) { return "文件不存在: " + shown; }
        return null;
    }

    /** 给模型看的结果：统一包一层 {"result": …}。result:null 是合法答复（这个位置上没有可查的内容），不是超时 */
    private static ToolResult reply(String operation, JsonElement reply) {
        JsonObject out = new JsonObject();
        out.add("result", present(reply));
        if (reply.isJsonNull())
            out.addProperty("notice", "LSP server 对 " + operation + " 返回了空结果：这个位置上没有可查的内容");
        return ToolResult.success(pretty(out));
    }

    /** 服务端的 JSON 给模型看之前换两处口径（能力补齐 WP9，真实服务器上实跑看到的）：位置从 LSP 的 0-based 换成和入参一致的 1-based——
     *  以前入参是 1-based、结果里却是服务端原样的 0-based，模型拿着这个行号去读文件会差一行；文件 URI 旁边带一份解码后的 path——
     *  中文路径在 URI 里是百分号编码，模型没法直接拿去用。结构原样保留（uri 不动，path 是加出来的） */
    static JsonElement present(JsonElement reply) {
        if (reply == null || reply.isJsonNull() || reply.isJsonPrimitive()) return reply;
        if (reply.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement element : reply.getAsJsonArray()) out.add(present(element));
            return out;
        }
        JsonObject in = reply.getAsJsonObject(), out = new JsonObject();
        for (java.util.Map.Entry<String, JsonElement> member : in.entrySet()) out.add(member.getKey(), present(member.getValue()));
        if (in.has("line") && in.has("character") && in.get("line").getAsJsonPrimitive().isNumber()
                && in.get("character").getAsJsonPrimitive().isNumber()) {
            out.addProperty("line", in.get("line").getAsInt() + 1);
            out.addProperty("character", in.get("character").getAsInt() + 1);
        } else if (in.has("uri") && in.get("uri").isJsonPrimitive() && in.get("uri").getAsJsonPrimitive().isString()) {
            String path = localPath(in.get("uri").getAsString());
            if (path != null) out.addProperty("path", path);
        }
        return out;
    }

    /** 文件 URI 解成本机路径；不是文件 URI（jdt:// 之类）、解不出来就返回 null */
    static String localPath(String uri) {
        try {
            java.net.URI parsed = new java.net.URI(uri);
            return "file".equalsIgnoreCase(parsed.getScheme()) ? Paths.get(parsed).toString() : null;
        } catch (Exception notAFileUri) { return null; }
    }

    /** 文件 → LSP 的文档 URI。JDK 8 在 Windows 上 {@link Path#toUri} 不转义非 ASCII 字符（中文路径原样留在 URI 里），
     *  LSP 的 URI 按 RFC 3986——这里自己编一遍：只留 RFC 3986 的 unreserved、sub-delims、":"、"@" 和分隔用的 "/"，其余按 UTF-8 百分号编码。
     *  ASCII 路径编出来和 {@link Path#toUri} 一样 */
    static String fileUri(Path file) {
        java.net.URI raw = file.toAbsolutePath().normalize().toUri();
        StringBuilder out = new StringBuilder(raw.getScheme()).append("://");
        if (raw.getRawAuthority() != null) out.append(raw.getRawAuthority());
        for (byte b : raw.getPath().getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c < 0x80 && "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~!$&'()*+,;=:@/".indexOf(c) >= 0)
                out.append((char) c);
            else out.append('%').append(String.format("%02X", c));
        }
        return out.toString();
    }

    // ==================== LSP 协议 ====================

    private static JsonObject textDocument(String uri) {
        JsonObject document = new JsonObject();
        document.addProperty("uri", uri);
        return document;
    }

    private JsonObject lspRequest(String operation, String uri, JsonObject args) {
        JsonObject params = new JsonObject();
        // TextDocumentIdentifier 是对象 {"uri": …}。以前传成了字符串，按规范实现的服务端只能报参数错误
        params.add("textDocument", textDocument(uri));
        params.add("position", position(intOf(args, "line", 1) - 1, intOf(args, "character", 1) - 1));   // 1-based → 0-based
        switch (operation) {
            case "goToDefinition": return method("textDocument/definition", params);
            case "goToImplementation": return method("textDocument/implementation", params);
            case "findReferences":
                params.add("context", context(true));
                return method("textDocument/references", params);
            case "hover": return method("textDocument/hover", params);
            case "documentSymbol": return method("textDocument/documentSymbol", params);
            case "workspaceSymbol":
                JsonObject query = new JsonObject();   // 工作区级的查询只带 query，不带文档和位置
                query.addProperty("query", text(args, "query"));
                return method("workspace/symbol", query);
            default:
                throw new IllegalArgumentException("未知 operation: " + operation
                        + "（支持 goToDefinition/findReferences/hover/documentSymbol/workspaceSymbol/"
                        + "goToImplementation/incomingCalls/outgoingCalls）");
        }
    }

    /** 调用层级是两段协议（LSP 3.17）：先 textDocument/prepareCallHierarchy 取出这个位置上的符号条目，
     *  再拿条目去问 callHierarchy/incomingCalls 或 outgoingCalls。以前把文件的 uri 当成 item 直接发第二段，服务端只能报错。
     *  返回 {"symbols": [...], "calls": [...]}；位置上没有符号时 calls 为空并带一句说明 */
    private JsonElement callHierarchy(LanguageSession session, String operation, String uri, JsonObject args) throws Exception {
        JsonObject params = new JsonObject();
        params.add("textDocument", textDocument(uri));
        int line = intOf(args, "line", 1), character = intOf(args, "character", 1);
        params.add("position", position(line - 1, character - 1));
        JsonElement prepared = request(session, method("textDocument/prepareCallHierarchy", params), requestTimeoutMs);
        if (prepared == null) throw new LspTimeoutException("textDocument/prepareCallHierarchy");   // 超时不是“这里没有符号”
        List<JsonObject> items = objects(prepared);
        if (items.isEmpty())
            throw new LspErrorException("这个位置（line " + line + ", character " + character + "）上没有可以查调用层级的符号；"
                    + "请把 line / character 对到函数或方法名上");
        JsonArray symbols = new JsonArray(), calls = new JsonArray();
        for (int i = 0; i < items.size() && i < MAX_CALL_HIERARCHY_ITEMS; i++) {
            JsonObject item = items.get(i);
            for (String field : new String[]{"name", "kind", "uri", "range", "selectionRange"})
                if (!item.has(field))
                    throw new LspErrorException("prepareCallHierarchy 返回的条目缺 " + field + "，没法继续查");
            JsonObject ask = new JsonObject();
            ask.add("item", item);
            String direction = "incomingCalls".equals(operation) ? "callHierarchy/incomingCalls" : "callHierarchy/outgoingCalls";
            JsonElement reply = request(session, method(direction, ask), requestTimeoutMs);
            if (reply == null) throw new LspTimeoutException(direction);   // 超时不是“没有调用”
            symbols.add(item.get("name"));
            for (JsonObject call : objects(reply)) calls.add(call);
        }
        JsonObject out = new JsonObject();
        out.add("symbols", symbols);
        out.add("calls", calls);
        if (items.size() > MAX_CALL_HIERARCHY_ITEMS)
            out.addProperty("notice", "这个位置上有 " + items.size() + " 个符号（重载），只查了前 " + MAX_CALL_HIERARCHY_ITEMS + " 个");
        return out;
    }

    /** LSP 里“数组或 null”的结果：null 当空；条目必须是对象 */
    private static List<JsonObject> objects(JsonElement reply) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        if (reply == null || reply.isJsonNull()) return out;
        if (!reply.isJsonArray()) throw new LspErrorException("LSP 应答不是数组: " + reply);
        JsonArray array = reply.getAsJsonArray();
        for (JsonElement element : array) {
            if (!element.isJsonObject()) throw new LspErrorException("LSP 应答里的条目不是对象: " + element);
            out.add(element.getAsJsonObject());
        }
        return out;
    }

    /** 这个操作对应服务端的哪一项能力 */
    static String providerOf(String operation) {
        switch (operation) {
            case "goToDefinition": return "definitionProvider";
            case "goToImplementation": return "implementationProvider";
            case "findReferences": return "referencesProvider";
            case "hover": return "hoverProvider";
            case "documentSymbol": return "documentSymbolProvider";
            case "workspaceSymbol": return "workspaceSymbolProvider";
            default: return "callHierarchyProvider";
        }
    }

    /** 服务端声明了这项能力没有：缺省、null、false 都是没有；true 或一个对象（带选项的）都是有 */
    static boolean supports(JsonObject capabilities, String operation) {
        JsonElement provider = capabilities == null ? null : capabilities.get(providerOf(operation));
        if (provider == null || provider.isJsonNull()) return false;
        return !provider.isJsonPrimitive() || !provider.getAsJsonPrimitive().isBoolean() || provider.getAsBoolean();
    }

    private static boolean needsDocument(String operation) { return !"workspaceSymbol".equals(operation); }

    /** LSP 的 languageId */
    static String languageId(String language) {
        switch (language) {
            case "js": return "javascript";
            case "jsx": return "javascriptreact";
            case "ts": return "typescript";
            case "tsx": return "typescriptreact";
            default: return language;
        }
    }

    /** 让服务端手上的这份文档与磁盘一致：第一次见它发 textDocument/didOpen；之后内容变了发 didChange（全文同步）。
     *  以前从不打开文档就直接查——按规范实现的服务端（jdtls、pyright）把它当没打开的文件，只能去猜磁盘上的内容 */
    private void syncDocument(LanguageSession session, String uri, String language, String text) throws Exception {
        synchronized (session) {
            OpenDocument open = session.openDocuments.get(uri);
            if (open == null) {
                JsonObject document = new JsonObject();
                document.addProperty("uri", uri);
                document.addProperty("languageId", languageId(language));
                document.addProperty("version", 1);
                document.addProperty("text", text);
                JsonObject params = new JsonObject();
                params.add("textDocument", document);
                notify(session, "textDocument/didOpen", params);
                session.openDocuments.put(uri, open = new OpenDocument(text));
            } else if (!open.text.equals(text)) {
                JsonObject document = new JsonObject();
                document.addProperty("uri", uri);
                document.addProperty("version", ++open.version);
                JsonObject change = new JsonObject();
                change.addProperty("text", text);
                JsonArray changes = new JsonArray();
                changes.add(change);
                JsonObject params = new JsonObject();
                params.add("textDocument", document);
                params.add("contentChanges", changes);
                notify(session, "textDocument/didChange", params);
                open.text = text;
            }
        }
    }

    private static JsonObject position(int line, int character) {
        JsonObject p = new JsonObject();
        p.addProperty("line", Math.max(0, line));
        p.addProperty("character", Math.max(0, character));
        return p;
    }

    private static JsonObject context(boolean includeDeclaration) {
        JsonObject c = new JsonObject();
        c.addProperty("includeDeclaration", includeDeclaration);
        return c;
    }

    private static JsonObject method(String method, JsonObject params) {
        JsonObject r = new JsonObject();
        r.addProperty("jsonrpc", "2.0");
        r.addProperty("method", method);
        r.add("params", params);
        return r;
    }

    /** §10.9 server 命令启动前持续信任复核：未批准/指纹变化 → 拒绝（不启动子进程） */
    private void trustCheck(String language, String serverCommand, List<String> cmdParts) {
        com.minion.core.security.TrustGate gate = trustGate;
        if (gate == null) return;
        java.nio.file.Path root = java.nio.file.Paths.get(workDir);
        com.minion.core.security.TrustedExecutable spec = com.minion.core.security.TrustedExecutable.of(
                com.minion.core.security.TrustedExecutable.TYPE_LSP, language, "user",
                cmdParts.isEmpty() ? serverCommand : cmdParts.get(0),
                cmdParts.isEmpty() ? java.util.Collections.<String>emptyList()
                        : cmdParts.subList(1, cmdParts.size()),
                java.util.Collections.<String, String>emptyMap(), workDir,
                com.minion.core.security.TrustedExecutable.referencedScripts(serverCommand, root));
        if (!gate.ensureTrusted(spec))
            throw new IllegalStateException("LSP server(" + language + ") 启动命令未通过持续信任复核"
                    + "（命令/参数已变化或未批准，§10.9），已拒绝启动子进程");
    }

    /** 启动命令拆成程序和参数：按空白分，双引号里的算一个（"C:\\Program Files\\...\\jdtls.bat"），引号里的 \\" 是一个双引号 */
    static List<String> splitCommand(String command) {
        List<String> out = new ArrayList<String>();
        StringBuilder word = new StringBuilder();
        boolean quoted = false, started = false;
        String text = command == null ? "" : command.trim();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted && ch == '\\' && i + 1 < text.length() && text.charAt(i + 1) == '"') { word.append('"'); i++; continue; }
            if (ch == '"') { quoted = !quoted; started = true; continue; }
            if (!quoted && Character.isWhitespace(ch)) {
                if (started) { out.add(word.toString()); word.setLength(0); started = false; }
                continue;
            }
            word.append(ch);
            started = true;
        }
        if (started) out.add(word.toString());
        return out;
    }

    /** 自己的进程号（LSP 用它盯着父进程，父进程没了服务端自己退出）；取不到给 null */
    private static Integer processId() {
        String name = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        if (at <= 0) return null;
        try { return Integer.valueOf(name.substring(0, at)); } catch (NumberFormatException notANumber) { return null; }
    }

    /** 会话获取/初始化（initialize + initialized 通知）；§10.9 启动前信任复核
     *  （复核在 compute 外：拒绝原因直达调用方，不被会话失败兜底吞成「不可用」）。
     *  本会话里已经禁用的 server 不再重启——每次调用都重新拉起一个起来就死的服务端，等于每次都白等一轮超时 */
    private LanguageSession sessionOf(String language, String serverCommand) {
        List<String> cmd = splitCommand(serverCommand);
        trustCheck(language, serverCommand, cmd);
        if (startupFailures.containsKey(language)) return null;   // 本会话里起不来的不再试（原因在 unavailable 里说）
        LanguageSession known = sessions.get(language);
        if (known != null) return known;
        return sessions.compute(language, (lang, existing) -> {
            if (existing != null) return existing;
            LanguageSession fresh = null;
            try {
                ProcessBuilder builder = new ProcessBuilder(cmd)
                        .directory(new java.io.File(workDir))
                        .redirectErrorStream(false);
                // 评测子进程里：配置覆盖项（可能有明文 model.key）不交给语言服务端（它跑的是项目里配的命令）（2026-12-10 复核）
                com.minion.core.config.ConfigOverrides.hideFromChildren(builder);
                Process p = builder.start();
                // 和别的子进程一样尽早挂进 Job Object：Minion 被杀掉（或崩溃）时整棵 server 进程树跟着收，不留孤儿
                boolean tracked = ProcessCleanup.track(p);
                fresh = new LanguageSession(p, tracked);
                // initialize 握手
                String rootUri = fileUri(Paths.get(workDir));
                JsonObject initParams = new JsonObject();
                Integer pid = processId();
                if (pid == null) initParams.add("processId", JsonNull.INSTANCE); else initParams.addProperty("processId", pid);
                initParams.addProperty("rootUri", rootUri);
                JsonObject clientInfo = new JsonObject();
                clientInfo.addProperty("name", "minion");
                initParams.add("clientInfo", clientInfo);
                JsonArray folders = new JsonArray();
                JsonObject folder = new JsonObject();
                folder.addProperty("uri", rootUri);
                folder.addProperty("name", new java.io.File(workDir).getName());
                folders.add(folder);
                initParams.add("workspaceFolders", folders);
                initParams.add("capabilities", new JsonObject());
                JsonElement reply = request(fresh, method("initialize", initParams), initTimeoutMs);   // 握手也是带编号的请求：答复按编号认
                if (reply == null) throw new IllegalStateException("initialize 超时（等了 " + initTimeoutMs + " 毫秒，服务端没有回握手应答）");
                if (reply.isJsonObject() && reply.getAsJsonObject().has("capabilities")
                        && reply.getAsJsonObject().get("capabilities").isJsonObject())
                    fresh.capabilities = reply.getAsJsonObject().getAsJsonObject("capabilities");
                notify(fresh, "initialized", new JsonObject());
                return fresh;
            } catch (Exception failed) {
                if (fresh != null) close(fresh);   // 握手没成：别把已经起来的进程留在那儿
                String reason = failed.getMessage() == null ? failed.getClass().getSimpleName() : failed.getMessage();
                startupFailures.put(lang, reason.length() > 300 ? reason.substring(0, 300) + "…" : reason);
                DiagnosticLog.warn("lsp", "server 启动失败（语言 " + lang + " 禁用）: " + failed.getMessage()
                        + stderrOf(fresh));
                return null;
            }
        });
    }

    /** 服务端为什么起不来 / 不可用，给调用方看的那一句（stderr 不在这里：只进诊断日志） */
    String unavailable(String language) {
        String reason = startupFailures.get(language);
        return reason == null
                ? "LSP server（" + language + "）不可用；本语言查询已禁用"
                : "LSP server（" + language + "）启动失败，本会话里不再重试: " + reason;
    }

    /** 服务端 stderr 的最后一段（接在诊断日志后面；没有就什么都不加） */
    private static String stderrOf(LanguageSession session) {
        if (session == null) return "";
        String tail = session.stderrTail();
        return tail.isEmpty() ? "" : "；server stderr 最后一段: " + tail;
    }

    /** 发送请求并等对应 id 的响应（后台线程同时收割 notification/diagnostics）。
     *  等不到答复（超时放弃）就发 $/cancelRequest（能力补齐 WP9）：不通知的话服务端还在白算这一条，后面排队的查询跟着慢。
     *  shutdown 例外——LSP 规定它不受取消影响 */
    private JsonElement request(LanguageSession session, JsonObject request, int timeoutMs) throws Exception {
        synchronized (session) {
            request.addProperty("id", session.nextId++);
        }
        JsonElement reply = roundTrip(session, request, timeoutMs);
        if (reply == null && !"shutdown".equals(request.get("method").getAsString())) cancel(session, request.get("id"));
        return reply;
    }

    /** $/cancelRequest 是通知（不带编号）；发不出去也无所谓（连接已经坏了的话这一条请求本来就没了） */
    private static void cancel(LanguageSession session, JsonElement id) {
        JsonObject params = new JsonObject();
        params.add("id", id);
        try { notify(session, "$/cancelRequest", params); } catch (Exception ignored) { }
    }

    /** 单请求往返：写帧，等到编号相同的响应为止。中间到的别的帧各有去处：通知进诊断缓存；服务端反过来发的请求要答；
     *  编号对不上的响应（上一回超时之后才到的迟到答复、根本没发过的编号）丢掉。
     *  以前不认编号，来一个带 result 的就当答复——迟到的旧答复会被当成本次的结果。超时返回 null */
    private JsonElement roundTrip(LanguageSession session, JsonObject request, int timeoutMs) throws Exception {
        JsonElement waiting = request.get("id");
        writeFrame(session, request.toString());
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return null;
            Object incoming = session.reader.poll(remaining);
            if (incoming == null) return null;                       // 超时
            if (incoming == EOF)                                     // 不是超时：服务端的输出断了
                throw new IllegalStateException("LSP server 关闭了输出（进程已退出）");
            if (incoming instanceof Exception) throw (Exception) incoming;
            JsonObject frame = (JsonObject) incoming;
            boolean hasId = frame.has("id") && !frame.get("id").isJsonNull();
            if (hasId && frame.has("method")) { answer(session, frame); continue; }
            if (hasId) {
                if (waiting == null || !waiting.equals(frame.get("id"))) continue;
                if (frame.has("error")) throw new LspErrorException("LSP error: " + frame.get("error"));
                // result:null 是合法答复（这个位置上没有定义 / 没有 hover 内容），以前把它当成超时
                return frame.has("result") && !frame.get("result").isJsonNull() ? frame.get("result") : JsonNull.INSTANCE;
            }
            if (frame.has("method")) dispatchNotification(frame);
        }
    }

    /** 服务端反过来发的请求（带 id 又带 method）：按 JSON-RPC 必须答，晾着会让服务端卡在那一处。
     *  客户端能力是空的，守规矩的服务端不会发；真发了——workspace/configuration 按它的 items 逐项答 null（没这项配置），
     *  进度条创建答 null（收到也不显示），别的一律答“方法不支持” */
    private void answer(LanguageSession session, JsonObject request) {
        JsonObject reply = new JsonObject();
        reply.addProperty("jsonrpc", "2.0");
        reply.add("id", request.get("id"));
        String method = request.get("method").getAsString();
        if ("workspace/configuration".equals(method)) {
            JsonArray values = new JsonArray();
            if (request.has("params") && request.get("params").isJsonObject()) {
                JsonObject params = request.getAsJsonObject("params");
                if (params.has("items") && params.get("items").isJsonArray())
                    for (JsonElement ignored : params.getAsJsonArray("items")) values.add(JsonNull.INSTANCE);
            }
            reply.add("result", values);
        } else if ("window/workDoneProgress/create".equals(method)) {
            reply.add("result", JsonNull.INSTANCE);
        } else {
            JsonObject error = new JsonObject();
            error.addProperty("code", -32601);
            error.addProperty("message", "Method not found: " + method);
            reply.add("error", error);
        }
        try { writeFrame(session, reply.toString()); } catch (Exception ignored) { }
    }

    /** server→client 通知分发（publishDiagnostics 缓存为被动诊断附件） */
    private void dispatchNotification(JsonObject notification) {
        String method = notification.has("method") ? notification.get("method").getAsString() : "";
        if ("textDocument/publishDiagnostics".equals(method) && notification.has("params")) {
            JsonObject params = notification.getAsJsonObject("params");
            if (params.has("uri") && params.has("diagnostics")) {
                String uri = params.get("uri").getAsString();
                try {
                    String path = Paths.get(new java.net.URI(uri)).toAbsolutePath().normalize().toString();
                    cachedDiagnostics.put(path, params.getAsJsonArray("diagnostics"));
                    // 先放缓存再长序号并唤醒：等序号的人醒来时缓存一定已经就绪
                    synchronized (diagLock) {
                        Long previous = diagSeq.get(path);
                        diagSeq.put(path, previous == null ? 1L : previous + 1L);
                        if (params.has("version") && params.get("version").isJsonPrimitive()) {
                            try { lastDiagVersion.put(path, params.get("version").getAsInt()); }
                            catch (RuntimeException notANumber) { lastDiagVersion.remove(path); }
                        } else lastDiagVersion.remove(path);
                        diagLock.notifyAll();
                    }
                } catch (Exception ignored) { }
            }
        }
    }

    private static void notify(LanguageSession session, String method, JsonObject params) throws Exception {
        JsonObject n = new JsonObject();
        n.addProperty("jsonrpc", "2.0");
        n.addProperty("method", method);
        n.add("params", params);
        writeFrame(session, n.toString());
    }

    /** Content-Length 帧写（LSP stdio 协议）。一个会话的写入串行化：答复服务端请求与收尾都可能从别的线程写 */
    private static void writeFrame(LanguageSession session, String json) throws Exception {
        synchronized (session) {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            session.stdin.write("Content-Length: " + body.length + "\r\n\r\n");
            session.stdin.write(json);
            session.stdin.flush();
        }
    }

    /** Content-Length 帧读（按字节）：头读到空行为止，正文读满 Content-Length 个字节再按 UTF-8 解码。
     *  EOF 返回 null；只到达一半的帧按损坏处理（抛 IOException），不返回半截内容。 */
    static JsonObject readFrame(java.io.InputStream in) throws Exception {
        int contentLength = -1;
        String line;
        while ((line = readHeaderLine(in)) != null && !line.isEmpty()) {
            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                contentLength = Integer.parseInt(line.substring(15).trim());
        }
        if (line == null) return null;                 // 流结束，没有新的帧
        if (contentLength <= 0) return null;
        if (contentLength > 64 * 1024 * 1024) throw new java.io.IOException("LSP 帧过大: " + contentLength);
        byte[] body = new byte[contentLength];
        int read = 0;
        while (read < contentLength) {
            int n = in.read(body, read, contentLength - read);
            if (n < 0) throw new java.io.EOFException("LSP 帧不完整: 已读 " + read + "/" + contentLength + " 字节");
            read += n;
        }
        return JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    /** 读一行帧头（以 \n 结束，去掉其前的 \r）；EOF 返回 null */
    private static String readHeaderLine(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(80);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            buffer.write(b);
        }
        if (b == -1 && buffer.size() == 0) return null;
        byte[] bytes = buffer.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') length--;
        return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
    }

    /** 会话关闭（随会话生命周期：{@code SessionLifecycle.shutdown} 会调）：先按协议收尾，再确保进程树终止 */
    public void shutdown() {
        for (LanguageSession s : sessions.values()) close(s);
        sessions.clear();
    }

    /** LSP 规定的收尾顺序：shutdown 请求 → exit 通知，服务端自己退出；不配合（超时、不回话）就强杀。两段等待都有限时 */
    void close(LanguageSession session) {
        try {
            if (session.process.isAlive()) {
                try { request(session, method("shutdown", new JsonObject()), SHUTDOWN_TIMEOUT_MS); } catch (Exception ignored) { }
                try { notify(session, "exit", new JsonObject()); } catch (Exception ignored) { }
                try { session.process.waitFor(SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        } finally {
            try { session.stdin.close(); } catch (Exception ignored) { }
            // 先结束进程、再关输出流：读线程可能正卡在 read 上，这时候去关管道会一直等到 read 返回（JDK 8 的管道流）——
            // 服务端卡住不吭声时就再也回不来。进程一死管道就到 EOF，读线程自己退出
            session.process.destroyForcibly();
            session.reader.close();
            if (session.tracked) ProcessCleanup.release(session.process);   // Job 的句柄收掉；KILL_ON_JOB_CLOSE 顺手清掉剩下的子孙
        }
    }

    private static String languageOf(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1);
        switch (ext) {
            case "java": return "java";
            case "py": return "python";
            case "js": case "ts": return ext;
            default: return ext.isEmpty() ? "unknown" : ext;
        }
    }

    private static String pretty(JsonElement e) {
        // serializeNulls：Gson 默认不打印值为 null 的成员，result:null 会从输出里消失
        return new com.google.gson.GsonBuilder().setPrettyPrinting().serializeNulls().create().toJson(e);
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString().trim() : "";
    }

    private static int intOf(JsonObject o, String key, int fallback) {
        try {
            return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsInt() : fallback;
        } catch (NumberFormatException e) { return fallback; }
    }
}
