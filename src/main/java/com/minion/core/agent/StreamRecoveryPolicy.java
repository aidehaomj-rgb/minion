package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;

import java.util.List;

/** 流恢复策略（路线图 T14-A1 / 第三批 A1）：从 AgentLoop 原样搬出的图片降级、过载与升档判定、
 *  上下文超限 / 空响应 / 长上下文空转恢复、重复控制动作指纹与纠偏提示文案。
 *  方法体逐字搬移，仅把对 AgentLoop 成员的访问改为经 RecoveryHost；逻辑与调用时序零修改。 */
final class StreamRecoveryPolicy {

    private final RecoveryHost host;

    StreamRecoveryPolicy(RecoveryHost host) { this.host = host; }

    /** 仅在观察到执行空转时才提前整理长历史，不改用户配置的自动压缩阈值。 */
    private static final int STALL_COMPRESSION_MIN_TOKENS = 131072;

    void markVisionUnsupported() {
        java.util.function.Consumer<Boolean> sink = host.visionRejectionSink();
        if (sink != null) try { sink.accept(true); } catch (RuntimeException ignored) { }
    }

    /** 上游对图片输入的明确拒绝（内网实证：400 + code 1210「图片输入格式/解析错误」） */
    static boolean isImageRejection(LlmException e) {
        if (e == null || e.httpCode != 400) return false;
        String text = ((e.getMessage() == null ? "" : e.getMessage()) + " " + (e.body == null ? "" : e.body))
                .toLowerCase(java.util.Locale.ROOT);
        return text.contains("1210") || text.contains("图片输入") || text.contains("图片格式")
                || text.contains("图片解析") || text.contains("image input")
                || text.contains("invalid image") || text.contains("image format");
    }

    boolean historyHasImages() {
        for (Message m : host.session().messages)
            if (m.role == Message.Role.USER && m.images != null && !m.images.isEmpty()) return true;
        return false;
    }

    /** 图片被拒自愈：抑制后续请求的全部图片输入并持久化 UNSUPPORTED 证据；提示模型改用文字路径 */
    boolean recoverFromImageRejection() {
        markVisionUnsupported();
        host.llmClient().setSuppressImages(true);
        host.ui().onWarning("模型接口拒绝图片输入，已自动切换为纯文本模式（跳过页面/截图图像，文字结果保留），继续当前任务");
        host.appendLive(Message.user("[系统提示] 上游模型接口拒绝了图片输入，本轮起不再附图；工具结果中的文字描述仍然完整，请依据文字继续，不要重试图像类调用。"));
        return true;
    }

    /** §1.2 过载判定：HTTP 529 或响应体含 overloaded_error */
    static boolean isOverload(LlmException e) {
        return e.httpCode == 529 || (e.getMessage() != null && e.getMessage().contains("overloaded_error"));
    }

    /**
     * §1.4 升档：本轮首次 length 截断且未用过升档——仅当当前是默认输出档
     * （模型配置 ≤ llmDefaultMaxTokensCap=8192，用户未显式配大档）才升到 escalated
     * （受 65536 硬上限）。用户已配大档视为显式选择，尊重不升。
     * 返回 true=已升档（调用方设置续接提示后 continue）。
     */
    boolean escalateMaxTokens() {
        if (host.session().runtimeModelConfig == null) return false;   // 无模型配置的裸会话保持 V68 续写路径
        int modelCap = host.session().runtimeModelConfig.maxOutputTokens;
        if (modelCap <= 0) modelCap = 8192;
        if (modelCap > host.llmDefaultMaxTokensCap()) return false;
        int target = Math.min(host.llmEscalatedMaxTokens(), 65536);
        if (target <= modelCap) return false;
        host.markLengthEscalationUsed();
        host.llmClient().setMaxTokensOverride(target);
        host.ui().onWarning("输出达到长度上限，已升档 max_tokens=" + target + " 后重发");
        return true;
    }

    /** 瞬时错误（429 限流 / 500 服务端报错 / 502 网关报错 / 网络超时 / 可恢复网络错误）：可进长重试。
     *  网络类靠 retryable 区分永久性故障——DNS 解析失败在 DeepSeekClient 置 retryable=false，此处不放行。
     *  与 SubAgentLoop 同名方法保持字面一致（两处重复，本次不抽公共组件） */
    boolean isTransientError(LlmException e) {
        return TurnSemantics.transientFailure(e);
    }

    /** OpenAI 兼容服务对上下文超限没有统一 code，只能兼容常见中英文错误正文。 */
    boolean isContextOverflow(LlmException e) {
        if (e == null || (e.httpCode != 400 && e.httpCode != 413)) return false;
        String text = ((e.getMessage() == null ? "" : e.getMessage()) + " "
                + (e.body == null ? "" : e.body)).toLowerCase(java.util.Locale.ROOT);
        return text.contains("context length") || text.contains("context window")
                || text.contains("maximum context") || text.contains("max context")
                || text.contains("too many tokens") || text.contains("token limit")
                || text.contains("上下文") && (text.contains("超") || text.contains("长度"));
    }

