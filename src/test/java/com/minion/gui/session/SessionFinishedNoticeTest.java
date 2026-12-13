package com.minion.gui.session;

import com.minion.core.agent.Session;
import com.minion.core.llm.FakeLlmClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * WP21 §10.2 / §10.8：任务结束的桌面通知从统一出口记录投影——说得出「等用户」「额度用尽」「失败」「已取消」，
 * 不再一律是「已暂停（退出码）」。旧会话没有出口记录时按 pauseCode / pauseReason 现推，再老的口径原样保留。
 */
public class SessionFinishedNoticeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private SessionHandle handle() throws Exception {
        Session s = Session.create(tmp.newFolder().toPath().toString(), "m");
        return new SessionHandle("sid-finished", "ws", s, null, new SessionController(), "标题", false, new FakeLlmClient());
    }

    private static com.minion.core.agent.TerminalDecision exit(String code, String reason) {
        com.minion.core.agent.TerminalDecision.End end = new com.minion.core.agent.TerminalDecision.End();
        end.taskId = "task-1"; end.revision = 1; end.turnId = "1"; end.exitCode = code; end.exitReason = reason;
        return com.minion.core.agent.TerminalDecision.resolve(end);
    }

    @Test public void noticeSaysHowTheTurnEnded() throws Exception {
        SessionHandle h = handle();
        h.session.taskState.status = "completed";
        assertEquals("已完成", SessionManager.finishedAs(h));
        h.session.taskState.status = "idle";
        assertEquals("没完成、也不是暂停", "已停止", SessionManager.finishedAs(h));

        // WP21 之前存下的会话：没有记录，只有退出码、没有原因——按现推的那份说，原因缺省只有标签
        h.session.taskState.status = "paused";
        h.session.taskState.pauseCode = "waiting_user";
        assertEquals("已暂停 · 等待用户", SessionManager.finishedAs(h));

        h.session.taskState.terminalDecision = exit("waiting_user", "等待用户资料/授权/选择：请上传需要核对的证据材料文件");
        assertEquals("已暂停 · 等待用户：请上传需要核对的证据材料文件", SessionManager.finishedAs(h));

        h.session.taskState.terminalDecision = exit("task_budget", "根任务运行时间达到上限 2 小时");
        assertEquals("已暂停 · 额度用尽，已暂停：根任务运行时间达到上限 2 小时", SessionManager.finishedAs(h));

        h.session.taskState.terminalDecision = exit("no_progress", "主任务待办尚未完成（1/2）");
        assertTrue(SessionManager.finishedAs(h).startsWith("已暂停 · 没有进展，已暂停："));

        h.session.taskState.terminalDecision = exit("model_error", "模型请求失败");
        assertEquals("失败：模型请求失败", SessionManager.finishedAs(h));

        h.session.taskState.terminalDecision = exit("interrupted", "用户主动中断；恢复前请核对可能执行的工具副作用");
        assertTrue(SessionManager.finishedAs(h).startsWith("已取消："));

        h.session.taskState.terminalDecision = exit("job_unknown", "外部作业尚未确认结果");
        assertTrue(SessionManager.finishedAs(h).startsWith("状态未知："));
    }

    /** 只有旧会话文件（pauseCode + pauseReason，没有记录）：按现推的那份说 */
    @Test public void anOldSessionGetsItsNoticeFromThePauseState() throws Exception {
        SessionHandle h = handle();
        h.session.taskState.status = "paused";
        h.session.taskState.pauseCode = "review_unknown";
        h.session.taskState.pauseReason = "结束核验无法确认：证据不足";
        assertEquals("已暂停 · 完成无法确认：证据不足", SessionManager.finishedAs(h));
        assertNull("现推不写回", h.session.taskState.terminalDecision);
    }
}
