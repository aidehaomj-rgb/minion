package com.minion.gui;

import com.minion.core.agent.StatsLine;
import com.minion.core.agent.SessionTrace;
import com.minion.core.agent.TraceTimeline;
import com.minion.gui.session.SessionHandle;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.*;
import javafx.scene.control.cell.TextFieldTableCell;
import javafx.scene.control.SplitPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.TextAlignment;
import javafx.util.Duration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 「诊断」页：只读回放一个任务的结构化时间轴（开发说明 2026-12-06 W18）。
 *
 * <p>读 {@link TraceTimeline}，不碰会话、不往循环里发任何东西。上面是每轮耗时的条形图（条内分段：首 token 等待 /
 * 生成 / 工具 / 其余；子 Agent 各占一行；竖线是回放游标），可以拖游标或按播放沿时间走；下面各页是轮次明细、
 * 工具耗时排序、StopGate 判定理由、子 Agent 树和事件表。文件在后台线程读，读回来再上界面线程；任务进行中
 * 每 3 秒看一眼文件有没有变（按大小 + 修改时间），变了才重读。
 */
final class TraceReplayPane extends BorderPane implements AutoCloseable {
    private static final Color TTFT = Color.web("#e0a03a"), MODEL = Color.web("#4a90d9"), TOOL = Color.web("#4caf50"),
            OTHER = Color.web("#c9cdd4"), CHILD = Color.web("#26a69a"), FAILED = Color.web("#d9534f"),
            TEXT = Color.web("#55595f"), GRID = Color.web("#d0d4da"), CURSOR = Color.web("#d32f2f");
    private static final double LEFT = 66, RIGHT = 14, TOP = 8, AXIS = 20, LANE_MIN = 3, LANE_MAX = 16;
    private static final long[] TICKS = {100, 200, 500, 1000, 2000, 5000, 10000, 15000, 30000, 60000, 120000, 300000, 600000};

    private final ComboBox<RunItem> runs = new ComboBox<RunItem>();
    private final Label status = new Label("无活动会话");
    private final Slider cursor = new Slider(0, 1000, 0);
    private final Label clock = new Label("0ms");
    private final Label now = new Label();
    private final Button play = new Button("播放");
    private final ComboBox<String> speed = new ComboBox<String>(FXCollections.observableArrayList("1×", "4×", "16×", "60×"));
    private final RoundChart chart = new RoundChart();
    private final TableView<TraceTimeline.Round> roundTable = new TableView<TraceTimeline.Round>();
    private final TableView<TraceTimeline.ToolStat> toolTable = new TableView<TraceTimeline.ToolStat>();
    private final TableView<TraceTimeline.Stop> stopTable = new TableView<TraceTimeline.Stop>();
    private final TreeView<String> childTree = new TreeView<String>();
    private final TextArea childDetail = new TextArea();
    private final TableView<EventRow> eventTable = new TableView<EventRow>();
    private final TextField filter = new TextField();
    private TabPane tabs;
    private final ExecutorService loader = Executors.newSingleThreadExecutor(TraceReplayPane::daemon);
    private final AtomicLong generation = new AtomicLong();
    private final Timeline player = new Timeline();
    private final Timeline poller = new Timeline(new KeyFrame(Duration.seconds(3), e -> poll()));
    private volatile boolean closed;
    private Path file;
    private BooleanSupplier running = () -> false;
    private String stamp = "";
    private TraceTimeline.Timeline timeline;
    private TraceTimeline.Run run;
    private long cursorMs;
    private boolean scrubbed;        // 用户自己动过游标：任务进行中也不再跟着末端走
    private boolean sliderDriven;    // 这一下的游标值是程序自己设的，不算用户拖动
    private boolean playing;
    private int highlighted = -1;