    /** 超限后压缩并让 while 循环重建请求；最多两次，避免错误配置导致无限循环。 */
    boolean recoverFromContextOverflow(int attempt) {
        if (host.contextManager() == null || attempt >= 2) return false;
        int before = host.contextManager().estimate(host.session().messages);
        host.session().observedContextLimit = host.contextManager().learnFromContextFailure(before);
        host.notifyCompressing(true);
        try {
            host.ui().onWarning("模型返回上下文超限，正在强制压缩并自动继续任务（第 "
                    + (attempt + 1) + " 次）");
            List<Message> old = host.session().messages;
            List<Message> compacted = host.compressForOverflow(old);
            int after = host.contextManager().estimate(compacted);
            if (after >= before || !host.adoptCompaction(old, compacted)) {
                host.ui().onWarning("强制压缩没有释放足够上下文，无法自动恢复");
                return false;
            }
            host.ui().onWarning("强制压缩完成（" + before + " → " + after + " token），正在继续执行");
            host.pushContextStats();
            return true;
        } finally {
            host.discardCompactionTicket();
            host.notifyCompressing(false);
        }
    }

    /** 零增量闸门：本次请求是否还没吐出任何可见内容。tool_calls 不参与判定——
     *  它累积在 DeepSeekClient 方法内的局部变量里，onFinish 前既不对外暴露也不渲染，重来无重复显示风险 */
    boolean noOutputYet(StringBuilder content, StringBuilder thinking) {
        return TurnSemantics.noOutput(content,thinking);
    }

    /** 服务端不报上下文超限、只静默返回空包时的恢复路径。配置的 maxContextTokens
     *  可能高于真实模型窗口，不能再依赖百分比阈值。 */
    boolean recoverFromSilentResponses(String symptom) {
        if (host.contextManager() == null) return false;
        int before = host.contextManager().estimate(host.session().messages);
        // Timeout/empty output can be transient gateway or protocol failures, not proof of a smaller context window.
        // We may compact once to recover this turn, but must not permanently lower the session's 150K target.
        host.notifyCompressing(true);
        try {
            host.ui().onWarning("模型" + symptom + "，正在强制压缩上下文并重建请求（当前 "
                    + before + " token）");
            List<Message> old = host.session().messages;
            // 同一请求重试后仍然超时：只概括最新的一段（一次请求），更早的归档。以前切段摘要再合并，
            // 内网慢模型在 9.8 万 token 上要 7～8 次串行请求、十几分钟，期间状态条一直是“上下文压缩中”
            List<Message> compacted = host.compressForOverflow(old);
            int after = host.contextManager().estimate(compacted);
            if (after >= before || !host.adoptCompaction(old, compacted)) {
                host.ui().onWarning("空响应恢复压缩未成功，将切换思考策略继续尝试");
                return false;
            }
            host.ui().onWarning("空响应恢复压缩完成（" + before + " → " + after
                    + " token），正在继续原任务");
            host.pushContextStats();
            return true;
        } finally {
            host.discardCompactionTicket();
            host.notifyCompressing(false);
        }
    }

    /** 长会话已出现计划空转时的一次性恢复；不是固定 131K 自动压缩线。
     *  保留当前任务控制记录和最近消息，压缩失败则保持原历史，不能降低用户配置窗口。 */
    boolean compressStalledLongContext() {
        if(host.contextManager()==null) return false;
        int before=host.contextManager().estimate(host.session().messages);
        if(before<STALL_COMPRESSION_MIN_TOKENS) return false;
        host.notifyCompressing(true);
        try {
            host.ui().onWarning("长上下文中检测到只规划不执行，正在整理旧历史并保留当前任务（"
                    +before+" token）");
            List<Message> old=host.session().messages;
            List<Message> compacted=host.compressSnapshot(old,false);
            int after=host.contextManager().estimate(compacted);
            if(compacted==old||after>=before) {
                host.ui().onWarning("旧历史整理未减少上下文，改用精简请求继续当前任务");
                return false;
            }
            if(!host.adoptCompaction(old,compacted)) return false;
            host.ui().onWarning("旧历史整理完成（"+before+" → "+after+" token），正在继续当前任务");
            host.pushContextStats();
            return true;
        } finally {
            host.discardCompactionTicket();
            host.notifyCompressing(false);
        }
    }

    /** 部分兼容服务会在正文通道只返回空格、换行、BOM 或零宽空格。 */
    static boolean hasVisibleText(CharSequence text) {
        return TurnSemantics.visible(text);
    }

