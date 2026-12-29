package com.minion.core.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** OpenAI 兼容 Chat Completions 流式客户端（SSE），内置 deepseek/qwen 思考参数适配。 */
public class DeepSeekClient implements LlmClient {

    /** 通用提供方（设置里 provider 下拉的一项）：按 OpenAI 标准发请求，火山方舟这类服务直接可用 */
    public static final String OPENAI_COMPATIBLE = "openai-compatible";

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final int CONNECT_TIMEOUT = 30;
    private static final int READ_TIMEOUT = 300;

    /** 首增量等待上限默认值：60s 内没收到任何有效增量即判定请求卡死 */
    private static final long DEFAULT_FIRST_TOKEN_TIMEOUT_MS = 60_000L;

    /** 首增量（首个非空 delta）超时阈值：超时即抛 TIMEOUT 交调用方长重试。
     *  包级可见供单测改小；与 CONNECT/READ_TIMEOUT 同风格，硬编码不进 config.properties */
    long firstTokenTimeoutMs = DEFAULT_FIRST_TOKEN_TIMEOUT_MS;

    private final String url;
    private final String apiKey;
    private final String model;
    private final boolean thinking;
    private final String reasoningEffort;
    private final String provider;
    private final int maxOutputTokens;
    /** SFM Agent Gateway 会话标识；同一个 Minion 会话内保持不变。 */
    private final String gatewaySessionId;
    private volatile OkHttpClient http;
    private final RequestTelemetry telemetry = new RequestTelemetry();
    /** 仅阻止本实例完全相同图片请求的永久性拒绝；不推断整个模型的视觉能力。 */
    private final java.util.LinkedHashSet<String> rejectedImageRequests = new java.util.LinkedHashSet<String>();
    public RequestTelemetry telemetry() { return telemetry; }
    public synchronized void clearRejectedImageRequests() { rejectedImageRequests.clear(); }
    /** 看门狗调度池（实例级，随 close 释放）：单线程 daemon，取消即出队、空闲可回收 */
    private final ScheduledExecutorService watchdogScheduler = newWatchdogScheduler();
    private volatile boolean closed;
    /** 仅实例内记忆网关能力；不修改用户模型配置。 */
    private volatile boolean requiredToolChoiceUnsupported;
    private static final String QWEN_PARALLEL_AUTO = "auto";
    /** llm.qwen.parallelToolCalls 的新实例出厂值（auto）；装配处按配置设置，子 Agent / 团队成员等各处新建的客户端一并生效 */
    private static volatile String qwenParallelToolCallsDefault = QWEN_PARALLEL_AUTO;
    /** auto 模式下，单次输出预算达到这个数才放开并行：额度有限时并行调用会把多个 JSON 一起截断 */
    static final int QWEN_PARALLEL_MIN_OUTPUT_TOKENS = 4096;
    /** 本实例的 llm.qwen.parallelToolCalls：auto | true | false */
    private volatile String qwenParallelToolCalls = qwenParallelToolCallsDefault;
    private final Map<Thread,okhttp3.Call> stopReviews=new ConcurrentHashMap<Thread,okhttp3.Call>();
    private final Map<Thread,okhttp3.Call> mainStreams=new ConcurrentHashMap<Thread,okhttp3.Call>();
    private static final int STOP_REVIEW_MAX_OUTPUT_TOKENS=1024;
    private static final int STOP_REVIEW_MAX_BODY_BYTES=65536;
    long stopReviewTimeoutMs=30000;

