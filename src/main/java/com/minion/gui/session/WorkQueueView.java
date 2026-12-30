package com.minion.gui.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code /work} 多对话任务总览（2.4.46 组合 2 第三批）：排序与文字渲染。纯内存、不认识会话管理器，
 * 只收已经读好的 {@link Row}，所以不需要 JavaFX 就能单独测。这里没有任何写动作：不抢页、不释放租约、不加载会话。
 */
public final class WorkQueueView {
    private WorkQueueView() { }

    public static final String USAGE = "用法: /work [list] | /work show <序号> | /work open <序号>";
    public static final String DISABLED = "多对话任务总览未开启（work.queue.enabled=false）";
    /** 列表最多显示这么多行；序号仍按完整排序列表编，show / open 可以用到全部 */
    public static final int MAX_ROWS = 20;
    public static final int MAX_TITLE = 40;
    public static final int MAX_SUMMARY = 80;
    public static final int MAX_MESSAGE = 100;
    /** 列表和详情的最后一行：说清楚 /work 不会替用户接管任何东西 */
    public static final String SAFETY = "仅列出状态，不自动抢页或释放租约；接管浏览器仍需在对应对话内确认";

    /** 一条「等待人工」信号：中文标签、次数、可选短摘要，以及它是不是要立刻处理的（等待确认 / 等待回答） */
    public static final class Need {
        public final String label;
        public final int count;
        public final String detail;
        public final boolean urgent;

        public Need(String label, int count, String detail, boolean urgent) {
            this.label = label == null ? "" : label;
            this.count = count;
            this.detail = detail == null ? "" : detail;
            this.urgent = urgent;
        }
    }

    /** 一个对话在总览里的一行（不可变；序号由排序后的位置决定） */
    public static final class Row {
        public final String sessionId;
        public final String workspace;
        public final String title;
        public final boolean running;
        public final boolean loaded;
        public final String taskStatus;
        public final List<Need> needs;
        public final int urgentNeeds;
        public final int leaseCount;
        public final List<String> leaseTargets;
        public final String artifactHint;
        public final boolean completionUnread;
        /** 排好序后由 {@link #sort} 回填的显示序号（从 1 起）；没排过序是 0 */
        private int index;

        public Row(String sessionId, String workspace, String title, boolean running, boolean loaded, String taskStatus,
                   List<Need> needs, int leaseCount, List<String> leaseTargets, String artifactHint,
                   boolean completionUnread) {
            this.sessionId = sessionId == null ? "" : sessionId;
            this.workspace = workspace == null ? "" : workspace;
            this.title = title == null ? "" : title;
            this.running = running;
            this.loaded = loaded;
            this.taskStatus = taskStatus == null ? "" : taskStatus;
            List<Need> copy = new ArrayList<Need>();
            int urgent = 0;
            if (needs != null) for (Need need : needs) if (need != null) { copy.add(need); if (need.urgent) urgent += need.count; }
            this.needs = Collections.unmodifiableList(copy);
            this.urgentNeeds = urgent;
            this.leaseCount = leaseCount;
            this.leaseTargets = leaseTargets == null
                    ? Collections.<String>emptyList() : Collections.unmodifiableList(new ArrayList<String>(leaseTargets));
            this.artifactHint = artifactHint;
            this.completionUnread = completionUnread;
        }

        public boolean hasNeeds() { return !needs.isEmpty(); }

        /**
         * 优先级，小的排前面：0 要立刻处理的等待人工（等待确认 / 等待回答，按次数多的在前）→ 1 其它等待人工
         * （浏览器、桌面、子任务结果）→ 2 运行中 → 3 暂停或失败（{@code TaskState.status} 为 paused / failed）
         * → 4 已结束未看 → 5 其它。
         */
        public int priority() {
            if (urgentNeeds > 0) return 0;
            if (hasNeeds()) return 1;
            if (running) return 2;
            String status = taskStatus.trim().toLowerCase(Locale.ROOT);
            if ("paused".equals(status) || "failed".equals(status)) return 3;
            if (completionUnread) return 4;
            return 5;
        }