    static String repeatedControlAction(ToolCall call) {
        if (call == null || call.name == null) return null;
        String name = call.name.toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Arrays.asList("agentcontrol", "todowrite", "todoread", "discovertools", "context", "skill")
                .contains(name)) return null;
        String rawArgs = call.arguments == null ? "{}" : call.arguments.trim();
        if ("agentcontrol".equals(name)) {
            try {
                JsonObject args = JsonParser.parseString(rawArgs).getAsJsonObject();
                String action = args.has("action") && !args.get("action").isJsonNull()
                        ? args.get("action").getAsString().trim() : "unknown";
                // child_wait 单次最多等待 30s，多子代理并行期间合法重复等待不应被当成死循环
                if ("child_wait".equals(action)) return null;
                // 纯轮询/重复打点类操作按动作名合并拦截（保留无进展保护与 checkpoint 自动交付）
                if (java.util.Arrays.asList("status", "verify", "checkpoint", "refresh_checkpoint", "hooks_status")
                        .contains(action)) {
                    return "AgentControl:" + action;
                }
                // 多步骤推进 / 分页查看 / 逐个复核子代理 / 修正参数重提 plan_steps：
                // 仅当参数完全一致时才算“同一内部状态操作重复”，避免合法推进被误杀
                return "AgentControl:" + action + "#" + normalizedArgsDigest(args);
            } catch (RuntimeException malformed) {
                return "AgentControl:malformed";
            }
        }
        // TodoWrite / DiscoverTools / Context / Skill 仅在参数完全相同时视为重复调用
        try {
            com.google.gson.JsonElement parsed = JsonParser.parseString(rawArgs);
            return call.name + "#" + normalizedArgsDigest(parsed);
        } catch (RuntimeException malformed) {
            return call.name + "#" + rawArgs;
        }
    }

    static String normalizedArgsDigest(com.google.gson.JsonElement el) {
        String canonical = canonicalJson(el);
        return StopGate.digest(canonical);
    }

    static String canonicalJson(com.google.gson.JsonElement el) {
        if (el == null || el.isJsonNull()) return "null";
        if (el.isJsonPrimitive()) return el.toString();
        if (el.isJsonArray()) {
            StringBuilder sb = new StringBuilder("[");
            com.google.gson.JsonArray arr = el.getAsJsonArray();
            for (int i = 0; i < arr.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(canonicalJson(arr.get(i)));
            }
            return sb.append(']').toString();
        }
        JsonObject obj = el.getAsJsonObject();
        java.util.TreeSet<String> keys = new java.util.TreeSet<String>(obj.keySet());
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (String k : keys) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(k).append("\":").append(canonicalJson(obj.get(k)));
        }
        return sb.append('}').toString();
    }

    /** Qwen 部署有时忽略 enable_thinking=false；/no_think 同时作用于聊天模板。
     *  连续失败后升级措辞，防止模型反复复述“我要继续/我要输出报告”。 */
    static String buildNoActionRecoveryHint(int attempt, boolean hadThinking) {
        String prefix = hadThinking ? "/no_think\n[系统完成性检查] "
                : "[系统完成性检查] 上一轮关闭思考后模型返回了空响应，本轮允许必要的简短思考，但必须产生正文或工具调用。";
        if (attempt >= 3) {
            return prefix + "这是第 " + attempt + " 次纠偏。禁止解释计划、禁止复述任务、禁止输出思考过程。"
                    + "你的下一条响应只允许是一个可执行的完整工具调用，或者直接交付完整最终结果；"
                    + "若已有分析结果，立即从尚未输出的位置续写正文。";
        }
        return prefix + (hadThinking
                ? "你刚才只生成了思考过程，没有给出正文或工具调用，原始任务尚未完成。"
                : "上一次模型响应没有可见正文或工具调用，原始任务尚未完成。")
                + "不要说明接下来准备做什么；立即生成下一步完整工具调用，"
                + "或在任务确已完成时直接给出包含实际结果的最终答复。";
    }

    static String buildMalformedToolRecoveryHint(int attempt) {
        return "/no_think\n[系统工具调用修复] 第 " + attempt
                + " 次：上一次 arguments 因过长或截断而不是合法 JSON，该调用未保存、未执行。"
                + "禁止原样重试超长调用。每次 arguments 总长度必须尽量小，文件 content 每块不超过1000字符；"
                + "写大文件时先调用 Write(mode=overwrite) 写首块，再多次调用 Write(mode=append) 追加后续块。"
                + "若只需修改局部，优先使用 Edit，不能把整份文件重新放进参数。"
                + "每轮严格只生成一个工具调用；Edit 每次只能修改一处，成功后下一轮再修改下一处。"
                + "现在只生成第一个短小、完整的工具调用。";
    }

    /** 视觉请求被接口拒绝时保留原图，绝不悄悄改成纯文字让模型猜测图中内容。 */
    String imageRequestError(LlmException error) {
        String message = error.getMessage() == null ? "请求失败" : error.getMessage();
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        boolean imageRejected = lower.contains("image_url") || lower.contains("image input")
                || lower.contains("vision") || lower.contains("不支持图片") || lower.contains("不支持图像");
        if (!imageRejected) return message;
        for (Message m : host.session().messages) {
            if (m.images != null && !m.images.isEmpty()) {
                return "模型接口拒绝了图片输入；原图已保留，未转为纯文本猜测。请检查当前模型的视觉接口，或切换支持图片的模型后重试。原错误: " + message;
            }
        }
        return message;
    }
}
