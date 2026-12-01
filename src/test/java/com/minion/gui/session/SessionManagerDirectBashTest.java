package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** `!` 前缀直执命令。2026-12-01 审查（P0）：以前在调用方——也就是界面线程——上同步执行：
 *  命令需要确认时，确认卡要靠界面线程弹出，而界面线程正阻塞在等确认结果，整个界面永久卡死
 *  （`!git push`、含 $() 的命令都会触发）；不需要确认时，命令跑多久界面就冻多久。现在放到后台线程。 */
public class SessionManagerDirectBashTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 记录每次确认询问发生在哪个线程；一律放行（用例里的命令都是无害的 echo） */
    private static final class RecordingUi implements ConfirmUi {
        final List<Thread> askThreads = Collections.synchronizedList(new ArrayList<Thread>());
        @Override public Decision ask(String message) { askThreads.add(Thread.currentThread()); return Decision.APPROVE; }
    }

    private final RecordingUi ui = new RecordingUi();

    private final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(ui, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    @Test public void directBashConfirmsAndRunsAwayFromTheCallingThread() throws Exception {
        Path jar = tmp.newFolder("direct-bash").toPath();
        Manager m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle h = m.createSession("直执");
        m.activateSession(h);
        try {
            Thread caller = Thread.currentThread();
            // 含 $() 的命令会被命令分析器判为需要确认
            m.dispatchCommand(h, "!echo direct-$(echo ok)");
            long end = System.currentTimeMillis() + 20000;
            while (ui.askThreads.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20);
            assertEquals("高危命令必须先确认", 1, ui.askThreads.size());
            assertNotSame("确认询问不能发生在调用方（界面）线程上", caller, ui.askThreads.get(0));
            end = System.currentTimeMillis() + 20000;
            String system = "";
            while (System.currentTimeMillis() < end) {
                system = lastSystem(h);
                if (system.contains("direct-ok")) break;
                Thread.sleep(20);
            }
            assertTrue(system, system.contains("direct-ok"));
            // 结果照旧进入会话上下文（供下一轮模型请求使用）
            boolean inContext = false;
            for (com.minion.core.llm.Message message : h.session.messages)
                if (message.content != null && message.content.contains("[! 直接执行] echo direct-$(echo ok)")) inContext = true;
            assertTrue(inContext);
        } finally { m.shutdown(); }
    }

    private static String lastSystem(SessionHandle h) {
        String found = "";
        for (EventList.Ev e : h.controller.eventList().snapshot()) if (e.kind == EventList.Kind.SYSTEM) found = e.text;
        return found;
    }
}