        public int index() { return index; }

        void assignIndex(int value) { index = value; }
    }

    /** 按优先级、再按会话号排，回填序号并返回新列表（输入不变）。两次调用结果逐字相同 */
    public static List<Row> sort(List<Row> rows) {
        List<Row> out = new ArrayList<Row>();
        if (rows == null) return out;
        for (Row row : rows) if (row != null) out.add(row);
        Collections.sort(out, new Comparator<Row>() {
            @Override public int compare(Row a, Row b) {
                int byPriority = a.priority() - b.priority();
                if (byPriority != 0) return byPriority;
                int byUrgent = b.urgentNeeds - a.urgentNeeds;
                return byUrgent != 0 ? byUrgent : a.sessionId.compareTo(b.sessionId);
            }
        });
        for (int i = 0; i < out.size(); i++) out.get(i).assignIndex(i + 1);
        return out;
    }

    // ==================== 文字清洗 ====================

    /** 压成单行并截断（超长加 …）；null 当空串 */
    public static String clip(String text, int max) {
        if (text == null) return "";
        String single = text.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        while (single.contains("  ")) single = single.replace("  ", " ");
        return single.length() <= max ? single : single.substring(0, Math.max(0, max - 1)) + "…";
    }

    private static final Pattern URL = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://[^\\s\"'<>）)，；]+");

