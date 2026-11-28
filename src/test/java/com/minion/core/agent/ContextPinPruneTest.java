package com.minion.core.agent;

import com.google.gson.Gson;
import com.minion.core.config.Config;
import com.minion.core.context.CompactionRestore;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.security.ReadStateStore;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 路线图 T17：上下文固定与裁剪——固定的文件在压缩后优先重读；单条工具输出可折叠成存根、原文落盘可读。 */
public class ContextPinPruneTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path write(String name, String body) throws Exception {
        Path file = tmp.getRoot().toPath().resolve(name);
        Files.createDirectories(file.getParent());
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private AgentLoop loop(Session session, FakeLlmClient llm) { return loop(session, llm, null); }

    private AgentLoop loop(Session session, FakeLlmClient llm, com.minion.core.context.ContextManager contextManager) {
        Config config = Config.load(tmp.getRoot().toPath());
        ConfirmGate gate = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(tmp.getRoot() + "/project.md"),
                gate, new RecordingUi(), contextManager, new Workspace(tmp.getRoot().toString()), session);
        loop.roundLimit = 4;
        return loop;
    }

    private AgentLoop loop(Session session) { return loop(session, new FakeLlmClient()); }

    private static Session session() { return Session.create("fake", "fake"); }

    private static void recordRead(Session session, Path file, String body) throws Exception {
        session.readState.record(ReadStateStore.keyOf(file), body, ReadStateStore.sha256(file), null,
                Files.getLastModifiedTime(file).toMillis(), 0, 0, false, false);
    }

    @Test public void pinnedFilesAreValidatedDeduplicatedAndPersisted() throws Exception {
        write("docs/spec.md", "# 规范\n必须遵守的约定。");
        write("notes.txt", "not pinned");
        AgentLoop loop = loop(session());
        assertTrue(loop.pinnedFiles().isEmpty());
        assertTrue(loop.pinFile("docs/spec.md"));
        assertFalse("已经固定过", loop.pinFile("docs/../docs/./spec.md"));
        assertEquals("存成相对工作区、正斜杠", Arrays.asList("docs/spec.md"), loop.pinnedFiles());
        try { loop.pinFile("missing.md"); fail(); } catch (IllegalArgumentException missing) { assertTrue(missing.getMessage().contains("普通文件")); }
        try { loop.pinFile("../outside.md"); fail(); } catch (IllegalArgumentException outside) { }
        try { loop.pinFile(tmp.getRoot().toString()); fail(); } catch (IllegalArgumentException directory) { }
        for (int i = 0; i < 7; i++) { write("f" + i + ".md", "x"); assertTrue(loop.pinFile("f" + i + ".md")); }
        write("over.md", "x");
        try { loop.pinFile("over.md"); fail(); } catch (IllegalArgumentException full) { assertTrue(full.getMessage().contains("最多固定 8")); }
        assertTrue(loop.unpinFile("docs/spec.md"));
        assertFalse("没固定过的不能重复取消", loop.unpinFile("docs/spec.md"));
        assertEquals(7, loop.pinnedFiles().size());
        // 旧快照没有这个字段：读出来是空列表，且读取不改写会话；落盘后再读回来
        Session old = new Gson().fromJson("{\"id\":\"old\",\"messages\":[]}", Session.class);
        assertNull(old.pinnedFiles);
        assertTrue(old.pinnedFilesSnapshot().isEmpty());
        assertNull("读取不得凭空造出新字段", old.pinnedFiles);
        Session restored = new Gson().fromJson(new Gson().toJson(loop.session()), Session.class);
        assertEquals("随会话落盘", Arrays.asList("f0.md", "f1.md", "f2.md", "f3.md", "f4.md", "f5.md", "f6.md"), restored.pinnedFilesSnapshot());
    }

    @Test public void pinnedFilesAreReinjectedAfterCompactionAheadOfRecentFilesWithinTheSameBudget() throws Exception {
        Path pinned = write("docs/spec.md", "PINNED-BODY 规范正文");
        Path recent = write("recent.log", "RECENT-BODY\n");
        Session session = session();
        recordRead(session, recent, "RECENT-BODY\n");
        List<Message> restored = CompactionRestore.restoreRecentFiles(session.readState, new ArrayList<Message>(),
                Arrays.asList(pinned.toString()));
        assertEquals(1, restored.size());
        String text = restored.get(0).content;
        assertTrue(text, text.startsWith("[压缩后文件重读] 以下固定到上下文的文件与最近工作文件"));
        assertTrue("固定的排在最近文件之前", text.indexOf("PINNED-BODY") < text.indexOf("RECENT-BODY"));
        assertTrue(text.contains("（固定到上下文，压缩后重读）") && text.contains("（压缩后重读）"));
        assertTrue("没有读状态也照常重读固定的文件", CompactionRestore.restoreRecentFiles(null, new ArrayList<Message>(),
                Arrays.asList(pinned.toString())).get(0).content.contains("PINNED-BODY"));
        List<Message> recentOnly = CompactionRestore.restoreRecentFiles(session.readState, new ArrayList<Message>());
        assertTrue("不传固定的文件时与原来完全一样", recentOnly.get(0).content.startsWith("[压缩后文件重读] 以下最近工作文件")
                && recentOnly.get(0).content.contains("RECENT-BODY") && !recentOnly.get(0).content.contains("PINNED-BODY"));
        // 预算共用：固定的文件占满 5 个名额后，最近文件挤不进来
        List<String> many = new ArrayList<String>();
        for (int i = 0; i < 5; i++) many.add(write("p" + i + ".md", "P" + i).toString());
        String full = CompactionRestore.restoreRecentFiles(session.readState, new ArrayList<Message>(), many).get(0).content;
        assertTrue(full, full.contains("P4") && !full.contains("RECENT-BODY"));
        // 同一个文件既固定又是最近读过：只注入一次
        String once = CompactionRestore.restoreRecentFiles(session.readState, new ArrayList<Message>(), Arrays.asList(recent.toString())).get(0).content;
        assertEquals(1, once.split("RECENT-BODY", -1).length - 1);
        assertTrue(once.contains("固定到上下文"));
    }

    @Test public void pinnedFilesSurviveARealCompactionThroughTheService() throws Exception {
        write("docs/spec.md", "PINNED-AFTER-COMPACTION");
        Session session = session();
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【最新用户要求】整理规范\n【已完成及证据】无\n【未完成】整理规范\n【关键决定及原因】无\n【证据位置】原文\n【失败尝试】无\n【下一步】继续\n【不确定事项】无";
        AgentLoop loop = loop(session, llm, new com.minion.core.context.ContextManager(150000, 0.8, 10, llm, 0));
        assertTrue(loop.pinFile("docs/spec.md"));
        session.taskState.begin("整理规范", true);
        session.messages.add(Message.realUser("整理规范"));
        for (int i = 0; i < 40; i++) session.messages.add(Message.assistant("填充内容第" + i + "段，用于撑大上下文。"));
        loop.compactNow();
        assertFalse("压缩确实采纳了（历史变短）", session.messages.stream().anyMatch(m -> m.content != null && m.content.contains("填充内容第5段")));
        Message last = session.messages.get(session.messages.size() - 1);
        assertTrue("压缩后的历史尾部有固定的文件", last.content != null && last.content.contains("PINNED-AFTER-COMPACTION")
                && last.content.contains("固定到上下文，压缩后重读"));
        assertTrue(loop.contextView().contains("固定到上下文的文件（1/8）") && loop.contextView().contains("· docs/spec.md"));
    }

    private static Message tool(String callId, String content) { return Message.toolResult(callId, "Bash", content); }

    @Test public void aLargeToolResultIsReplacedByAStubAndTheOriginalIsKeptOnDisk() throws Exception {
        Session session = session();
        char[] big = new char[9000]; Arrays.fill(big, 'a'); big[8999] = 'Z';
        Message result = tool("call-1", new String(big));
        result.toolSucceeded = true; result.taskId = "t1";
        session.messages.add(Message.user("查一下"));
        session.messages.add(result);
        session.messages.add(tool("call-2", "short"));
        AgentLoop loop = loop(session, new FakeLlmClient());
        assertFalse(loop.pruneToolOutput(null).ok);
        assertFalse("找不到", loop.pruneToolOutput("nope").ok);
        assertTrue("太短的不折叠", loop.pruneToolOutput("call-2").output.contains("折叠没有意义"));
        ToolResult pruned = loop.pruneToolOutput("call-1");
        assertTrue(pruned.output, pruned.ok && pruned.output.contains("已折叠工具输出（Bash）") && pruned.output.contains("pruned-call-1.txt"));
        Message stub = session.messages.get(1);
        assertEquals("角色、id、事件都不变：调用与结果仍然配对", Message.Role.TOOL, stub.role);
        assertEquals("call-1", stub.toolCallId);
        assertEquals(result.eventId, stub.eventId);
        assertEquals("Bash", stub.name);
        assertTrue(Boolean.TRUE.equals(stub.toolSucceeded) && "t1".equals(stub.taskId));
        assertTrue(stub.content, stub.content.startsWith("[已折叠：原输出 9000 字符；全文见 .minion/tool-results/") && stub.content.endsWith("/pruned-call-1.txt]"));
        Path stored;
        try (java.util.stream.Stream<Path> files = Files.walk(tmp.getRoot().toPath().resolve(".minion/tool-results"))) {
            stored = files.filter(p -> p.getFileName().toString().equals("pruned-call-1.txt")).findFirst().get();
        }
        assertEquals("原文落盘，可再用 Read 读取", new String(big), new String(Files.readAllBytes(stored), StandardCharsets.UTF_8));
        assertEquals("消息条数不变", 3, session.messages.size());
        assertTrue("再折叠一次如实说已经折叠过", loop.pruneToolOutput("call-1").output.contains("已经折叠过"));
        assertEquals("已折叠的不再算作大输出", 0, loop.largestToolOutputs(5).size());
        assertTrue(loop.contextView().contains("最大的工具输出：无"));
    }

    @Test public void theLargestToolOutputsAreListedBiggestFirstForTheContextMenu() {
        Session session = session();
        session.messages.add(tool("c1", new String(new char[3000]).replace('\0', 'x')));
        session.messages.add(tool("c2", new String(new char[8000]).replace('\0', 'y')));
        session.messages.add(tool("c3", new String(new char[500]).replace('\0', 'z')));
        AgentLoop loop = loop(session, new FakeLlmClient());
        List<Object[]> largest = loop.largestToolOutputs(2);
        assertEquals(2, largest.size());
        assertEquals("c2", largest.get(0)[1]);
        assertEquals(8000, largest.get(0)[2]);
        assertEquals("c1", largest.get(1)[1]);
        assertEquals("Bash", largest.get(1)[0]);
        assertEquals("小到不值得折叠的不列", 2, loop.largestToolOutputs(10).size());
    }
}
