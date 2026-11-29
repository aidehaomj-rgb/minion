package com.minion.core.eval;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** CLI: minion eval --suite <dir> --trace-a <dir> --trace-b <dir> --out <dir>. */
public final class EvalCli {

    private EvalCli() { }

    public static int run(String[] args) {
        try {
            Options options = Options.parse(args);
            if (options.help) {
                System.out.println(usage());
                return 0;
            }
            List<Path> cases = findCases(options.suite);
            if (cases.isEmpty()) throw new IllegalArgumentException("suite 中没有 case.yaml: " + options.suite);
            List<Row> rows = new ArrayList<Row>();
            for (Path file : cases) {
                EvalCase evalCase = EvalCase.load(file);
                Path traceA = findTrace(options.traceA, evalCase.id, cases.size());
                Path traceB = options.traceB == null ? null : findTrace(options.traceB, evalCase.id, cases.size());
                EvalEngine.Result a = EvalEngine.evaluate(evalCase, EvalTrace.load(traceA));
                EvalEngine.Result b = traceB == null ? null : EvalEngine.evaluate(evalCase, EvalTrace.load(traceB));
                rows.add(new Row(evalCase, a, b, traceA, traceB));
            }
            Files.createDirectories(options.out);
            Files.write(options.out.resolve("summary.md"), summary(rows).getBytes(StandardCharsets.UTF_8));
            Files.write(options.out.resolve("results.json"), json(rows).getBytes(StandardCharsets.UTF_8));
            System.out.println("Eval report: " + options.out.resolve("summary.md"));
            for (Row row : rows) {
                EvalEngine.Result current = row.b == null ? row.a : row.b;
                if (!current.passed()) return 1;
            }
            return 0;
        } catch (Exception e) {
            System.err.println("eval failed: " + e.getMessage());
            return 1;
        }
    }

    private static List<Path> findCases(Path suite) throws IOException {
        List<Path> result = new ArrayList<Path>();
        try (Stream<Path> stream = Files.walk(suite)) {
            stream.filter(path -> Files.isRegularFile(path) && "case.yaml".equals(path.getFileName().toString()))
                    .forEach(result::add);
        }
        Collections.sort(result, Comparator.comparing(Path::toString));
        return result;
    }

    private static Path findTrace(Path root, String id, int caseCount) throws IOException {
        if (Files.isRegularFile(root)) {
            if (caseCount != 1) throw new IOException("多个 case 时 --trace-a/--trace-b 必须是目录: " + root);
            return root;
        }
        Path named = root.resolve(id + ".jsonl");
        if (Files.isRegularFile(named)) return named;
        Path single = root.resolve("trace.jsonl");
        if (caseCount == 1 && Files.isRegularFile(single)) return single;
        throw new IOException("找不到轨迹: " + named);
    }

    private static String summary(List<Row> rows) {
        StringBuilder out = new StringBuilder("# Minion Eval A/B Summary\n\n");
        out.append("| Case | Category | A | B | Tool calls A/B | Duration A/B |\n");
        out.append("| --- | --- | :---: | :---: | ---: | ---: |\n");
        for (Row row : rows) {
            out.append("| ").append(row.evalCase.id).append(" | ").append(row.evalCase.category)
                    .append(" | ").append(row.a.passed() ? "PASS" : "FAIL")
                    .append(" | ").append(row.b == null ? "-" : row.b.passed() ? "PASS" : "FAIL")
                    .append(" | ").append(row.a.toolCalls).append(" / ")
                    .append(row.b == null ? "-" : String.valueOf(row.b.toolCalls))
                    .append(" | ").append(row.a.durationMillis).append("ms / ")
                    .append(row.b == null ? "-" : row.b.durationMillis + "ms").append(" |\n");
        }
        out.append("\n## Checks\n");
        for (Row row : rows) {
            out.append("\n### ").append(row.evalCase.id).append("\n");
            appendChecks(out, "A", row.a);
            if (row.b != null) appendChecks(out, "B", row.b);
        }
        return out.toString();
    }

    private static void appendChecks(StringBuilder out, String label, EvalEngine.Result result) {
        out.append("- ").append(label).append(": ").append(result.passed() ? "PASS" : "FAIL").append('\n');
        for (EvalEngine.Check check : result.checks) {
            out.append("  - ").append(check.pass ? "PASS" : "FAIL").append(' ')
                    .append(check.rule).append(": ").append(check.detail).append('\n');
        }
    }

    private static String json(List<Row> rows) {
        JsonObject root = new JsonObject();
        JsonArray cases = new JsonArray();
        for (Row row : rows) {
            JsonObject item = new JsonObject();
            item.addProperty("id", row.evalCase.id);
            item.addProperty("category", row.evalCase.category);
            item.addProperty("aPassed", row.a.passed());
            if (row.b == null) {
                item.add("bPassed", null);
                item.add("toolCallsB", null);
                item.add("durationB", null);
            } else {
                item.addProperty("bPassed", row.b.passed());
                item.addProperty("toolCallsB", row.b.toolCalls);
                item.addProperty("durationB", row.b.durationMillis);
            }
            item.addProperty("toolCallsA", row.a.toolCalls);
            item.addProperty("durationA", row.a.durationMillis);
            cases.add(item);
        }
        root.add("cases", cases);
        return new GsonBuilder().serializeNulls().create().toJson(root);
    }

    private static String usage() {
        return "用法: minion eval --suite <case目录> --trace-a <轨迹目录或文件> "
                + "[--trace-b <轨迹目录或文件>] [--out <输出目录>]";
    }

    private static final class Row {
        final EvalCase evalCase;
        final EvalEngine.Result a, b;
        final Path traceA, traceB;
        Row(EvalCase evalCase, EvalEngine.Result a, EvalEngine.Result b, Path traceA, Path traceB) {
            this.evalCase = evalCase;
            this.a = a;
            this.b = b;
            this.traceA = traceA;
            this.traceB = traceB;
        }
    }

    private static final class Options {
        Path suite = Paths.get("evals/core");
        Path traceA;
        Path traceB;
        Path out = Paths.get("eval-report");
        boolean help;

        static Options parse(String[] args) {
            Options options = new Options();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--help".equals(arg) || "-h".equals(arg)) options.help = true;
                else if ("--suite".equals(arg)) options.suite = Paths.get(value(args, ++i, arg));
                else if ("--trace-a".equals(arg)) options.traceA = Paths.get(value(args, ++i, arg));
                else if ("--trace-b".equals(arg)) options.traceB = Paths.get(value(args, ++i, arg));
                else if ("--out".equals(arg)) options.out = Paths.get(value(args, ++i, arg));
                else throw new IllegalArgumentException("未知参数: " + arg);
            }
            if (!options.help && options.traceA == null) throw new IllegalArgumentException("缺少 --trace-a");
            return options;
        }

        private static String value(String[] args, int at, String flag) {
            if (at >= args.length) throw new IllegalArgumentException(flag + " 缺少值");
            return args[at];
        }
    }
}
