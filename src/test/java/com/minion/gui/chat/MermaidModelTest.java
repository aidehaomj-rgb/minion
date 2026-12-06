package com.minion.gui.chat;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class MermaidModelTest {

    @Test public void parsesFlowchartNodesEdgesAndLabels() {
        MermaidModel model = MermaidModel.parse(
                "flowchart TD\nA[开始] -->|通过| B{检查}\nB --> C[结束]\n");
        assertEquals(MermaidModel.Type.FLOWCHART, model.type);
        assertEquals("TD", model.direction);
        assertEquals(3, model.nodes.size());
        assertEquals(2, model.edges.size());
        assertEquals("通过", model.edges.get(0).label);
        assertNull(model.error);
    }

    @Test public void parsesSequenceParticipantsAndMessages() {
        MermaidModel model = MermaidModel.parse(
                "sequenceDiagram\nparticipant U as 用户\nparticipant A as 助手\nU->>A: 问题\nA-->>U: 回答\n");
        assertEquals(MermaidModel.Type.SEQUENCE, model.type);
        assertEquals(2, model.nodes.size());
        assertEquals(2, model.messages.size());
        assertTrue(model.messages.get(1).dashed);
        assertNull(model.error);
    }

    @Test public void unsupportedOrMalformedKeepsReadableError() {
        MermaidModel model = MermaidModel.parse("pie\n\"A\": 1");
        assertTrue(model.error.contains("支持"));
        MermaidModel badGantt = MermaidModel.parse("gantt\nsection 构建\n任务 : 2026-02-30, 3d");
        assertTrue(badGantt.error.contains("无效"));
    }

    @Test public void parsesGanttSectionsDatesDurationsAndStatus() {
        MermaidModel model = MermaidModel.parse(
                "gantt\ntitle 内网发布计划\ndateFormat YYYY-MM-DD\nsection 开发\n功能 :done, build, 2026-12-01, 3d\n联调 :active, after build, 2d\nsection 发布\n验收 : 2026-12-08, 2026-12-09\n");
        assertEquals(MermaidModel.Type.GANTT, model.type);
        assertEquals("内网发布计划", model.title);
        assertEquals(3, model.ganttTasks.size());
        assertEquals("2026-12-04", model.ganttTasks.get(0).end);
        assertEquals("2026-12-04", model.ganttTasks.get(1).start);
        assertEquals("2026-12-06", model.ganttTasks.get(1).end);
        assertTrue(model.ganttTasks.get(0).done);
        assertTrue(model.ganttTasks.get(1).active);
        assertEquals("发布", model.ganttTasks.get(2).section);
        assertNull(model.error);
    }

    @Test public void parsesMindmapIndentationTreeAndAppliesNodeLimit() {
        MermaidModel model = MermaidModel.parse(
                "mindmap\n  root((离线 Agent))\n    模型\n      主对话\n      独立审查\n    工具\n      本地执行\n");
        assertEquals(MermaidModel.Type.MINDMAP, model.type);
        assertNull(model.error);
        assertEquals(1, model.mindmapRoots.size());
        assertEquals("离线 Agent", model.mindmapRoots.get(0).label);
        assertEquals(2, model.mindmapRoots.get(0).children.size());
        assertEquals("独立审查", model.mindmapRoots.get(0).children.get(0).children.get(1).label);

        StringBuilder large = new StringBuilder("mindmap\nroot\n");
        for (int i = 0; i <= MermaidModel.MAX_NODES; i++) large.append("  node").append(i).append('\n');
        assertTrue(MermaidModel.parse(large.toString()).error.contains("节点太多"));
    }

    @Test public void supportsChainsStandaloneNodesAndRoundedLabels() {
        MermaidModel model = MermaidModel.parse(
                "flowchart LR\nA([开始])\nA --> B --> C[\"结束 (v1)\"]\n");
        assertEquals(3, model.nodes.size());
        assertEquals(2, model.edges.size());
        assertEquals("开始", model.edges.get(0).from.label);
        assertEquals("结束 (v1)", model.edges.get(1).to.label);
    }

    @Test public void supportsInlineEdgeLabels() {
        MermaidModel model = MermaidModel.parse("flowchart TD\nA -- 通过 --> B\n");
        assertEquals(1, model.edges.size());
        assertEquals("通过", model.edges.get(0).label);
    }

    /** 超过离线渲染上限（每个节点/消息都是一个 Label）：返回原因让卡片只显示源码，不在 FX 线程上摆几千个控件 */
    @Test public void oversizedDiagramsFallBackToSourceInsteadOfRenderingThousandsOfLabels() {
        StringBuilder chain = new StringBuilder("flowchart TD\n");
        for (int i = 1; i < MermaidModel.MAX_NODES; i++)
            chain.append("n").append(i - 1).append(" --> n").append(i).append('\n');
        MermaidModel fine = MermaidModel.parse(chain.toString());
        assertNull(fine.error);
        assertEquals(MermaidModel.MAX_NODES, fine.nodes.size());   // 正好到上限：照常渲染
        MermaidModel tooBig = MermaidModel.parse(chain + "n" + (MermaidModel.MAX_NODES - 1) + " --> extra\n");
        assertTrue(tooBig.error, tooBig.error.contains("节点太多"));
        assertTrue(tooBig.error, tooBig.error.contains("源码"));

        StringBuilder seq = new StringBuilder("sequenceDiagram\n");
        for (int i = 0; i < MermaidModel.MAX_MESSAGES; i++) seq.append("A->>B: m").append(i).append('\n');
        assertNull(MermaidModel.parse(seq.toString()).error);
        MermaidModel many = MermaidModel.parse(seq.append("A->>B: one too many\n").toString());
        assertTrue(many.error, many.error.contains("消息太多"));
    }
}
