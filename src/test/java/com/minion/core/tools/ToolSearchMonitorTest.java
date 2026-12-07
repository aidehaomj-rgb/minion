package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.Session;
import com.minion.core.llm.Message;
import com.minion.core.tools.dev.ProcessTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** §5.4 ToolSearch 工具 + §3.2 Monitor 验收 */
public class ToolSearchMonitorTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    @Test public void toolSearchSelectsAndScores() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadTool(new Workspace(".")));
        registry.register(new GlobTool(new Workspace(".")));
        registry.register(new TodoWriteTool(new com.minion.core.agent.TodoList()));
        ToolSearchTool search = new ToolSearchTool(registry);
        // select 直选
        ToolResult direct = search.execute(args("{\"query\":\"select:Read,Glob\"}"));
        assertTrue(direct.ok);
        assertTrue(direct.output.contains("== Read =="));
        assertTrue(direct.output.contains("== Glob =="));
        assertFalse(direct.output.contains("TodoWrite"));
        // 关键词命中（描述含"文件"）
        ToolResult byWord = search.execute(args("{\"query\":\"文件\"}"));
        assertTrue(byWord.ok);
        assertTrue(byWord.output.contains("Read") || byWord.output.contains("Glob"));
        // 无命中不报错
        assertTrue(search.execute(args("{\"query\":\"zzz不存在的词\"}")).ok);
        // 空查询拒绝
        assertFalse(search.execute(args("{\"query\":\"\"}")).ok);
    }

    /** Monitor：后台命令输出按批投递会话（经 Session 的轮边界通道）；TaskStop 可终止 */
    @Test public void monitorInjectsEventsInBatches() throws Exception {
        com.minion.core.tools.Workspace workspace = new com.minion.core.tools.Workspace(tmp.newFolder().getAbsolutePath());
        Session session = Session.create(workspace.workDir(), "m");
        // 事件不再直写 session.messages：由会话循环在轮边界注入；这里没有循环，测试自己接收
        final java.util.List<Message> delivered = new java.util.concurrent.CopyOnWriteArrayList<Message>();
        session.controlNoticeSink = delivered::add;
        ProcessTool process = new ProcessTool(workspace);
        MonitorTool monitor = new MonitorTool(process, session);
        ToolResult started = monitor.execute(args(
                "{\"command\":\"echo line1 && echo line2 && echo line3\",\"description\":\"测试监控\"}"));
        assertTrue(started.output, started.ok);
        String jobId = started.output.split("\n", 2)[0].replace("监控已启动 ", "").split("（")[0].trim();
        // 等监听线程收割（进程快退；轮询 ≤10s）
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline
                && delivered.stream().noneMatch(m -> m.content != null && m.content.contains("[监控结束]")))
            Thread.sleep(200);
        boolean ended = delivered.stream()
                .anyMatch(m -> m.content != null && m.content.contains("[监控结束]"));
        assertTrue("监控应投递结束事件", ended);
        boolean hasEvent = delivered.stream()
                .anyMatch(m -> m.content != null && m.content.contains("line1"));
        assertTrue("监控事件行应投递到会话", hasEvent);
        assertTrue("监听线程不得直接写 session.messages", session.messages.isEmpty());
        // TaskStop 终止通道（已退出的进程按结算处理）
        TaskStopTool stop = new TaskStopTool(process);
        assertTrue(stop.execute(args("{\"task_id\":\"" + jobId + "\"}")).ok);
        process.shutdown();
    }
}
