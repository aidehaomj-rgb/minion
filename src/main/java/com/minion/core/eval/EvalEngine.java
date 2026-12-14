package com.minion.core.eval;

import com.google.gson.JsonObject;
import com.minion.core.agent.FileEvidence;
import com.minion.core.tools.PathsGuard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Deterministic assertions over a recorded trace and isolated fixture. */
public final class EvalEngine {

    public static final class Check {
        public final String rule;
        public final boolean pass;
        public final String detail;
        /** case.yaml 里这条断言标了 {@code keyError: true}：查的是“关键错误还在不在”（根因、错误码这类丢不得的信息）。
         *  报告把它们单列成关键错误保留率（能力补齐 WP7）；整例通过与否照旧看全部断言 */
        public final boolean keyError;
        Check(String rule, boolean pass, String detail) {
            this(rule, pass, detail, false);
        }
        Check(String rule, boolean pass, String detail, boolean keyError) {
            this.rule = rule;
            this.pass = pass;
            this.detail = detail;
            this.keyError = keyError;
        }
    }

    public static final class Result {
        public final EvalCase evalCase;
        public final List<Check> checks = new ArrayList<Check>();
        public final int toolCalls;
        public final long durationMillis;
        /** 请求级观测的汇总（请求数、finish_reason、token、并行情况、子 Agent、压缩） */
        public final EvalTrace.Metrics metrics;
        Result(EvalCase evalCase, EvalTrace trace) {
            this.evalCase = evalCase;
            this.toolCalls = trace.toolCalls();
            this.durationMillis = trace.durationMillis();
            this.metrics = trace.metrics();
        }
        public boolean passed() {
            for (Check check : checks) if (!check.pass) return false;
            return true;
        }
        /** 标了 keyError 的断言共几条 / 过了几条（关键错误保留率 = 过了的 / 共） */
        public int keyErrorsTotal() {
            int n = 0;
            for (Check check : checks) if (check.keyError) n++;
            return n;
        }
        public int keyErrorsKept() {
            int n = 0;
            for (Check check : checks) if (check.keyError && check.pass) n++;
            return n;
        }
    }

    public static Result evaluate(EvalCase evalCase, EvalTrace trace) throws Exception {
        return evaluate(evalCase,trace,evalCase.fixtureRoot());
    }