    TraceReplayPane() {
        getStyleClass().add("trace-replay");
        status.getStyleClass().add("artifact-meta");
        Button refresh = new Button("刷新");
        refresh.setOnAction(e -> reload(false));
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox tools = new HBox(8, new Label("诊断回放"), runs, status, spacer, refresh);
        tools.setAlignment(Pos.CENTER_LEFT);
        tools.setPadding(new Insets(0, 0, 6, 0));
        setTop(tools);

        chart.setMinHeight(150);
        chart.setPrefHeight(210);
        clock.setMinWidth(64);
        now.getStyleClass().add("artifact-meta");
        now.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(now, Priority.ALWAYS);
        HBox controls = new HBox(8, play, speed, cursor, clock, now);
        controls.setAlignment(Pos.CENTER_LEFT);
        VBox timelineBox = new VBox(6, chart, controls);
        SplitPane agents = new SplitPane(childTree, childDetail);
        agents.setDividerPositions(.5);
        filter.setPromptText("筛选事件（类型 / 工具名 / 文字）");
        VBox events = new VBox(4, filter, eventTable);
        VBox.setVgrow(eventTable, Priority.ALWAYS);
        TabPane tabs = new TabPane(
                tab("轮次", roundTable), tab("工具耗时", toolTable), tab("StopGate 判定", stopTable),
                tab("子 Agent", agents), tab("事件", events));
        this.tabs = tabs;
        // 上面时间轴（按图的高度），下面明细占满剩下的
        VBox.setVgrow(tabs, Priority.ALWAYS);
        setCenter(new VBox(6, timelineBox, tabs));

        columns(roundTable, column("轮次", r -> String.valueOf(r.index), 44), column("开始", r -> format(r.startMs), 62),
                column("耗时", r -> r.endMs < 0 ? "进行中" : format(r.durationMs()), 66),
                column("模型", r -> format(r.modelMs), 62), column("TTFT", r -> r.ttftMs < 0 ? "-" : format(r.ttftMs), 62),
                column("工具（跨度/合计）", r -> format(r.toolSpanMs()) + " / " + format(r.toolTotalMs()), 118),
                column("调用", r -> String.valueOf(r.toolCalls), 44),
                column("输入", r -> StatsLine.formatTokens(r.inputTokens), 56),
                column("输出", r -> StatsLine.formatTokens(r.outputTokens), 56),
                column("finish", r -> r.finish + (r.ok ? "" : " ✕"), 92),
                column("KV 前缀", r -> r.prefixLabel(), 230));
        columns(toolTable, column("工具", s -> s.name, 150), column("次数", s -> String.valueOf(s.count), 56),
                column("失败", s -> String.valueOf(s.failures), 48), column("总耗时", s -> format(s.totalMs), 80),
                column("平均", s -> format(s.avgMs()), 70), column("最长", s -> format(s.maxMs), 80),
                column("占工具耗时", s -> run == null || run.totalToolMs() <= 0 ? "-"
                        : Math.round(100.0 * s.totalMs / run.totalToolMs()) + "%", 90));
        columns(stopTable, column("时间", s -> format(s.t), 64), column("status", s -> s.status, 96),
                column("来源", s -> s.source, 110), column("类型", s -> s.kind, 70),
                column("理由", s -> s.reason, 420), column("下一步", s -> s.nextStep, 220),
                column("有效", s -> s.valid ? "是" : "否", 48),
                column("备注", s -> (s.noProgress ? "无进展 " : "") + (s.recoverableReviewFailure ? "核验格式故障 " : "")
                        + (s.reviewUnavailable ? "核验器无结论 " : "") + "证据 " + s.evidence, 170));
        columns(eventTable, column("时间", r -> r.t, 70), column("类型", r -> r.type, 86),
                column("主体", r -> r.actor, 96), column("摘要", r -> r.summary, 640));
        filter.textProperty().addListener((o, a, b) -> applyFilter());
        childDetail.setEditable(false);
        childDetail.setWrapText(true);
        childTree.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> showChild(b == null ? null : b.getValue()));
        for (TableView<?> table : new TableView<?>[]{roundTable, toolTable, stopTable, eventTable}) {
            readableColumns(table);
            table.setEditable(false);
            // 列都是格式化好的文字，按表头排序只会按字符串排（10 排在 2 前面、1.2s 排在 950ms 前面），回放的顺序就乱了
            for (TableColumn<?, ?> column : table.getColumns()) column.setSortable(false);
            table.setPlaceholder(new Label("没有记录"));
        }

