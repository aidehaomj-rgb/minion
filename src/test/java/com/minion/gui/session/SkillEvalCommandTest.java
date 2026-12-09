package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.eval.ScriptedSkillModel;
import com.minion.core.skills.Skill;
import com.minion.gui.command.CommandDispatcher;
import com.minion.gui.input.SlashSuggester;
import com.minion.gui.input.Suggestion;
import com.minion.core.tools.confirm.ConfirmUi;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * /skill-eval（2026-12-07 内网效能升级 W10）：命令进 /help 与补全、用法与未接线的提示；
 * 真正跑起来是后台线程（命令立刻返回），结果回到会话的系统行。真跑那项用 MockWebServer 上的脚本化模型，
 * 评测子进程是无界面模式，所以顺带验证了「工作区里的项目技能在无界面会话里看得到」。
 */
public class SkillEvalCommandTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.APPROVE; }
    };

    @Test
    public void theCommandIsListedInHelpAndCompletionAndRoutedToItsHandler() throws Exception {
        String[] entry = null;
        for (String[] item : CommandDispatcher.helpCatalog())
            if ("/skill-eval".equals(item[0])) entry = item;
        assertNotNull("命令要进 /help 清单（补全与命令面板都从它取）", entry);
        assertTrue(entry[1], entry[1].contains("金样例"));
        boolean suggested = false;
        for (Suggestion item : SlashSuggester.all(new ArrayList<Skill>()))
            if ("/skill-eval".equals(item.insertText)) suggested = true;
        assertTrue("斜杠补全里要有 /skill-eval", suggested);

        Path jar = tmp.newFolder("jar").toPath();
        SessionManager manager = new SessionManager(UI, Config.load(jar), jar, WorkspaceManager.load(jar),
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        try {
            SessionHandle h = manager.createSession(null);
            CommandDispatcher wired = new CommandDispatcher().skillEval((handle, target) -> "started:" + target);
            assertTrue(wired.dispatch(null, "/skill-eval").startsWith("用法: /skill-eval <技能名|all>"));
            assertEquals("没有会话不能起后台线程", "无活动会话", wired.dispatch(null, "/skill-eval demo"));
            assertEquals("started:demo", wired.dispatch(h, "/skill-eval demo"));
            assertEquals("started:demo", wired.dispatch(h, "/技能评测   demo  extra"));
            assertEquals("技能评测未接线", new CommandDispatcher().dispatch(h, "/skill-eval demo"));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    public void theCommandRunsTheEvalInTheBackgroundAndReportsIntoTheSystemLine() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new ScriptedSkillModel());
        server.start();
        Path jar = tmp.newFolder("jar").toPath();
        Path project = tmp.newFolder("project").toPath();
        SessionManager manager = new SessionManager(UI, Config.load(jar), jar, WorkspaceManager.load(jar),
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        try {
            // 评测跑的是会话当前的模型：登记一个指向脚本化模型的档案并选给这个会话（评测子进程由此不连真实网络）
            ModelConfig mock = new ModelConfig();
            mock.displayName = "评测用的脚本化模型";
            mock.url = server.url("/chat/completions").toString();
            mock.apiKey = "test-key";
            mock.modelName = "test-model";
            assertTrue(manager.models().add(mock));
            // 工作区要经 SessionManager 登记（它才会建这个空间的上下文），切换成功后新会话才落在临时目录里
            assertTrue(manager.addWorkspace("评测工作区", project.toString(), "", null));
            assertTrue(manager.switchWorkspace("评测工作区"));
            SessionHandle h = manager.createSession(null);
            assertTrue(manager.selectModelForSession(h, mock.displayName));
            Path workDir = Paths.get(h.loop.workspace().workDir());
            // 临时目录给的是 8.3 短路径（ZHANGM~1），比真实路径才比得准
            assertTrue("会话要落在临时工作区里：" + workDir.toRealPath() + " 不在 " + project.toRealPath() + " 下",
                    workDir.toRealPath().startsWith(project.toRealPath()));
            Path skill = Files.createDirectories(workDir.resolve("skills").resolve(ScriptedSkillModel.SKILL));
            Files.write(skill.resolve("SKILL.md"), ("---\nname: " + ScriptedSkillModel.SKILL
                    + "\ndescription: 登记发票的示例技能（评测用）\n---\n登记发票先核对发票号，再写进 out.txt。\n")
                    .getBytes(StandardCharsets.UTF_8));
            Files.write(skill.resolve("golden.json"), ("{\"cases\":[{\"name\":\"登记发票\",\"input\":\"帮我把这张发票登记了：发票号 2026-77\","
                    + "\"expectedContains\":[\"发票号 2026-77\"],\"requiredTools\":[\"Write\"]}]}").getBytes(StandardCharsets.UTF_8));
            int before = h.controller.eventList().size();

            long started = System.currentTimeMillis();
            manager.dispatchCommand(h, "/skill-eval " + ScriptedSkillModel.SKILL);
            String immediate = awaitSystemLine(h, before, "正在评测技能", 5_000);
            assertTrue("命令要立刻返回，不能等评测跑完", System.currentTimeMillis() - started < 5_000);
            assertTrue(immediate, immediate.startsWith("正在评测技能 " + ScriptedSkillModel.SKILL));

            String reported = awaitSystemLine(h, before, "技能评测 " + ScriptedSkillModel.SKILL, 120_000);
            assertTrue(reported, reported.contains("技能评测 " + ScriptedSkillModel.SKILL + "：全部通过。"));
            assertTrue(reported, reported.contains("PASS  " + ScriptedSkillModel.SKILL));
            assertTrue(reported, reported.contains("技能 " + ScriptedSkillModel.SKILL + " 命中 1/1"));
            Path summary = workDir.resolve("eval-report").resolve("skill-" + ScriptedSkillModel.SKILL).resolve("summary.md");
            assertTrue("报告要落在工作区的 eval-report/ 下", Files.isRegularFile(summary));
            String report = new String(Files.readAllBytes(summary), StandardCharsets.UTF_8);
            assertTrue(report, report.contains("技能 `" + ScriptedSkillModel.SKILL + "`：金样例 1 例，技能命中 1 "));
            assertTrue("评测用的要是会话的模型", report.contains("test-model"));
            assertTrue("请求要打到脚本化模型上", server.getRequestCount() >= 2);
        } finally {
            manager.shutdown();
            server.shutdown();
        }
    }

    /**
     * 评测在界面自己的进程里跑：全程不换全局的 System.out / System.err（2026-12-09 审计 P1 #20）。
     * 以前靠换掉全局流来截评测输出——评测跑的这段时间里别的线程写到标准输出上的东西都被截走，两次评测并发还会把
     * 全局流还原成对方的缓冲区。这里在全局流上接一个探针，另起一个线程在评测期间往标准输出上写字。
     * 顺带核对密钥：会话的密钥经环境变量交给评测子进程，它发请求时带着
     */
    @Test
    public void bystanderOutputIsNotSwallowedWhileTheEvalRuns() throws Exception {
        ScriptedSkillModel model = new ScriptedSkillModel();
        MockWebServer server = new MockWebServer();
        server.setDispatcher(model);
        server.start();
        Path jar = tmp.newFolder("jar").toPath();
        Path project = tmp.newFolder("project").toPath();
        SessionManager manager = new SessionManager(UI, Config.load(jar), jar, WorkspaceManager.load(jar),
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        java.io.PrintStream originalOut = System.out, originalErr = System.err;
        java.io.ByteArrayOutputStream seen = new java.io.ByteArrayOutputStream();
        java.io.PrintStream probe = new java.io.PrintStream(seen, true, "UTF-8");
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        /** 旁观线程一共往标准输出上写了几行、其中有几行没落进探针（被别人换掉的全局流截走了） */
        java.util.concurrent.atomic.AtomicInteger written = new java.util.concurrent.atomic.AtomicInteger(),
                elsewhere = new java.util.concurrent.atomic.AtomicInteger();
        Thread bystander = new Thread(() -> {
            while (!stop.get()) {
                java.io.PrintStream target = System.out;   // 逐行看当时的标准输出是谁：被换掉的话这一行就落不进探针
                target.println("[bystander] " + System.nanoTime());
                written.incrementAndGet();
                if (target != probe) elsewhere.incrementAndGet();
                try { Thread.sleep(50); } catch (InterruptedException done) { return; }
            }
        }, "skill-eval-bystander");
        try {
            ModelConfig mock = new ModelConfig();
            mock.displayName = "评测用的脚本化模型";
            mock.url = server.url("/chat/completions").toString();
            mock.apiKey = "test-key";
            mock.modelName = "test-model";
            assertTrue(manager.models().add(mock));
            assertTrue(manager.addWorkspace("评测工作区", project.toString(), "", null));
            assertTrue(manager.switchWorkspace("评测工作区"));
            SessionHandle h = manager.createSession(null);
            assertTrue(manager.selectModelForSession(h, mock.displayName));
            Path skill = Files.createDirectories(Paths.get(h.loop.workspace().workDir()).resolve("skills")
                    .resolve(ScriptedSkillModel.SKILL));
            Files.write(skill.resolve("SKILL.md"), ("---\nname: " + ScriptedSkillModel.SKILL
                    + "\ndescription: 登记发票的示例技能（评测用）\n---\n登记发票先核对发票号，再写进 out.txt。\n")
                    .getBytes(StandardCharsets.UTF_8));
            Files.write(skill.resolve("golden.json"), ("{\"cases\":[{\"name\":\"登记发票\",\"input\":\"帮我把这张发票登记了：发票号 2026-77\","
                    + "\"expectedContains\":[\"发票号 2026-77\"],\"requiredTools\":[\"Write\"]}]}").getBytes(StandardCharsets.UTF_8));
            int before = h.controller.eventList().size();

            System.setOut(probe);
            System.setErr(probe);
            bystander.start();
            manager.dispatchCommand(h, "/skill-eval " + ScriptedSkillModel.SKILL);
            String reported = awaitSystemLine(h, before, "技能评测 " + ScriptedSkillModel.SKILL, 120_000);
            assertTrue(reported, reported.contains("：全部通过。"));
            assertSame("评测跑完，全局的标准输出还是评测开始前接上的那一个", probe, System.out);
            assertSame(probe, System.err);
        } finally {
            stop.set(true);
            bystander.join(5000);
            System.setOut(originalOut);
            System.setErr(originalErr);
            manager.shutdown();
            server.shutdown();
        }
        assertTrue("旁观线程一行都没写", written.get() > 0);
        assertEquals("评测跑的这段时间里，别的线程写到标准输出上的东西被截走了 " + elsewhere.get() + " 行", 0,
                elsewhere.get());
        assertFalse("子进程一个请求都没发", model.authorizations.isEmpty());
        for (String authorization : model.authorizations)
            assertEquals("会话的密钥要交给评测子进程：它发请求时带着", "Bearer test-key", authorization);
    }

    @Test
    public void badTargetsAndAModelWithoutAnAddressAreRefusedWithoutStartingAnything() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        SessionManager manager = new SessionManager(UI, Config.load(jar), jar, WorkspaceManager.load(jar),
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        try {
            SessionHandle h = manager.createSession(null);
            int before = h.controller.eventList().size();
            // 没有接口地址的模型不能评测：否则子进程会按它自己的默认配置去连真实模型
            ModelConfig keyless = new ModelConfig();
            keyless.displayName = "没有地址的模型";
            keyless.modelName = "x";
            keyless.apiKey = "k";
            assertTrue(manager.models().add(keyless));
            assertTrue(manager.selectModelForSession(h, keyless.displayName));
            manager.dispatchCommand(h, "/skill-eval ../x");
            manager.dispatchCommand(h, "/skill-eval c:evil");
            manager.dispatchCommand(h, "/skill-eval demo");

            List<String> refused = awaitSystemLines(h, before, 3, 5_000);
            assertTrue(refused.get(0), refused.get(0).startsWith("技能名只能是单段目录名"));
            assertTrue(refused.get(1), refused.get(1).startsWith("技能名只能是单段目录名"));
            assertTrue(refused.get(2), refused.get(2).startsWith("当前会话的模型没有配置接口地址"));
            Thread.sleep(300);
            assertEquals("被拒的命令只能有提示行，不能起后台线程", refused, systemLines(h, before));
        } finally {
            manager.shutdown();
        }
    }

    private static List<String> systemLines(SessionHandle h, int fromIndex) {
        List<String> out = new ArrayList<String>();
        for (EventList.Ev event : h.controller.eventList().snapshot()) {
            if (fromIndex > 0) { fromIndex--; continue; }
            if (event.kind == EventList.Kind.SYSTEM) out.add(event.text);
        }
        return out;
    }

    /** 等会话里攒够 count 条系统行；超时返回到目前为止的（便于看是哪里不对） */
    private static List<String> awaitSystemLines(SessionHandle h, int fromIndex, int count, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            List<String> lines = systemLines(h, fromIndex);
            if (lines.size() >= count) return lines;
            Thread.sleep(100);
        }
        return systemLines(h, fromIndex);
    }

    /** 等会话里出现一条以 prefix 开头的系统行；超时返回到目前为止的系统行全文（便于看是哪里不对） */
    private static String awaitSystemLine(SessionHandle h, int fromIndex, String prefix, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        StringBuilder seen = new StringBuilder();
        while (System.currentTimeMillis() < deadline) {
            seen.setLength(0);
            List<EventList.Ev> events = h.controller.eventList().snapshot();
            for (int i = fromIndex; i < events.size(); i++) {
                EventList.Ev event = events.get(i);
                if (event.kind != EventList.Kind.SYSTEM || event.text == null) continue;
                if (event.text.startsWith(prefix)) return event.text;
                seen.append(event.text).append('\n');
            }
            Thread.sleep(100);
        }
        return "超时；这段时间的系统行：\n" + seen;
    }
}
