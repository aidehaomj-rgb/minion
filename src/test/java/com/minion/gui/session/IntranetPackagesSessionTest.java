package com.minion.gui.session;

import com.minion.core.agent.AgentDefinitions;
import com.minion.core.agent.AgentLoop;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpStore;
import com.minion.core.plugins.GoldenPlugin;
import com.minion.core.plugins.IntranetPackagesTest;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP19：三个内网插件包经真实 {@code SessionManager} 走一遍「离线包导入 → 清单 → 批准材料 → 批准 → health → 重载 →
 * 只读脚本的行为」（开发说明 WP19 第 1、4 条里这台机器上做得成的部分）。
 * 三个包在 {@code plugins/} 下（没入库的用户文件），只在有它的开发机上跑；脚本只在临时工作区里跑：
 * 只读的那几个（Git 变更摘要、发布前巡检、环境检查）和「工作区没有 pom.xml」这一条失败路径——Maven 构建本身不在这里跑。
 * 「带假凭据的 Git 仓库」里的凭据是编的占位值，不是真秘密；巡检脚本只报路径、不报正文，这里就是验它。
 */
public class IntranetPackagesSessionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String OFFICE = "intranet-office-workflows", AUDIT = "intranet-repo-audit", TOOLKIT = "offline-java-toolkit";
    private static final String[] PACKAGES = {OFFICE, AUDIT, TOOLKIT};
    private static final String SUMMARY = "plugin_intranet_repo_audit_git_change_summary",
            RELEASE_AUDIT = "plugin_intranet_repo_audit_release_audit", RUNTIME_CHECK = "plugin_offline_java_toolkit_runtime_check",
            MVN_TEST = "plugin_offline_java_toolkit_mvn_test";
    private static final String[] ALL_TOOLS = {SUMMARY, RELEASE_AUDIT, RUNTIME_CHECK, MVN_TEST,
            "plugin_offline_java_toolkit_mvn_compile", "plugin_offline_java_toolkit_mvn_package"};
    /** 编的假凭据：巡检脚本的输出里只能出现文件路径，不能出现它 */
    private static final String FAKE_SECRET = "FAKE-SECRET-VALUE-4b2c";

    /** 确认桩：工具调用的确认一律放行；可执行能力的审批按开关走 */
    private static final class ScriptedConfirmUi implements ConfirmUi {
        volatile Decision pluginDecision = Decision.REJECT;
        @Override public Decision ask(String message) {
            return message.startsWith("插件可执行能力批准") ? pluginDecision : Decision.APPROVE;
        }
    }

    private static final class Manager extends SessionManager {
        final FakeLlmClient llm = new FakeLlmClient();
        Manager(ConfirmUi confirmUi, Config config, Path jar, WorkspaceManager ws, McpManager mcp) {
            super(confirmUi, config, jar, ws, ModelManager.load(jar), new ArrayList<Skill>(), null, mcp);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return llm; }
    }

    private Path tmpFolder(String name) throws Exception {
        return Files.createDirectories(tmp.getRoot().toPath().resolve(name));
    }

    /** 在 dir 下跑一条命令（等它结束；出错时把输出带进断言） */
    private static void run(Path dir, String... command) throws Exception {
        List<String> line = new ArrayList<String>();
        for (String part : command) line.add(part);
        Process process = new ProcessBuilder(line).directory(dir.toFile()).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) >= 0) output.write(buffer, 0, read);
        }
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("没有按时结束: " + String.join(" ", command));
        }
        assertEquals("在 " + dir + " 跑 " + String.join(" ", command) + " 的输出: " + new String(output.toByteArray(), StandardCharsets.UTF_8),
                0, process.exitValue());
    }

    private static boolean await(long millis, java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    private static ToolCall call(String id, String name, String arguments) {
        ToolCall call = new ToolCall();
        call.id = id; call.name = name; call.arguments = arguments;
        return call;
    }

    private static boolean finished(FakeLlmClient llm, SessionHandle session, int from) throws Exception {
        return await(180_000, () -> llm.requests.size() > from && !session.running);
    }

    /** 某个工具调用（按 id）的回执正文（第一行之后的全截下来，最多 600 字）：失败时看得到脚本到底回了什么 */
    private static String resultOfCall(List<FakeLlmClient.RequestRecord> requests, String callId) {
        if (requests.isEmpty()) return "（这一轮没有任何请求）";
        List<Message> messages = requests.get(requests.size() - 1).messages;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).toolCalls == null) continue;
            for (ToolCall made : messages.get(i).toolCalls) {
                if (!callId.equals(made.id) || i + 1 >= messages.size()) continue;
                String content = messages.get(i + 1).content;
                if (content == null) return "（回执是空的）";
                return content.substring(0, Math.min(600, content.length()));
            }
        }
        return "（没找到这次调用的回执）";
    }

    private static boolean named(List<AgentDefinitions.Definition> definitions, String name) {
        for (AgentDefinitions.Definition definition : definitions) if (definition.name.equals(name)) return true;
        return false;
    }

    private static boolean skilled(SessionHandle h, String name) {
        for (Skill skill : h.loop.allSkills()) if (skill.name.equals(name)) return true;
        return false;
    }

    @Test public void theThreeRealPackagesInstallListApproveReloadAndTheirReadOnlyScriptsBehave() throws Exception {
        Assume.assumeTrue("脚本工具是 bash 运行时，只在装了 Git Bash 的 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        IntranetPackagesTest.assumePackages();
        Path jar = tmpFolder("jar"), plain = tmpFolder("plain-work"), gitWork = tmpFolder("git-work");
        Path zips = tmpFolder("zips");
        for (String name : PACKAGES)
            GoldenPlugin.zip(IntranetPackagesTest.copyOf(IntranetPackagesTest.pluginsDir().resolve(name),
                    tmpFolder("src-" + name).resolve(name)), zips.resolve(name + "-1.0.0.zip"));
        // 「仓库」工作区：一个 Git 仓库，里面有一个带假凭据的 properties 文件
        Files.write(gitWork.resolve("app.properties"),
                ("db.url = jdbc:h2:mem:x\npassword = " + FAKE_SECRET + "\n").getBytes(StandardCharsets.UTF_8));
        run(gitWork, "git", "init", "-q");

        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("plain", plain.toString(), null, null));
        assertTrue(workspaces.add("git", gitWork.toString(), null, null));
        assertTrue(workspaces.setCurrent("plain"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            // ===== 1. 三个离线包经 /plugin install 导入（没有登记任何市场）；装完再建会话——插件的技能和子代理定义从各会话的下一轮起生效 =====
            for (String name : PACKAGES) {
                String installed = manager.pluginCommand(new String[]{"/plugin", "install", zips.resolve(name + "-1.0.0.zip").toString()});
                assertTrue(installed, installed.startsWith("已安装 " + name + "@1.0.0（离线包 "));
            }
            SessionHandle h = manager.createSession("内网包验收");
            manager.activateSession(h);

            // ===== 2. 清单：命令、技能、子代理都在，每个包有几项要批准、怎么批准；没批准的脚本工具不注册 =====
            String listed = manager.pluginCommand(new String[]{"/plugin", "list"});
            assertTrue(listed, listed.contains("技能 3、子代理 1、命令 /" + OFFICE + ":data-report、/" + OFFICE + ":meeting-minutes、/"
                    + OFFICE + ":weekly-report、Hook 0、MCP 0"));
            assertTrue(listed, listed.contains("技能 1、子代理 1、命令 /" + AUDIT + ":release-audit、Hook 0、MCP 0、脚本工具 2；"
                    + "其中 2 项未获批准，不会执行 → /plugin approve " + AUDIT));
            assertTrue(listed, listed.contains("技能 1、子代理 1、命令 /" + TOOLKIT + ":offline-verify、Hook 0、MCP 0、脚本工具 4；"
                    + "其中 4 项未获批准，不会执行 → /plugin approve " + TOOLKIT));
            assertTrue("两个带脚本的包各自的权限声明也列出来", listed.contains("权限声明（未获批准）：读取范围: workspace；写入范围: 无；执行本地命令: 是")
                    && listed.contains("权限声明（未获批准）：读取范围: workspace；写入范围: workspace；执行本地命令: 是"));
            for (String skill : new String[]{"weekly-report", "meeting-minutes", "data-report", "release-audit", "offline-java-delivery"})
                assertTrue("技能 " + skill, skilled(h, skill));
            for (String agent : new String[]{"document-reviewer", "release-reviewer", "offline-reviewer"})
                assertTrue("子代理 " + agent, named(h.loop.agentDefinitions(), agent));
            for (String tool : ALL_TOOLS) assertNull("没批准的脚本工具不注册: " + tool, h.loop.registry().get(tool));

            // ===== 3. 批准材料：办公包没有可执行能力；巡检包 3 项（权限声明 + 两个只读脚本）；工具包 5 项（权限声明 + 四个脚本） =====
            String nothing = manager.pluginCommand(new String[]{"/plugin", "approve", OFFICE});
            assertTrue(nothing, nothing.startsWith("插件 " + OFFICE + " 没有声明可执行能力（Hook / MCP / 脚本工具），不需要批准"));
            String auditAsking = manager.pluginCommand(new String[]{"/plugin", "approve", AUDIT});
            assertTrue(auditAsking, auditAsking.contains("有 3 项可执行能力等待批准"));
            assertTrue(auditAsking, auditAsking.contains("脚本工具 " + SUMMARY) && auditAsking.contains("运行时: bash；脚本: scripts/git_change_summary.sh")
                    && auditAsking.contains("声明只读: 是"));
            String toolkitAsking = manager.pluginCommand(new String[]{"/plugin", "approve", TOOLKIT});
            assertTrue(toolkitAsking, toolkitAsking.contains("有 5 项可执行能力等待批准"));
            assertTrue(toolkitAsking, toolkitAsking.contains("脚本工具 " + MVN_TEST) && toolkitAsking.contains("声明只读: 否"));

            // ===== 4. 批准：六个脚本工具进会话 =====
            confirmUi.pluginDecision = Decision.APPROVE;
            manager.pluginCommand(new String[]{"/plugin", "approve", AUDIT});
            manager.pluginCommand(new String[]{"/plugin", "approve", TOOLKIT});
            for (String tool : ALL_TOOLS)
                assertTrue("批准后注册: " + tool, await(30_000, () -> h.loop.registry().get(tool) != null));

            // ===== 5. health 与 reload =====
            for (String name : PACKAGES) {
                String health = manager.pluginCommand(new String[]{"/plugin", "health", name});
                assertTrue(health, health.contains(name + "@1.0.0") && !health.contains("异常"));
            }
            String reloaded = manager.pluginCommand(new String[]{"/plugin", "reload"});
            assertTrue(reloaded, reloaded.startsWith("插件已重载："));
            for (String tool : ALL_TOOLS) assertNotNull("重载后还在: " + tool, h.loop.registry().get(tool));

            // ===== 6. 普通（不是仓库、没有 pom.xml）工作区：只读脚本说清情况，失败路径的退出码不是 0 =====
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("t1", SUMMARY, "{}")), null);
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("t2", MVN_TEST, "{}")), null);
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("t3", RUNTIME_CHECK, "{}")), null);
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("t4", RELEASE_AUDIT, "{}")), null);
            manager.llm.addTurn("都看完了。" + AgentLoop.TASK_COMPLETE_MARKER);
            int before = manager.llm.requests.size();
            manager.dispatchCommand(h, "巡检一下这个工作区");
            assertTrue("这一轮要跑完", finished(manager.llm, h, before));
            List<FakeLlmClient.RequestRecord> turn = manager.llm.requests.subList(before, manager.llm.requests.size());
            String summary = resultOfCall(turn, "t1"), mvn = resultOfCall(turn, "t2"), runtime = resultOfCall(turn, "t3"), audit = resultOfCall(turn, "t4");
            assertTrue("不是 Git 仓库要说清: " + summary, summary.contains("当前工作区不是 Git 仓库"));
            assertTrue("没有 pom.xml 要说清、且是失败: " + mvn, mvn.contains("当前工作区没有 pom.xml"));
            assertTrue("失败路径的退出码不是 0，回执第一行就说: " + mvn, mvn.startsWith("脚本退出码 1"));
            assertTrue("环境检查四段都跑了、结论是两句里的一句: " + runtime,
                    runtime.contains("== Java ==") && runtime.contains("== Maven ==") && runtime.contains("== Git ==")
                            && runtime.contains("== Bash ==") && (runtime.contains("环境检查未通过：先补齐上述运行时，再执行离线构建。")
                            || runtime.contains("环境检查完成：Java、Maven、Git 和 Bash 均可用。")));
            assertEquals("java / mvn 找不到时退出码是 1，都找得到时是 0: " + runtime,
                    runtime.contains("未在 PATH 找到"), runtime.startsWith("脚本退出码 1"));
            assertTrue("巡检在普通目录也跑得了: " + audit, audit.contains("== 超过 20MiB 的文件 =="));
            assertFalse("没有假凭据的目录里不会凭空报出来: " + audit, audit.contains("app.properties"));

            // ===== 7. 带假凭据的 Git 仓库：只报路径、不报正文；变更摘要跑得起来（新会话跟着会话管理器切过去的工作区） =====
            assertTrue(manager.switchWorkspace("git"));
            SessionHandle g = manager.createSession("仓库巡检");
            manager.activateSession(g);
            assertNotNull("另一个工作区的会话里也有这些工具", g.loop.registry().get(RELEASE_AUDIT));
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("g1", RELEASE_AUDIT, "{}")), null);
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("g2", SUMMARY, "{}")), null);
            manager.llm.addTurn("巡检完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            before = manager.llm.requests.size();
            manager.dispatchCommand(g, "发布前巡检");
            assertTrue("这一轮要跑完", finished(manager.llm, g, before));
            List<FakeLlmClient.RequestRecord> gitTurn = manager.llm.requests.subList(before, manager.llm.requests.size());
            String releaseAudit = resultOfCall(gitTurn, "g1"), changeSummary = resultOfCall(gitTurn, "g2");
            assertTrue("报出文件路径: " + releaseAudit, releaseAudit.contains("app.properties"));
            assertFalse("不报疑似秘密的正文: " + releaseAudit, releaseAudit.contains(FAKE_SECRET));
            assertTrue("Git 仓库里的变更摘要: " + changeSummary, changeSummary.contains("== 分支与工作区状态 ==")
                    && changeSummary.contains("app.properties"));
            assertFalse("别的工具的输出里也没有它", changeSummary.contains(FAKE_SECRET) || audit.contains(FAKE_SECRET));

            // ===== 8. 中文加空格的路径（开发机上的 Git Bash；Win7 上另验）：路径和文件名原样，只报路径不报正文 =====
            Path chinese = Files.createDirectories(tmp.getRoot().toPath().resolve("中文 工作区"));
            Files.write(chinese.resolve("会议纪要.md"), ("密码备忘：\npassword = " + FAKE_SECRET + "\n").getBytes(StandardCharsets.UTF_8));
            assertTrue(manager.addWorkspace("chinese", chinese.toString(), null, null));
            assertTrue(manager.switchWorkspace("chinese"));
            SessionHandle c = manager.createSession("中文路径巡检");
            manager.activateSession(c);
            assertNotNull("这个工作区的会话里也有这些工具", c.loop.registry().get(RELEASE_AUDIT));
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("c1", RELEASE_AUDIT, "{}")), null);
            manager.llm.addTurnWithTools(java.util.Collections.singletonList(call("c2", SUMMARY, "{}")), null);
            manager.llm.addTurn("巡检完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            before = manager.llm.requests.size();
            manager.dispatchCommand(c, "发布前巡检");
            assertTrue("这一轮要跑完", finished(manager.llm, c, before));
            List<FakeLlmClient.RequestRecord> chineseTurn = manager.llm.requests.subList(before, manager.llm.requests.size());
            String chineseAudit = resultOfCall(chineseTurn, "c1"), chineseSummary = resultOfCall(chineseTurn, "c2");
            assertTrue("中文文件名原样报出来: " + chineseAudit, chineseAudit.contains("会议纪要.md"));
            assertFalse("不报疑似秘密的正文: " + chineseAudit, chineseAudit.contains(FAKE_SECRET));
            assertTrue("中文路径原样: " + chineseSummary,
                    chineseSummary.contains("当前工作区不是 Git 仓库: ") && chineseSummary.contains("中文 工作区"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }
}
