package com.minion.gui.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal parser for Mermaid flowchart and sequenceDiagram blocks. */
public final class MermaidModel {

    /** 离线渲染上限：每个节点/连线都是一个 Label，模型吐出几千个节点时 FX 线程会被卡死；超限只显示源码 */
    public static final int MAX_NODES = 60;
    public static final int MAX_EDGES = 120;
    public static final int MAX_MESSAGES = 120;

    private static final Pattern EDGE_LABEL = Pattern.compile(
            "([A-Za-z0-9_.-]+(?:\\[[^\\]]*\\]|\\([^)]*\\))?)\\s+--\\s+([^>]+?)\\s+-->\\s+");
    private static final Pattern ARROW = Pattern.compile("\\s*(-->|---|==>|-\\.->)\\s*(?:\\|([^|]*)\\|)?\\s*");
    private static final Pattern NODE = Pattern.compile(
            "^([A-Za-z0-9_.-]+)\\s*(?:\\[\\(([^)]*)\\)\\]|\\[([^\\]]*)\\]|\\(\\[([^\\]]*)\\]\\)|\\(([^)]*)\\)|\\{([^}]*)\\})?$");
    private static final Pattern PARTICIPANT = Pattern.compile(
            "^(?:participant|actor)\\s+(\\S+)(?:\\s+as\\s+(.+))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MESSAGE = Pattern.compile("^([^\\s:]+?)\\s*(-->>|->>|-->|->)\\s*([^:]+):\\s*(.+)$");

    public enum Type { FLOWCHART, SEQUENCE }

    public static final class Node {
        public final String id;
        public final String label;
        Node(String id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    public static final class Edge {
        public final Node from;
        public final Node to;
        public final String label;
        Edge(Node from, Node to, String label) {
            this.from = from;
            this.to = to;
            this.label = label;
        }
    }

    public static final class Message {
        public final Node from;
        public final Node to;
        public final String text;
        public final boolean dashed;
        Message(Node from, Node to, String text, boolean dashed) {
            this.from = from;
            this.to = to;
            this.text = text;
            this.dashed = dashed;
        }
    }

    public final Type type;
    public final String direction;
    public final List<Node> nodes;
    public final List<Edge> edges;
    public final List<Message> messages;
    public final String error;

    private MermaidModel(Type type, String direction, List<Node> nodes,
                         List<Edge> edges, List<Message> messages, String error) {
        this.type = type;
        this.direction = direction;
        this.nodes = nodes;
        this.edges = edges;
        this.messages = messages;
        this.error = error;
    }

    public static MermaidModel parse(String source) {
        String text = source == null ? "" : source.replace("\r\n", "\n");
        String first = firstMeaningfulLine(text).toLowerCase(java.util.Locale.ROOT);
        if (first.startsWith("flowchart") || first.startsWith("graph")) return flowchart(text);
        if (first.startsWith("sequencediagram")) return sequence(text);
        return new MermaidModel(Type.FLOWCHART, "TD", new ArrayList<Node>(),
                new ArrayList<Edge>(), new ArrayList<Message>(),
                "首批仅支持 flowchart/graph 与 sequenceDiagram");
    }

    private static MermaidModel flowchart(String source) {
        Map<String, Node> nodes = new LinkedHashMap<String, Node>();
        List<Edge> edges = new ArrayList<Edge>();
        String direction = "TD";
        for (String raw : source.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("%%") || line.startsWith("subgraph")
                    || line.equals("end") || line.startsWith("classDef")
                    || line.startsWith("class ") || line.startsWith("style ")) continue;
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("flowchart") || lower.startsWith("graph")) {
                String[] parts = line.split("\\s+");
                if (parts.length > 1) direction = parts[1].toUpperCase(java.util.Locale.ROOT);
                continue;
            }
            if (!line.contains("-->") && !line.contains("---") && !line.contains("==>")
                    && !line.contains("-.->")) {
                Node standalone = node(nodes, line);
                if (standalone == null) continue;
                continue;
            }
            line = EDGE_LABEL.matcher(line).replaceAll("$1 -->|$2| ");
            Matcher arrow = ARROW.matcher(line);
            List<String> parts = new ArrayList<String>();
            List<String> labels = new ArrayList<String>();
            int cursor = 0;
            while (arrow.find()) {
                parts.add(line.substring(cursor, arrow.start()).trim());
                labels.add(arrow.group(2) == null ? "" : arrow.group(2).trim());
                cursor = arrow.end();
            }
            if (parts.isEmpty()) continue;
            parts.add(line.substring(cursor).trim());
            if (parts.size() < 2) continue;
            Node previous = node(nodes, parts.get(0));
            if (previous == null) continue;
            for (int index = 1; index < parts.size(); index++) {
                Node next = node(nodes, parts.get(index));
                if (next == null) break;
                edges.add(new Edge(previous, next, labels.get(index - 1)));
                previous = next;
            }
        }
        String error = limitError(nodes.size(), edges.size(), 0);
        if (error == null && edges.isEmpty()) error = "没有找到可解析的流程图连线";
        return new MermaidModel(Type.FLOWCHART, direction, new ArrayList<Node>(nodes.values()),
                edges, new ArrayList<Message>(), error);
    }

    private static MermaidModel sequence(String source) {
        Map<String, Node> participants = new LinkedHashMap<String, Node>();
        List<Message> messages = new ArrayList<Message>();
        for (String raw : source.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("%%") || line.equalsIgnoreCase("sequenceDiagram")
                    || line.startsWith("autonumber") || line.equals("end")
                    || line.startsWith("alt ") || line.startsWith("else")
                    || line.startsWith("loop ") || line.startsWith("opt ")) continue;
            Matcher participant = PARTICIPANT.matcher(line);
            if (participant.matches()) {
                String id = participant.group(1);
                String label = participant.group(2) == null ? id : participant.group(2).trim();
                participants.put(id, new Node(id, strip(label)));
                continue;
            }
            Matcher message = MESSAGE.matcher(line);
            if (!message.matches()) continue;
            Node from = participant(participants, message.group(1).trim());
            Node to = participant(participants, message.group(3).trim());
            boolean dashed = message.group(2).contains("--");
            messages.add(new Message(from, to, message.group(4).trim(), dashed));
        }
        String error = limitError(participants.size(), 0, messages.size());
        if (error == null && messages.isEmpty()) error = "没有找到可解析的时序消息";
        return new MermaidModel(Type.SEQUENCE, "LR", new ArrayList<Node>(participants.values()),
                new ArrayList<Edge>(), messages, error);
    }