    private static ScheduledExecutorService newWatchdogScheduler() {
        ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "llm-first-token-watchdog");
            t.setDaemon(true);
            return t;
        });
        ex.setRemoveOnCancelPolicy(true);                     // 长流式期间不留已取消任务
        ex.setKeepAliveTime(60, TimeUnit.SECONDS);            // 配合下面允许核心线程超时回收
        ex.allowCoreThreadTimeOut(true);
        return ex;
    }

    public DeepSeekClient(String url, String apiKey, String model,
                          boolean thinking, String reasoningEffort, String provider) {
        this(url, apiKey, model, thinking, reasoningEffort, provider, 8192);
    }

    public DeepSeekClient(String url, String apiKey, String model,
                          boolean thinking, String reasoningEffort, String provider,
                          int maxOutputTokens) {
        this(url, apiKey, model, thinking, reasoningEffort, provider, maxOutputTokens, null);
    }

    public DeepSeekClient(String url, String apiKey, String model,
                          boolean thinking, String reasoningEffort, String provider,
                          int maxOutputTokens, String sessionId) {
        this.url = endpoint(url, provider);
        this.apiKey = apiKey;
        this.model = model;
        this.thinking = thinking;
        this.reasoningEffort = reasoningEffort;
        this.provider = provider;
        this.maxOutputTokens = Math.max(256, Math.min(maxOutputTokens <= 0 ? 8192 : maxOutputTokens, 65536));
        this.gatewaySessionId = sessionId == null ? "" : sessionId.trim();
        // HTTP/SSL initialization is deferred until the first request.
    }

    /** 装配处按配置设置新实例的出厂值（llm.qwen.parallelToolCalls：auto / true / false；写错按 auto） */
    public static void setQwenParallelToolCallsDefault(String mode) {
        qwenParallelToolCallsDefault = normalizeQwenParallel(mode);
    }

    /** 只改本实例（单测或显式指定某个客户端时用） */
    public void setQwenParallelToolCalls(String mode) {
        qwenParallelToolCalls = normalizeQwenParallel(mode);
    }

    private static String normalizeQwenParallel(String mode) {
        if ("true".equalsIgnoreCase(mode) || "false".equalsIgnoreCase(mode))
            return mode.toLowerCase(java.util.Locale.ROOT);
        return QWEN_PARALLEL_AUTO;
    }

    @Override public String providerName() { return provider; }
    public void setStopReviewTimeoutMs(long timeoutMs) {
        this.stopReviewTimeoutMs = Math.max(1000L, timeoutMs);
    }

    /** Qwen 这一轮是否只允许一个工具调用。恢复轮（关思考的请求，或带 requireAction 的动作恢复）始终只允许一个 */
    private boolean qwenSingleToolCall(boolean disableThinking, boolean requireAction) {
        String mode = qwenParallelToolCalls;
        if ("false".equals(mode)) return true;
        if (requireAction) return true;
        // 按本请求实际生效的额度判（§1.4 长度升档会覆盖 max_tokens）：只看配置值的话，升到充足额度仍被按成单调用，
        // 被压到很小额度时反而放开了并行（2026-12-09 审计 P1 #9）
        return "auto".equals(mode) && (disableThinking || effectiveMaxTokens() < QWEN_PARALLEL_MIN_OUTPUT_TOKENS);
    }

    /** 本请求实际生效的输出额度：长度升档的覆盖值优先 */
    private int effectiveMaxTokens() { return maxTokensOverride > 0 ? maxTokensOverride : maxOutputTokens; }

    /** 把接口地址补全成 chat/completions 端点。OpenAI 兼容的服务在文档里大多按“基础地址”写
     *  （https://api.deepseek.com、…/v1、…/compatible-mode/v1，以及 …/api/v3、…/api/paas/v4、…/v1/openai 这类
     *  以版本段结尾的地址），各家 SDK 都会自动补路径；这里也一样——否则请求打到站点根路径，只会得到一个
     *  看不出原因的 404。已经是完整端点的地址、带自定义路径或查询串（查询串可能直接跟在域名后面）的地址、
     *  以及 SFM 远程 Agent 的地址都原样保留。 */
    public static String endpoint(String url, String provider) {
        if (url == null) return null;
        String trimmed = url.trim();
        if ("sfm-agent".equalsIgnoreCase(provider == null ? "" : provider)) return trimmed;
        if (trimmed.indexOf('?') >= 0 || trimmed.indexOf('#') >= 0) return trimmed;   // 带查询串 / 片段的地址不猜
        int scheme = trimmed.indexOf("://");
        if (scheme < 0) return trimmed;                                              // 没有协议头：由请求层报错
        int slash = trimmed.indexOf('/', scheme + 3);
        if (slash == scheme + 3 || slash < 0 && trimmed.length() == scheme + 3) return trimmed;   // "://" 后面没有主机
        String path = slash < 0 ? "" : trimmed.substring(slash);
        String base = trimmed.replaceAll("/+$", ""), barePath = path.replaceAll("/+$", "");
        if (barePath.isEmpty()) return base + "/v1/chat/completions";
        if (barePath.toLowerCase(java.util.Locale.ROOT).endsWith("/chat/completions")) return base;
        String last = barePath.substring(barePath.lastIndexOf('/') + 1);
        if ("v1".equalsIgnoreCase(last) || VERSION_SEGMENT.matcher(last).matches() || "openai".equalsIgnoreCase(last))
            return base + "/chat/completions";
        return trimmed;
    }

    /** 以版本号结尾的路径段：v3、v4、v2、v1beta、v1alpha…… */
    private static final java.util.regex.Pattern VERSION_SEGMENT =
            java.util.regex.Pattern.compile("(?i)v\\d+[a-z]{0,8}\\d{0,4}");

    /** §1.4 长度升档：>0 时覆盖 max_tokens（仍受 65536 硬上限）；0=恢复配置值 */
    private volatile int maxTokensOverride;
    @Override public void setMaxTokensOverride(int override) {
        this.maxTokensOverride = override > 0 ? Math.min(override, 65536) : 0;
    }

    /** 组合 A P0-2：会话级推理力度覆盖（/effort 写入；null = 继承模型配置）。volatile：只影响之后发出的请求 */
    private volatile String reasoningEffortOverride;
    @Override public void setReasoningEffortOverride(String effort) {
        // 只认约定的档位：inherit / 空 / 认不出的值一律回到模型配置，不把杂值发进请求体
        String tier = ReasoningEffortTiers.normalize(effort);
        this.reasoningEffortOverride = ReasoningEffortTiers.INHERIT.equals(tier) ? null : tier;
    }
    /** 本次请求实际发出的力度档位：会话覆盖优先，否则用模型配置（与接线前逐字一致） */
    String effectiveReasoningEffort() {
        String override = reasoningEffortOverride;
        return override == null ? reasoningEffort : override;
    }

    private synchronized OkHttpClient http() {
        if (closed) throw new IllegalStateException("LLM client is closed");
        if (http == null) http = new OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT, TimeUnit.SECONDS).build();
        return http;
    }

    boolean httpInitialized() { return http != null; }

    /** 把接口地址交给 OkHttp。没有协议头这类填错的地址，给一句看得懂的中文提示，
     *  而不是让 OkHttp 的 IllegalArgumentException（英文）一路抛到会话层变成“未知错误”。 */
    private Request.Builder at(String address) throws LlmException {
        try {
            return new Request.Builder().url(address);
        } catch (IllegalArgumentException invalid) {
            throw new LlmException(LlmException.Type.BAD_REQUEST,
                    "接口地址不完整，需要以 http:// 或 https:// 开头（设置 → 模型 → URL，例如 https://api.deepseek.com/v1/chat/completions）", false);
        }
    }

    private Request buildRequest(List<Message> messages, List<JsonObject> tools,
                                 boolean disableThinking) throws LlmException {
        return buildRequest(messages, tools, disableThinking, false);
    }

    /** 视觉滚动窗口：请求只携带最近 {@link #MAX_REQUEST_IMAGES} 张历史图片（从末尾向前数），
     *  更早的带图消息降级为纯文本（正文描述保留——模型仍知道看过哪些页/图）。
     *  只影响请求体：会话存储、事件流、门禁判定不变。
     *  实证（内网 1210 报错根因）：pdf_view 逐页视觉检查一次任务累积 38 张页面图，
     *  全量随每次请求发送，触发上游 400(1210 图片输入格式/解析错误) 并持续膨胀上下文。 */
    static final int MAX_REQUEST_IMAGES = 4;
    /** 运行期图片抑制：上游明确拒绝图片输入（如 400/1210）后置位，后续请求全部降级纯文本 */
    private volatile boolean suppressImages;
    @Override public void setSuppressImages(boolean suppress) { this.suppressImages = suppress; }
    static List<Message> clampImages(List<Message> messages) {
        return clampImages(messages, false);
    }
    static List<Message> clampImages(List<Message> messages, boolean suppressAll) {
        if (suppressAll) {   // 自愈模式：全部历史图片降级（正文描述保留）
            List<Message> out = new ArrayList<Message>(messages.size());
            for (Message m : messages)
                out.add(m.role == Message.Role.USER && m.images != null && !m.images.isEmpty() ? textOnly(m) : m);
            return out;
        }
        int budget = MAX_REQUEST_IMAGES;
        List<Message> out = new ArrayList<Message>(messages.size());
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            boolean hasImages = m.role == Message.Role.USER && m.images != null && !m.images.isEmpty();
            if (!hasImages) { out.add(0, m); continue; }
            if (budget <= 0) { out.add(0, textOnly(m)); continue; } // 预算耗尽：历史图片降级为纯文本
            budget -= m.images.size();                              // 最新一条允许透支（整体保留多页对比）
            out.add(0, m);
        }
        return out;
    }
    private static Message textOnly(Message m) {
        Message copy = new Message();
        copy.role = m.role; copy.content = m.content; copy.reasoningContent = m.reasoningContent;
        copy.toolCalls = m.toolCalls; copy.toolCallId = m.toolCallId; copy.name = m.name;
        copy.summary = m.summary; copy.pinned = m.pinned; copy.supplement = m.supplement;
        copy.userAuthored = m.userAuthored; copy.toolImage = m.toolImage;
        copy.replyToToolCallId = m.replyToToolCallId; copy.steeringId = m.steeringId; copy.ts = m.ts;
        return copy;   // images 置空即降级；其余字段原样
    }

    private Request buildRequest(List<Message> messages, List<JsonObject> tools,
                                 boolean disableThinking, boolean requireAction) throws LlmException {
        return buildRequest(messages, tools, disableThinking, requireAction, false);
    }

    private Request buildRequest(List<Message> messages, List<JsonObject> tools,
                                 boolean disableThinking, boolean requireAction, boolean structuredProbe) throws LlmException {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("stream", true);
        body.addProperty("max_tokens", effectiveMaxTokens());
        final boolean hasTools = tools != null && !tools.isEmpty();
        if (structuredProbe) {
            JsonObject format = new JsonObject(); format.addProperty("type", "json_object");
            body.add("response_format", format);
        }
        // 按供应商生成思考参数（deepseek: thinking/reasoning_effort；qwen: enable_thinking）
        String effectiveProvider = effectiveProvider();
        JsonObject tp = thinkingParams(effectiveProvider, thinking && !disableThinking, effectiveReasoningEffort());
        // DeepSeek 默认可开启思考；恢复时省略 thinking 并不等于关闭。
        // required 在思考模式下不受支持，必须显式 disabled 后才发送。
        if (disableThinking && "deepseek".equalsIgnoreCase(effectiveProvider)) {
            tp = new JsonObject();
            JsonObject disabled = new JsonObject(); disabled.addProperty("type", "disabled");
            tp.add("thinking", disabled);
        }
        if (tp != null) {
            for (Map.Entry<String, JsonElement> e : tp.entrySet()) body.add(e.getKey(), e.getValue());
        }
        // qwen 流式默认不返回 usage，需显式 include_usage；deepseek 不发送（零回归）
        if ("qwen".equalsIgnoreCase(effectiveProvider)) {
            // Qwen 部署差异：DashScope/部分网关读取顶层 enable_thinking，
            // vLLM/OpenAI server 读取 chat_template_kwargs。两处同时发送以确保恢复轮真能关思考。
            JsonObject templateArgs = new JsonObject();
            templateArgs.addProperty("enable_thinking", thinking && !disableThinking);
            body.add("chat_template_kwargs", templateArgs);
            // 工具参数输出额度有限时，并行调用会把多个 JSON 一起截断。llm.qwen.parallelToolCalls：
            // false 保持每轮只允许一个；true 只在动作恢复轮收回；auto（默认）在输出预算充足且不是恢复轮时放开。
            // 没带 tools 的请求不发这个字段：它只管并行工具调用，与工具无关的请求带上纯属多余，个别网关会直接拒
            //（2026-12-09 审计 P1 #9；恢复轮恰恰是最不能 400 的请求）
            if (hasTools && qwenSingleToolCall(disableThinking, requireAction))
                body.addProperty("parallel_tool_calls", false);
            JsonObject so = new JsonObject();
            so.addProperty("include_usage", true);
            body.add("stream_options", so);
        } else if (OPENAI_COMPATIBLE.equalsIgnoreCase(effectiveProvider)) {
            // 通用提供方按 OpenAI 标准发：流式末帧带 usage（用量取服务端实数）；不带任何一家的专属参数，也不替用户限制并行工具调用
            JsonObject so = new JsonObject();
            so.addProperty("include_usage", true);
            body.add("stream_options", so);
        }
        JsonArray msgs = new JsonArray();
        for (Message m : clampImages(messages, suppressImages)) msgs.add(m.toApiJson());
        body.add("messages", msgs);
        if (hasTools) {
            JsonArray arr = new JsonArray();
            for (JsonObject t : tools) arr.add(t);
            body.add("tools", arr);
            if (requireAction) {
                body.addProperty("tool_choice", "required");
                body.addProperty("parallel_tool_calls", false);
            }
        }
        Request.Builder rb = at(url)
                .header("Authorization", "Bearer " + apiKey)
                .post(RequestBody.create(JSON, body.toString()));
        return rb.build();
    }

    /** 兼容旧配置：模型名明确为 Qwen 时，即使 provider 误选 deepseek 也按 Qwen 协议发送。
     *  用户明确选了通用提供方 openai-compatible 时尊重用户的选择，不再按模型名改成 Qwen。 */
    private String effectiveProvider() { return effectiveProviderOf(provider, model); }

    /** 同上，静态口径：{@code /effort} 的状态文案也用它判断力度参数会不会随请求发出 */
    static String effectiveProviderOf(String provider, String model) {
        if (OPENAI_COMPATIBLE.equalsIgnoreCase(provider)) return OPENAI_COMPATIBLE;
        if ("qwen".equalsIgnoreCase(provider)) return "qwen";
        return model != null && model.toLowerCase(java.util.Locale.ROOT).contains("qwen")
                ? "qwen" : provider;
    }

    /** 该配置下请求里会不会带 reasoning_effort：未开深度思考不带；通用提供方（openai-compatible）按 OpenAI 标准不带 */
    public static boolean sendsReasoningEffort(String provider, String model, boolean thinking) {
        return thinking && !OPENAI_COMPATIBLE.equalsIgnoreCase(effectiveProviderOf(provider, model));
    }

    /** 按供应商生成思考参数；deepseek/未知关闭思考时返回 null（不发参数）。
     *  qwen3 混合模型默认开思考，必须显式传 enable_thinking=false 才关，故关闭时也返回参数。
     *  openai-compatible 走 OpenAI 标准：开思考只发 thinking.type=enabled（DeepSeek 与火山方舟的豆包都认），
     *  不带档位参数，也不发 qwen 专属的 enable_thinking。 */
    static JsonObject thinkingParams(String provider, boolean thinking, String reasoningEffort) {
        if (OPENAI_COMPATIBLE.equalsIgnoreCase(provider)) {
            if (!thinking) return null;
            JsonObject o = new JsonObject();
            JsonObject th = new JsonObject();
            th.addProperty("type", "enabled");
            o.add("thinking", th);
            return o;
        }
        if ("qwen".equalsIgnoreCase(provider)) {
            JsonObject o = new JsonObject();
            o.addProperty("enable_thinking", thinking);
            if (thinking) {
                o.addProperty("reasoning_effort", reasoningEffort);
            }
            return o;
        }
        if (!thinking) return null;
        JsonObject o = new JsonObject();
        JsonObject th = new JsonObject();
        th.addProperty("type", "enabled");
        o.add("thinking", th);
        o.addProperty("reasoning_effort", reasoningEffort);
        return o;
    }

    /** 全部 in-flight 请求（多子 agent 并行时不止一个） */
    private final Set<okhttp3.Call> inFlightCalls = ConcurrentHashMap.newKeySet();

    /** 中断进行中的请求（Ctrl+C / 用户打断）：取消全部 in-flight 请求 */
    public void cancel() {
        for (okhttp3.Call c : inFlightCalls) {
            c.cancel();
        }
        for(okhttp3.Call c:stopReviews.values()) c.cancel();
    }

    @Override public void cancelStopReview(Thread owner) {
        if(owner!=null) {okhttp3.Call c=stopReviews.get(owner);if(c!=null)c.cancel();}
    }

    @Override public void cancelStreamOf(Thread owner) {
        if(owner!=null) {okhttp3.Call c=mainStreams.get(owner);if(c!=null)c.cancel();}
    }

    /**
     * 释放底层资源：取消 in-flight 请求、关 dispatcher 线程、清空连接池、关看门狗调度线程。
     * 幂等；okhttp 4.x 已有 OkHttpClient.close()，但当前手动序列（dispatcher shutdown +
     * evictAll）在 4.12 下同样等价收敛；连接池的 keep-alive 清理线程是非 daemon 的
     * （空闲 5 分钟才退出）——close 后连接池线程立即终止，JVM 不再被拖住（关窗约
     * 5 分钟残留的根因）。看门狗线程虽可 60s 空闲回收，频繁换模型时显式关闭更干净。
     */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        cancel();
        if (watchdogScheduler != null) watchdogScheduler.shutdownNow();
        OkHttpClient h = http;
        if (h != null) {
            h.dispatcher().executorService().shutdown();
            h.connectionPool().evictAll();
        }
    }

    @Override
    public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
            throws LlmException {
        if ("sfm-agent".equalsIgnoreCase(provider)) {
            streamSfmAgent(messages, handler);
            return;
        }
        streamChatInternal(messages, tools, handler, false);
    }

    @Override
    public void streamChatWithoutThinking(List<Message> messages, List<JsonObject> tools,
                                          StreamHandler handler) throws LlmException {
        if ("sfm-agent".equalsIgnoreCase(provider)) {
            streamSfmAgent(messages, handler);
            return;
        }
        streamChatInternal(messages, tools, handler, true);
    }

    @Override
    public void streamChatForAction(List<Message> messages, List<JsonObject> tools,
                                    StreamHandler handler) throws LlmException {
        if ("sfm-agent".equalsIgnoreCase(provider) || tools == null || tools.isEmpty()) {
            streamChatWithoutThinking(messages, tools, handler);
            return;
        }
        if (requiredToolChoiceUnsupported) {
            streamChatInternal(messages, tools, handler, true);
            return;
        }
        try {
            streamChatInternal(messages, tools, handler, true, true);
        } catch (LlmException e) {
            if (!isToolChoiceUnsupported(e)) throw e;
            // HTTP 参数拒绝发生在收到模型内容前；仅这种明确能力错误允许一次协议回退。
            requiredToolChoiceUnsupported = true;
            com.minion.core.diagnostics.DiagnosticLog.info("llm-action-recovery",
                    "required_tool_choice=unsupported fallback=auto");
            streamChatInternal(messages, tools, handler, true);
        }
    }

    private static boolean isToolChoiceUnsupported(LlmException e) {
        if (LlmRecovery.classify(e) == LlmRecovery.Category.IMAGE_REJECTED) return false;
        if (e.httpCode != 400 && e.httpCode != 422) return false;
        String s = (String.valueOf(e.body) + " " + e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return (s.contains("tool_choice") || s.contains("tool choice"))
                && (s.contains("not supported") || s.contains("unsupported") || s.contains("unknown")
                || s.contains("unrecognized") || s.contains("unrecognised") || s.contains("invalid value")
                || s.contains("不支持"));
    }

    /**
     * SFM Agent Studio Gateway 协议：
     * POST {stream:true, delta:true, sessionId, message:{text,metadata,attachments}}
     * SSE data 中正文位于 content[].text.value，和 OpenAI choices.delta 不同。
     * 网关自身负责 agent/tool 执行，因此不发送 Minion 的 tools schema。
     */
    private void streamSfmAgent(List<Message> messages, StreamHandler handler) throws LlmException {
        RequestTelemetry.Attempt metric = new RequestTelemetry.Attempt("sfm_stream", messages, null);
        try { streamSfmAgentAttempt(messages, handler, metric); }
        catch (LlmException e) { metric.failure = LlmRecovery.classify(e); metric.recovery = LlmRecovery.action(e); throw e; }
        finally { telemetry.record(metric); }
    }

    private void streamSfmAgentAttempt(List<Message> messages, StreamHandler handler,
                                       RequestTelemetry.Attempt metric) throws LlmException {
        // 网关可能已在远端执行动作，本地不知道工具边界；禁用本地工具承诺循环截停。
        handler.onToolCallDelta();
        if (gatewaySessionId.isEmpty()) {
            throw new LlmException(LlmException.Type.BAD_REQUEST,
                    "SFM Agent 配置缺少 sessionId，请在 设置 → 模型 中填写服务端提供的 sessionId", false);
        }
        String text = "";
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m != null && m.role == Message.Role.USER && m.content != null
                    && !m.content.trim().isEmpty() && m.isUserInstruction()
                    && (m.origin == null || m.origin == Message.Origin.REAL_USER)) {
                int reminder=m.content.indexOf("\n\n<minion_context>");
                text = reminder > 0 ? m.content.substring(0,reminder) : m.content;
                break;
            }
        }
        JsonObject body = new JsonObject();
        body.addProperty("stream", true);
        body.addProperty("delta", true);
        body.addProperty("sessionId", gatewaySessionId);
        JsonObject msg = new JsonObject();
        msg.addProperty("text", text);
        // SFM 接口的 message.metadata 类型是对象（{}），数组（[]）会被 Spring 参数校验拒绝为 400。
        msg.add("metadata", new JsonObject());
        // SFM 接口示例要求无附件时也保留一个空附件对象，不能发送空数组。
        JsonArray attachments = new JsonArray();
        JsonObject emptyAttachment = new JsonObject();
        emptyAttachment.addProperty("url", "");
        emptyAttachment.addProperty("name", "");
        attachments.add(emptyAttachment);
        msg.add("attachments", attachments);
        body.add("message", msg);
        Request.Builder rb = at(url)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .post(RequestBody.create(JSON, body.toString()));
        okhttp3.Call call = http().newCall(rb.build());
        inFlightCalls.add(call);
        Thread streamOwner = Thread.currentThread();
        mainStreams.put(streamOwner, call);
        final boolean[] watchdogFired = new boolean[1];
        final ScheduledFuture<?> watchdog = watchdogScheduler.schedule(() -> {
            watchdogFired[0] = true; call.cancel();
        }, firstTokenTimeoutMs, TimeUnit.MILLISECONDS);
        Usage usage = null;
        StringBuilder out = new StringBuilder();
        metric.networkStart();
        try (Response response = call.execute()) {
            metric.headers();
            if (!response.isSuccessful()) throw httpFailure(response);
            if (response.body() == null) throw new LlmException(LlmException.Type.OTHER, "空响应", false);
            BufferedSource source = response.body().source();
            String line,eventName="";
            while ((line = source.readUtf8Line()) != null) {
                if(line.startsWith("event:")){eventName=line.substring(6).trim();continue;}
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                JsonObject chunk;
                try { chunk = JsonParser.parseString(data).getAsJsonObject(); }
                catch (RuntimeException ignored) { continue; }
                metric.sse = true;
                if("error".equalsIgnoreCase(eventName))throwBusinessError(chunk,data);
                throwIfBusinessError(chunk,data);
                eventName="";
                if (chunk.has("usage") && chunk.get("usage").isJsonObject())
                    metric.observedUsage(chunk.getAsJsonObject("usage"));
                JsonArray content = chunk.has("content") && chunk.get("content").isJsonArray()
                        ? chunk.getAsJsonArray("content") : null;
                if (content == null) continue;
                for (JsonElement e : content) {
                    if (!e.isJsonObject()) continue;
                    JsonObject item = e.getAsJsonObject();
                    if (!item.has("text") || item.get("text").isJsonNull()) continue;
                    JsonElement textElement = item.get("text");
                    if (textElement.isJsonArray()) {
                        for (JsonElement part : textElement.getAsJsonArray()) {
                            if (part.isJsonObject()) appendSfmText(part.getAsJsonObject(), out, handler, watchdog, metric);
                        }
                    } else if (textElement.isJsonObject()) {
                        // 兼容部分网关版本返回 text:{value:...} 的旧格式。
                        appendSfmText(textElement.getAsJsonObject(), out, handler, watchdog, metric);
                    }
                }
            }
        } catch (IOException e) {
            if (watchdogFired[0]) throw new LlmException(LlmException.Type.TIMEOUT,
                    ModelErrorAdvisor.firstTokenTimeoutMessage(thresholdText()), true);
            if (isTimeout(e)) throw new LlmException(LlmException.Type.TIMEOUT, ModelErrorAdvisor.timeoutMessage(e.getMessage()), true);
            throw networkFailure(e);
        } finally {
            metric.networkEnd();
            watchdog.cancel(false); inFlightCalls.remove(call);
            mainStreams.remove(streamOwner, call);
        }
        usage = metric.resolve(messages, out.toString());
        metric.finish = "stop";
        handler.onUsage(usage);
        handler.onFinish("stop", usage, new ArrayList<ToolCall>());
    }

    private void appendSfmText(JsonObject text, StringBuilder out, StreamHandler handler,
                               ScheduledFuture<?> watchdog, RequestTelemetry.Attempt metric) {
        if (!text.has("value") || text.get("value").isJsonNull()) return;
        String delta = text.get("value").getAsString();
        if (delta.isEmpty()) return;
        watchdog.cancel(false);
        metric.delta();
        out.append(delta);
        handler.onContent(delta);
    }

    private void streamChatInternal(List<Message> messages, List<JsonObject> tools,
                                    StreamHandler handler, boolean disableThinking)
            throws LlmException {
        streamChatInternal(messages, tools, handler, disableThinking, false);
    }

    private void streamChatInternal(List<Message> messages, List<JsonObject> tools,
                                    StreamHandler handler, boolean disableThinking, boolean requireAction)
            throws LlmException {
        trackedStream(messages, tools, handler, disableThinking, requireAction, false);
    }

    /** 只供用户显式合成探测使用；不改变普通聊天或模型配置。仅测 json_object，非 JSON Schema。 */
    public void probeStructuredOutput(List<Message> messages, StreamHandler handler) throws LlmException {
        if ("sfm-agent".equalsIgnoreCase(provider))
            throw new LlmException(LlmException.Type.BAD_REQUEST, "远端有状态Agent不支持隔离能力探测", false);
        trackedStream(messages, null, handler, true, false, true);
    }

    private void trackedStream(List<Message> messages, List<JsonObject> tools, StreamHandler handler,
                               boolean disableThinking, boolean requireAction, boolean structuredProbe) throws LlmException {
        RequestTelemetry.Attempt metric = new RequestTelemetry.Attempt(structuredProbe ? "structured_probe" : "chat_stream", messages, tools);
        String imageSignature = null;
        try {
            if (closed) throw new LlmException(LlmException.Type.OTHER, "客户端已关闭", false);
            Request request = buildRequest(messages, tools, disableThinking, requireAction, structuredProbe);
            boolean hasImages = false;
            for (Message m : messages) if (m.images != null && !m.images.isEmpty()) { hasImages = true; break; }
            if (hasImages) {
                imageSignature = requestSignature(request);
                synchronized (this) {
                    if (rejectedImageRequests.contains(imageSignature)) {
                        metric.cachedRejection = true;
                        throw new LlmRecovery.Failure(LlmRecovery.Category.IMAGE_REJECTED, LlmException.Type.BAD_REQUEST,
                                "同一图片请求已被接口明确拒绝，未重复发送；请改变请求/接口，或手动清除拒绝记录后重试", false, 400, null);
                    }
                }
            }
            streamChatAttempt(messages, tools, handler, request, metric);
        } catch (LlmException e) {
            metric.failure = LlmRecovery.classify(e);
            metric.recovery = LlmRecovery.action(e);
            if (imageSignature != null && metric.failure == LlmRecovery.Category.IMAGE_REJECTED) {
                synchronized (this) {
                    rejectedImageRequests.add(imageSignature);
                    while (rejectedImageRequests.size() > 16) rejectedImageRequests.remove(rejectedImageRequests.iterator().next());
                }
            }
            throw e;
        } finally { telemetry.record(metric); }
    }

    private String requestSignature(Request request) throws LlmException {
        try {
            okio.Buffer bytes = new okio.Buffer(); request.body().writeTo(bytes);
            return bytes.sha256().hex();
        } catch (IOException e) { throw new LlmException(LlmException.Type.OTHER, "无法计算图片请求指纹", false); }
    }

    private static void throwIfBusinessError(JsonObject json,String raw)throws LlmException{
        if(json==null||!json.has("error")||json.get("error").isJsonNull())return;
        JsonElement error=json.get("error");
        if(error.isJsonObject())throwBusinessError(error.getAsJsonObject(),raw);
        else{
            JsonObject wrapped=new JsonObject();wrapped.addProperty("message",error.getAsString());
            throwBusinessError(wrapped,raw);
        }
    }
    private static void throwBusinessError(JsonObject error,String raw)throws LlmException{
        if(error!=null&&error.has("error")&&!error.get("error").isJsonNull()){
            JsonElement nested=error.get("error");
            if(nested.isJsonObject())throwBusinessError(nested.getAsJsonObject(),raw);
            else{
                JsonObject wrapped=new JsonObject();wrapped.addProperty("message",nested.getAsString());
                throwBusinessError(wrapped,raw);
            }
            return;
        }
        String code=primitiveText(error,"code"),type=primitiveText(error,"type");
        int status=0;
        try{status=Integer.parseInt(code);}catch(RuntimeException ignored){}
        if(status<400||status>599){
            String kind=(code+" "+type).toLowerCase(java.util.Locale.ROOT);
            if(kind.contains("invalid_api_key")||kind.contains("authentication")||kind.contains("unauthorized"))status=401;
            else if(kind.contains("insufficient_quota")||kind.contains("permission")||kind.contains("forbidden"))status=403;
            else if(kind.contains("rate_limit")||kind.contains("too_many"))status=429;
            else if(kind.contains("overloaded"))status=529;
            else if(kind.contains("not_found"))status=404;
            else if(kind.contains("server_error")||kind.contains("internal_error"))status=500;
            else status=400;
        }
        throw LlmException.of(status,raw);
    }
    private static String primitiveText(JsonObject json,String key){
        if(json==null||!json.has(key)||json.get(key).isJsonNull()||!json.get(key).isJsonPrimitive())return "";
        return json.get(key).getAsString();
    }

    private void streamChatAttempt(List<Message> messages, List<JsonObject> tools, StreamHandler handler,
                                   Request request, RequestTelemetry.Attempt metric) throws LlmException {
        List<ToolCall> acc = new ArrayList<ToolCall>();
        StringBuilder content = new StringBuilder();
        StringBuilder thinkingSb = new StringBuilder();
        Usage usage = null;
        String finish = null;
        boolean sawDone = false;
        final okhttp3.Call call = http().newCall(request);
        inFlightCalls.add(call);
        final Thread streamOwner = Thread.currentThread();
        mainStreams.put(streamOwner, call);
        // 首增量看门狗：READ_TIMEOUT 管的是"两个 SSE chunk 之间的间隔"（300s），
        // 治不了"连上了但模型迟迟不产出"。此处独立计时，到点 cancel 解除阻塞并归为 TIMEOUT。
        // READ_TIMEOUT 保持 300s 不变，避免误杀正在持续吐字的慢流
        final boolean[] watchdogFired = new boolean[1];
        final ScheduledFuture<?> watchdog = watchdogScheduler.schedule(() -> {
            watchdogFired[0] = true;
            call.cancel();
        }, firstTokenTimeoutMs, TimeUnit.MILLISECONDS);
        metric.networkStart();
        try (Response response = call.execute()) {
            metric.headers();
            if (!response.isSuccessful()) throw httpFailure(response);
            if (response.body() == null) throw new LlmException(LlmException.Type.OTHER, "空响应", false);
            BufferedSource source = response.body().source();
            String line,eventName="";
            while ((line = source.readUtf8Line()) != null) {
                if(line.startsWith("event:")){eventName=line.substring(6).trim();continue;}
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty()) continue;
                if (data.equals("[DONE]")) { sawDone = true; break; }
                JsonObject chunk;
                try { chunk = JsonParser.parseString(data).getAsJsonObject(); }
                catch (RuntimeException malformed) { throw LlmRecovery.format(); }
                metric.sse = true;
                if("error".equalsIgnoreCase(eventName))throwBusinessError(chunk,data);
                throwIfBusinessError(chunk,data);
                eventName="";
                JsonArray choices = chunk.has("choices") && chunk.get("choices").isJsonArray()
                        ? chunk.getAsJsonArray("choices") : null;
                if (choices != null && choices.size() > 0) {
                    if (!choices.get(0).isJsonObject()) throw LlmRecovery.format();
                    JsonObject choice = choices.get(0).getAsJsonObject();
                    JsonObject delta = choice.has("delta") && choice.get("delta").isJsonObject()
                            ? choice.getAsJsonObject("delta") : null;
                    if (delta != null) {
                        // 同一SSE帧含工具参数和正文时，先通知工具存在，避免误截有效动作。
                        if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()
                                && delta.getAsJsonArray("tool_calls").size() > 0) handler.onToolCallDelta();
                        // 空字符串增量不转发：qwen 流式每 chunk 的 delta 同时携带 content 与
                        // reasoning_content 字段（另一个为空字符串，非 null）——若空串也回调，
                        // ChatView 每正文 chunk 追加一段，界面表现为"同一段回复不停重复"
                        if (delta.has("reasoning_content") && !delta.get("reasoning_content").isJsonNull()) {
                            String d = deltaText(delta, "reasoning_content");
                            if (!d.isEmpty()) {
                                metric.delta();
                                watchdog.cancel(false); // 首个有效增量到达：计时职责交回 READ_TIMEOUT
                                thinkingSb.append(d);
                                handler.onThinking(d);
                            }
                        }
                        if (delta.has("content") && !delta.get("content").isJsonNull()) {
                            String d = deltaText(delta, "content");
                            if (!d.isEmpty()) {
                                metric.delta();
                                watchdog.cancel(false);
                                content.append(d);
                                handler.onContent(d);
                            }
                        }
                        if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()
                                && delta.getAsJsonArray("tool_calls").size() > 0) {
                            metric.delta();
                            watchdog.cancel(false); // 工具调用增量同样是"模型已产出"的信号
                            try { accumulateToolCalls(delta.getAsJsonArray("tool_calls"), acc); }
                            catch (RuntimeException malformed) { throw LlmRecovery.format(); }
                        }
                    }
                    if (handler.shouldStopResponse() && acc.isEmpty()) {
                        finish = RepetitionGuard.FINISH;
                        call.cancel(); // 只关闭本次请求，其他并发子Agent不受影响。
                        break;
                    }
                    if (choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()) {
                        String rawFinish = deltaText(choice, "finish_reason").trim();
                        if (!rawFinish.isEmpty()) {
                            finish = normalizeFinishReason(rawFinish);
                        }
                    }
                }
                if (chunk.has("usage") && chunk.get("usage").isJsonObject()
                        && !chunk.get("usage").isJsonNull()) {
                    metric.observedUsage(chunk.getAsJsonObject("usage"));
                }
            }
        } catch (IOException e) {
            if (!call.isCanceled() && (content.length() > 0 || thinkingSb.length() > 0 || !acc.isEmpty())) {
                finish = "incomplete";
            } else {
            // 顺序敏感：okhttp 被 cancel 抛的是 IOException("canceled")，既不 instanceof SocketTimeout，
            // 也分不清是看门狗还是用户中断——故必须最先查 watchdogFired 标志
            if (watchdogFired[0]) {
                throw new LlmException(LlmException.Type.TIMEOUT,
                        ModelErrorAdvisor.firstTokenTimeoutMessage(thresholdText()), true);
            }
            if (call.isCanceled()) throw new LlmRecovery.Failure(LlmRecovery.Category.CANCELLED,
                    LlmException.Type.NETWORK, "请求已取消", false, 0, null);
            if (isTimeout(e)) {
                throw new LlmException(LlmException.Type.TIMEOUT, ModelErrorAdvisor.timeoutMessage(e.getMessage()), true);
            }
            throw networkFailure(e);
            }
        } finally {
            metric.networkEnd();
            watchdog.cancel(false); // 幂等兜底（正常完成/异常路径都要摘掉定时任务）
            inFlightCalls.remove(call);
            mainStreams.remove(streamOwner, call);
        }
        StringBuilder estimatedOutput = new StringBuilder(content).append(thinkingSb);
        for (ToolCall tc : acc) estimatedOutput.append(tc.name == null ? "" : tc.name).append(tc.arguments == null ? "" : tc.arguments);
        usage = metric.resolve(messages, estimatedOutput.toString());
        // EOF 本身不是模型完成信号：网关可能以 HTTP 200 提前结束 SSE。
        if (finish == null) finish = sawDone ? (acc.isEmpty() ? "stop" : "tool_calls") : "incomplete";
        metric.finish = finish;
        if ("incomplete".equals(finish) || "length".equals(finish)) metric.failure = LlmRecovery.Category.TRUNCATED;
        com.minion.core.diagnostics.DiagnosticLog.info("llm-finish",
                "reason=" + finish + " done=" + sawDone + " promptTokens=" + usage.inputTokens
                + " usageEstimated=" + usage.estimated + " completionTokens=" + usage.outputTokens
                + " contentChars=" + content.length() + " thinkingChars=" + thinkingSb.length()
                + " toolCalls=" + acc.size());
        if (finish.equals("tool_calls") && acc.isEmpty()) {
            throw new LlmException(LlmException.Type.BAD_REQUEST,
                    "模型声明工具调用但未返回工具参数", false);
        }
        handler.onUsage(usage);
        handler.onFinish(finish, usage, acc);
    }

    private static String normalizeFinishReason(String raw) {
        String lower = raw.toLowerCase(java.util.Locale.ROOT);
        if ("end_turn".equals(lower) || "eos".equals(lower) || "stop_sequence".equals(lower)) {
            return "stop";
        }
        if ("max_tokens".equals(lower) || "model_context_window_exceeded".equals(lower)) {
            return "length";
        }
        return raw;
    }

    private static String deltaText(JsonObject object, String name) throws LlmException {
        if (!object.get(name).isJsonPrimitive() || !object.getAsJsonPrimitive(name).isString())
            throw LlmRecovery.format();
        return object.get(name).getAsString();
    }

    private void accumulateToolCalls(JsonArray deltas, List<ToolCall> acc) {
        for (int i = 0; i < deltas.size(); i++) {
            JsonObject d = deltas.get(i).getAsJsonObject();
            int index = d.has("index") ? d.get("index").getAsInt() : 0;
            while (acc.size() <= index) {
                ToolCall tc = new ToolCall();
                tc.id = "";
                tc.arguments = "";
                acc.add(tc);
            }
            ToolCall tc = acc.get(index);
            if (d.has("id") && !d.get("id").isJsonNull()) tc.id = d.get("id").getAsString();
            if (d.has("type") && !d.get("type").isJsonNull()) tc.type = d.get("type").getAsString();
            if (d.has("function") && d.get("function").isJsonObject()) {
                JsonObject fn = d.getAsJsonObject("function");
                if (fn.has("name") && !fn.get("name").isJsonNull()) tc.name = fn.get("name").getAsString();
                if (fn.has("arguments") && !fn.get("arguments").isJsonNull()) {
                    tc.arguments = tc.arguments == null ? "" : tc.arguments
                            + fn.get("arguments").getAsString();
                }
            }
        }
    }

    @Override
    public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
        // 摘要必须有正文。普通思考模式可能把单次输出预算耗在 reasoning_content，
        // 导致上下文越长越无法压缩；先请求无思考正文，网关不支持时再回退原模式。
        String summary = completeChatOnce(messages, systemPrompt, true);
        if (!summary.trim().isEmpty() || !thinking) return summary;
        return completeChatOnce(messages, systemPrompt, false);
    }

    /** 结束检查不进入执行会话，不带工具，超时仅取消当前Call。 */
    @Override public StopReviewResponse reviewStop(String input,String systemPrompt) throws LlmException {
        if(closed)throw new LlmException(LlmException.Type.OTHER,"客户端已关闭",false);
        if("sfm-agent".equalsIgnoreCase(provider))throw new LlmException(LlmException.Type.BAD_REQUEST,"SFM远程Agent不支持隔离结束检查，不能向远端执行会话注入核验请求",false);
        List<Message> request=new ArrayList<Message>();request.add(Message.system(systemPrompt));request.add(Message.user(input));
        Request base=buildRequest(request,null,true);okio.Buffer buffer=new okio.Buffer();
        try {base.body().writeTo(buffer);}catch(IOException e){throw new LlmException(LlmException.Type.OTHER,"无法构建结束核验请求",false);}
        JsonObject body=JsonParser.parseString(buffer.readUtf8()).getAsJsonObject();
        body.addProperty("stream",false);body.addProperty("max_tokens",STOP_REVIEW_MAX_OUTPUT_TOKENS);body.remove("stream_options");
        Request isolated=base.newBuilder().post(RequestBody.create(JSON,body.toString())).build();
        okhttp3.Call call=http().newCall(isolated);call.timeout().timeout(stopReviewTimeoutMs,TimeUnit.MILLISECONDS);
        Thread owner=Thread.currentThread();stopReviews.put(owner,call);
        RequestTelemetry.Attempt metric=new RequestTelemetry.Attempt("stop_review_nonstream",request,null);
        metric.networkStart();
        try(Response response=call.execute()) {
            metric.headers();
            if(response.body()==null) {
                if(!response.isSuccessful())throw LlmException.of(response.code(),"");
                throw new LlmException(LlmException.Type.OTHER,"结束核验空响应",false);
            }
            BufferedSource source=response.body().source();source.request(STOP_REVIEW_MAX_BODY_BYTES+1);
            if(source.buffer().size()>STOP_REVIEW_MAX_BODY_BYTES)throw new LlmException(LlmException.Type.OTHER,"结束核验响应过长",false);
            String raw=source.readUtf8();
            metric.networkEnd();
            if(!response.isSuccessful())throw ModelErrorAdvisor.withoutSecret(LlmException.of(response.code(),raw),apiKey);
            JsonObject json=JsonParser.parseString(raw).getAsJsonObject();
            throwIfBusinessError(json,raw);
            JsonObject choice=json.getAsJsonArray("choices").get(0).getAsJsonObject();
            String finish=choice.get("finish_reason").getAsString();JsonObject message=choice.getAsJsonObject("message");
            JsonElement proposedTools=message.get("tool_calls");
            boolean hasTools=proposedTools!=null&&!proposedTools.isJsonNull()
                    &&(!proposedTools.isJsonArray()||proposedTools.getAsJsonArray().size()>0);
            if(!"stop".equals(finish)||hasTools)throw new LlmRecovery.Failure(LlmRecovery.Category.TRUNCATED,
                    LlmException.Type.OTHER,"结束核验响应未正常完整结束",false,0,null);
            String text=message.get("content").getAsString();
            if(json.has("usage")&&json.get("usage").isJsonObject())metric.observedUsage(json.getAsJsonObject("usage"));
            Usage usage=metric.resolve(request,text);metric.finish=finish;
            return new StopReviewResponse(text,usage);
        } catch(IOException e) {
            // OkHttp 的整次调用超时是 InterruptedIOException("timeout")，不是 SocketTimeoutException（quickComplete 早已为此修过）：
            // 以前这里把它判成 NETWORK + 不可重试，结束核验一次 30 秒整超时就既不重试、也不走“核验不可用→已返回待复核”，
            // 而是把已经交付的子 Agent 判成“需主Agent处理”——正是 2026-12-01 办公室实测那条的根因（2026-12-02 审查补齐）。
            // 连接被重置 / 提前 EOF 同样是请求层的瞬时故障，核验是只读的，允许重试。
            boolean timedOut=isTimeout(e)||e instanceof java.io.InterruptedIOException;
            boolean transientIo=timedOut||e instanceof java.net.SocketException||e instanceof java.io.EOFException;
            LlmException failure=new LlmException(timedOut?LlmException.Type.TIMEOUT:LlmException.Type.NETWORK,"结束核验请求失败: "+e.getMessage(),transientIo);
            metric.failure=LlmRecovery.classify(failure);metric.recovery=LlmRecovery.action(failure);throw failure;
        } catch(LlmException e) {metric.failure=LlmRecovery.classify(e);metric.recovery=LlmRecovery.action(e);throw e;}
        catch(RuntimeException e){metric.failure=LlmRecovery.Category.FORMAT;throw new LlmRecovery.Failure(
                LlmRecovery.Category.FORMAT,LlmException.Type.OTHER,"结束核验返回协议不合法",false,0,null);}
        finally {metric.networkEnd();stopReviews.remove(owner,call);telemetry.record(metric);}
    }

    /** 预算化短问答（路线图 T16 意图守卫）：非流式、关闭思考、小 max_tokens、按次硬超时；只取消当前 Call。 */
    @Override public String quickComplete(List<Message> messages,String systemPrompt,int maxTokens,long timeoutMillis) throws LlmException {
        if(closed)throw new LlmException(LlmException.Type.OTHER,"客户端已关闭",false);
        if("sfm-agent".equalsIgnoreCase(provider))throw new LlmException(LlmException.Type.BAD_REQUEST,"SFM远程Agent不支持隔离短问答",false);
        List<Message> request=new ArrayList<Message>();request.add(Message.system(systemPrompt));request.addAll(messages);
        Request base=buildRequest(request,null,true);okio.Buffer buffer=new okio.Buffer();
        try {base.body().writeTo(buffer);}catch(IOException e){throw new LlmException(LlmException.Type.OTHER,"无法构建短问答请求",false);}
        JsonObject body=JsonParser.parseString(buffer.readUtf8()).getAsJsonObject();
        body.addProperty("stream",false);body.addProperty("max_tokens",Math.max(64,Math.min(maxTokens,STOP_REVIEW_MAX_OUTPUT_TOKENS)));
        body.remove("stream_options");
        Request isolated=base.newBuilder().post(RequestBody.create(JSON,body.toString())).build();
        okhttp3.Call call=http().newCall(isolated);call.timeout().timeout(timeoutMillis,TimeUnit.MILLISECONDS);
        Thread owner=Thread.currentThread();stopReviews.put(owner,call);   // 与结束核验共用登记表：cancel()/cancelStopReview(owner) 能一并取消
        try(Response response=call.execute()) {
            if(response.body()==null) {
                if(!response.isSuccessful())throw LlmException.of(response.code(),"");
                throw new LlmException(LlmException.Type.OTHER,"短问答空响应",false);
            }
            BufferedSource source=response.body().source();source.request(STOP_REVIEW_MAX_BODY_BYTES+1);
            if(source.buffer().size()>STOP_REVIEW_MAX_BODY_BYTES)throw new LlmException(LlmException.Type.OTHER,"短问答响应过长",false);
            String raw=source.readUtf8();
            if(!response.isSuccessful())throw ModelErrorAdvisor.withoutSecret(LlmException.of(response.code(),raw),apiKey);
            JsonObject json=JsonParser.parseString(raw).getAsJsonObject();
            throwIfBusinessError(json,raw);
            JsonObject choice=json.getAsJsonArray("choices").get(0).getAsJsonObject();
            com.google.gson.JsonElement finish=choice.get("finish_reason");
            if(finish!=null&&!finish.isJsonNull()&&!"stop".equals(finish.getAsString()))   // 被截断的半截 JSON 没法用，按“没结论”处理
                throw new LlmException(LlmException.Type.OTHER,"短问答输出不完整（finish_reason="+finish.getAsString()+"）",false);
            return choice.getAsJsonObject("message").get("content").getAsString();
        } catch(IOException e) {
            // OkHttp 的整次调用超时是 InterruptedIOException("timeout")，不是 SocketTimeoutException
            boolean timedOut=isTimeout(e)||e instanceof java.io.InterruptedIOException;
            throw new LlmException(timedOut?LlmException.Type.TIMEOUT:LlmException.Type.NETWORK,"短问答请求失败: "+e.getMessage(),false);
        } catch(RuntimeException e){throw new LlmException(LlmException.Type.OTHER,"短问答返回协议不合法",false);}
        finally {stopReviews.remove(owner,call);}
    }

    private String completeChatOnce(List<Message> messages, String systemPrompt,
                                    boolean disableThinking) throws LlmException {
        final StringBuilder out = new StringBuilder();
        final LlmException[] err = new LlmException[1];
        List<Message> all = new ArrayList<Message>();
        all.add(Message.system(systemPrompt));
        all.addAll(messages);
        StreamHandler handler = new StreamHandler() {
            @Override
            public void onContent(String delta) { out.append(delta); }
            @Override
            public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                if ("incomplete".equals(finishReason) || "length".equals(finishReason)) {
                    err[0] = new LlmException(LlmException.Type.OTHER,
                            "摘要响应未完整结束，保留原始上下文", false);
                }
            }
            @Override
            public void onError(LlmException e) { err[0] = e; }
        };
        if (disableThinking) streamChatWithoutThinking(all, null, handler);
        else streamChat(all, null, handler);
        if (err[0] != null) throw err[0];
        return out.toString();
    }

    private boolean isTimeout(IOException e) {
        return e instanceof java.net.SocketTimeoutException
                || (e.getCause() != null && e.getCause() instanceof java.net.SocketTimeoutException);
    }

    /** 阈值展示文本：整秒说"N 秒"，不足秒说"N 毫秒"（单测把阈值改到亚秒级时文案不失真） */
    private String thresholdText() {
        return firstTokenTimeoutMs % 1000 == 0 && firstTokenTimeoutMs >= 1000
                ? (firstTokenTimeoutMs / 1000) + " 秒" : firstTokenTimeoutMs + " 毫秒";
    }

    /** 将网络异常映射为统一重试语义；独立方法便于不依赖本机 DNS/代理环境做确定性测试。
     *  消息末尾带一句排障建议（ModelErrorAdvisor）；retryable 的定法不变。 */
    static LlmException networkFailure(IOException e) {
        if (isDnsFailure(e)) return new LlmException(LlmException.Type.NETWORK,
                "网络错误: " + e.getMessage() + "（域名无法解析，请检查设置中的 API 地址）。" + ModelErrorAdvisor.CHECKLIST, false);
        return new LlmException(LlmException.Type.NETWORK, ModelErrorAdvisor.networkMessage(String.valueOf(e.getMessage())), true);
    }

    /** 域名解析失败（API 地址配错 / 本机断网）：永久性故障，标记 retryable=false 交调用方短路。
     *  okhttp 可能直抛 UnknownHostException，也可能包成 IOException，故沿 cause 链查（限深 5 层防自环）。
     *  只认 DNS——ConnectException（服务重启期必然短暂拒连）与 SSLException 仍按可恢复处理 */
    private static boolean isDnsFailure(Throwable e) {
        Throwable t = e;
        for (int i = 0; i < 5 && t != null; i++) {
            if (t instanceof java.net.UnknownHostException) return true;
            t = t.getCause();
        }
        return false;
    }

    private String responseBody(Response r) {
        try { return r.body() != null ? r.body().string() : ""; }
        catch (IOException e) { return ""; }
    }

    /** 非 2xx 统一出口：响应体全文落诊断日志（400 偶发根因排查），解析 Retry-After 供重试延迟取大值。 */
    private LlmException httpFailure(Response response) {
        String body = responseBody(response);
        String logBody = body.length() > 65536 ? body.substring(0, 65536) + "...(截断)" : body;
        DiagnosticLog.warn("llm", "HTTP " + response.code() + " "
                + response.request().url().newBuilder().query(null).build()
                + " body=" + logBody);
        return ModelErrorAdvisor.withoutSecret(LlmException.of(response.code(), body, retryAfterMs(response)), apiKey);
    }

    /** Retry-After 头：秒数或 HTTP-date；非法/负值/超过 5 分钟一律忽略（防异常值把重试挂死）。 */
    static long retryAfterMs(Response response) {
        String v = response.header("Retry-After");
        if (v == null || v.trim().isEmpty()) return 0;
        v = v.trim();
        long ms;
        try {
            ms = Long.parseLong(v) * 1000L;
        } catch (NumberFormatException e) {
            try {
                java.util.Date d = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US).parse(v);
                ms = d.getTime() - System.currentTimeMillis();
            } catch (java.text.ParseException pe) { return 0; }
        }
        if (ms <= 0 || ms > 300000L) return 0;
        return ms;
    }
}
