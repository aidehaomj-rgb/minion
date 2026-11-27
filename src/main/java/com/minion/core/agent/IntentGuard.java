package com.minion.core.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 意图守卫（路线图 T16 / 第三批 D3）：新任务开始前，用一次预算化的小调用判断请求是否存在会导致返工的歧义、
 * 是否属于跨多个文件 / 多个阶段的复杂任务。默认 OFF；超时、异常、解析失败一律按“没有结论”处理，绝不阻塞。
 * 先做廉价预筛——带明确路径、命令样文本、问候致谢、只有只读动词的请求不调模型。
 */
final class IntentGuard {
    enum Mode { OFF, HINT, GATE }

    /** 一次分类的结论；suggestPlan() 为真时界面给建议条，HINT 提示模型先澄清，GATE 另外拦住有副作用的工具。 */
    static final class Verdict {
        boolean ambiguous, complex;
        final List<String> missing = new ArrayList<String>(), questions = new ArrayList<String>();
        String reason = "";
        boolean suggestPlan() { return ambiguous || complex; }
    }

    static final String SYSTEM = "你是需求意图检查器，不执行任务。只输出一个 JSON 对象，不要输出其他文字，不要使用 Markdown 代码围栏。"
            + "字段：ambiguous（布尔：请求是否存在会导致返工的歧义——目标、范围、对象或验收标准不明且有多个合理解释）；"
            + "complex（布尔：是否属于跨多个文件的改造，或需要多个阶段才能完成的报告、方案类任务）；"
            + "missing（字符串数组：缺失的关键信息，每条不超过 20 字，最多 5 条）；"
            + "questions（字符串数组：可以直接向用户提的选择题，每条不超过 40 字，最多 3 条）；"
            + "reason（字符串：不超过 30 字）。信息充分时 ambiguous 为 false，missing 与 questions 为空数组。";

    static final int MAX_TOKENS = 128;

    /** 带明确对象：盘符、UNC、相对路径、带扩展名的文件名。 */
    private static final Pattern PATH = Pattern.compile(
            "[A-Za-z]:[\\\\/]|\\\\\\\\[^\\s\\\\]+\\\\|(^|[\\s\"'“”‘’(（:=,，])\\.?\\.?[/\\\\][^\\s]*"
            + "|\\b[\\w\\-\\u4e00-\\u9fa5]+\\.(?i:java|py|js|ts|jsx|tsx|md|txt|json|xml|yml|yaml|csv|tsv|xlsx?|xlsm|docx?|pptx?|pdf"
            + "|html|css|sql|sh|ps1|bat|properties|gradle|toml|ini|conf)(?-i)\\b");
    /** 命令样文本：斜杠命令、管道、串联、常见可执行程序。 */
    private static final Pattern COMMAND = Pattern.compile(
            "(?m)^\\s*/\\w+|&&|\\|\\||(^|\\s)(?i:npm|pnpm|yarn|git|mvn|gradle|python\\d?|pip|java|javac|node|docker|kubectl|curl|wget)(?-i)\\s");
    /** 写动词：只有它们出现、又没有明确对象时才值得花一次小调用。单字“写”只认“写一个/写份/帮我写”这类组合。 */
    private static final Pattern WRITE_VERB = Pattern.compile(
            "实现|修改|优化|重构|迁移|新增|添加|开发|编写|写一?[个份套张]|写个|写份|帮我写|给我写|写下|写成|改造|删除|重建|升级|接入|集成"
                    + "|修复|修一下|改成|改为|调整|设计|搭建|创建|生成|制作|部署|替换|合并|拆分|重写|加上|去掉|增加|支持|完善|输出|报告|方案|文档");

    private final LlmClient llm;
    private final int maxTokens;
    private final long timeoutMillis;

    IntentGuard(LlmClient llm, int maxTokens, long timeoutMillis) {
        this.llm = llm; this.maxTokens = maxTokens; this.timeoutMillis = timeoutMillis;
    }

    /** 三档：HINT / GATE 需显式开启，其余（含大小写变体之外的任何值）一律 OFF。 */
    static Mode mode(String value) {
        String v = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if ("HINT".equals(v)) return Mode.HINT;
        if ("GATE".equals(v)) return Mode.GATE;
        return Mode.OFF;
    }

    /** 廉价预筛：命中任一即不调模型（零 LLM 开销）。 */
    static boolean shouldClassify(String input) {
        if (input == null) return false;
        String text = input.trim();
        if (text.isEmpty()) return false;
        boolean writes = WRITE_VERB.matcher(text).find();
        if (!writes) return false;                       // 问候 / 致谢 / 只读 / 纯问答（短句自然落在这里）
        if (PATH.matcher(text).find()) return false;     // 已有明确文件 / 路径
        if (COMMAND.matcher(text).find()) return false;  // 命令样文本
        return true;
    }

    /** 一次预算化分类。返回 null=超时 / 异常 / 无法解析，调用方视同“无歧义”。 */
    Verdict classify(String input) {
        if (!shouldClassify(input)) return null;
        List<Message> request = new ArrayList<Message>();
        request.add(Message.user("用户请求：\n" + (input.length() > 4000 ? input.substring(0, 4000) : input)));
        String raw;
        try {
            raw = llm.quickComplete(request, SYSTEM, maxTokens, timeoutMillis);
        } catch (Exception e) {
            DiagnosticLog.warn("intent-guard", "意图检查未得到结论（已按无歧义继续）: " + e.getMessage());
            return null;
        }
        return parse(raw);
    }

    /** 从模型输出里取出第一个 JSON 对象；任何不合规都返回 null，不抛异常。 */
    static Verdict parse(String raw) {
        if (raw == null) return null;
        int open = raw.indexOf('{'), close = raw.lastIndexOf('}');
        if (open < 0 || close <= open) return null;
        try {
            JsonObject o = JsonParser.parseString(raw.substring(open, close + 1)).getAsJsonObject();
            Verdict v = new Verdict();
            v.ambiguous = flag(o, "ambiguous");
            v.complex = flag(o, "complex");
            v.missing.addAll(strings(o, "missing", 5, 60));
            v.questions.addAll(strings(o, "questions", 3, 120));
            JsonElement reason = o.get("reason");
            v.reason = reason == null || reason.isJsonNull() ? "" : clip(reason.getAsString(), 60);
            return v;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /** 布尔字段：只认 true / false（含大小写变体）。其他取值（如 "yes"）算协议不合规，整个结论作废。 */
    private static boolean flag(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) return false;
        if (e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
        String v = e.getAsString().trim();
        if ("true".equalsIgnoreCase(v)) return true;
        if ("false".equalsIgnoreCase(v)) return false;
        throw new IllegalArgumentException("意图检查的 " + key + " 不是布尔值: " + v);
    }

    private static List<String> strings(JsonObject o, String key, int maxItems, int maxChars) {
        List<String> out = new ArrayList<String>();
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonArray()) return out;
        for (JsonElement item : e.getAsJsonArray()) {
            if (item == null || item.isJsonNull()) continue;
            String s = clip(item.getAsString().trim(), maxChars);
            if (!s.isEmpty() && !out.contains(s)) out.add(s);
            if (out.size() >= maxItems) break;
        }
        return out;
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }

    static String join(List<String> items) {
        StringBuilder out = new StringBuilder();
        for (String item : items) {
            if (out.length() > 0) out.append("；");
            out.append(item);
        }
        return out.toString();
    }
}