    /**
     * 地址只留协议和主机名：路径、查询串、片段、用户名密码都去掉，所以令牌不会跟着地址出现在总览里。
     * 主机名里带端口时保留端口；不是地址的文字原样留着。
     */
    public static String safeHosts(String text) {
        if (text == null) return "";
        Matcher matcher = URL.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String url = matcher.group();
            int schemeEnd = url.indexOf("://");
            String scheme = url.substring(0, schemeEnd);
            String rest = url.substring(schemeEnd + 3);
            String authority = rest.split("[/?#]", 2)[0];
            int at = authority.lastIndexOf('@');
            if (at >= 0) authority = authority.substring(at + 1);
            String shown = authority.isEmpty() ? scheme + "://" : scheme + "://" + authority;
            matcher.appendReplacement(out, Matcher.quoteReplacement(shown + "/…"));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** 页签号短码（前 8 位）：总览里不出现完整页签号，也不去找它的地址 */
    public static String shortTarget(String targetId) {
        if (targetId == null) return "";
        String trimmed = targetId.trim();
        return trimmed.length() <= 8 ? trimmed : trimmed.substring(0, 8);
    }

    /** 路径只取文件名；空路径返回 null */
    public static String artifactName(String path) {
        if (path == null) return null;
        String trimmed = path.trim();
        if (trimmed.isEmpty()) return null;
        int cut = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String name = trimmed.substring(cut + 1).trim();
        return name.isEmpty() ? null : name;
    }

    // ==================== 列表 ====================

    private static String state(Row row) {
        if (row.running) return "运行中";
        String status = row.taskStatus.trim().toLowerCase(Locale.ROOT);
        if ("paused".equals(status)) return "已暂停";
        if ("failed".equals(status)) return "失败";
        if (row.completionUnread) return "已结束未看";
        return "空闲";
    }

    private static String needsText(List<Need> needs) {
        LinkedHashSet<String> labels = new LinkedHashSet<String>();
        for (Need need : needs) labels.add(need.count > 1 ? need.label + "×" + need.count : need.label);
        return String.join("/", labels);
    }

    /** 一行（不带序号，详情里也用） */
    public static String line(Row row) {
        StringBuilder sb = new StringBuilder();
        if (row.hasNeeds()) sb.append('[').append(needsText(row.needs)).append("] ");
        sb.append(row.title);
        sb.append(" (").append(row.workspace).append(", ").append(state(row));
        if (row.leaseCount > 0) sb.append(", 租约").append(row.leaseCount).append("页");
        if (!row.loaded) sb.append(", 未加载");
        sb.append(')');
        return sb.toString();
    }

    /**
     * 列表正文。{@code sortedRows} 是 {@link #sort} 的结果；序号就是它在完整列表里的位置。
     *
     * @param total            排序后的对话总数（与 sortedRows.size() 相同；由调用方再报一次，避免两边口径不一）
     * @param activeLeases     浏览器里现有的全部租约数
     * @param unmappedLeases   其中持有方对不上任何对话的租约数
     * @param browserRunning   浏览器会话已经建出来了（没建就如实说没有租约，不去启动它）
     * @param currentSessionId 当前打开的对话号，可空
     */
    public static String renderList(List<Row> sortedRows, int total, int activeLeases, int unmappedLeases,
                                    boolean browserRunning, String currentSessionId) {
        List<Row> rows = sortedRows == null ? Collections.<Row>emptyList() : sortedRows;
        StringBuilder sb = new StringBuilder();
        sb.append("多对话任务总览（共 ").append(total).append(" 个对话；浏览器租约占用 ")
                .append(browserRunning ? activeLeases : 0).append(" 个页签）\n");
        sb.append("排序：等待人工 > 运行中 > 暂停/失败 > 其它；输入 /work show <序号> 详情，/work open <序号> 打开对话");
        int shown = Math.min(rows.size(), MAX_ROWS);
        for (int i = 0; i < shown; i++) {
            Row row = rows.get(i);
            sb.append("\n").append(row.index()).append(". ").append(line(row));
            if (currentSessionId != null && currentSessionId.equals(row.sessionId)) sb.append(" [当前对话]");
        }
        sb.append('\n');
        if (total == 0) sb.append("还没有对话；用 /new 新建一个");
        else if (total > shown) sb.append("共 ").append(total).append(" 个对话（显示前 ").append(shown)
                .append("，用 /work show <1-").append(total).append("> 查看详情）");
        else sb.append("共 ").append(total).append(" 个对话");
        if (!browserRunning) sb.append("；浏览器尚未启动，当前 0 个租约");
        if (browserRunning && unmappedLeases > 0) sb.append("；另有 ").append(unmappedLeases).append(" 个页签的租约不属于任何对话");
        sb.append('\n').append(SAFETY);
        return sb.toString();
    }

    // ==================== 详情 ====================

    /**
     * 详情正文。{@code detailLines} 是调用方按对话现读的几行（摘要、等待明细、租约、成果、最近消息），
     * 这里原样接在状态行后面。
     */
    public static String renderDetail(Row row, List<String> detailLines, int total) {
        StringBuilder sb = new StringBuilder();
        sb.append("对话 ").append(row.index()).append("：").append(line(row));
        sb.append("\n任务状态：").append(row.taskStatus.trim().isEmpty() ? "未记录" : row.taskStatus.trim())
                .append("；").append(row.loaded ? "已加载" : "未加载（只读了列表里的轻量信息）");
        if (detailLines != null) for (String detail : detailLines) if (detail != null && !detail.isEmpty()) sb.append('\n').append(detail);
        sb.append("\n打开对话：/work open ").append(row.index());
        sb.append('\n').append(SAFETY);
        return sb.toString();
    }

    /** 把序号参数读成 1 起的正整数；不是正整数返回 -1 */
    public static int parseIndex(String text) {
        if (text == null) return -1;
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.length() > 9) return -1;
        for (int i = 0; i < trimmed.length(); i++) if (trimmed.charAt(i) < '0' || trimmed.charAt(i) > '9') return -1;
        return "0".equals(trimmed) ? -1 : Integer.parseInt(trimmed);
    }

    public static String outOfRange(int total) {
        return total == 0 ? "序号超出范围（当前没有对话），请先输入 /work 查看列表"
                : "序号超出范围（当前 1.." + total + "），请先输入 /work 查看列表";
    }
}