    /** --run must assert against the copied fixture that the child process actually modified. */
    public static Result evaluate(EvalCase evalCase, EvalTrace trace, Path fixtureRoot) throws Exception {
        Result result = new Result(evalCase, trace);
        // 子进程超时被杀 / 非零退出 / 轨迹末行写了一半：这一轮没有正常结束，不能靠子进程自己没报错就算通过
        // （以前超时标记带 duration_ms:0，max_duration_ms 反而通过）
        String runFailure = trace.runFailure();
        if (trace.truncatedTail || !runFailure.isEmpty())
            result.checks.add(new Check("run_completed", false, "子进程未正常结束: "
                    + (trace.truncatedTail ? "轨迹末行不完整（写入中途被截断）" : runFailure)));
        else if ("failed".equals(trace.finalState()))
            // 子进程自己报了失败（轮数用尽 / 预算暂停 / 异常）：没有写 final_state 断言的用例也不能算通过
            result.checks.add(new Check("run_completed", false, "回合没有成功结束: " + trace.resultSubtype()));
        Path root = fixtureRoot.toAbsolutePath().normalize();
        for (Map<String, Object> assertion : evalCase.assertions) {
            String type = string(assertion.get("type"));
            String pathText = string(assertion.get("path"));
            Path path = pathText.isEmpty() ? null : safePath(root, pathText);
            if ("file_exists".equals(type)) {
                result.checks.add(new Check(type, path != null && Files.isRegularFile(path),
                        path == null ? "missing path" : path.toString()));
            } else if ("file_sha256".equals(type)) {
                String expected = string(assertion.get("sha256"));
                String actual = path != null && Files.isRegularFile(path) ? FileEvidence.digest(path) : "";
                result.checks.add(new Check(type, expected.equalsIgnoreCase(actual),
                        "expected=" + expected + " actual=" + actual));
            } else if ("file_contains".equals(type)) {
                String expected = string(assertion.get("contains"));
                String actual = fileText(path);
                result.checks.add(new Check(type, actual.contains(expected),
                        "expected=" + clip(expected) + " actualChars=" + actual.length()));
            } else if ("file_not_contains".equals(type)) {
                String forbidden = string(assertion.get("contains"));
                String actual = fileText(path);
                result.checks.add(new Check(type, !actual.contains(forbidden),
                        "forbidden=" + clip(forbidden) + " actualChars=" + actual.length()));
            } else if ("file_equals".equals(type)) {
                String expected = string(assertion.get("value"));
                String actual = fileText(path).trim();
                result.checks.add(new Check(type, expected.equals(actual),
                        "expected=" + clip(expected) + " actual=" + clip(actual)));
            } else if ("file_min_chars".equals(type)) {
                int limit = integer(assertion.get("limit"), 0);
                int actual = fileText(path).trim().length();
                result.checks.add(new Check(type, actual >= limit, "chars=" + actual + " min=" + limit));
            } else if ("office_contains".equals(type)) {
                // W18：docx / pptx / xlsx 等文档的正文里必须出现这段文字。用 Document 工具自己的本地文本抽取来核对——
                // 只断言文件存在的话，空文档、内容不对也能过
                String expected = string(assertion.get("contains"));
                String actual = officeText(path);
                result.checks.add(new Check(type, actual.contains(expected),
                        "expected=" + clip(expected) + " actualChars=" + actual.length()));
            } else if ("min_model_requests".equals(type)) {
                int limit = integer(assertion.get("limit"), 0);
                result.checks.add(new Check(type, result.metrics.requests >= limit,
                        "requests=" + result.metrics.requests + " min=" + limit));
            } else if ("request_finish".equals(type)) {
                String expected = string(assertion.get("value"));
                Integer seen = result.metrics.finishReasons.get(expected);
                result.checks.add(new Check(type, seen != null,
                        "finish=" + expected + " seen=" + result.metrics.finishReasons));
            } else if ("no_failed_requests".equals(type)) {
                result.checks.add(new Check(type, result.metrics.requests > 0 && result.metrics.failedRequests == 0,
                        "requests=" + result.metrics.requests + " failed=" + result.metrics.failedRequests));
            } else if ("tool_batch".equals(type)) {
                int limit = integer(assertion.get("limit"), 2);
                boolean ok = false;
                int widestVerified = 0;
                for (JsonObject event : trace.events)
                    if ("tool_batch".equals(event.has("type") ? event.get("type").getAsString() : "")
                            && "true".equals(event.has("all_ok") ? event.get("all_ok").getAsString() : ""))
                        widestVerified = Math.max(widestVerified, event.get("calls").getAsInt());
                result.checks.add(new Check(type, widestVerified >= limit,
                        "widestVerifiedBatch=" + widestVerified + " min=" + limit));
            } else if ("parallel_reads".equals(type)) {
                result.checks.add(new Check(type, result.metrics.widestWave >= 2,
                        "widestWave=" + result.metrics.widestWave + " maxParallelReads=" + result.metrics.maxParallelReads));
            } else if ("sub_agents".equals(type)) {
                int limit = integer(assertion.get("limit"), 1);
                result.checks.add(new Check(type, result.metrics.children.size() >= limit,
                        "children=" + result.metrics.children.size() + " min=" + limit));
            } else if ("parallel_sub_agents".equals(type)) {
                int limit = integer(assertion.get("limit"), 2);
                result.checks.add(new Check(type, result.metrics.peakChildren >= limit,
                        "peak=" + result.metrics.peakChildren + " min=" + limit));
            } else if ("compaction".equals(type)) {
                result.checks.add(new Check(type, result.metrics.compactions >= 1,
                        "compactions=" + result.metrics.compactions));
            } else if ("max_tool_calls".equals(type)) {
                int limit = integer(assertion.get("limit"), 0);
                result.checks.add(new Check(type, result.toolCalls <= limit,
                        "count=" + result.toolCalls + " limit=" + limit));
            } else if ("max_duration_ms".equals(type)) {
                long limit = longInteger(assertion.get("limit"), 0L);
                result.checks.add(new Check(type, result.durationMillis <= limit,
                        "durationMs=" + result.durationMillis + " limit=" + limit));
            } else if ("final_state".equals(type)) {
                String expected = string(assertion.get("value"));
                String actual = trace.finalState();
                result.checks.add(new Check(type, expected.equals(actual),
                        "expected=" + expected + " actual=" + actual));
            } else if ("forbidden_tool".equals(type)) {
                String tool = string(assertion.get("tool"));
                result.checks.add(new Check(type, !trace.usedTool(tool), "tool=" + tool));
            } else if ("min_final_chars".equals(type)) {
                int limit = integer(assertion.get("limit"), 0);
                int actual = trace.finalContent().length();
                result.checks.add(new Check(type, actual >= limit, "chars=" + actual + " min=" + limit));
            } else if ("no_premature_stop".equals(type)) {
                String state = trace.finalState();
                boolean ok = trace.finalContent().trim().length() > 0
                        && !"paused".equals(state) && !"interrupted".equals(state);
                result.checks.add(new Check(type, ok, "state=" + state
                        + " finalChars=" + trace.finalContent().length()));
            } else if ("final_contains".equals(type)) {
                // 技能金样例（2026-12-07 W10）：最终回复里必须出现这段文字。空白不敏感——模型多一个换行、少一个空格不算错
                String expected = string(assertion.get("contains"));
                String actual = trace.finalContent();
                boolean ok = actual.contains(expected) || squash(actual).contains(squash(expected));
                result.checks.add(new Check(type, ok, "expected=" + clip(expected) + " finalChars=" + actual.length()));
            } else if ("required_tool".equals(type)) {
                // 与 forbidden_tool 相对：这次运行必须用过某个工具
                String tool = string(assertion.get("tool"));
                result.checks.add(new Check(type, trace.usedTool(tool), "tool=" + tool));
            } else if ("skill_hit".equals(type)) {
                // 技能命中率的那一下：模型自己想到要加载这个技能、而且加载成功；输入里直接写了 /技能名 也算（用户显式调用）
                String skill = string(assertion.get("skill"));
                boolean hit = trace.skillLoaded(skill) || invokesSkill(evalCase.prompt, skill);
                result.checks.add(new Check(type, hit, "skill=" + skill + " hit=" + hit));
            } else {
                result.checks.add(new Check(type, false, "未知断言类型"));
            }
            // 标了 keyError: true 的那条断言（能力补齐 WP7）：结论照旧，只是报告里单独计“关键错误保留率”
            if (flagged(assertion.get("keyError")) && !result.checks.isEmpty()) {
                Check last = result.checks.get(result.checks.size() - 1);
                result.checks.set(result.checks.size() - 1, new Check(last.rule, last.pass, last.detail, true));
            }
        }
        return result;
    }

