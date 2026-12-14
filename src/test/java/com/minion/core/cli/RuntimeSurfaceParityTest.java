package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.config.Config;
import com.minion.core.llm.SideQuery;
import com.minion.core.security.ReadStateStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * GUI / CLI / SDK 运行面一致性（2026-12-13 WP2）的装配契约：
 * <ul>
 *   <li>两个装配方走同一份 RuntimeFeatureSettings，不再各自给会话字段直接赋值；</li>
 *   <li>真实入口（HeadlessRunner）跑一次：配置真的写到了会话上、技能的 paths 条件激活与嵌套发现在无界面同样生效；</li>
 *   <li>有意保留的差异（固定安全子集、Config 工具受 --allowedTools 约束、--bare 零扩展）写死在这里，
 *       改动它们的人必须同时改运行面能力矩阵文档。</li>
 * </ul>
 */
public class RuntimeSurfaceParityTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String REGULAR = "常规技能说明，始终在清单里", DOCS = "只在改文档时才该出现的技能说明",
            NESTED = "嵌在子目录里的技能说明";

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static MockResponse sse(JsonObject delta, String finish) {
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static MockResponse toolCall(String id, String name, String arguments) {
        JsonObject call = new JsonObject();
        call.addProperty("index", 0);
        call.addProperty("id", id);
        call.addProperty("type", "function");
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        call.add("function", function);
        JsonArray calls = new JsonArray();
        calls.add(call);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        return sse(delta, "tool_calls");
    }

    /** 本地假模型：每次请求读下一个文件（参数依次给出），读完后收尾。记下每次请求的正文 */
    private static MockWebServer scriptedModel(List<String> bodies, String... reads) {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            volatile int requests;
            @Override public MockResponse dispatch(RecordedRequest request) {
                bodies.add(request.getBody().readUtf8());
                int n = ++requests;
                if (n <= reads.length) return toolCall("call-" + n, "Read", "{\"path\":\"" + reads[n - 1] + "\"}");
                JsonObject delta = new JsonObject();
                delta.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
                return sse(delta, "stop");
            }
        });
        try { server.start(); } catch (IOException e) { throw new IllegalStateException(e); }
        return server;
    }

    /** 失败时给排查用的片段：needle 每次出现前后各几十个字符 */
    private static String snippets(String text, String needle) {
        StringBuilder sb = new StringBuilder();
        for (int at = text.indexOf(needle); at >= 0 && sb.length() < 600; at = text.indexOf(needle, at + needle.length()))
            sb.append(" ‹").append(text.substring(Math.max(0, at - 70), Math.min(text.length(), at + 50))).append("›");
        return sb.length() == 0 ? "（正文里没有「" + needle + "」）" : sb.toString();
    }

    private static int run(String[] argv, Path home) throws Exception {
        return new HeadlessRunner(MinionCli.parse(argv), home,
                new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true)).run();
    }

    /** home 当 jar 目录：配置 + 指向假模型的 model.json */
    private Path home(String modelUrl) throws IOException {
        Path home = tmp.newFolder("home").toPath();
        write(home.resolve("config.properties"), "model.thinking=false\n");
        write(home.resolve("model.json"), "{\"models\":[{\"displayName\":\"一致性\",\"url\":\"" + modelUrl
                + "\",\"apiKey\":\"test\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"一致性\",\"defaultModelName\":\"一致性\"}");
        return home;
    }

    /**
     * 工作区：一个常规技能、一个带 paths 的条件技能、一个嵌在深层子目录里的技能。
     * 嵌套的放在第 8 层：项目技能扫描只走到第 6 层（SkillSet.MAX_SCAN_DEPTH），它只能靠触碰其目录下的文件被向上发现
     */
    private Path workspace() throws IOException {
        Path work = tmp.newFolder("ws").toPath();
        write(work.resolve("skills/regular/SKILL.md"),
                "---\nname: regular\ndescription: " + REGULAR + "\n---\n正文\n");
        write(work.resolve("skills/docs-guide/SKILL.md"),
                "---\nname: docs-guide\ndescription: " + DOCS + "\npaths:\n  - 'docs/**'\n---\n正文\n");
        write(work.resolve("deep/a/b/c/d/.minion/skills/nested/SKILL.md"),
                "---\nname: nested\ndescription: " + NESTED + "\n---\n正文\n");
        write(work.resolve("docs/spec.md"), "# 规格\n内容\n");
        write(work.resolve("deep/a/b/c/d/src/A.java"), "class A {}\n");
        write(work.resolve("project.md"), "# 项目\n");
        return work;
    }

    /**
     * 真实入口：-p 模式跑一次。以前无界面把带 paths 的条件技能也常驻清单、不建激活器（嵌套技能发现不了），
     * 配置也只应用了六项。现在：条件技能起初不在清单里，读到匹配文件后才激活并提示；嵌套技能在触碰其目录下的文件后被发现；
     * --config 给的运行时设置真的写到了会话上。
     */
    @Test public void headlessRunAppliesRuntimeSettingsAndPathSkillActivation() throws Exception {
        List<String> bodies = new ArrayList<String>();
        MockWebServer server = scriptedModel(bodies, "docs/spec.md", "deep/a/b/c/d/src/A.java");
        String previousDir = System.getProperty("user.dir");
        long sideBudget = SideQuery.rateLimitBudgetMs();
        try {
            Path work = workspace();
            Path home = home(server.url("/chat/completions").toString());
            System.setProperty("user.dir", work.toString());
            int exit = run(new String[]{"-p", "读两个文件", "--output-format", "json", "--permission-mode", "bypassPermissions",
                    "--config", "sidequery.rateLimitBudgetMs=7777"}, home);
            assertEquals(0, exit);
            assertEquals(3, bodies.size());
            String first = bodies.get(0), second = bodies.get(1), third = bodies.get(2);
            assertTrue("常规技能一直在清单里", first.contains(REGULAR));
            assertFalse("带 paths 的条件技能不该常驻清单", first.contains(DOCS));
            assertFalse("嵌套技能在触碰之前不该出现", first.contains(NESTED));
            assertTrue("读到匹配文件后激活并提示: " + second, second.contains("[技能激活]") && second.contains("docs-guide"));
            assertFalse("没触碰子目录之前嵌套技能不出现", second.contains(NESTED));
            assertTrue("触碰子目录下的文件后发现嵌套技能: " + third, third.contains("[技能激活]") && third.contains("nested"));
            assertEquals("--config 的运行时设置写到了会话上", 7777L, SideQuery.rateLimitBudgetMs());
        } finally {
            System.setProperty("user.dir", previousDir);
            SideQuery.configureRateLimitRetry(com.minion.core.agent.RetryPolicy.transientErrors(), sideBudget);
            server.shutdown();
        }
    }

    /**
     * 上下文管理器上的设置（这里拿工具结果预算作代表）：模型连读 7 次同一个长文件，第 8 次请求里最早的那个工具结果
     * 被折叠（保护窗是最近 12 条消息）。以前无界面不应用 toolResults.budget.*，原文照发。
     */
    @Test public void headlessRunAppliesTheContextSettings() throws Exception {
        List<String> bodies = new ArrayList<String>();
        // 七个各不相同的文件：Read 的 CC 语义会把同一文件的重复读取换成存根，同一个文件读七次量不出预算
        String[] reads = {"big0.txt", "big1.txt", "big2.txt", "big3.txt", "big4.txt", "big5.txt", "big6.txt"};
        MockWebServer server = scriptedModel(bodies, reads);
        String previousDir = System.getProperty("user.dir");
        try {
            Path work = tmp.newFolder("ws-budget").toPath();
            for (int f = 0; f < reads.length; f++) {
                StringBuilder big = new StringBuilder("文件 " + f + "\n");
                for (int i = 0; i < 40; i++)
                    big.append(f).append(" 第 ").append(i).append(" 行：").append("内容内容内容内容内容内容内容内容内容内容内容内容内容").append('\n');
                big.append("END-OF-BIG-FILE\n");
                write(work.resolve(reads[f]), big.toString());
            }
            write(work.resolve("project.md"), "# 项目\n");
            Path home = home(server.url("/chat/completions").toString());
            System.setProperty("user.dir", work.toString());
            // context.preservePrefixCache 出厂为 true，开着时工具结果预算不生效（两者的目的相反，见 config.properties 的说明），
            // 所以这里显式关掉它——这也是 WP7 要让 doctor 说清楚的那个「假开启」
            assertEquals(0, run(new String[]{"-p", "读七次", "--output-format", "json", "--permission-mode", "bypassPermissions",
                    "--config", "context.preservePrefixCache=false",
                    "--config", "toolResults.budget.enabled=true", "--config", "toolResults.budget.chars=700"}, home));
            assertEquals(8, bodies.size());
            assertFalse("保护窗（最近 12 条）内的结果不折叠", bodies.get(6).contains("旧工具结果超预算已折叠"));
            assertTrue("第 8 次请求：最早的工具结果应按预算折叠" + snippets(bodies.get(7), "超预算已折叠"),
                    bodies.get(7).contains("旧工具结果超预算已折叠"));
        } finally {
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    /** --bare 零扩展：不装技能、不做条件激活、不加载项目指令 */
    @Test public void bareModeStaysBare() throws Exception {
        List<String> bodies = new ArrayList<String>();
        MockWebServer server = scriptedModel(bodies, "docs/spec.md", "deep/a/b/c/d/src/A.java");
        String previousDir = System.getProperty("user.dir");
        try {
            Path work = workspace();
            Path home = home(server.url("/chat/completions").toString());
            System.setProperty("user.dir", work.toString());
            assertEquals(0, run(new String[]{"-p", "极简", "--output-format", "json", "--bare"}, home));
            for (String body : bodies) {
                assertFalse(body, body.contains(REGULAR) || body.contains(DOCS) || body.contains(NESTED)
                        || body.contains("[技能激活]"));
            }
        } finally {
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    /** 无界面的工具面是固定安全子集 + Config 只读视图；团队、LSP、Office、WebFetch 这些只在界面。改这个清单要同时改能力矩阵文档 */
    @Test public void headlessToolSurfaceIsTheFixedSafeSubsetPlusConfig() throws IOException {
        Config config = Config.load(tmp.newFolder().toPath());
        Workspace workspace = new Workspace(tmp.newFolder().toPath().toString());
        ToolRegistry all = HeadlessRunner.withConfigTool(
                HeadlessRunner.newRegistry(workspace, config, new ReadStateStore(), null, null), config, null);
        List<String> names = new ArrayList<String>();
        for (Tool tool : all.all()) names.add(tool.name());
        java.util.Collections.sort(names);
        String expected = String.join(",", "ApplyPatch", "Bash", "Config", "Edit", "Files", "Git", "Glob", "Grep",
                "MultiEdit", "NotebookEdit", "Read", "StructuredOutput", "Write");
        assertEquals(expected, String.join(",", names));
        // --allowedTools：Config 与别的工具同一个口径（按去空白的名字比）
        assertTrue(HeadlessRunner.toolAllowed("Config", Arrays.asList("Read", " Config ")));
        assertFalse(HeadlessRunner.toolAllowed("Config", Arrays.asList("Read")));
        assertTrue(HeadlessRunner.toolAllowed("Config", null));
        List<String> only = new ArrayList<String>();
        for (Tool tool : HeadlessRunner.withConfigTool(HeadlessRunner.newRegistry(workspace, config,
                new ReadStateStore(), Arrays.asList("Read"), null), config, Arrays.asList("Read")).all())
            only.add(tool.name());
        assertEquals("[Read]", only.toString());
    }

    /** 两个装配方都走 RuntimeFeatureSettings，不再各自给会话字段直接赋值（否则两个运行面会再次分叉） */
    @Test public void bothAssemblersGoThroughTheSharedRuntimeSettings() throws IOException {
        String[] forbidden = {"llmAutoContinue", "llmEscalatedMaxTokens", "llmMaxContinueRecovery", "budgetEnabled",
                "toolsParallelMetadataDriven", "coordinatorMode", "childConcurrency", "childWorktreeSelfTest",
                "childMaxTokensPerRun", "admissionEnabled", "childReadLockWaitMs", "childPermissionBubble",
                "childTranscriptSnapshotEvery", "sessionMemoryCompactEnabled", "toolSummaryEnabled", "microcompactEnabled",
                "microcompactIdleMinutes", "compactRestoreEnabled", "costTrackingEnabled", "cacheBreakDetectEnabled",
                "resumeOnChildReturn"};
        String[][] files = {
                {"gui", "src/main/java/com/minion/gui/session/RuntimeConfigurer.java", "RuntimeFeatureSettings.from(",
                        "\\w+\\.apply\\(loop\\);", "\\w+\\.applyContext\\(loop\\.contextManager\\(\\)\\);"},
                {"headless", "src/main/java/com/minion/core/cli/HeadlessRunner.java", "RuntimeFeatureSettings.forHeadless(",
                        "\\w+\\.apply\\(loop\\);", "\\w+\\.applyContext\\(context\\);"}};
        for (String[] file : files) {
            String source = new String(Files.readAllBytes(java.nio.file.Paths.get(file[1])), StandardCharsets.UTF_8);
            assertTrue(file[0] + " 要经 RuntimeFeatureSettings 装配会话", source.contains(file[2]));
            assertTrue(file[0] + " 要把设置写到会话上", source.matches("(?s).*" + file[3] + ".*"));
            assertTrue(file[0] + " 要把设置写到上下文管理器上", source.matches("(?s).*" + file[4] + ".*"));
            for (String field : forbidden)
                assertFalse(file[0] + " 不该再直接给 loop." + field + " 赋值",
                        source.matches("(?s).*loop\\." + field + "\\s*=[^=].*"));
            for (String call : new String[]{"setSchemaRouterEnabled(", "setChildRoundLimit(", "setEpisodeMemoryEnabled(",
                    "setLlmRecallEnabled(", "configureLlmRecall(", "CheckpointStore.retain(", "setPreservePrefixCache(",
                    "configureRateLimitRetry(", "configureNoProgressReminder(", "setParentResumeRequester("})
                assertFalse(file[0] + " 不该再直接调 " + call, source.contains(call));
        }
    }
}
