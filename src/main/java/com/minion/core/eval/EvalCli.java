package com.minion.core.eval;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ModelProbe;
import com.minion.core.cli.HeadlessRunner;
import com.minion.core.config.Config;
import com.minion.core.config.ConfigOverrides;
import com.minion.core.config.ContextStrategy;
import com.minion.core.config.HeadlessModelConfig;
import com.minion.core.config.ModelConfig;
import com.minion.core.llm.ModelCapabilityProfile;
import com.minion.core.llm.ModelCapabilityStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * CLI: minion eval --suite &lt;case 目录或包内套件名&gt; [--trace-a &lt;轨迹&gt;] [--trace-b &lt;轨迹&gt;]
 * [--out &lt;目录&gt;] [--run] [--probe] [--config key=value] [--baseline results.json]。
 *
 * <p>不跑真实模型时只评估录制轨迹。{@code --run} 逐个用例起子进程跑真实模型（fixture 的拷贝目录里），
 * 每条记录请求数、finish_reason、token、耗时、工具批的执行方式、子 Agent 并行峰值、压缩次数
 * （来自无界面模式的请求级观测），再按可机器判定的断言给结论；{@code --baseline} 拿上一次的 results.json
 * 算成功率 / 耗时 / token 的差值，列出回归与修复（2026-12-06，Win7 内网适配 T3 / T6）。
 *
 * <p>上下文策略 A/B 对比（能力补齐 WP7）：{@code --suite context-ab --run --out 目录} 分别按两种配置各跑一遍，再
 * {@code --trace-a 目录A/traces --trace-b 目录B/traces} 出对比报告。每一臂的策略名取自子进程 init 事件报的<b>实际</b>值
 * （不是命令行里写的），报告把压缩收益、缓存损失、任务质量（通过率、关键错误保留率）分开列。microcompact 单独一套
 * {@code context-c}，不与 B 混在一起归因。
 */
public final class EvalCli {

    /** 随包的套件（jar 内 evals/&lt;名字&gt;）：--suite 直接写名字即可，内网机上不必另找用例目录。
     *  context-ab / context-c 是上下文策略对比的固定任务（能力补齐 WP7）：前者 A、B 两种配置各跑一遍再对比，
     *  后者只给 microcompact（C）单独用 */
    static final String[] BUNDLED_SUITES = {"intranet-smoke", "offline-bench", "context-ab", "context-c"};

    private EvalCli() { }

    public static int run(String[] args) {
        try {
            if (EvalRepeat.requested(args)) return EvalRepeat.run(args);
            if (args.length > 0 && "skill".equals(args[0])) return SkillGoldenEval.run(args);   // 技能金样例（W10）
            if (args.length > 0 && "memory-shadow".equals(args[0])) return MemoryCandidateShadowEval.run(args);   // 记忆候选影子评估（能力补齐 WP5）
            Options options = Options.parse(args);
            if (options.help) {
                System.out.println(usage());
                return 0;
            }
            options.suiteName = options.suite;
            options.suite = resolveSuite(options.suite);
            try {
                return evaluate(options);
            } finally {
                // 从 jar 里解压出来的临时套件用完即删；用户给的目录和类路径里的目录不动
                if (options.suite.getFileName() != null
                        && options.suite.getFileName().toString().startsWith("minion-eval-"))
                    try { deleteTree(options.suite); } catch (IOException ignored) { }
            }
        } catch (Exception e) {
            System.err.println("eval failed: " + e.getMessage());
            return 1;
        }
    }