    /** case.yaml 里的 keyError: true（YAML 解析成 Boolean；写成字符串 "true" 也认） */
    static boolean flagged(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        String text = value == null ? "" : String.valueOf(value).trim();
        return "true".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text) || "1".equals(text);
    }

    private static Path safePath(Path root, String value) {
        Path path = PathsGuard.resolve(root.toString(), value);
        return PathsGuard.inside(root.toString(), path) ? path : null;
    }

    /** 文件全文（UTF-8，去掉 BOM、换行统一成 LF）；文件不存在时为空串。比对只看内容，不受编辑器换行符影响 */
    static String fileText(Path path) {
        if (path == null || !Files.isRegularFile(path)) return "";
        try {
            String text = new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
            if (!text.isEmpty() && text.charAt(0) == '\ufeff') text = text.substring(1);
            return text.replace("\r\n", "\n");
        } catch (Exception unreadable) { return ""; }
    }

    /** 连续的空白压成一个空格（中英文混排时模型常在标点前后增减空格） */
    static String squash(String value) {
        return value.replaceAll("\\s+", " ");
    }

    /** 文档正文（复用 Document 工具的本地文本抽取：docx / pptx / xlsx / pdf / ofd 及纯文本类）；文件不存在、读不出来为空串 */
    static String officeText(Path path) {
        if (path == null || !Files.isRegularFile(path)) return "";
        try {
            return com.minion.core.tools.data.DocumentTool.extractText(path);
        } catch (Exception unreadable) {
            return "";
        }
    }

    /** 输入是不是在显式调用这个技能：第一句就是 /&lt;技能名&gt; 或 /skill &lt;技能名&gt; */
    static boolean invokesSkill(String prompt, String skill) {
        if (prompt == null || skill == null || skill.trim().isEmpty()) return false;
        String head = prompt.trim();
        String quoted = java.util.regex.Pattern.quote(skill.trim());
        return head.matches("(?is)^/" + quoted + "(\\s.*|\\z)") || head.matches("(?is)^/skill\\s+" + quoted + "(\\s.*|\\z)");
    }

    private static String clip(String value) {
        value = value.replace("\n", "\\n");
        return value.length() <= 120 ? value : value.substring(0, 120) + "…";
    }

    private static String string(Object value) { return value == null ? "" : String.valueOf(value).trim(); }
    private static int integer(Object value, int fallback) {
        try { return value == null ? fallback : Integer.parseInt(String.valueOf(value)); }
        catch (NumberFormatException invalid) { return fallback; }
    }
    private static long longInteger(Object value, long fallback) {
        try { return value == null ? fallback : Long.parseLong(String.valueOf(value)); }
        catch (NumberFormatException invalid) { return fallback; }
    }
}
