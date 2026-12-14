package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.Microcompact;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * microcompact 改的是会话历史本身（能力补齐 WP7 的“数据与回滚”）。它和工具结果预算正相反：预算只动请求副本、关掉就恢复；
 * microcompact 把较早的可再生工具结果换成占位符，关掉开关不会把正文找回来。这里用真实的事件日志与会话存储核对：
 * <ul>
 *   <li>闲置满阈值后的下一轮开始前清理，之后的请求按占位符来建；</li>
 *   <li>占位符随下一次完整快照落盘；关掉开关再跑，历史里还是占位符；</li>
 *   <li>完整快照之前进程重启，会从快照 + 事件日志读回原文（这是事件日志的既有行为，不是可以依赖的恢复手段）；</li>
 *   <li>实验前备份的会话目录里原文还在——这才是可靠的恢复办法。</li>
 * </ul>
 * 不睡眠：闲置与否只看 lastAssistantAt，测试里直接把它拨回 5 分钟前。
 */
public class MicrocompactPersistenceTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    /** 只记 microcompact 的回调与警告 */
    private static final class Notice implements AgentUi {
        int cleaned, warnings;
        @Override public void onMicrocompact(int cleaned) { this.cleaned += cleaned; }
        @Override public void onWarning(String message) { if (message.contains("microcompact")) warnings++; }
    }

    private static final String PLACEHOLDER_TEXT = Microcompact.PLACEHOLDER;
    private static final String ORIGINAL_1 = "第 1 个文件的正文（ORIGINAL-1）", ORIGINAL_2 = "第 2 个文件的正文（ORIGINAL-2）";

    private final class Rig {
        final Path project = tmp.newFolder("project").toPath();
        final Path sessions = tmp.newFolder("sessions").toPath();
        final Notice ui = new Notice();
        final AgentLoop loop;

        Rig(FakeLlmClient model, boolean microcompact) throws IOException {
            Workspace ws = new Workspace(project.toString());
            Session session = Session.create(ws.workDir(), "fake");
            loop = new AgentLoop(model, new ToolRegistry(), new SystemPromptBuilder(null),
                    new ConfirmGate(Config.load(project), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui, null, ws, session);
            loop.setGlobalMemoryRoot(project);
            loop.setSessionStore(new SessionStore(sessions));
            loop.microcompactEnabled = microcompact;
            loop.microcompactIdleMinutes = 1;
        }

        /** 七次成功的 Read（最近 5 条保留，所以最早的 2 条会被清理），再把闲置时间拨到 5 分钟前 */
        void sevenReads() throws IOException {
            append(Message.user("读七个文件"));
            for (int i = 1; i <= 7; i++) {
                Message call = Message.assistant("读取第 " + i + " 个");
                ToolCall toolCall = new ToolCall();
                toolCall.id = "call-" + i;
                toolCall.type = "function";
                toolCall.name = "Read";
                toolCall.arguments = "{\"path\":\"file" + i + ".txt\"}";
                List<ToolCall> calls = new ArrayList<ToolCall>();
                calls.add(toolCall);
                call.toolCalls = calls;
                append(call);
                append(Message.toolResult("call-" + i, "Read", "第 " + i + " 个文件的正文（ORIGINAL-" + i + "）", true));
            }
            idleForFiveMinutes();
        }

        void idleForFiveMinutes() { loop.lastAssistantAt = System.currentTimeMillis() - 5 * 60_000L; }

        /** 与会话运行时同一步骤：先写事件日志，再进内存 */
        private void append(Message message) throws IOException {
            loop.store.appendMessage(loop.session, message);
            loop.messages().add(message);
        }

        List<String> toolTexts(List<Message> messages) {
            List<String> out = new ArrayList<String>();
            for (Message m : messages) if (m.role == Message.Role.TOOL) out.add(m.content);
            return out;
        }

        List<String> persisted() throws IOException {
            return toolTexts(new SessionStore(sessions).load(loop.session.id).messages);
        }

        /** 主循环每次请求发给模型的消息正文（流式请求记在 requests 里） */
        String requestText() {
            StringBuilder out = new StringBuilder();
            for (FakeLlmClient.RequestRecord record : ((FakeLlmClient) loop.llm).requests)
                for (Message m : record.messages) if (m.content != null) out.append(m.content).append('\n');
            return out.toString();
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path path : walk.collect(java.util.stream.Collectors.toList())) {
                Path dest = to.resolve(from.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(dest);
                else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    @Test public void anIdleSessionLosesItsOlderToolResultsBeforeTheNextRequest() throws Exception {
        FakeLlmClient model = new FakeLlmClient(); model.addTurn("收到");
        Rig rig = new Rig(model, true);
        try {
            rig.sevenReads();
            rig.loop.runUserTurn("继续");
            assertEquals("闲置后最早 2 条可再生结果换成占位符", Arrays.asList(
                    PLACEHOLDER_TEXT, PLACEHOLDER_TEXT,
                    "第 3 个文件的正文（ORIGINAL-3）", "第 4 个文件的正文（ORIGINAL-4）", "第 5 个文件的正文（ORIGINAL-5）",
                    "第 6 个文件的正文（ORIGINAL-6）", "第 7 个文件的正文（ORIGINAL-7）"), rig.toolTexts(rig.loop.messages()));
            String request = rig.requestText();
            assertTrue("之后的请求按占位符来建", request.contains(PLACEHOLDER_TEXT));
            assertFalse("被清理的正文不再发给模型", request.contains("ORIGINAL-1") || request.contains("ORIGINAL-2"));
            assertEquals("回调报了清理条数（时间轴 / stream-json 据此记一条）", 2, rig.ui.cleaned);
            assertEquals(1, rig.ui.warnings);
        } finally { rig.loop.shutdown(); }
    }

    @Test public void placeholdersReachTheSnapshotAndTurningItOffDoesNotBringTheTextBack() throws Exception {
        FakeLlmClient model = new FakeLlmClient(); model.addTurn("收到"); model.addTurn("收到");
        Rig rig = new Rig(model, true);
        try {
            rig.sevenReads();
            // 实验前备份会话目录（快照 + 事件日志）
            Path backup = tmp.newFolder("backup").toPath();
            copyTree(rig.sessions, backup);

            rig.loop.runUserTurn("继续");
            assertEquals(2, rig.ui.cleaned);
            rig.loop.store.save(rig.loop.session);   // 完整快照：真实运行里每 20 次状态保存写一次，另有别的入口
            assertEquals("占位符进了持久会话", Arrays.asList(PLACEHOLDER_TEXT, PLACEHOLDER_TEXT),
                    rig.persisted().subList(0, 2));

            // 关掉开关再跑一轮：历史里还是占位符，没有任何东西把正文找回来
            rig.loop.microcompactEnabled = false;
            rig.idleForFiveMinutes();
            rig.loop.runUserTurn("再继续");
            assertEquals("关着就不再清理", 2, rig.ui.cleaned);
            assertEquals(PLACEHOLDER_TEXT, rig.toolTexts(rig.loop.messages()).get(0));
            rig.loop.store.save(rig.loop.session);
            assertEquals("关掉开关之后落盘的也还是占位符", PLACEHOLDER_TEXT, rig.persisted().get(0));

            // 备份里的原文还在：要找回被清理的正文只能靠它
            List<String> restored = rig.toolTexts(new SessionStore(backup).load(rig.loop.session.id).messages);
            assertEquals(ORIGINAL_1, restored.get(0));
            assertEquals(ORIGINAL_2, restored.get(1));
        } finally { rig.loop.shutdown(); }
    }

    /**
     * 事件日志的既有行为（不是本工作包改的，也不是可以依赖的恢复手段）：清理之后只写了状态事件，完整快照还没重写，
     * 这时进程重启，会从「上一次快照 + 之后的消息事件」读回原文。
     */
    @Test public void beforeTheNextFullSnapshotARestartStillReadsTheOriginals() throws Exception {
        FakeLlmClient model = new FakeLlmClient(); model.addTurn("收到");
        Rig rig = new Rig(model, true);
        try {
            rig.sevenReads();
            rig.loop.runUserTurn("继续");
            assertEquals("运行中的会话里正文已经没了", PLACEHOLDER_TEXT, rig.toolTexts(rig.loop.messages()).get(0));
            assertEquals("完整快照之前重启：原文从事件日志读回来", ORIGINAL_1, rig.persisted().get(0));
        } finally { rig.loop.shutdown(); }
    }

    /** 开关关着（出厂默认）：闲置再久也不动会话历史 */
    @Test public void withTheSwitchOffNothingIsEverRemoved() throws Exception {
        FakeLlmClient model = new FakeLlmClient(); model.addTurn("收到");
        Rig rig = new Rig(model, false);
        try {
            rig.sevenReads();
            rig.loop.runUserTurn("继续");
            assertEquals(ORIGINAL_1, rig.toolTexts(rig.loop.messages()).get(0));
            assertEquals(0, rig.ui.cleaned);
            assertFalse(rig.requestText().contains(PLACEHOLDER_TEXT));
        } finally { rig.loop.shutdown(); }
    }
}
