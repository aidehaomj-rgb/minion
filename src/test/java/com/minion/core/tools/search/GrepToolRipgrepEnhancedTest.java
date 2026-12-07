package com.minion.core.tools.search;

import com.google.gson.JsonParser;
import com.minion.core.tools.GrepTool;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W2：GrepTool 的增强参数（glob / type / output_mode / context / offset / head_limit）与 multiline
 * 全部真实走随包 rg.exe，输出与 Java 回退一致；rg 进程挂进 Job、结束后释放。
 * 用随包 vendored 二进制（offline-package/ripgrep/rg.exe），不存在时 Assume 跳过。
 */
public class GrepToolRipgrepEnhancedTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final Path VENDORED = Paths.get("offline-package/ripgrep/rg.exe").toAbsolutePath();
    private Path ws;
    private Workspace workspace;
    private Path dumpDir;
    private Process rgUsed;

    @Before
    public void setup() throws Exception {
        Assume.assumeTrue("vendored rg.exe 不存在，跳过旁路测试", Files.isRegularFile(VENDORED));
        RipgrepSidecar.overrideForTests(VENDORED.toString());
        ws = tmp.newFolder("ws").toPath();
        workspace = new Workspace(ws.toString());
        write(".gitignore", "ignored/\n");
        write("alpha.java", "class A {\n    int needle = 1;\n}\n");
        write("beta.py", "needle one\nneedle two\n");
        write("notes.md", "l1\nl2\nNEEDLE l3\nl4\nl5\nl6\nneedle l7\nl8\n");
        write("sub/gamma.tsx", "needle\n");
        write("sub/delta.java", "nothing here\n");
        write("ignored/x.txt", "needle\n");
        write("multi.txt", "start\nfoo\nbar\nend\n");
    }

    @After
    public void teardown() {
        RipgrepSidecar.overrideForTests(null);
    }

    private void write(String rel, String content) throws Exception {
        Path p = ws.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 跑一次 Grep，并记下它有没有真的启动 rg */
    private ToolResult grep(String json) throws Exception {
        RipgrepSidecar.lastLaunchedForTests = null;
        rgUsed = null;
        ToolResult result = new GrepTool(workspace, null, dumpDir == null ? null : dumpDir.toString(), null)
                .execute(JsonParser.parseString(json).getAsJsonObject());
        rgUsed = RipgrepSidecar.lastLaunchedForTests;
        return result;
    }

    private void assertRanRipgrep(String what) {
        assertNotNull(what + "：应当真实启动 rg.exe，而不是退回 Java 遍历", rgUsed);
    }

    private static List<String> lines(String output) {
        List<String> out = new ArrayList<String>();
        for (String line : output.split("\n")) if (!line.trim().isEmpty()) out.add(line);
        return out;
    }

    private static List<String> sortedLines(String output) {
        List<String> out = lines(output);
        Collections.sort(out);
        return out;
    }

    @Test
    public void globAndTypeReachRipgrep() throws Exception {
        ToolResult byGlob = grep("{\"pattern\":\"needle\",\"glob\":\"*.java,*.py\"}");
        assertRanRipgrep("glob");
        assertTrue(byGlob.output, byGlob.ok);
        assertTrue(byGlob.output, byGlob.output.contains("alpha.java:2: int needle = 1;")
                && byGlob.output.contains("beta.py:1: needle one"));
        assertFalse(byGlob.output, byGlob.output.contains("notes.md") || byGlob.output.contains("gamma.tsx"));

        ToolResult byType = grep("{\"pattern\":\"needle\",\"type\":\"ts\"}");
        assertRanRipgrep("type");
        assertTrue(byType.output, byType.output.contains("sub/gamma.tsx:1: needle") && !byType.output.contains("beta.py"));

        ToolResult excluded = grep("{\"pattern\":\"needle\",\"glob\":\"!*.md,!*.py,!*.java,!*.txt\"}");
        assertRanRipgrep("! 开头的排除 glob");
        assertTrue(excluded.output, excluded.output.contains("sub/gamma.tsx:1: needle") && !excluded.output.contains("notes.md"));

        ToolResult inSub = grep("{\"pattern\":\"needle\",\"glob\":\"sub/**\",\"output_mode\":\"count\"}");
        assertRanRipgrep("带目录的 glob");
        assertEquals(Arrays.asList("sub/gamma.tsx:1"), lines(inSub.output));
    }

    @Test
    public void filesWithMatchesAndCountReachRipgrep() throws Exception {
        ToolResult files = grep("{\"pattern\":\"needle\",\"output_mode\":\"files_with_matches\"}");
        assertRanRipgrep("files_with_matches");
        assertTrue(files.output, files.ok);
        assertEquals(Arrays.asList("alpha.java", "beta.py", "notes.md", "sub/gamma.tsx"), lines(files.output));

        ToolResult count = grep("{\"pattern\":\"needle\",\"output_mode\":\"count\"}");
        assertRanRipgrep("count");
        assertEquals(Arrays.asList("alpha.java:1", "beta.py:2", "notes.md:1", "sub/gamma.tsx:1"), lines(count.output));

        ToolResult paged = grep("{\"pattern\":\"needle\",\"output_mode\":\"count\",\"offset\":1}");
        assertTrue(paged.output, paged.output.startsWith("beta.py:2\nnotes.md:1\nsub/gamma.tsx:1"));
        assertTrue(paged.output, paged.output.contains("共 4 条") && paged.output.contains("已跳过前 1 条"));
    }

    @Test
    public void contextLinesComeThroughRipgrepInFileOrderAndMatchJavaFallback() throws Exception {
        ToolResult viaRipgrep = grep("{\"pattern\":\"needle\",\"context\":2}");
        assertRanRipgrep("context");
        assertTrue(viaRipgrep.output, viaRipgrep.ok);
        // 上下文行沿用既有格式「文件:行号-」，按文件顺序，命中行永远是「:」
        assertEquals(Arrays.asList(
                "alpha.java:1- class A {", "alpha.java:2: int needle = 1;", "alpha.java:3- }",
                "beta.py:1: needle one", "beta.py:2: needle two",
                "notes.md:5- l5", "notes.md:6- l6", "notes.md:7: needle l7", "notes.md:8- l8",
                "sub/gamma.tsx:1: needle"),
                lines(viaRipgrep.output));

        RipgrepSidecar.overrideForTests("");
        ToolResult viaJava = grep("{\"pattern\":\"needle\",\"context\":2}");
        assertNull("Java 回退不该启动 rg", rgUsed);
        assertEquals("上下文行的内容与格式应当一致", sortedLines(viaJava.output), sortedLines(viaRipgrep.output));
    }

    @Test
    public void offsetAndHeadLimitPageTheRipgrepStream() throws Exception {
        dumpDir = ws.resolve("dumpdir");
        ToolResult first = grep("{\"pattern\":\"needle\",\"head_limit\":1}");
        assertRanRipgrep("head_limit");
        assertTrue(first.output, first.ok);
        assertTrue(first.output, first.output.startsWith("alpha.java:2: int needle = 1;\n"));
        assertTrue(first.output, first.output.contains("共 5 条") && first.output.contains("完整结果已保存到"));
        Path[] dumps = dumpDir.toFile().listFiles() == null ? new Path[0]
                : Arrays.stream(dumpDir.toFile().listFiles()).map(java.io.File::toPath).toArray(Path[]::new);
        assertEquals("超出显示层的全量结果落成一份文件", 1, dumps.length);
        String full = new String(Files.readAllBytes(dumps[0]), StandardCharsets.UTF_8);
        assertTrue(full, full.contains("beta.py:2: needle two") && full.contains("sub/gamma.tsx:1: needle"));

        ToolResult second = grep("{\"pattern\":\"needle\",\"head_limit\":1,\"offset\":1}");
        assertTrue(second.output, second.output.startsWith("beta.py:1: needle one\n")
                && second.output.contains("已跳过前 1 条"));
        assertFalse(second.output, second.output.contains("alpha.java"));
    }

    @Test
    public void multilineRunsOnRipgrepAndIsRefusedWithoutIt() throws Exception {
        ToolResult across = grep("{\"pattern\":\"foo\\nbar\",\"multiline\":true}");
        assertRanRipgrep("multiline");
        assertTrue(across.output, across.ok);
        assertEquals(Arrays.asList("multi.txt:2: foo", "multi.txt:3: bar"), lines(across.output));

        RipgrepSidecar.overrideForTests("");
        ToolResult without = grep("{\"pattern\":\"foo\\nbar\",\"multiline\":true}");
        assertNull(without.output, rgUsed);
        assertFalse("没有 rg 时不能悄悄按行匹配", without.ok);
        assertTrue(without.output, without.output.contains("不支持") && without.output.contains("multiline"));
    }

    /** 同一组参数：rg 路径与 Java 回退路径的输出逐行相同（不配落盘目录，截断提示也就完全一致） */
    @Test
    public void ripgrepAndJavaFallbackAgreeOnEveryEnhancedCombination() throws Exception {
        String[] cases = {
                "{\"pattern\":\"needle\",\"glob\":\"*.md\",\"context\":1}",
                "{\"pattern\":\"needle\",\"type\":\"py,java\",\"output_mode\":\"count\"}",
                "{\"pattern\":\"needle\",\"output_mode\":\"files_with_matches\",\"offset\":1}",
                "{\"pattern\":\"needle\",\"context\":2,\"head_limit\":3}",
                "{\"pattern\":\"needle\",\"context\":1,\"offset\":2,\"head_limit\":2}",
                "{\"pattern\":\"NEEDLE\",\"ignoreCase\":true,\"context\":1}",
                "{\"pattern\":\"needle\",\"glob\":\"sub/**\",\"output_mode\":\"count\"}",
                "{\"pattern\":\"needle\",\"glob\":\"!*.md,!*.py\",\"context\":1,\"maxResults\":2}",
        };
        for (String c : cases) {
            ToolResult viaRipgrep = grep(c);
            assertRanRipgrep(c);
            RipgrepSidecar.overrideForTests("");
            ToolResult viaJava = grep(c);
            assertNull("Java 回退不该再启动 rg: " + c, rgUsed);
            RipgrepSidecar.overrideForTests(VENDORED.toString());
            assertTrue(c + " -> " + viaRipgrep.output, viaRipgrep.ok && viaJava.ok);
            assertEquals(c, sortedLines(viaJava.output), sortedLines(viaRipgrep.output));
        }
    }

    /** 正文里出现 "12:30:45" 这类片段时，旧的正则解析会把路径认错；rg -0 之后路径 / 行号 / 正文边界固定 */
    @Test
    public void colonsInsideContentDoNotConfuseTheParserAndLongLinesAreCut() throws Exception {
        write("clock.log", "quiet\n2026-12-07 12:30:45 needle logged\n");
        StringBuilder huge = new StringBuilder("needle ");
        for (int i = 0; i < 3000; i++) huge.append('x');
        write("big.txt", huge + "\n");
        ToolResult r = grep("{\"pattern\":\"needle\",\"glob\":\"*.txt,*.log\",\"context\":1}");
        assertRanRipgrep("-0 解析");
        assertTrue(r.output, r.output.contains("clock.log:1- quiet\nclock.log:2: 2026-12-07 12:30:45 needle logged"));
        assertTrue(r.output, r.output.contains("big.txt:1: needle xxxxxxxxxx") && r.output.contains("..."));
        for (String line : lines(r.output))
            assertTrue("单行应当截断到 1000 字符: " + line.length(), line.length() <= 1000 + "...".length() + "big.txt:1- ".length());
    }

    @Test
    public void ripgrepProcessIsTrackedWhileRunningAndReleasedAfterwards() throws Exception {
        Assume.assumeTrue("Job Object 跟踪只在 Windows 上有", isWindows());
        // 探测宿主是否允许嵌套 Job。要用长驻进程：JVM 里第一次 track() 要先加载 JNA（约 300ms），
        // 瞬间退出的进程等它去挂 Job 时已经结束，会误判成“宿主不允许”
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java.exe");
        Process probe = new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
                RipgrepProcessGuardTest.SlowProcess.class.getName(), "30000").start();
        boolean hostAllowsJobs = ProcessCleanup.track(probe);
        ProcessCleanup.release(probe);
        probe.waitFor(5, TimeUnit.SECONDS);
        Assume.assumeTrue("宿主禁止嵌套 Job，跳过跟踪断言", hostAllowsJobs);

        // rg 不给路径时从 stdin 读：stdin 管道不关它就一直等，正好用来看“运行中”的状态
        RipgrepSidecar.Guard guard = RipgrepSidecar.startGuarded(
                new ProcessBuilder(VENDORED.toString(), "needle"), "Grep");
        java.util.Set<Integer> family;
        try {
            Process running = guard.process();
            assertTrue("运行中的 rg 应当挂在 Job 里", ProcessCleanup.isTracked(running));
            assertTrue("Job 里至少有 rg 自己", ProcessCleanup.activeProcessCount(running) >= 1);
            // rg 是控制台程序：启动时会带一个 conhost 子进程，track() 把它一并收养进 Job（关 Job 时一起收掉，不留孤儿）
            family = ProcessCleanup.descendantPids(running);
            assertTrue("rg 的 conhost 子进程应被收养进 Job: " + family, family.isEmpty()
                    || ProcessCleanup.activeProcessCount(running) >= 1 + family.size());
        } finally {
            guard.close();
        }
        assertFalse("close 之后 Job 已释放", ProcessCleanup.isTracked(guard.process()));
        assertTrue("close 之后进程已退出", guard.process().waitFor(5, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (int pid : family) {
            while (ProcessCleanup.isAlive(pid) && System.nanoTime() < deadline) Thread.sleep(20);
            assertFalse("conhost 不应成为孤儿进程: pid " + pid, ProcessCleanup.isAlive(pid));
        }

        // 正常搜索跑完：进程退出、Job 释放，不留句柄
        grep("{\"pattern\":\"needle\",\"context\":1}");
        assertRanRipgrep("正常搜索");
        assertFalse("搜索结束后 rg 进程应当已退出", rgUsed.isAlive());
        assertFalse("搜索结束后 Job 应当已释放", ProcessCleanup.isTracked(rgUsed));
        assertEquals(-1, ProcessCleanup.activeProcessCount(rgUsed));
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    }
}