    /** 超过离线渲染上限返回原因（调用方据此只显示源码），否则 null */
    private static String limitError(int nodes, int edges, int messages) {
        if (nodes > MAX_NODES) return "节点太多（" + nodes + " 个，离线渲染上限 " + MAX_NODES + "），已改为显示源码";
        if (edges > MAX_EDGES) return "连线太多（" + edges + " 条，离线渲染上限 " + MAX_EDGES + "），已改为显示源码";
        if (messages > MAX_MESSAGES) return "消息太多（" + messages + " 条，离线渲染上限 " + MAX_MESSAGES + "），已改为显示源码";
        return null;
    }

    private static Node node(Map<String, Node> nodes, String raw) {
        String text = raw.trim();
        Matcher matcher = NODE.matcher(text);
        if (!matcher.matches()) return null;
        String id = matcher.group(1);
        String label = matcher.group(2) != null ? matcher.group(2)
                : matcher.group(3) != null ? matcher.group(3)
                : matcher.group(4) != null ? matcher.group(4)
                : matcher.group(5) != null ? matcher.group(5)
                : matcher.group(6) != null ? matcher.group(6) : id;
        Node existing = nodes.get(id);
        if (existing == null || (id.equals(existing.label) && !id.equals(label))) {
            Node created = new Node(id, strip(label));
            nodes.put(id, created);
            return created;
        }
        return existing;
    }

    private static Node participant(Map<String, Node> participants, String id) {
        Node node = participants.get(id);
        if (node == null) {
            node = new Node(id, id);
            participants.put(id, node);
        }
        return node;
    }

    private static String strip(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() >= 2 && ((text.startsWith("\"") && text.endsWith("\""))
                || (text.startsWith("'") && text.endsWith("'")))) {
            return text.substring(1, text.length() - 1);
        }
        return text;
    }

    private static String firstMeaningfulLine(String source) {
        for (String line : source.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("%%")) return trimmed;
        }
        return "";
    }
}
