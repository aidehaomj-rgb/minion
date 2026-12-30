package com.minion.gui.command;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.dev.LspServerCatalog;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;

import static org.junit.Assert.*;

/** 组合 3 第二批：/doctor lsp 走只读报告；无参 /doctor 与 /诊断环境 的输出不受影响 */
public class DoctorLspCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SessionHandle h;

    private void openSession() {
        Config config = Config.load(tmp.getRoot().toPath());
        ToolRegistry registry = new ToolRegistry();
        SessionController controller = new SessionController();
        Session session = Session.create(tmp.getRoot().getPath(), "test-model");
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), controller, null,
                new Workspace(tmp.getRoot().getPath()), session);
        h = new SessionHandle("sid123456789", "ws", session, loop, controller, "标题", false, null);
    }

    @After public void closeSession() {
        if (h != null) { h.pool.shutdownNow(); h.loop.shutdown(); }
    }

    @Test public void doctorLspReturnsTheReadOnlyReportAndPlainDoctorIsUntouched() {
        openSession();
        CommandDispatcher dispatcher = new CommandDispatcher();
        dispatcher.doctor(() -> "环境诊断原文");
        dispatcher.lspDoctor(() -> LspServerCatalog.doctorReport(Config.load(tmp.getRoot().toPath()),
                Collections.<java.nio.file.Path>emptyList(), Collections.<java.nio.file.Path>emptyList()));

        assertEquals("环境诊断原文", dispatcher.dispatch(h, "/doctor"));
        assertEquals("环境诊断原文", dispatcher.dispatch(h, "/诊断环境"));
        String report = dispatcher.dispatch(h, "/doctor lsp");
        assertTrue(report, report.startsWith("LSP 诊断（只读检查：没有启动任何语言服务器，也没有运行下面找到的任何程序）"));
        assertTrue(report, report.contains("lsp.enabled = false（出厂默认 false）"));
        assertTrue(dispatcher.dispatch(h, "/doctor   LSP ").contains("lsp.editDiagnostics.enabled = true（出厂默认 true）"));
        assertTrue(dispatcher.dispatch(h, "/诊断环境 lsp").contains("不会自动运行"));
    }

    @Test public void doctorLspWithoutAWiredSourceSaysSoInsteadOfFailing() {
        openSession();
        assertEquals("/doctor lsp 不可用（LSP 诊断源未接线）", new CommandDispatcher().dispatch(h, "/doctor lsp"));
        assertEquals("/doctor 不可用（诊断源未接线）", new CommandDispatcher().dispatch(h, "/doctor"));
    }
}