        runs.setPrefWidth(330);
        runs.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
            if (b != null && b.run != run) {
                run = b.run;      // 用户挑了另一个任务：从头看这一个，游标放到它的末端
                renderRun(true);
            }
        });
        speed.getSelectionModel().select("4×");
        play.setOnAction(e -> togglePlay());
        cursor.valueProperty().addListener((o, a, b) -> {
            if (sliderDriven) return;
            seek(b.longValue());
        });
        player.getKeyFrames().add(new KeyFrame(Duration.millis(50), e -> tick()));
        player.setCycleCount(Timeline.INDEFINITE);
        poller.setCycleCount(Timeline.INDEFINITE);
        poller.play();
    }

    private static Thread daemon(Runnable work) {
        Thread thread = new Thread(work, "trace-replay-loader");
        thread.setDaemon(true);
        return thread;
    }

    private static Tab tab(String title, Region content) {
        Tab tab = new Tab(title, content);
        tab.setClosable(false);
        return tab;
    }

    /** 只读文字列：值在取数据时就格式化好 */
    private static <T> TableColumn<T, String> column(String title, Function<T, String> value, double width) {
        TableColumn<T, String> column = new TableColumn<T, String>(title);
        column.setCellValueFactory(c -> new ReadOnlyObjectWrapper<String>(value.apply(c.getValue())));
        column.setCellFactory(TextFieldTableCell.forTableColumn());
        column.setPrefWidth(width);
        return column;
    }

    @SafeVarargs
    private static <T> void columns(TableView<T> target, TableColumn<T, String>... columns) {
        target.getColumns().addAll(columns);
    }

    /** 表比各列的可读宽度加起来宽：各列按比例摊满；窄（右侧栏不宽时）：各列保持可读宽度，出横向滚动条——
     *  不把「KV 前缀」「理由」这些要看的列挤成省略号。JavaFX 8 自带的摊满是近似均分，会把这些宽列反而压窄，所以自己算 */
    private static void readableColumns(TableView<?> table) {
        table.setColumnResizePolicy(resize -> {
            double preferred = 0;
            for (TableColumn<?, ?> column : table.getColumns()) preferred += column.getPrefWidth();
            double scale = preferred <= 0 ? 1 : Math.max(1, table.getWidth() / preferred);   // 只放大不缩小
            for (TableColumn<?, ?> column : table.getColumns()) {
                double width = column.getPrefWidth() * scale;
                column.setMinWidth(width);
                column.setMaxWidth(width);
            }
            return true;
        });
    }

    /** 指向一个会话的时间轴文件（null = 没有会话）。running：任务还在跑时游标跟着末端走 */
    void showTrace(Path traceFile, BooleanSupplier isRunning) {
        file = traceFile;
        running = isRunning == null ? () -> false : isRunning;
        scrubbed = false;
        stopPlay();
        run = null;       // 换了会话：上一个会话的游标位置不带过来
        timeline = null;
        cursorMs = 0;
        reload(false);
    }

    void setSession(SessionHandle handle) {
        if (handle == null || handle.loop == null) {
            showTrace(null, null);
            return;
        }
        final SessionHandle current = handle;
        showTrace(SessionTrace.file(Paths.get(current.loop.workspace().workDir()), current.id), () -> current.running);
    }

    // ---- 读取 ----

    private void poll() {
        if (closed || file == null || getScene() == null || getScene().getWindow() == null || !getScene().getWindow().isShowing()) return;
        if (!isVisible()) return;
        String current = stampOf(file);
        if (current.equals(stamp)) return;
        reload(running.getAsBoolean() && !scrubbed);
    }

    private static String stampOf(Path path) {
        try {
            return Files.size(path) + "@" + Files.getLastModifiedTime(path).toMillis();
        } catch (IOException | RuntimeException missing) {
            return "";
        }
    }

    private void reload(boolean follow) {
        final Path target = file;
        final long ticket = generation.incrementAndGet();
        final int keepRun = run == null ? -1 : run.index;
        final boolean fresh = run == null;   // 第一次看到这个会话的时间轴：游标放到末端（任务进行中就跟着走）
        if (target == null) {
            stamp = "";
            timeline = null;
            run = null;
            runs.getItems().clear();
            renderRun(false);
            return;
        }
        status.setText("正在读取…");
        loader.execute(() -> {
            final String seen = stampOf(target);
            final TraceTimeline.Timeline loaded;
            try {
                loaded = TraceTimeline.read(target);
            } catch (IOException | RuntimeException unreadable) {   // 被占用 / 读到一半失败：这一页先当空的
                Platform.runLater(() -> {
                    if (!closed && ticket == generation.get()) status.setText("时间轴文件读不出来");
                });
                return;
            }
            Platform.runLater(() -> {
                if (closed || ticket != generation.get()) return;
                stamp = seen;
                timeline = loaded;
                List<RunItem> items = new ArrayList<RunItem>();
                TraceTimeline.Run keep = null;
                for (TraceTimeline.Run candidate : loaded.runs) {
                    items.add(new RunItem(candidate));
                    if (candidate.index == keepRun) keep = candidate;
                }
                runs.getItems().setAll(items);
                run = keep != null ? keep : loaded.last();
                int at = 0;
                for (int i = 0; i < items.size(); i++)
                    if (items.get(i).run == run) at = i;
                if (!items.isEmpty()) runs.getSelectionModel().select(at);
                renderRun(follow || fresh);
            });
        });
    }

    private void renderRun(boolean follow) {
        roundTable.getItems().clear();
        toolTable.getItems().clear();
        stopTable.getItems().clear();
        childTree.setRoot(null);
        childDetail.clear();
        if (run == null) {
            applyFilter();
            status.setText(timeline == null ? "无活动会话"
                    : timeline.runs.isEmpty() ? "这个会话还没有时间轴" : "时间轴文件读不出来");
            now.setText("");
            chart.draw();
            return;
        }
        roundTable.getItems().setAll(run.rounds);
        toolTable.getItems().setAll(run.ranking());
        stopTable.getItems().setAll(run.stops);
        TreeItem<String> root = new TreeItem<String>("主 Agent" + (run.prompt.isEmpty() ? "" : "：" + firstLine(run.prompt)));
        root.setExpanded(true);
        for (TraceTimeline.Child child : run.children) {
            root.getChildren().add(new TreeItem<String>(shortId(child.id) + "  " + format(child.durationMs()) + "  请求 "
                    + child.requests + "  工具 " + child.tools.size() + (child.endMs < 0 ? "  未结束" : "")));
        }
        childTree.setRoot(root);
        applyFilter();
        long span = Math.max(1000L, run.durationMs());
        sliderDriven = true;
        cursor.setMax(span);
        if (follow || cursorMs > span) cursorMs = run.durationMs();
        cursor.setValue(cursorMs);
        sliderDriven = false;
        status.setText("任务 " + run.index + " · " + run.rounds.size() + " 轮 · " + format(run.durationMs()) + " · "
                + (run.ended ? "已结束" : "进行中") + (run.cut ? " · 超过上限，后面的没有记录" : "")
                + (run.rounds.isEmpty() || run.rounds.get(0).prefixTracked ? "" : " · 未开启缓存打破检测，KV 前缀未跟踪"));
        setCursor(cursorMs);
    }

    // ---- 回放 ----

    private void togglePlay() {
        if (playing) {
            stopPlay();
            return;
        }
        if (run == null) return;
        if (cursorMs >= run.durationMs()) setCursor(0);   // 已经在末端：从头放
        playing = true;
        play.setText("暂停");
        player.play();
    }

    private void stopPlay() {
        playing = false;
        play.setText("播放");
        player.stop();
    }

    private void tick() {
        if (run == null || closed) {
            stopPlay();
            return;
        }
        setCursor(cursorMs + 50L * factor());
        if (cursorMs >= run.durationMs()) stopPlay();
    }

    private long factor() {
        String chosen = speed.getSelectionModel().getSelectedItem();
        try {
            return Long.parseLong(chosen.replace("×", "").trim());
        } catch (RuntimeException notANumber) {
            return 1L;
        }
    }

    private void seek(long ms) {
        scrubbed = true;
        stopPlay();
        setCursor(ms);
    }

    private void setCursor(long ms) {
        long end = run == null ? 0L : run.durationMs();
        cursorMs = Math.max(0L, Math.min(ms, end));
        sliderDriven = true;
        cursor.setValue(cursorMs);
        sliderDriven = false;
        clock.setText(format(cursorMs));
        now.setText(describe(cursorMs));
        chart.draw();
        highlight();
    }

    /** 游标处正在发生什么（回放时的一行字） */
    private String describe(long ms) {
        if (run == null) return "";
        List<String> tools = new ArrayList<String>();
        List<String> children = new ArrayList<String>();
        TraceTimeline.Round round = null;
        for (TraceTimeline.Round candidate : run.rounds) {
            if (round == null && ms >= candidate.startMs && (candidate.endMs < 0 || ms < candidate.endMs)) round = candidate;
            for (TraceTimeline.ToolCall call : candidate.tools)
                if (call.startMs <= ms && (!call.finished || call.endMs > ms)) tools.add(call.name);
        }
        for (TraceTimeline.Child child : run.children)
            if (child.startMs >= 0 && child.startMs <= ms && (child.endMs < 0 || child.endMs > ms)) children.add(shortId(child.id));
        StringBuilder out = new StringBuilder();
        if (round == null) out.append(ms <= 0 ? "任务开始" : "任务已结束");
        else if (ms <= round.startMs + Math.max(0L, round.ttftMs)) out.append("第 ").append(round.index).append(" 轮：等待首 token");
        else if (ms <= round.startMs + round.modelMs) out.append("第 ").append(round.index).append(" 轮：模型生成中");
        else if (!tools.isEmpty()) out.append("第 ").append(round.index).append(" 轮：工具 ").append(tools);
        else {
            out.append("第 ").append(round.index).append(" 轮：");
            TraceTimeline.Stop stop = null;
            TraceTimeline.Stop block = null;
            boolean compacting = false;
            for (TraceTimeline.Event event : run.events) {
                if (event.t > ms) break;
                if ("compaction".equals(event.type)) compacting = "start".equals(event.field("status"));
            }
            for (TraceTimeline.Stop candidate : run.stops)
                if (candidate.t <= ms && candidate.t >= round.startMs) stop = candidate;
            for (TraceTimeline.Stop candidate : run.stops)
                if (candidate.t > ms && block == null) block = candidate;
            // 判定落定前：这一轮在等门禁（核验中）或在压缩上下文；落定后写出理由
            out.append(compacting ? "上下文压缩中"
                    : stop != null ? "StopGate " + stop.status + "：" + stop.reason
                    : block != null ? "完成度门禁核验中" : "整理上下文 / 等待下一步");
        }
        if (!children.isEmpty()) out.append("   子 Agent 运行中：").append(children);
        return out.toString();
    }

    private void applyFilter() {
        List<EventRow> rows = new ArrayList<EventRow>();
        if (run != null) {
            String needle = filter.getText() == null ? "" : filter.getText().trim().toLowerCase(Locale.ROOT);
            for (TraceTimeline.Event event : run.events) {
                EventRow row = new EventRow(event);
                if (needle.isEmpty() || (row.type + " " + row.actor + " " + row.summary).toLowerCase(Locale.ROOT).contains(needle))
                    rows.add(row);
            }
        }
        eventTable.getItems().setAll(rows);
        highlighted = -1;
        highlight();
    }

    /** 事件表里选中游标处的那一条；播放时跟着滚 */
    private void highlight() {
        if (run == null || eventTable.getItems().isEmpty()) return;
        int at = -1;
        List<EventRow> rows = eventTable.getItems();
        for (int i = 0; i < rows.size(); i++)
            if (rows.get(i).event.t <= cursorMs) at = i;
        if (at < 0) return;
        if (at != highlighted) {
            highlighted = at;
            eventTable.getSelectionModel().clearAndSelect(at);
        }
        if (playing) eventTable.scrollTo(at);
    }

    private void showChild(String value) {
        childDetail.clear();
        if (run == null || value == null) return;
        for (TraceTimeline.Child child : run.children) {
            if (!value.startsWith(shortId(child.id))) continue;
            StringBuilder out = new StringBuilder("ID: ").append(child.id).append("\n说明: ").append(child.description)
                    .append("\n耗时: ").append(child.durationMs() < 0 ? "未结束" : format(child.durationMs()))
                    .append("\n请求: ").append(child.requests).append("  输入 ").append(StatsLine.formatTokens(child.inputTokens))
                    .append("  输出 ").append(StatsLine.formatTokens(child.outputTokens))
                    .append("\n工具: ").append(child.tools.size()).append(" 次，共 ").append(format(child.toolTotalMs()));
            for (TraceTimeline.ToolCall call : child.tools)
                out.append("\n  ").append(call.name).append("  ").append(call.finished ? format(call.durationMs()) : "进行中")
                        .append(call.ok || !call.finished ? "" : "  失败").append("  ").append(singleLine(call.args));
            out.append("\n结果:\n").append(child.summary);
            childDetail.setText(out.toString());
            return;
        }
    }

    // ---- 给自测看的只读快照 ----
    int shownRounds() { return roundTable.getItems().size(); }
    List<String> toolOrder() {
        List<String> out = new ArrayList<String>();
        for (TraceTimeline.ToolStat stat : toolTable.getItems()) out.add(stat.name);
        return out;
    }
    int shownStops() { return stopTable.getItems().size(); }
    int childCount() { return childTree.getRoot() == null ? 0 : childTree.getRoot().getChildren().size(); }
    int shownEvents() { return eventTable.getItems().size(); }
    int runCount() { return runs.getItems().size(); }
    boolean playing() { return playing; }
    int selectedEvent() { return eventTable.getSelectionModel().getSelectedIndex(); }
    long cursorMs() { return cursorMs; }
    String headline() { return now.getText(); }
    String statusText() { return status.getText(); }
    int lanesDrawn() { return chart.lanes; }
    boolean columnsAreNotSortable() {
        for (TableView<?> table : new TableView<?>[]{roundTable, toolTable, stopTable, eventTable})
            for (TableColumn<?, ?> column : table.getColumns())
                if (column.isSortable()) return false;
        return true;
    }

    void playFromStart() {
        if (run != null) setCursor(0);
        togglePlay();
    }
    void playbackSpeed(String label) { speed.getSelectionModel().select(label); }
    void selectTab(int index) { tabs.getSelectionModel().select(index); }
    void seekTo(long ms) { seek(ms); }
    void filterEvents(String text) { filter.setText(text); }

    @Override public void close() {
        closed = true;
        generation.incrementAndGet();
        stopPlay();
        poller.stop();
        loader.shutdownNow();
    }

    // ---- 小件 ----

    static final class RunItem {
        final TraceTimeline.Run run;
        RunItem(TraceTimeline.Run run) { this.run = run; }
        @Override public String toString() {
            String at = run.startedAt <= 0 ? "" : new SimpleDateFormat("MM-dd HH:mm:ss").format(new Date(run.startedAt)) + "  ";
            return "任务 " + run.index + "  " + at + (run.ended ? "已结束 " : "进行中 ") + format(run.durationMs());
        }
    }

    static final class EventRow {
        final TraceTimeline.Event event;
        final String t, type, actor, summary;
        EventRow(TraceTimeline.Event event) {
            this.event = event;
            t = format(event.t);
            type = event.type;
            actor = event.child == null ? "主 Agent" : shortId(childId(event.child));
            summary = event.summary();
        }
    }

    private static String childId(String child) { return child == null ? "" : child; }

    static String format(long ms) {
        if (ms < 0) return "-";
        if (ms < 1000) return ms + "ms";
        if (ms < 60000) return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
        return ms / 60000 + "m " + String.format(Locale.ROOT, "%02d", ms / 1000 % 60) + "s";
    }

    /** 子 Agent 的 ID 是 UUID：界面上只留前 8 位 */
    static String shortId(String id) {
        if (id == null) return "";
        return id.length() <= 12 ? id : id.substring(0, 8);
    }

    private static String firstLine(String text) {
        int line = text.indexOf('\n');
        String one = line < 0 ? text : text.substring(0, line);
        return one.length() <= 60 ? one : one.substring(0, 60) + "…";
    }

    private static String singleLine(String text) {
        return text == null ? "" : text.replace("\n", " ");
    }

    /** 每轮耗时条形图：一行一轮，条内依次是首 token 等待 / 生成 / 工具 / 其余；子 Agent 各一行；竖线是回放游标 */
    private final class RoundChart extends Region {
        private final Canvas canvas = new Canvas();
        volatile int lanes;   // FX 线程写、自测线程读
        RoundChart() {
            getChildren().add(canvas);
            canvas.widthProperty().bind(widthProperty());
            canvas.heightProperty().bind(heightProperty());
            canvas.widthProperty().addListener((o, a, b) -> draw());
            canvas.heightProperty().addListener((o, a, b) -> draw());
            canvas.setOnMouseClicked(e -> seek(at(e.getX())));
            canvas.setOnMouseDragged(e -> seek(at(e.getX())));
        }
        private long at(double x) {
            long span = run == null ? 1000L : Math.max(1000L, run.durationMs());
            return (long) ((x - LEFT) / Math.max(1, canvas.getWidth() - LEFT - RIGHT) * span);
        }
        void draw() {
            double w = canvas.getWidth(), h = canvas.getHeight();
            GraphicsContext g = canvas.getGraphicsContext2D();
            g.clearRect(0, 0, w, h);
            lanes = 0;
            if (run == null) {
                g.setFill(TEXT);
                g.setFont(Font.font(12));
                g.setTextAlign(TextAlignment.CENTER);
                g.fillText(file == null ? "无活动会话"
                        : timeline != null && !timeline.runs.isEmpty() ? "时间轴文件读不出来" : "这个会话还没有时间轴", w / 2, h / 2);
                g.setTextAlign(TextAlignment.LEFT);
                return;
            }
            long span = Math.max(1000L, run.durationMs());
            double plot = Math.max(1, w - LEFT - RIGHT);
            lanes = run.rounds.size() + run.children.size();
            double lane = Math.max(LANE_MIN, Math.min(LANE_MAX, (h - TOP - AXIS) / Math.max(1, lanes)));
            boolean label = lane >= 9;
            double y = TOP;
            g.setFont(Font.font(11));
            for (TraceTimeline.Round round : run.rounds) {
                double x0 = x(round.startMs, plot, span);
                double x1 = x(Math.max(round.responseMs, round.endMs < 0 ? run.durationMs() : round.endMs), plot, span);
                g.setFill(OTHER);
                g.fillRect(x0, y, Math.max(1, x1 - x0), lane - 1);
                if (round.firstToolMs() >= 0) {
                    g.setFill(TOOL);
                    g.fillRect(x(round.firstToolMs(), plot, span), y,
                            Math.max(1, x(round.lastToolMs(), plot, span) - x(round.firstToolMs(), plot, span)), lane - 1);
                }
                g.setFill(round.ok ? MODEL : FAILED);
                g.fillRect(x0, y, Math.max(1, x(round.startMs + round.modelMs, plot, span) - x0), lane - 1);
                if (round.ttftMs > 0 && round.ttftMs <= round.modelMs) {
                    g.setFill(TTFT);
                    g.fillRect(x0, y, Math.max(1, x(round.startMs + round.ttftMs, plot, span) - x0), lane - 1);
                }
                if (round.prefixChanged) {   // 行首一道紫：这一轮的 KV 前缀变过
                    g.setFill(Color.MAGENTA);
                    g.fillRect(LEFT - 5, y, 3, lane - 1);
                }
                if (label) {
                    g.setFill(TEXT);
                    g.setTextAlign(TextAlignment.RIGHT);
                    g.fillText(String.valueOf(round.index), LEFT - 9, y + lane - 3);
                    g.setTextAlign(TextAlignment.LEFT);
                }
                y += lane;
            }
            for (TraceTimeline.Child child : run.children) {
                double x0 = x(Math.max(0L, child.startMs), plot, span);
                double x1 = x(child.endMs < 0 ? run.durationMs() : child.endMs, plot, span);
                g.setFill(CHILD);
                g.fillRect(x0, y, Math.max(1, x1 - x0), lane - 1);
                if (label) {
                    g.setFill(TEXT);
                    g.setTextAlign(TextAlignment.RIGHT);
                    g.fillText(shortId(child.id), LEFT - 9, y + lane - 3);
                    g.setTextAlign(TextAlignment.LEFT);
                }
                y += lane;
            }
            g.setLineWidth(1);
            for (TraceTimeline.Event event : run.events)
                if ("compaction".equals(event.type) && "start".equals(event.field("status"))) {
                    g.setStroke(Color.web("#7e57c2"));   // 上下文压缩：竖线
                    g.strokeLine(x(event.t, plot, span), TOP - 2, x(event.t, plot, span), y + 2);
                }
            g.setStroke(GRID);
            g.strokeLine(LEFT, y + 4, w - RIGHT, y + 4);
            g.setFill(TEXT);
            long tick = TICKS[TICKS.length - 1];
            for (long candidate : TICKS)
                if (span / candidate <= 10) {
                    tick = candidate;
                    break;
                }
            for (long ms = 0; ms <= span; ms += tick) {
                double x = x(ms, plot, span);
                g.strokeLine(x, y + 4, x, y + 8);
                g.fillText(format(ms), x + 3, y + AXIS);
            }
            g.setStroke(CURSOR);
            g.setLineWidth(1.5);
            g.strokeLine(x(cursorMs, plot, span), TOP - 3, x(cursorMs, plot, span), y + 9);
            g.setLineWidth(1);
        }
        private double x(long ms, double plot, long span) {
            return LEFT + plot * ms / span;
        }
    }
}
