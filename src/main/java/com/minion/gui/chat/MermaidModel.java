package com.minion.gui.chat;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded, offline parser for the supported Mermaid subsets. */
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
    private static final Pattern DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern DURATION = Pattern.compile("^(\\d+)([dwh])$", Pattern.CASE_INSENSITIVE);

    public enum Type { FLOWCHART, SEQUENCE, GANTT, MINDMAP }

    public static final class Node {
        public final String id;
        public final String label;
        Node(String id, String label) { this.id = id; this.label = label; }
    }

    public static final class Edge {
        public final Node from;
        public final Node to;
        public final String label;
        Edge(Node from, Node to, String label) { this.from = from; this.to = to; this.label = label; }
    }

    public static final class Message {
        public final Node from;
        public final Node to;
        public final String text;
        public final boolean dashed;
        Message(Node from, Node to, String text, boolean dashed) {
            this.from = from; this.to = to; this.text = text; this.dashed = dashed;
        }
    }

    public static final class GanttTask {
        public final String section, name, start, end;
        public final boolean done, active;
        GanttTask(String section, String name, String start, String end, boolean done, boolean active) {
            this.section = section; this.name = name; this.start = start; this.end = end;
            this.done = done; this.active = active;
        }
    }

    public static final class MindNode {
        public final String label;
        public final List<MindNode> children = new ArrayList<MindNode>();
        MindNode(String label) { this.label = label; }
    }

    public final Type type;
    public final String direction;
    public final List<Node> nodes;
    public final List<Edge> edges;
    public final List<Message> messages;
    public final List<GanttTask> ganttTasks;
    public final List<MindNode> mindmapRoots;
    public final String title;
    public final String error;

    private MermaidModel(Type type, String direction, List<Node> nodes, List<Edge> edges,
                         List<Message> messages, List<GanttTask> ganttTasks,
                         List<MindNode> mindmapRoots, String title, String error) {
        this.type = type; this.direction = direction; this.nodes = nodes; this.edges = edges;
        this.messages = messages; this.ganttTasks = ganttTasks; this.mindmapRoots = mindmapRoots;
        this.title = title; this.error = error;
    }

    private static MermaidModel model(Type type, String direction, List<Node> nodes,
                                      List<Edge> edges, List<Message> messages, String error) {
        return new MermaidModel(type, direction, nodes, edges, messages,
                new ArrayList<GanttTask>(), new ArrayList<MindNode>(), "", error);
    }

    public static MermaidModel parse(String source) {
        String text = source == null ? "" : source.replace("\r\n", "\n").replace('\r', '\n');
        String first = firstMeaningfulLine(text).toLowerCase(Locale.ROOT);
        if (first.startsWith("flowchart") || first.startsWith("graph")) return flowchart(text);
        if (first.startsWith("sequencediagram")) return sequence(text);
        if (first.equals("gantt")) return gantt(text);
        if (first.equals("mindmap")) return mindmap(text);
        return model(Type.FLOWCHART, "TD", new ArrayList<Node>(), new ArrayList<Edge>(),
                new ArrayList<Message>(), "离线版支持 flowchart/graph、sequenceDiagram、gantt 与 mindmap");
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
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("flowchart") || lower.startsWith("graph")) {
                String[] parts = line.split("\\s+");
                if (parts.length > 1) direction = parts[1].toUpperCase(Locale.ROOT);
                continue;
            }
            if (!line.contains("-->") && !line.contains("---") && !line.contains("==>")
                    && !line.contains("-.->")) {
                node(nodes, line);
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
        return model(Type.FLOWCHART, direction, new ArrayList<Node>(nodes.values()), edges,
                new ArrayList<Message>(), error);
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
        return model(Type.SEQUENCE, "LR", new ArrayList<Node>(participants.values()),
                new ArrayList<Edge>(), messages, error);
    }

    private static MermaidModel gantt(String source) {
        List<GanttTask> tasks = new ArrayList<GanttTask>();
        Map<String, String> endsById = new LinkedHashMap<String, String>();
        String section = "未分组", title = "";
        boolean invalid = false;
        for (String raw : source.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("%%") || line.equalsIgnoreCase("gantt")
                    || line.toLowerCase(Locale.ROOT).startsWith("dateformat")
                    || line.toLowerCase(Locale.ROOT).startsWith("axisformat")
                    || line.toLowerCase(Locale.ROOT).startsWith("excludes")
                    || line.toLowerCase(Locale.ROOT).startsWith("tickinterval")
                    || line.toLowerCase(Locale.ROOT).startsWith("todaymarker")
                    || line.equalsIgnoreCase("weekends")) continue;
            if (line.toLowerCase(Locale.ROOT).startsWith("title ")) {
                title = strip(line.substring(6).trim());
                continue;
            }
            if (line.toLowerCase(Locale.ROOT).startsWith("section ")) {
                section = strip(line.substring(8).trim());
                if (section.isEmpty()) section = "未分组";
                continue;
            }
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String name = strip(line.substring(0, colon).trim());
            String metadata = line.substring(colon + 1).trim();
            if (name.isEmpty() || metadata.isEmpty()) { invalid = true; continue; }
            boolean done = false, active = false;
            String id = null, start = null, end = null, duration = null, after = null;
            for (String tokenRaw : metadata.split(",")) {
                String token = tokenRaw.trim();
                String lower = token.toLowerCase(Locale.ROOT);
                if (lower.equals("done")) done = true;
                else if (lower.equals("active")) active = true;
                else if (lower.equals("crit") || lower.equals("milestone")) { /* Display-neutral status. */ }
                else if (lower.startsWith("after ")) after = token.substring(6).trim();
                else if (DATE.matcher(token).matches()) {
                    if (start == null) start = token; else if (end == null) end = token;
                } else if (DURATION.matcher(token).matches()) duration = token;
                else if (token.matches("[A-Za-z0-9_.-]+") && id == null) id = token;
            }
            try {
                if (start == null && after != null) start = endsById.get(after);
                if (start == null) { invalid = true; continue; }
                Date startDate = date(start);
                if (end == null) end = duration == null ? add(startDate, 1, 'd') : addDuration(startDate, duration);
                if (date(end).before(startDate)) { invalid = true; continue; }
                GanttTask task = new GanttTask(section, name, start, end, done, active);
                tasks.add(task);
                if (id != null) endsById.put(id, end);
            } catch (ParseException | IllegalArgumentException badDate) {
                invalid = true;
            }
        }
        String error = limitError(tasks.size(), 0, 0);
        if (error == null && invalid) error = "部分甘特图任务日期或工期无效，已改为显示源码";
        else if (error == null && tasks.isEmpty()) error = "没有找到可解析的甘特图任务";
        return new MermaidModel(Type.GANTT, "LR", new ArrayList<Node>(), new ArrayList<Edge>(),
                new ArrayList<Message>(), tasks, new ArrayList<MindNode>(), title, error);
    }

    private static MermaidModel mindmap(String source) {
        List<MindNode> roots = new ArrayList<MindNode>();
        List<IndentNode> stack = new ArrayList<IndentNode>();
        int count = 0;
        boolean invalid = false;
        for (String raw : source.split("\n")) {
            if (raw.trim().isEmpty() || raw.trim().startsWith("%%") || raw.trim().equalsIgnoreCase("mindmap")) continue;
            int indent = 0;
            for (int idx = 0; idx < raw.length(); idx++) {
                char c = raw.charAt(idx);
                if (c == ' ') indent++;
                else if (c == '\t') indent += 4;
                else break;
            }
            String label = mindLabel(raw.trim());
            if (label.isEmpty()) { invalid = true; continue; }
            MindNode node = new MindNode(label);
            while (!stack.isEmpty() && stack.get(stack.size() - 1).indent >= indent)
                stack.remove(stack.size() - 1);
            if (stack.isEmpty()) roots.add(node);
            else stack.get(stack.size() - 1).node.children.add(node);
            stack.add(new IndentNode(indent, node));
            count++;
        }
        String error = limitError(count, 0, 0);
        if (error == null && roots.isEmpty()) error = "没有找到可解析的思维导图节点";
        else if (error == null && invalid) error = "部分思维导图节点格式无效，已改为显示源码";
        return new MermaidModel(Type.MINDMAP, "TD", new ArrayList<Node>(), new ArrayList<Edge>(),
                new ArrayList<Message>(), new ArrayList<GanttTask>(), roots, "", error);
    }

    private static final class IndentNode {
        final int indent; final MindNode node;
        IndentNode(int indent, MindNode node) { this.indent = indent; this.node = node; }
    }

    private static Date date(String value) throws ParseException {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        format.setLenient(false);
        return format.parse(value);
    }

    private static String addDuration(Date start, String duration) throws ParseException {
        Matcher matcher = DURATION.matcher(duration);
        if (!matcher.matches()) throw new ParseException("invalid duration", 0);
        return add(start, Long.parseLong(matcher.group(1)), matcher.group(2).toLowerCase(Locale.ROOT).charAt(0));
    }

    private static String add(Date start, long amount, char unit) {
        Calendar calendar = Calendar.getInstance(Locale.ROOT);
        calendar.setTime(start);
        int field = unit == 'w' ? Calendar.WEEK_OF_YEAR : unit == 'h' ? Calendar.HOUR_OF_DAY : Calendar.DAY_OF_YEAR;
        if (amount > Integer.MAX_VALUE) amount = Integer.MAX_VALUE;
        calendar.add(field, (int) amount);
        return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(calendar.getTime());
    }

    /** 超过离线渲染上限返回原因（调用方据此只显示源码），否则 null */
    private static String limitError(int nodes, int edges, int messages) {
        if (nodes > MAX_NODES) return "节点太多（" + nodes + " 个，离线渲染上限 " + MAX_NODES + "），已改为显示源码";
        if (edges > MAX_EDGES) return "连线太多（" + edges + " 条，离线渲染上限 " + MAX_EDGES + "），已改为显示源码";
        if (messages > MAX_MESSAGES) return "消息太多（" + messages + " 条，离线渲染上限 " + MAX_MESSAGES + "），已改为显示源码";
        return null;
    }

    private static Node node(Map<String, Node> nodes, String raw) {
        Matcher matcher = NODE.matcher(raw.trim());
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
        if (node == null) { node = new Node(id, id); participants.put(id, node); }
        return node;
    }

    private static String mindLabel(String raw) {
        String text = strip(raw);
        if (text.equals("root")) text = "";
        else if (text.startsWith("root") && text.length() > 4) {
            char next = text.charAt(4);
            if (Character.isWhitespace(next) || next == '(' || next == '[' || next == '{')
                text = text.substring(4).trim();
        }
        String[] pairs = {"((", "))", "{{", "}}", "[", "]", "(", ")"};
        for (int i = 0; i < pairs.length; i += 2)
            if (text.startsWith(pairs[i]) && text.endsWith(pairs[i + 1]) && text.length() >= pairs[i].length() + pairs[i + 1].length())
                return strip(text.substring(pairs[i].length(), text.length() - pairs[i + 1].length()).trim());
        return text;
    }

    private static String strip(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() >= 2 && ((text.startsWith("\"") && text.endsWith("\""))
                || (text.startsWith("'") && text.endsWith("'"))))
            return text.substring(1, text.length() - 1);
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
