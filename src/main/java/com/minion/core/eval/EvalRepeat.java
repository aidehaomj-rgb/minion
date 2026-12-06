package com.minion.core.eval;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Repeat a real-model suite locally and report stability instead of hiding variance behind one lucky run. */
final class EvalRepeat {
    private EvalRepeat() { }

    static boolean requested(String[] args) {
        for (String arg : args) if ("--repeat".equals(arg)) return true;
        return false;
    }

    static int run(String[] args) throws IOException {
        Path out = Paths.get("eval-report");
        Path baseline = null;
        int repeat = -1;
        boolean realRun = false;
        List<String> child = new ArrayList<String>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--repeat".equals(arg)) {
                if (repeat >= 0) throw new IllegalArgumentException("--repeat 只能指定一次");
                repeat = positive(value(args, ++i, arg), arg);
            } else if ("--out".equals(arg)) {
                out = Paths.get(value(args, ++i, arg));
            } else if ("--baseline".equals(arg)) {
                baseline = Paths.get(value(args, ++i, arg));
            } else {
                if ("--run".equals(arg)) realRun = true;
                child.add(arg);
            }
        }
        if (repeat < 0) throw new IllegalArgumentException("--repeat 缺少值");
        if (!realRun) throw new IllegalArgumentException("--repeat 需要同时给 --run");
        if (repeat > 20) throw new IllegalArgumentException("--repeat 不能超过 20，避免误启动长时间跑批");

        int failures = 0;
        for (int attempt = 1; attempt <= repeat; attempt++) {
            List<String> one = new ArrayList<String>(child);
            one.add("--out");
            one.add(out.resolve("run-" + attempt).toString());
            System.out.println("\n===== 真实模型验收第 " + attempt + "/" + repeat + " 轮 =====");
            if (EvalCli.run(one.toArray(new String[one.size()])) != 0) failures++;
        }
        int aggregate = aggregate(out, repeat, baseline);
        return failures == 0 && aggregate == 0 ? 0 : 1;
    }

    /** Aggregate run-N/results.json. Every configured attempt counts; a missing report is a failed attempt. */
    static int aggregate(Path out, int repeat, Path baseline) throws IOException {
        if (repeat <= 0) throw new IllegalArgumentException("repeat 必须大于 0");
        Map<String, List<JsonObject>> byCase = new LinkedHashMap<String, List<JsonObject>>();
        Map<String, String> categories = new LinkedHashMap<String, String>();
        String suite = "", model = "无法确定（没有可用报告）";
        JsonObject probe = null;
        for (int attempt = 1; attempt <= repeat; attempt++) {
            Path report = out.resolve("run-" + attempt).resolve("results.json");
            if (!Files.isRegularFile(report)) continue;
            JsonObject root = read(report);
            if (suite.isEmpty() && root.has("suite") && !root.get("suite").isJsonNull()) suite = root.get("suite").getAsString();
            if (root.has("model") && !root.get("model").isJsonNull()
                    && model.startsWith("无法确定")) model = root.get("model").getAsString();
            if (probe == null && root.has("probe") && root.get("probe").isJsonObject()) probe = root.getAsJsonObject("probe");
            if (!root.has("cases") || !root.get("cases").isJsonArray()) continue;
            for (JsonElement element : root.getAsJsonArray("cases")) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                if (!item.has("id")) continue;
                String id = item.get("id").getAsString();
                JsonObject copy = item.deepCopy();
                copy.addProperty("attempt", attempt);
                copy.addProperty("report", report.toString());
                if (!byCase.containsKey(id)) byCase.put(id, new ArrayList<JsonObject>());
                byCase.get(id).add(copy);
                if (item.has("category")) categories.put(id, item.get("category").getAsString());
            }
        }

        JsonArray cases = new JsonArray();
        StringBuilder summary = new StringBuilder("# Minion 真实模型稳定性验收\n\n");
        summary.append("- 套件：`").append(suite).append("`\n");
        summary.append("- 模型：").append(model).append("\n");
        summary.append("- 每例计划运行 ").append(repeat).append(" 次；缺少报告或进程异常均计为失败\n");
        summary.append("- 执行方式：本机无人值守；人工接管次数为 0。该数字不覆盖 GUI 中的人工干预\n\n");
        summary.append("| Case | Category | 通过/运行 | 用例成功率 | 首次通过 | p50(s) | p95(s) | 平均请求 | 平均 token |\n");
        summary.append("| --- | --- | ---: | ---: | :---: | ---: | ---: | ---: | ---: |\n");

        Map<String, JsonObject> previous = baseline == null ? Collections.<String, JsonObject>emptyMap() : baselineCases(baseline);
        List<String> regressions = new ArrayList<String>(), fixes = new ArrayList<String>();
        int stable = 0, passedRuns = 0;
        for (Map.Entry<String, List<JsonObject>> entry : byCase.entrySet()) {
            String id = entry.getKey();
            List<JsonObject> attempts = entry.getValue();
            int passed = 0;
            long durationTotal = 0, tokenTotal = 0, requestTotal = 0;
            List<Long> durations = new ArrayList<Long>();
            boolean firstPassed = false;
            JsonArray attemptJson = new JsonArray();
            for (JsonObject attempt : attempts) {
                int number = attempt.get("attempt").getAsInt();
                boolean ok = attempt.has("passed") && attempt.get("passed").getAsBoolean();
                if (ok) passed++;
                if (number == 1) firstPassed = ok;
                long duration = longValue(attempt, "durationMs");
                long tokens = longValue(attempt, "tokens");
                durationTotal += duration;
                tokenTotal += tokens;
                durations.add(duration);
                if (attempt.has("metrics") && attempt.get("metrics").isJsonObject())
                    requestTotal += longValue(attempt.getAsJsonObject("metrics"), "requests");
                attemptJson.add(attempt);
            }
            passedRuns += passed;
            boolean stablePass = attempts.size() == repeat && passed == repeat;
            if (stablePass) stable++;
            long averageDuration = attempts.isEmpty() ? 0 : Math.round((double) durationTotal / attempts.size());
            long averageTokens = attempts.isEmpty() ? 0 : Math.round((double) tokenTotal / attempts.size());
            double averageRequests = attempts.isEmpty() ? 0 : (double) requestTotal / attempts.size();
            double rate = (double) passed / repeat;

            JsonObject item = new JsonObject();
            item.addProperty("id", id);
            item.addProperty("category", categories.containsKey(id) ? categories.get(id) : "");
            item.addProperty("repeat", repeat);
            item.addProperty("completedReports", attempts.size());
            item.addProperty("passedRuns", passed);
            item.addProperty("passed", stablePass);
            item.addProperty("successRate", rate);
            item.addProperty("firstAttemptPassed", firstPassed);
            item.addProperty("durationMs", averageDuration);
            item.addProperty("tokens", averageTokens);
            item.addProperty("p50DurationMs", percentile(durations, 50));
            item.addProperty("p95DurationMs", percentile(durations, 95));
            item.addProperty("averageRequests", averageRequests);
            item.addProperty("manualInterventions", 0);
            item.add("attempts", attemptJson);
            cases.add(item);

            JsonObject base = previous.get(id);
            if (base != null) {
                boolean before = base.get("passed").getAsBoolean();
                if (before && !stablePass) regressions.add(id);
                if (!before && stablePass) fixes.add(id);
            }
            summary.append("| ").append(id).append(" | ").append(categories.containsKey(id) ? categories.get(id) : "")
                    .append(" | ").append(passed).append("/").append(repeat)
                    .append(" | ").append(Math.round(rate * 1000) / 10.0).append("%")
                    .append(" | ").append(firstPassed ? "是" : "否")
                    .append(" | ").append(percentile(durations, 50) / 1000.0)
                    .append(" | ").append(percentile(durations, 95) / 1000.0)
                    .append(" | ").append(Math.round(averageRequests * 10) / 10.0)
                    .append(" | ").append(averageTokens).append(" |\n");
        }
        int totalRuns = byCase.size() * repeat;
        summary.insert(summary.indexOf("\n| Case"),
                "\n- 稳定通过用例：" + stable + "/" + byCase.size() + "（每一轮都通过才计入）\n"
                        + "- 全部尝试通过率：" + passedRuns + "/" + totalRuns + "\n"
                        + (baseline == null ? "" : "- 基线：`" + baseline + "`；回归："
                        + (regressions.isEmpty() ? "无" : String.join("、", regressions)) + "；修复："
                        + (fixes.isEmpty() ? "无" : String.join("、", fixes)) + "\n"));
        summary.append("\n各轮原始报告在 `run-N/`；用例 JSON 的 `attempts` 保留每次请求指标与断言，不以平均数掩盖失败。\n");

        JsonObject root = new JsonObject();
        root.addProperty("type", "minion.eval-repeat.v1");
        root.addProperty("generatedAt", Instant.now().toString());
        root.addProperty("suite", suite);
        root.addProperty("model", model);
        root.add("probe", probe);
        root.addProperty("repeat", repeat);
        root.addProperty("total", byCase.size());
        root.addProperty("passed", stable);
        root.addProperty("successRate", byCase.isEmpty() ? 0 : (double) stable / byCase.size());
        root.addProperty("totalRuns", totalRuns);
        root.addProperty("passedRuns", passedRuns);
        root.addProperty("attemptSuccessRate", totalRuns == 0 ? 0 : (double) passedRuns / totalRuns);
        root.addProperty("baseline", baseline == null ? null : baseline.toString());
        root.add("cases", cases);
        Files.createDirectories(out);
        Files.write(out.resolve("summary.md"), summary.toString().getBytes(StandardCharsets.UTF_8));
        Files.write(out.resolve("results.json"), new GsonBuilder().serializeNulls().create().toJson(root).getBytes(StandardCharsets.UTF_8));
        System.out.println("稳定性汇总: " + out.resolve("summary.md"));
        System.out.println("稳定通过 " + stable + "/" + byCase.size() + "；全部尝试通过 " + passedRuns + "/" + totalRuns);
        return !byCase.isEmpty() && stable == byCase.size() ? 0 : 1;
    }

    private static JsonObject read(Path file) throws IOException {
        return JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static Map<String, JsonObject> baselineCases(Path file) throws IOException {
        JsonObject root = read(file);
        Map<String, JsonObject> result = new LinkedHashMap<String, JsonObject>();
        if (!root.has("cases") || !root.get("cases").isJsonArray()) return result;
        for (JsonElement element : root.getAsJsonArray("cases")) {
            if (!element.isJsonObject()) continue;
            JsonObject item = element.getAsJsonObject();
            if (item.has("id") && item.has("passed")) result.put(item.get("id").getAsString(), item);
        }
        return result;
    }

    static long percentile(List<Long> values, int percentile) {
        if (values.isEmpty()) return 0;
        List<Long> sorted = new ArrayList<Long>(values);
        Collections.sort(sorted);
        int rank = (int) Math.ceil(percentile / 100.0 * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    private static long longValue(JsonObject item, String key) {
        return item.has(key) && !item.get(key).isJsonNull() ? item.get(key).getAsLong() : 0;
    }

    private static int positive(String value, String flag) {
        final int parsed;
        try { parsed = Integer.parseInt(value); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException(flag + " 的值无效: " + value); }
        if (parsed <= 0) throw new IllegalArgumentException(flag + " 必须大于 0");
        return parsed;
    }

    private static String value(String[] args, int at, String flag) {
        if (at >= args.length) throw new IllegalArgumentException(flag + " 缺少值");
        return args[at];
    }
}