    static int evaluate(Options options) throws Exception {
        List<Path> cases = findCases(options.suite);
        if (cases.isEmpty()) throw new IllegalArgumentException("suite 中没有 case.yaml: " + options.suite);
        Path jarDir = jarDir();
        JsonObject probe = options.run && options.probe ? probeCapabilities(jarDir, options) : null;
        RunOutput runOutput=options.run?runSuite(cases,options,jarDir,probe):null;
        if(runOutput!=null)options.traceA=runOutput.traces;
        Map<String,JsonObject> baseline=options.baseline==null
                ?Collections.<String,JsonObject>emptyMap():loadBaseline(options.baseline);
        List<Row> rows = new ArrayList<Row>();
        for (Path file : cases) {
            EvalCase evalCase = EvalCase.load(file);
            Path traceA = findTrace(options.traceA, evalCase.id, cases.size());
            Path traceB = options.traceB == null ? null : findTrace(options.traceB, evalCase.id, cases.size());
            // 两臂的文件断言都对着它们自己那次运行改过的 fixture 判（轨迹目录旁边的 fixtures/<id>，--run 都会留）；
            // 没有这个目录（拿录好的轨迹对比）才退回套件里没动过的素材
            Path runFixture = runOutput != null && runOutput.fixtures.containsKey(evalCase.id)
                    ? runOutput.fixtures.get(evalCase.id) : runFixtureOf(options.traceA, evalCase);
            EvalTrace loadedA=EvalTrace.load(traceA),loadedB=traceB==null?null:EvalTrace.load(traceB);
            EvalEngine.Result a = EvalEngine.evaluate(evalCase, loadedA, runFixture);
            // B 臂同理
            EvalEngine.Result b = loadedB == null ? null
                    : EvalEngine.evaluate(evalCase, loadedB, runFixtureOf(options.traceB, evalCase));
            rows.add(new Row(evalCase, a, b, traceA, traceB, baseline.get(evalCase.id), loadedA.contextStrategy(),
                    loadedB == null ? "" : loadedB.contextStrategy()));
        }
        String model = options.run ? describeModel(jarDir, options) : "未运行（只评估轨迹）";
        Files.createDirectories(options.out);
        Files.write(options.out.resolve("summary.md"),
                summary(rows, options, model, probe, options.run ? strategyChecks(rows, jarDir, options) : null)
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(options.out.resolve("results.json"),
                json(rows, options, model, probe).getBytes(StandardCharsets.UTF_8));
        options.console.println("Eval report: " + options.out.resolve("summary.md"));
        int failed = 0;
        for (Row row : rows) {
            EvalEngine.Result current = row.b == null ? row.a : row.b;
            if (current.passed()) options.console.println("PASS  " + digest(row));
            else { failed++; options.console.println("FAIL  " + digest(row)); }
        }
        options.console.println("通过 " + (rows.size() - failed) + "/" + rows.size());
        for (Map.Entry<String, int[]> skill : skillStats(rows).entrySet())
            options.console.println("技能 " + skill.getKey() + " 命中 " + skill.getValue()[1] + "/" + skill.getValue()[0]
                    + hitRateLabel(skill.getValue()[0], skill.getValue()[1]));
        return failed == 0 ? 0 : 1;
    }

    /** 技能金样例的用例（category 形如 skill:&lt;技能名&gt;）：技能名 → {用例数, 命中数}。普通套件返回空表 */
    static Map<String, int[]> skillStats(List<Row> rows) {
        Map<String, int[]> out = new LinkedHashMap<String, int[]>();
        for (Row row : rows) {
            if (row.evalCase.category == null || !row.evalCase.category.startsWith(SkillGoldenEval.CATEGORY_PREFIX)) continue;
            String skill = row.evalCase.category.substring(SkillGoldenEval.CATEGORY_PREFIX.length());
            int[] counts = out.get(skill);
            if (counts == null) out.put(skill, counts = new int[2]);
            counts[0]++;
            EvalEngine.Result current = row.b == null ? row.a : row.b;
            for (EvalEngine.Check check : current.checks)
                if ("skill_hit".equals(check.rule) && check.pass) counts[1]++;
        }
        return out;
    }

    static String hitRateLabel(int cases, int hit) {
        return cases == 0 ? "（-）" : "（命中率 " + Math.round(100.0 * hit / cases) + "%）";
    }

    private static String digest(Row row) {
        EvalEngine.Result current = row.b == null ? row.a : row.b;
        EvalTrace.Metrics m = current.metrics;
        return row.evalCase.id + "  请求 " + m.requests + (m.retries > 0 ? "（重试 " + m.retries + "：" + m.lastRetry + "）" : "")
                + "  token " + m.totalTokens() + "  耗时 " + (current.durationMillis / 100) / 10.0 + "s  finish " + m.finishReasons;
    }

    // ---------- 套件 ----------

    /** 目录就用目录；否则按包内套件名找（类路径里的 evals/&lt;名&gt;：IDE / 测试是 classes 目录，jar 里解压到临时目录——fixture 要是真实文件） */
    static Path resolveSuite(Path suite) throws Exception {
        if (Files.isDirectory(suite)) return suite;
        String name = suite.toString().replace(java.io.File.separatorChar, '/');
        String missing = "找不到 suite: " + suite + "（包内置套件: " + String.join(", ", BUNDLED_SUITES) + "）";
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) throw new IllegalArgumentException(missing);
        java.net.URL root = EvalCli.class.getResource("/evals/" + name + "/");
        if (root == null) throw new IllegalArgumentException(missing);
        if ("file".equals(root.getProtocol())) return Paths.get(root.toURI());
        if (!"jar".equals(root.getProtocol())) throw new IllegalArgumentException(missing);
        Path jar = Paths.get(((java.net.JarURLConnection) root.openConnection()).getJarFileURL().toURI());
        Path temp = Files.createTempDirectory("minion-eval-" + name + "-");
        String prefix = "evals/" + name + "/";
        int extracted = 0;
        try (java.util.jar.JarFile archive = new java.util.jar.JarFile(jar.toFile())) {
            java.util.Enumeration<java.util.jar.JarEntry> entries = archive.entries();
            while (entries.hasMoreElements()) {
                java.util.jar.JarEntry entry = entries.nextElement();
                String entryName = entry.getName();
                if (entry.isDirectory() || !entryName.startsWith(prefix)) continue;
                Path target = temp.resolve(entryName.substring("evals/".length())).normalize();
                if (!target.startsWith(temp)) throw new IOException("套件条目越界: " + entryName);
                Files.createDirectories(target.getParent());
                try (InputStream in = archive.getInputStream(entry)) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                extracted++;
            }
        }
        if (extracted == 0) throw new IllegalArgumentException(missing);
        return temp;
    }

