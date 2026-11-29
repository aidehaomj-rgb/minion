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
        MermaidModel model = MermaidModel.parse("mindmap\nroot\n child");
        assertTrue(model.error.contains("仅支持"));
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
}
