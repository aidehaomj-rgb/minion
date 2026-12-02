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
            RunOutput runOutput=options.run?runSuite(cases,options):null;
            if(runOutput!=null)options.traceA=runOutput.traces;
            List<Row> rows = new ArrayList<Row>();
            for (Path file : cases) {
                EvalCase evalCase = EvalCase.load(file);
                Path traceA = findTrace(options.traceA, evalCase.id, cases.size());
                Path traceB = options.traceB == null ? null : findTrace(options.traceB, evalCase.id, cases.size());
                Path runFixture=runOutput!=null&&runOutput.fixtures.containsKey(evalCase.id)
                        ?runOutput.fixtures.get(evalCase.id):evalCase.fixtureRoot();
                EvalEngine.Result a = EvalEngine.evaluate(evalCase, EvalTrace.load(traceA),runFixture);
                EvalEngine.Result b = traceB == null ? null
                        : EvalEngine.evaluate(evalCase, EvalTrace.load(traceB),evalCase.fixtureRoot());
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
                + "[--trace-b <轨迹目录或文件>] [--out <输出目录>] [--run]";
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
        boolean run;

        static Options parse(String[] args) {
            Options options = new Options();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--help".equals(arg) || "-h".equals(arg)) options.help = true;
                else if ("--suite".equals(arg)) options.suite = Paths.get(value(args, ++i, arg));
                else if ("--trace-a".equals(arg)) options.traceA = Paths.get(value(args, ++i, arg));
                else if ("--trace-b".equals(arg)) options.traceB = Paths.get(value(args, ++i, arg));
                else if ("--out".equals(arg)) options.out = Paths.get(value(args, ++i, arg));
                else if ("--run".equals(arg)) options.run = true;
                else throw new IllegalArgumentException("未知参数: " + arg);
            }
            if (!options.help && !options.run && options.traceA == null) throw new IllegalArgumentException("缺少 --trace-a 或 --run");
            return options;
        }

        private static String value(String[] args, int at, String flag) {
            if (at >= args.length) throw new IllegalArgumentException(flag + " 缺少值");
            return args[at];
        }
    }

    private static RunOutput runSuite(List<Path> cases,Options options)throws Exception{
        Path traces=options.out.resolve("traces");
        Files.createDirectories(traces);
        Map<String,Path> fixtures=new LinkedHashMap<String,Path>();
        for(Path file:cases){
            EvalCase evalCase=EvalCase.load(file);
            if(evalCase.prompt==null||evalCase.prompt.trim().isEmpty())
                throw new IllegalArgumentException("case 缺少 prompt，不能 --run: "+file);
            if(evalCase.id==null||evalCase.id.trim().isEmpty()||".".equals(evalCase.id)
                    ||"..".equals(evalCase.id)||evalCase.id.indexOf('/')>=0||evalCase.id.indexOf('\\')>=0)
                throw new IllegalArgumentException("eval case id 必须是单段目录名: "+evalCase.id);
            Path fixture=options.out.resolve("fixtures").resolve(evalCase.id);
            Path fixturesRoot=options.out.resolve("fixtures").toAbsolutePath().normalize();
            fixture=fixturesRoot.resolve(evalCase.id).normalize();
            if(fixture.equals(fixturesRoot)||!fixture.startsWith(fixturesRoot))
                throw new IllegalArgumentException("eval case id 不能越出 fixtures 目录: "+evalCase.id);
            if(fixtures.containsKey(evalCase.id))
                throw new IllegalArgumentException("eval case id 重复: "+evalCase.id+"（第二个会先删掉第一个的 fixture）");
            deleteTree(fixture);
            copyTree(evalCase.fixtureRoot(),fixture);
            fixtures.put(evalCase.id,fixture);
            Path trace=traces.resolve(evalCase.id+".jsonl");
            Path stderr=traces.resolve(evalCase.id+".err.log");
            ProcessBuilder pb=new ProcessBuilder(command(evalCase.prompt));
            pb.directory(fixture.toFile());
            pb.redirectOutput(trace.toFile());
            pb.redirectError(stderr.toFile());
            long started=System.nanoTime();
            Process process=pb.start();
            if(!process.waitFor(30,java.util.concurrent.TimeUnit.MINUTES)){
                process.destroyForcibly();
                process.waitFor();   // 句柄释放、trace 文件不再增长后再动它
                appendRunFailure(trace,"timeout",136,elapsedMillis(started));
                continue;
            }
            if(process.exitValue()!=0)
                appendRunFailure(trace,"process_exit",process.exitValue(),elapsedMillis(started));
        }
        return new RunOutput(traces,fixtures);
    }

    private static long elapsedMillis(long startedNanos){
        return Math.max(0L,(System.nanoTime()-startedNanos)/1_000_000L);
    }

    /** 追加运行期失败标记。duration_ms 记真实耗时：以前写 0，超时（30 分钟）的用例反而能过 max_duration_ms */
    private static void appendRunFailure(Path trace,String subtype,int exitCode,long durationMs){
        try{
            // 子进程被强杀时最后一行可能只写了一半：先截到最后一个换行，别让标记粘在半行后面
            byte[] existing=Files.readAllBytes(trace);
            int keep=existing.length;
            while(keep>0&&existing[keep-1]!='\n'&&existing[keep-1]!='\r')keep--;
            if(keep!=existing.length)Files.write(trace,java.util.Arrays.copyOf(existing,keep));
            JsonObject failure=new JsonObject();
            failure.addProperty("type","result");failure.addProperty("protocolVersion",1);
            failure.addProperty("subtype",subtype);failure.addProperty("is_error",true);
            failure.addProperty("exit_code",exitCode);failure.addProperty("duration_ms",durationMs);
            Files.write(trace,(new Gson().toJson(failure)+"\n").getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.APPEND);
        }catch(Exception ignored){}
    }

    private static List<String> command(String prompt)throws Exception{
        Path javaExe=Paths.get(System.getProperty("java.home"),"bin",
                System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("win")
                        ?"java.exe":"java");
        List<String> cmd=new ArrayList<String>();
        cmd.add(javaExe.toString());
        Path location=Paths.get(EvalCli.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if(Files.isDirectory(location)){
            cmd.add("-cp");cmd.add(absoluteClassPath());cmd.add("com.minion.Boot");
        }else{
            cmd.add("-jar");cmd.add(location.toString());
        }
        cmd.add("-p");cmd.add(prompt);
        cmd.add("--output-format");cmd.add("stream-json");
        // 评测在 fixture 的拷贝目录里无人值守地跑：用例要能执行构建 / 测试类命令。非只读命令从 2026-12-02 起
        // 要确认，无界面模式下“问 = 拒”，所以这里显式用 bypassPermissions（与主流 eval 口径一致）
        cmd.add("--permission-mode");cmd.add("bypassPermissions");
        cmd.add("--max-turns");cmd.add("80");
        return cmd;
    }

    private static void copyTree(Path source,Path target)throws IOException{
        if(!Files.exists(source))throw new IOException("fixture 不存在: "+source);
        if(!Files.isDirectory(source))throw new IOException("fixture 不是目录: "+source);
        if(Files.isSymbolicLink(source))throw new IOException("fixture 不能是符号链接: "+source);
        Files.createDirectories(target);
        try(Stream<Path> stream=Files.walk(source)){
            for(Path path:stream.collect(java.util.stream.Collectors.toList())){
                Path relative=source.relativize(path);
                Path dest=target.resolve(relative);
                if(Files.isSymbolicLink(path))throw new IOException("fixture 内不允许符号链接: "+path);
                if(Files.isDirectory(path))Files.createDirectories(dest);
                else{
                    Files.createDirectories(dest.getParent());
                    Files.copy(path,dest,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path path)throws IOException{
        if(!Files.exists(path,java.nio.file.LinkOption.NOFOLLOW_LINKS))return;
        try(Stream<Path> stream=Files.walk(path)){
            for(Path item:stream.sorted(java.util.Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList()))
                Files.deleteIfExists(item);
        }
    }

    private static String absoluteClassPath(){
        StringBuilder out=new StringBuilder();
        String raw=System.getProperty("java.class.path","");
        for(String item:raw.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))){
            if(item==null||item.trim().isEmpty())continue;
            if(out.length()>0)out.append(java.io.File.pathSeparator);
            out.append(Paths.get(item).toAbsolutePath().normalize());
        }
        return out.toString();
    }

    private static final class RunOutput{
        final Path traces;final Map<String,Path> fixtures;
        RunOutput(Path traces,Map<String,Path> fixtures){this.traces=traces;this.fixtures=fixtures;}
    }
}