    private static Path jarDir() throws Exception {
        Path location = Paths.get(EvalCli.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return Files.isDirectory(location) ? location : location.getParent();
    }

    static List<Path> findCases(Path suite) throws IOException {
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

    /** 一次运行留下的 fixture 拷贝（轨迹目录旁边的 fixtures/&lt;id&gt;；--run 的输出目录就是这个布局）；没有就退回套件里没动过的素材 */
    static Path runFixtureOf(Path traceRoot, EvalCase evalCase) {
        Path root = traceRoot;
        if (Files.isRegularFile(root)) root = root.getParent();
        Path run = root == null ? null
                : root.toAbsolutePath().normalize().resolve("..").resolve("fixtures").resolve(evalCase.id).normalize();
        return run != null && Files.isDirectory(run) ? run : evalCase.fixtureRoot();
    }

    /**
     * --run 时对每一臂做两项核对（能力补齐 WP7），结果写进报告（见 {@link #strategyCheck}）。返回 null = 没法核对
     */
    static List<String> strategyChecks(List<Row> rows, Path jarDir, Options options) {
        List<String> out = new ArrayList<String>();
        for (Row row : rows) {
            Config config;
            try {
                config = Config.load(jarDir);
                List<String> overrides = new ArrayList<String>(options.configOverrides);
                overrides.addAll(ConfigOverrides.of(row.evalCase.config));
                ConfigOverrides.apply(config, overrides);
            } catch (Exception unresolved) {
                return null;
            }
            String note = strategyCheck(row.evalCase.id, row.strategyA, config);
            if (note != null) out.add(note);
        }
        return out;
    }

    /**
     * 对一个用例的核对：reported 是子进程 init 事件报的策略名（旧版本的子进程没报，是空串），config 是
     * 「命令行配置 + 用例配置」叠加之后的。没问题返回 null。
     * <ul>
     *   <li>子进程没报策略：这一臂按什么策略跑的无从核对；</li>
     *   <li>子进程报的与命令行配置算出来的不一致：两边的配置不是一份；</li>
     *   <li>这一臂的配置本身是假开启：toolResults.budget.enabled=true 而 context.preservePrefixCache 没设成 false
     *       （键名写错、或者忘了写，--config 不认识写错的键也不报错），预算不生效，实际跑的是 A。想跑 B 的人在这一步被点醒。</li>
     * </ul>
     */
    static String strategyCheck(String caseId, String reported, Config config) {
        ContextStrategy.Effective expected = ContextStrategy.of(config);
        if (reported.isEmpty())
            return caseId + "：子进程的 init 事件没有报上下文策略（旧版本的子进程），这一臂按什么策略跑的无从核对";
        if (!expected.name().equals(reported))
            return caseId + "：子进程实际装的是「" + reported + "」，按命令行配置算应该是「" + expected.name()
                    + "」——两边的配置不是一份，这一臂不能当作「" + expected.name() + "」来读";
        if (expected.budgetMasked)
            return caseId + "：这一臂的配置是假开启——toolResults.budget.enabled=true，但 context.preservePrefixCache "
                    + "没有设成 false（没写，或者键名写错了；--config 不认识写错的键，也不报错），工具结果预算不生效，实际跑的是「"
                    + ContextStrategy.PREFIX_STABLE + "」。要跑策略 B 请加 --config context.preservePrefixCache=false";
        return null;
    }

    // ---------- 模型与能力档案 ----------

    /** 与子进程里无界面会话相同的取法（HeadlessModelConfig）：密钥不进任何输出 */
    private static HeadlessModelConfig.Resolved resolvedModel(Path jarDir, List<String> overrides) {
        Config config = Config.load(jarDir);
        ConfigOverrides.apply(config, overrides);
        return HeadlessModelConfig.resolve(jarDir, config, null, overrides);
    }

    private static String describeModel(Path jarDir, Options options) {
        try {
            HeadlessModelConfig.Resolved resolved = resolvedModel(jarDir, options.configOverrides);
            return resolved.model.modelName + "（来源 " + resolved.source + "）";
        } catch (Exception unresolved) { return "无法确定（" + unresolved.getClass().getSimpleName() + "）"; }
    }

    /**
     * 模型能力探测：与界面“手动模型自检”同一份代码（ModelProbe.run），只发合成内容，不发项目文件。
     * 没有有效的能力档案，无界面会话不进入只读工具批量试用——冒烟的“2 个只读工具”用例就测不出模型
     * 支不支持并行调用。探测结果由 runSuite 写进各 fixture 的 .minion/model-capabilities。
     */
    private static JsonObject probeCapabilities(Path jarDir, Options options) throws Exception {
        // 2026-12-13 审查整改：模型配置有误时与 -p 子进程同一口径——不发探测请求
        // （照这个配置发请求只会打到出厂的公网地址、带着空密钥）
        HeadlessModelConfig.Resolved resolved = resolvedModel(jarDir, options.configOverrides);
        if (resolved.configurationError != null)
            throw new IllegalStateException("模型配置有误，未发起任何模型请求：" + resolved.configurationError);
        ModelConfig model = resolved.model;
        options.console.println("模型能力探测中（" + model.modelName + "）…");
        JsonObject report = ModelProbe.run(model, probed -> HeadlessRunner.newLlmClient(probed, probed.modelName), false);
        for (JsonElement item : report.getAsJsonArray("cases"))
            options.console.println("  " + item.getAsJsonObject().get("name").getAsString() + ": "
                    + item.getAsJsonObject().get("status").getAsString());
        return report;
    }

    /** 档案按模型配置指纹归档；用例自己改了模型配置（输出上限等）时指纹不同，探测结果对它不适用，不写 */
    private static void seedProfile(Path fixture, Path jarDir, Options options, EvalCase evalCase,
                                    ModelCapabilityProfile profile) throws IOException {
        if (profile == null) return;
        Config config = Config.load(jarDir);
        List<String> overrides = new ArrayList<String>(options.configOverrides);
        overrides.addAll(ConfigOverrides.of(evalCase.config));
        ConfigOverrides.apply(config, overrides);
        String fingerprint = ModelProbe.fingerprint(HeadlessModelConfig.resolve(jarDir, config, null, overrides).model);
        if (!profile.fingerprint.equals(fingerprint)) return;
        Path root = fixture.resolve(".minion/model-capabilities");
        Files.createDirectories(root);
        new ModelCapabilityStore(root).save(profile);
    }

    // ---------- 跑批 ----------

    private static RunOutput runSuite(List<Path> cases,Options options,Path jarDir,JsonObject probe)throws Exception{
        Path traces=options.out.resolve("traces");
        Files.createDirectories(traces);
        Map<String,Path> fixtures=new LinkedHashMap<String,Path>();
        ModelCapabilityProfile profile = probe == null ? null : ModelProbe.profile(probe);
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
            seedProfile(fixture,jarDir,options,evalCase,profile);
            fixtures.put(evalCase.id,fixture);
            Path trace=traces.resolve(evalCase.id+".jsonl");
            Path stderr=traces.resolve(evalCase.id+".err.log");
            List<String> overrides=new ArrayList<String>(options.configOverrides);
            overrides.addAll(ConfigOverrides.of(evalCase.config));
            ProcessBuilder pb=new ProcessBuilder(command(evalCase.prompt));
            // 覆盖项经环境变量交给子进程，不进命令行（2026-12-09 审计 P1 #20）：--config model.key=… 以前就明晃晃写在
            // 子进程的命令行上，任务管理器、进程列表、崩溃报告都看得到
            pb.environment().put(ConfigOverrides.ENV_NAME,ConfigOverrides.toEnv(overrides));
            pb.directory(fixture.toFile());
            pb.redirectOutput(trace.toFile());
            pb.redirectError(stderr.toFile());
            long started=System.nanoTime();
            Process process=pb.start();
            com.minion.core.tools.ProcessCleanup.track(process);
            try{
                if(!process.waitFor(options.timeoutMinutes,java.util.concurrent.TimeUnit.MINUTES)){
                    com.minion.core.tools.ProcessCleanup.terminate(process);
                    process.waitFor();   // 句柄释放、trace 文件不再增长后再动它
                    appendRunFailure(trace,"timeout",136,elapsedMillis(started));
                    continue;
                }
                if(process.exitValue()!=0)
                    appendRunFailure(trace,"process_exit",process.exitValue(),elapsedMillis(started));
            }finally{
                com.minion.core.tools.ProcessCleanup.release(process);
            }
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

    /** 子进程的命令行：不带任何 --config 覆盖项（它们经环境变量 MINION_CONFIG 交给子进程，见 runSuite） */
    static List<String> command(String prompt)throws Exception{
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

    static void copyTree(Path source,Path target)throws IOException{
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
                    Files.copy(path,dest,StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    static void deleteTree(Path path)throws IOException{
        if(!Files.exists(path,java.nio.file.LinkOption.NOFOLLOW_LINKS))return;
        try(Stream<Path> stream=Files.walk(path)){
            for(Path item:stream.sorted(Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList()))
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

    // ---------- 报告 ----------

    /** 报告里写的套件名：技能金样例是 skill:<名>（不是路径），普通套件是用户给的名字 / 目录 */
    static String suiteLabel(Options options) {
        return options.suiteLabel != null ? options.suiteLabel : options.suiteName.toString();
    }

    static String usage() {
        return "用法: minion eval --suite <case目录或包内套件名> [--trace-a <轨迹目录或文件>] "
                + "[--trace-b <轨迹目录或文件>] [--out <输出目录>] [--run] [--probe] "
                + "[--config key=value] [--baseline <上一次的 results.json>] [--timeout-minutes N] [--repeat N]\n"
                + "  --run       逐个用例起子进程跑真实模型（fixture 的拷贝目录里，无人值守）\n"
                + "  --repeat    整套真实模型用例重复 N 次（1～20），汇总每例稳定性与 p50/p95 耗时；\n"
                + "              原始报告在 run-N/，缺报告也计失败，必须配合 --run\n"
                + "  --probe     跑之前做一次模型能力探测（合成内容，不发项目文件），结果写进各 fixture；\n"
                + "              没有它，只读工具的批量试用不会发生\n"
                + "  --config    只给本次子进程的配置覆盖，可重复；case.yaml 的 config: 在它之后叠加\n"
                + "  --baseline  与上一次的 results.json 对比成功率 / 耗时 / token，列出回归与修复\n"
                + "技能金样例（2026-12-07 W10）：minion eval skill <技能名|all> [--skills-root <目录>] 与上面同一组参数——\n"
                + "              读 skills/<技能名>/golden.json，每个金样例转成一个用例（校验最终回复含 expectedContains、\n"
                + "              用过 requiredTools、技能被加载），报告同格式，另给技能命中率\n"
                + "记忆候选影子评估（能力补齐 WP5）：minion eval memory-shadow [--project <项目目录>]——\n"
                + "              不带参数离线跑内置的 8 类标注用例（不调模型）；--project 把一个项目里真实候选的影子结论和人工决定对照\n"
                + "上下文策略 A/B 对比（能力补齐 WP7）：同一套固定任务按两种配置各跑一遍，再拿两份轨迹出对比报告。A = 前缀稳定（出厂默认），\n"
                + "              B = context.preservePrefixCache=false 且 toolResults.budget.enabled=true；报告里每臂的策略名取自子进程报的实际值：\n"
                + "              minion eval --suite context-ab --run --out ctx-A\n"
                + "              minion eval --suite context-ab --run --out ctx-B --config context.preservePrefixCache=false --config toolResults.budget.enabled=true\n"
                + "              minion eval --suite context-ab --trace-a ctx-A/traces --trace-b ctx-B/traces --out ctx-AB\n"
                + "              microcompact 是单独的 C 变量，用自己的套件，不混进 A/B：\n"
                + "              minion eval --suite context-c --run --out ctx-C --config microcompact.enabled=true --config microcompact.idleMinutes=1\n"
                + "              （它会改评测工作目录里的持久会话；拿真实会话做实验前先备份会话目录）\n"
                + "  包内置套件: " + String.join(", ", BUNDLED_SUITES) + "（内网冒烟: --suite intranet-smoke --run --probe）";
    }

    private static boolean passed(Row row) { return (row.b == null ? row.a : row.b).passed(); }

    private static boolean baselinePassed(JsonObject baseline) {
        return baseline != null && baseline.has("passed") && baseline.get("passed").getAsBoolean();
    }

    private static String summary(List<Row> rows, Options options, String model, JsonObject probe, List<String> strategyNotes) {
        StringBuilder out = new StringBuilder("# Minion Eval 报告\n\n");
        int passed = 0, basePassed = 0, based = 0;
        long duration = 0, baseDuration = 0, tokens = 0, baseTokens = 0;
        List<String> regressions = new ArrayList<String>(), fixes = new ArrayList<String>();
        int verifiedBatches = 0, widestWave = 0, peakChildren = 0, lengthFinishes = 0;
        long childTokens = 0, allTokens = 0;
        for (Row row : rows) {
            EvalEngine.Result current = row.b == null ? row.a : row.b;
            EvalTrace.Metrics m = current.metrics;
            if (current.passed()) passed++;
            duration += current.durationMillis;
            tokens += m.totalTokens();
            childTokens += m.childInputTokens + m.childOutputTokens;
            allTokens += m.inputTokens + m.outputTokens;
            verifiedBatches += m.verifiedBatches;
            widestWave = Math.max(widestWave, m.widestWave);
            peakChildren = Math.max(peakChildren, m.peakChildren);
            Integer lengths = m.finishReasons.get("length");
            if (lengths != null) lengthFinishes += lengths;
            if (row.baseline != null) {
                based++;
                if (baselinePassed(row.baseline)) basePassed++;
                baseDuration += row.baseline.get("durationMs").getAsLong();
                baseTokens += row.baseline.get("tokens").getAsLong();
                if (baselinePassed(row.baseline) && !current.passed()) regressions.add(row.evalCase.id);
                if (!baselinePassed(row.baseline) && current.passed()) fixes.add(row.evalCase.id);
            }
        }
        out.append("- 套件：`").append(suiteLabel(options)).append("`\n");
        out.append("- 模型：").append(model).append("\n");
        // 能力补齐 WP7：每一臂实际装上的上下文策略（子进程 init 事件报的，不是命令行里写的），以及与命令行配置的核对结果
        String armA = arms(rows, false), armB = arms(rows, true);
        if (!armA.isEmpty()) out.append("- 上下文策略（子进程 init 事件报的实际值）：本臂 ").append(armA)
                .append(armB.isEmpty() ? "" : "；B 臂 " + armB).append("\n");
        if (strategyNotes != null) for (String note : strategyNotes) out.append("- [警告] ").append(note).append("\n");
        out.append("- 用例 ").append(rows.size()).append("，通过 ").append(passed).append("，成功率 ")
                .append(rows.isEmpty() ? "-" : Math.round(100.0 * passed / rows.size()) + "%").append("\n");
        if (options.baseline != null) {
            out.append("- 基线：`").append(options.baseline).append("`；有基线的 ").append(based).append(" 条里基线通过 ")
                    .append(basePassed).append("、本次通过 ").append(countPassedAmong(rows))
                    .append("；平均耗时 ").append(seconds(duration, rows.size())).append("s（基线 ")
                    .append(seconds(baseDuration, based)).append("s），token 合计 ").append(tokens).append("（基线 ")
                    .append(baseTokens).append("）\n");
            out.append("- 回归（基线通过、本次失败）：").append(regressions.isEmpty() ? "无" : String.join("、", regressions))
                    .append("；修复（基线失败、本次通过）：").append(fixes.isEmpty() ? "无" : String.join("、", fixes))
                    .append("\n");
        }
        if (probe != null) {
            out.append("- 模型能力探测：");
            for (JsonElement item : probe.getAsJsonArray("cases"))
                out.append(item.getAsJsonObject().get("name").getAsString()).append(" ")
                        .append(item.getAsJsonObject().get("status").getAsString()).append("；");
            out.append("\n");
        }
        out.append("- 并行证据：多调用且全部成功的工具批 ").append(verifiedBatches).append(" 个；真正并行执行过的最宽一波只读调用 ")
                .append(widestWave).append("；同时在跑的子 Agent 峰值 ").append(peakChildren)
                .append("；子 Agent 的 token 合计 ").append(childTokens).append("，占全部 token 的 ")
                .append(allTokens <= 0 ? 0 : Math.round(100.0 * childTokens / allTokens)).append("%（小任务里占比很高就是拆得过细）\n");
        out.append("- 输出上限：finish_reason=length 共 ").append(lengthFinishes).append(" 次\n");
        // 技能金样例（W10）：每个技能一行命中率
        for (Map.Entry<String, int[]> skill : skillStats(rows).entrySet())
            out.append("- 技能 `").append(skill.getKey()).append("`：金样例 ").append(skill.getValue()[0])
                    .append(" 例，技能命中 ").append(skill.getValue()[1]).append(" ")
                    .append(hitRateLabel(skill.getValue()[0], skill.getValue()[1])).append("\n");
        out.append("\n## 用例\n\n");
        out.append("| Case | Category | A | B | 基线 | 请求 | finish_reason | 输入/输出 token | 首字(ms) | 耗时 A/B (s) "
                + "| 验证通过的批 | 最宽并行波 | 子Agent(峰值) | 子Agent token占比 | 压缩 | 工具调用 A/B | Δ耗时(s) | Δtoken |\n");
        out.append("| --- | --- | :---: | :---: | :---: | ---: | --- | --- | ---: | ---: | ---: | --- | --- | :---: | --- | ---: | ---: | ---: |\n");
        for (Row row : rows) {
            EvalEngine.Result current = row.b == null ? row.a : row.b;
            EvalTrace.Metrics m = current.metrics;
            out.append("| ").append(row.evalCase.id).append(" | ").append(row.evalCase.category)
                    .append(" | ").append(row.a.passed() ? "PASS" : "FAIL")
                    .append(" | ").append(row.b == null ? "-" : row.b.passed() ? "PASS" : "FAIL")
                    .append(" | ").append(row.baseline == null ? "-" : baselinePassed(row.baseline) ? "PASS" : "FAIL")
                    .append(" | ").append(m.requests).append(m.failedRequests == 0 ? "" : "（失败 " + m.failedRequests + "）")
                    .append(m.retries == 0 ? "" : "（重试 " + m.retries + "：" + m.lastRetry + "）")
                    .append(" | ").append(m.finishReasons).append(" | ").append(m.inputTokens).append("/").append(m.outputTokens)
                    .append(m.usageEstimated ? "（含估算）" : "")
                    .append(" | ").append(m.firstDeltaMs < 0 ? "-" : m.firstDeltaMs)
                    .append(" | ").append(row.a.durationMillis / 1000.0)
                    .append(row.b == null ? "" : " / " + row.b.durationMillis / 1000.0)
                    .append(" | ").append(m.verifiedBatches).append(" | ").append(m.widestWave)
                    .append(" | ").append(m.children.size()).append("(").append(m.peakChildren).append(")")
                    .append(" | ").append(m.childRequests == 0 ? "-" : m.childTokenPercent() + "%")
                    .append(" | ").append(m.compactions).append(" | ").append(row.a.toolCalls)
                    .append(row.b == null ? "" : " / " + row.b.toolCalls);
            if (row.baseline != null)
                out.append(" | ").append((current.durationMillis - row.baseline.get("durationMs").getAsLong()) / 1000.0)
                        .append(" | ").append(m.totalTokens() - row.baseline.get("tokens").getAsLong()).append(" |\n");
            else out.append(" | - | - |\n");
        }
        out.append(strategyComparison(rows));
        out.append("\n## Checks\n");
        for (Row row : rows) {
            out.append("\n### ").append(row.evalCase.id).append("\n");
            appendChecks(out, "A", row.a);
            if (row.b != null) appendChecks(out, "B", row.b);
            EvalEngine.Result current = row.b == null ? row.a : row.b;
            if (!current.passed()) appendLogExcerpt(out, row);
        }
        return out.toString();
    }

    /** 失败用例附上子进程 stderr 的末尾（请求重试、核验失败、诊断行都在这里）：开发文档要求记录“失败时的 logs/ 片段” */
    private static void appendLogExcerpt(StringBuilder out, Row row) {
        Path errLog = row.traceA == null ? null : row.traceA.resolveSibling(row.evalCase.id + ".err.log");
        if (errLog == null || !Files.isRegularFile(errLog)) return;
        try {
            List<String> lines = Files.readAllLines(errLog, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;
            out.append("\n日志片段（`").append(errLog.getFileName()).append("` 末尾 ").append(Math.min(12, lines.size())).append(" 行）：\n\n```\n");
            for (String line : lines.subList(Math.max(0, lines.size() - 12), lines.size()))
                out.append(line.length() > 400 ? line.substring(0, 400) + "…" : line).append('\n');
            out.append("```\n");
        } catch (IOException unreadable) { }
    }

    private static int countPassedAmong(List<Row> rows) {
        int n = 0;
        for (Row row : rows) if (row.baseline != null && passed(row)) n++;
        return n;
    }

    /** 一臂里各用例实际装上的上下文策略名 → “名字（例数）”；轨迹都没报时为空串 */
    static String arms(List<Row> rows, boolean armB) {
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (Row row : rows) {
            String name = armB ? row.strategyB : row.strategyA;
            if (name.isEmpty()) continue;
            Integer seen = counts.get(name);
            counts.put(name, seen == null ? 1 : seen + 1);
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, Integer> count : counts.entrySet()) {
            if (out.length() > 0) out.append("、");
            out.append(count.getKey()).append("（").append(count.getValue()).append(" 例）");
        }
        return out.toString();
    }

    /** 没有 B 臂（只跑了一臂 / 只评估一份轨迹）时为空串 */
    static String strategyComparison(List<Row> rows) {
        boolean compared = false;
        for (Row row : rows) if (row.b != null) compared = true;
        if (!compared) return "";
        StringBuilder out = new StringBuilder("\n## 上下文策略对比（A/B）\n\n");
        out.append("策略名取自各用例子进程 init 事件报的实际值：A 臂 `").append(arms(rows, false)).append("`，B 臂 `")
                .append(arms(rows, true)).append("`。每格是 A / B。\n\n");
        out.append("| Case | 压缩 A/B | 峰值输入token A/B | 输入token A/B | 缓存命中token A/B | 缓存命中率 A/B | 首字(ms) A/B "
                + "| 模型耗时(s) A/B | 总耗时(s) A/B | 通过 A/B | 关键错误保留 A:B |\n");
        out.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
        long compactionsA = 0, compactionsB = 0, peakA = 0, peakB = 0, inputA = 0, inputB = 0;
        long hitA = 0, hitB = 0, missA = 0, missB = 0;
        int reportedA = 0, reportedB = 0, passedA = 0, passedB = 0, keptA = 0, keptB = 0, keyTotalA = 0, keyTotalB = 0, cases = 0;
        int trimmedA = 0, trimmedB = 0;
        List<String> regressions = new ArrayList<String>(), fixes = new ArrayList<String>();
        for (Row row : rows) {
            if (row.b == null) continue;
            EvalEngine.Result a = row.a, b = row.b;
            EvalTrace.Metrics ma = a.metrics, mb = b.metrics;
            cases++;
            compactionsA += ma.compactions; compactionsB += mb.compactions;
            peakA += ma.peakInputTokens; peakB += mb.peakInputTokens;
            inputA += ma.inputTokens; inputB += mb.inputTokens;
            hitA += ma.cacheHitTokens; hitB += mb.cacheHitTokens;
            missA += ma.cacheMissTokens; missB += mb.cacheMissTokens;
            reportedA += ma.cacheReportedRequests; reportedB += mb.cacheReportedRequests;
            trimmedA += ma.microcompactCleaned; trimmedB += mb.microcompactCleaned;
            if (a.passed()) passedA++;
            if (b.passed()) passedB++;
            keptA += a.keyErrorsKept(); keptB += b.keyErrorsKept();
            keyTotalA += a.keyErrorsTotal(); keyTotalB += b.keyErrorsTotal();
            if (a.passed() && !b.passed()) regressions.add(row.evalCase.id);
            if (!a.passed() && b.passed()) fixes.add(row.evalCase.id);
            out.append("| ").append(row.evalCase.id)
                    .append(" | ").append(ma.compactions).append('/').append(mb.compactions)
                    .append(" | ").append(ma.peakInputTokens).append('/').append(mb.peakInputTokens)
                    .append(" | ").append(ma.inputTokens).append('/').append(mb.inputTokens)
                    .append(" | ").append(cacheTokens(ma)).append('/').append(cacheTokens(mb))
                    .append(" | ").append(cacheRatio(ma)).append('/').append(cacheRatio(mb))
                    .append(" | ").append(ma.firstDeltaMs < 0 ? "-" : ma.firstDeltaMs).append('/')
                    .append(mb.firstDeltaMs < 0 ? "-" : mb.firstDeltaMs)
                    .append(" | ").append(seconds(ma.modelMillis)).append('/').append(seconds(mb.modelMillis))
                    .append(" | ").append(a.durationMillis / 1000.0).append('/').append(b.durationMillis / 1000.0)
                    .append(" | ").append(a.passed() ? "PASS" : "FAIL").append('/').append(b.passed() ? "PASS" : "FAIL")
                    .append(" | ").append(a.keyErrorsKept()).append('/').append(a.keyErrorsTotal())
                    .append(" : ").append(b.keyErrorsKept()).append('/').append(b.keyErrorsTotal()).append(" |\n");
        }
        out.append("\n三组分开看，不合成一个“谁更好”：\n\n");
        out.append("- 压缩收益：压缩 A ").append(compactionsA).append(" 次 / B ").append(compactionsB).append(" 次（B−A ")
                .append(compactionsB - compactionsA).append("）；峰值输入 token 合计 A ").append(peakA).append(" / B ").append(peakB)
                .append("；输入 token 合计 A ").append(inputA).append(" / B ").append(inputB).append("（B−A ").append(inputB - inputA)
                .append("）\n");
        out.append("- 缓存损失：");
        if (reportedA == 0 && reportedB == 0)
            out.append("接口没有报缓存字段（prompt_cache_hit_tokens / cached_tokens），缓存无法比较——前缀稳定的收益在这里看不出来\n");
        else out.append("缓存命中 token A ").append(hitA).append(" / B ").append(hitB).append("（B−A ").append(hitB - hitA)
                .append("），命中率 A ").append(percent(hitA, missA)).append(" / B ").append(percent(hitB, missB))
                .append("（只算报了缓存字段的请求：A ").append(reportedA).append(" 次 / B ").append(reportedB).append(" 次）\n");
        out.append("- 任务质量：通过 A ").append(passedA).append('/').append(cases).append(" / B ").append(passedB).append('/')
                .append(cases).append("；关键错误保留 A ").append(keptA).append('/').append(keyTotalA).append(" / B ").append(keptB)
                .append('/').append(keyTotalB).append("；A 过 B 不过：").append(regressions.isEmpty() ? "无" : String.join("、", regressions))
                .append("；A 不过 B 过：").append(fixes.isEmpty() ? "无" : String.join("、", fixes)).append("\n");
        if (trimmedA > 0 || trimmedB > 0)
            out.append("- [提示] microcompact 在这一组里清理过旧工具结果（A ").append(trimmedA).append(" 条 / B ").append(trimmedB)
                    .append(" 条）：它改的是持久会话，关掉开关不会恢复；microcompact 是单独的 C 变量，不该混进 A/B 对比里归因\n");
        out.append("- 读法：真实模型每次回答都有随机性，单次差异不能当成策略差异，每种配置用 `--repeat` 重复运行后再下结论；")
                .append("token 与缓存是机械量度，取舍的依据是任务质量（通过率、关键错误保留）。\n");
        return out.toString();
    }

    private static String cacheTokens(EvalTrace.Metrics m) {
        return m.cacheReportedRequests == 0 ? "未报" : String.valueOf(m.cacheHitTokens);
    }

    private static String cacheRatio(EvalTrace.Metrics m) {
        return m.cacheReportedRequests == 0 ? "-" : percent(m.cacheHitTokens, m.cacheMissTokens);
    }

    /** 命中率 = 命中 /（命中 + 未命中）；接口只报了命中数时按 100% 算不了，写“?” */
    private static String percent(long hit, long miss) {
        return hit + miss == 0 ? "?" : Math.round(1000.0 * hit / (hit + miss)) / 10.0 + "%";
    }

    private static String seconds(long millis, int count) {
        return count == 0 ? "-" : String.valueOf(Math.round(millis / 1000.0 / count * 10) / 10.0);
    }

    private static String seconds(long millis) {
        return String.valueOf(Math.round(millis / 100.0) / 10.0);
    }

    private static void appendChecks(StringBuilder out, String label, EvalEngine.Result result) {
        out.append("- ").append(label).append(": ").append(result.passed() ? "PASS" : "FAIL").append('\n');
        for (EvalEngine.Check check : result.checks) {
            out.append("  - ").append(check.pass ? "PASS" : "FAIL").append(' ')
                    .append(check.rule).append(": ").append(check.detail).append('\n');
        }
    }

    private static String json(List<Row> rows, Options options, String model, JsonObject probe) {
        JsonObject root = new JsonObject();
        root.addProperty("generatedAt", java.time.Instant.now().toString());
        root.addProperty("suite", suiteLabel(options));
        root.addProperty("model", model);
        root.add("probe", probe);
        int passed = 0;
        for (Row row : rows) if (passed(row)) passed++;
        root.addProperty("total", rows.size());
        root.addProperty("passed", passed);
        root.addProperty("successRate", rows.isEmpty() ? 0.0 : Math.round(10000.0 * passed / rows.size()) / 10000.0);
        root.addProperty("baseline", options.baseline == null ? null : options.baseline.toString());
        // 能力补齐 WP7：每一臂实际装上的上下文策略（子进程 init 事件报的；旧轨迹为空串）
        root.addProperty("contextStrategy", arms(rows, false));
        root.addProperty("contextStrategyB", arms(rows, true));
        JsonArray cases = new JsonArray();
        for (Row row : rows) {
            EvalEngine.Result current = row.b == null ? row.a : row.b;
            JsonObject item = new JsonObject();
            item.addProperty("id", row.evalCase.id);
            item.addProperty("category", row.evalCase.category);
            item.addProperty("contextStrategy", row.strategyA);
            if (row.b != null) item.addProperty("contextStrategyB", row.strategyB);
            // 关键错误保留：标了 keyError 的断言过了几条 / 共几条（B 臂另记一份）
            item.addProperty("keyErrorsKept", row.a.keyErrorsKept());
            item.addProperty("keyErrorsTotal", row.a.keyErrorsTotal());
            if (row.b != null) {
                item.addProperty("keyErrorsKeptB", row.b.keyErrorsKept());
                item.addProperty("keyErrorsTotalB", row.b.keyErrorsTotal());
            }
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
            // 以下为 2026-12-06 新增：当前结果（有 B 取 B）的结论、耗时与请求级观测；基线对比只读这几个键
            item.addProperty("passed", current.passed());
            item.addProperty("durationMs", current.durationMillis);
            item.addProperty("tokens", current.metrics.totalTokens());
            item.add("metrics", metricsJson(current.metrics));
            JsonArray checks = new JsonArray();
            for (EvalEngine.Check check : current.checks) {
                JsonObject c = new JsonObject();
                c.addProperty("rule", check.rule);
                c.addProperty("pass", check.pass);
                c.addProperty("detail", check.detail);
                checks.add(c);
            }
            item.add("checks", checks);
            // 技能金样例（W10）：属于哪个技能、这次有没有命中
            if (row.evalCase.category != null && row.evalCase.category.startsWith(SkillGoldenEval.CATEGORY_PREFIX)) {
                item.addProperty("skill", row.evalCase.category.substring(SkillGoldenEval.CATEGORY_PREFIX.length()));
                item.addProperty("skillHit", skillHit(current));
            }
            cases.add(item);
        }
        root.add("cases", cases);
        Map<String, int[]> skills = skillStats(rows);
        if (!skills.isEmpty()) {
            JsonArray skillArray = new JsonArray();
            for (Map.Entry<String, int[]> skill : skills.entrySet()) {
                JsonObject s = new JsonObject();
                s.addProperty("name", skill.getKey());
                s.addProperty("cases", skill.getValue()[0]);
                s.addProperty("hit", skill.getValue()[1]);
                s.addProperty("hitRate", skill.getValue()[0] == 0 ? 0.0
                        : Math.round(10000.0 * skill.getValue()[1] / skill.getValue()[0]) / 10000.0);
                skillArray.add(s);
            }
            root.add("skills", skillArray);
        }
        return new GsonBuilder().serializeNulls().create().toJson(root);
    }

    static boolean skillHit(EvalEngine.Result result) {
        for (EvalEngine.Check check : result.checks) if ("skill_hit".equals(check.rule)) return check.pass;
        return false;
    }

    private static JsonObject metricsJson(EvalTrace.Metrics m) {
        JsonObject o = new JsonObject();
        o.addProperty("requests", m.requests);
        o.addProperty("failedRequests", m.failedRequests);
        o.addProperty("inputTokens", m.inputTokens);
        o.addProperty("outputTokens", m.outputTokens);
        o.addProperty("usageEstimated", m.usageEstimated);
        o.addProperty("firstDeltaMs", m.firstDeltaMs);
        JsonObject finishes = new JsonObject();
        for (Map.Entry<String, Integer> entry : m.finishReasons.entrySet()) finishes.addProperty(entry.getKey(), entry.getValue());
        o.add("finishReasons", finishes);
        o.addProperty("verifiedBatches", m.verifiedBatches);
        o.addProperty("widestWave", m.widestWave);
        o.addProperty("maxParallelReads", m.maxParallelReads);
        o.addProperty("children", m.children.size());
        o.addProperty("peakChildren", m.peakChildren);
        o.addProperty("retries", m.retries);
        o.addProperty("lastRetry", m.lastRetry);
        o.addProperty("compactions", m.compactions);
        // 能力补齐 WP7：上下文策略对比要看的几样
        o.addProperty("peakInputTokens", m.peakInputTokens);
        o.addProperty("modelMillis", m.modelMillis);
        o.addProperty("cacheHitTokens", m.cacheHitTokens);
        o.addProperty("cacheMissTokens", m.cacheMissTokens);
        o.addProperty("cacheReportedRequests", m.cacheReportedRequests);
        o.addProperty("microcompactCleaned", m.microcompactCleaned);
        // 能力补齐 WP8：子 Agent 的请求和 token（观察小任务有没有被过度拆分）
        o.addProperty("childRequests", m.childRequests);
        o.addProperty("childInputTokens", m.childInputTokens);
        o.addProperty("childOutputTokens", m.childOutputTokens);
        o.addProperty("childTokenPercent", m.childTokenPercent());
        return o;
    }

    /** 只取对比要用的键：passed / durationMs / tokens（旧版 results.json 没有它们时按“没有基线”处理） */
    private static Map<String, JsonObject> loadBaseline(Path file) throws IOException {
        JsonObject root = new JsonParser().parseString(
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
        Map<String, JsonObject> out = new LinkedHashMap<String, JsonObject>();
        if (!root.has("cases") || !root.get("cases").isJsonArray()) return out;
        for (JsonElement element : root.getAsJsonArray("cases")) {
            if (!element.isJsonObject()) continue;
            JsonObject item = element.getAsJsonObject();
            String id = item.has("id") ? item.get("id").getAsString() : "";
            if (id.isEmpty() || !item.has("passed") || !item.has("durationMs") || !item.has("tokens")) continue;
            JsonObject kept = new JsonObject();
            kept.addProperty("passed", item.get("passed").getAsBoolean());
            kept.addProperty("durationMs", item.get("durationMs").getAsLong());
            kept.addProperty("tokens", item.get("tokens").getAsLong());
            out.put(id, kept);
        }
        return out;
    }

    private static final class Row {
        final EvalCase evalCase;
        final EvalEngine.Result a, b;
        final Path traceA, traceB;
        /** 上一次 results.json 里同 id 的结论（没有基线时为 null） */
        final JsonObject baseline;
        /** A / B 臂子进程 init 事件报的实际上下文策略名（旧轨迹为空串） */
        final String strategyA, strategyB;
        Row(EvalCase evalCase, EvalEngine.Result a, EvalEngine.Result b, Path traceA, Path traceB, JsonObject baseline,
            String strategyA, String strategyB) {
            this.evalCase = evalCase;
            this.a = a;
            this.b = b;
            this.traceA = traceA;
            this.traceB = traceB;
            this.baseline = baseline;
            this.strategyA = strategyA;
            this.strategyB = strategyB;
        }
    }

    static final class Options {
        Path suite = Paths.get("evals/core");
        /** 用户给的套件名（报告里写它，不写 jar 里解压出来的临时目录） */
        Path suiteName = suite;
        /** 技能金样例（eval skill）：技能目录的根（下面是 &lt;技能名&gt;/ 或 skills/&lt;技能名&gt;/）；null = 当前目录的 skills/ 与 jar 同目录的 skills/ */
        Path skillsRoot;
        /** 报告里写的套件名（技能金样例写成 skill:<名>，不是路径，所以不走 suiteName） */
        String suiteLabel;
        Path traceA;
        Path traceB;
        Path out = Paths.get("eval-report");
        Path baseline;
        boolean help;
        boolean run;
        boolean probe;
        int timeoutMinutes = 30;
        final List<String> configOverrides = new ArrayList<String>();
        /**
         * PASS / FAIL、报告位置、技能命中率打在哪（2026-12-09 审计 P1 #20）。命令行 = 标准输出；
         * 界面的 /skill-eval 在自己的进程里跑，传一个自己的流进来——以前靠换掉全局的 System.out / System.err 来截，
         * 评测跑几分钟，这期间整个界面进程别的线程的输出都被截走，两次评测并发还会把全局流还原成对方的缓冲区
         */
        java.io.PrintStream console = System.out;

        static Options parse(String[] args) {
            Options options = new Options();
            // 环境变量里的覆盖项排在命令行前面：两边都写了的，命令行的赢（与 minion -p 同一个口径）
            options.configOverrides.addAll(ConfigOverrides.fromEnv(System.getenv()));
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--help".equals(arg) || "-h".equals(arg)) options.help = true;
                else if ("--suite".equals(arg)) options.suite = Paths.get(value(args, ++i, arg));
                else if ("--trace-a".equals(arg)) options.traceA = Paths.get(value(args, ++i, arg));
                else if ("--trace-b".equals(arg)) options.traceB = Paths.get(value(args, ++i, arg));
                else if ("--out".equals(arg)) options.out = Paths.get(value(args, ++i, arg));
                else if ("--run".equals(arg)) options.run = true;
                else if ("--probe".equals(arg)) options.probe = true;
                else if ("--baseline".equals(arg)) options.baseline = Paths.get(value(args, ++i, arg));
                else if ("--skills-root".equals(arg)) options.skillsRoot = Paths.get(value(args, ++i, arg));
                else if ("--config".equals(arg)) options.configOverrides.add(value(args, ++i, arg));
                else if ("--timeout-minutes".equals(arg)) {
                    try { options.timeoutMinutes = Integer.parseInt(value(args, ++i, arg)); }
                    catch (NumberFormatException invalid) { throw new IllegalArgumentException("--timeout-minutes 的值无效: " + arg); }
                    if (options.timeoutMinutes <= 0) throw new IllegalArgumentException("--timeout-minutes 必须大于 0");
                } else throw new IllegalArgumentException("未知参数: " + arg);
            }
            if (!options.help && !options.run && options.traceA == null) throw new IllegalArgumentException("缺少 --trace-a 或 --run");
            if (options.probe && !options.run) throw new IllegalArgumentException("--probe 需要同时给 --run");
            ConfigOverrides.check(options.configOverrides);   // 只校验 key=value 写法；真正的覆盖发生在子进程里
            return options;
        }

        private static String value(String[] args, int at, String flag) {
            if (at >= args.length) throw new IllegalArgumentException(flag + " 缺少值");
            return args[at];
        }
    }

    private static final class RunOutput{
        final Path traces;final Map<String,Path> fixtures;
        RunOutput(Path traces,Map<String,Path> fixtures){this.traces=traces;this.fixtures=fixtures;}
    }
}
