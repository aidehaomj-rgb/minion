package com.minion.gui.chat;

import com.minion.core.agent.TaskState;
import com.minion.gui.chat.TranscriptModel.AgentCell;
import com.minion.gui.chat.TranscriptModel.AgentsBlock;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.SessionHandle;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 子 Agent 矩阵卡（路线图 T02）：子 agent 的启动、工具与实时输出聚到一张卡里，不再平铺进主对话流。
 * 卡片够宽时排两列、窄时单列；每个子 agent 一格——状态灯、短 ID 与分工、已用时与 Token、
 * 正在执行的工具、3 行实时输出。点格子弹出明细（完整输出与工具记录），运行中的可以单独终止。
 * 全部返回后卡片定格；之后再有新的子 agent 启动则另开一张。
 */
final class AgentsCard extends VBox implements BlockView {

    /** 卡片内容区不窄于这个宽度时排两列 */
    static final int TWO_COLUMN_MIN_WIDTH = 560;
    static final double GAP = 8;

    private final AgentsBlock block;
    private final SessionHandle handle;
    private final Label header = new Label();
    private final GridPane grid = new GridPane();
    /** 当前排成几列：卡片宽度变化时在 1 与 2 之间切换 */
    private int columns;
    private final Map<AgentCell, AgentRow> rows = new IdentityHashMap<AgentCell, AgentRow>();
    /** 有子 agent 在跑且卡片在屏时每秒刷新一次：已用时、Token、状态灯、明细弹窗 */
    private Timeline clock;
    private boolean blink;
    private Stage details;
    private AgentCell detailsCell;
    private TextArea detailsText;
    private Button stopButton;
    /** 运行期补充指令输入（路线图 T15）：只在子 agent 运行中显示 */
    private HBox steerRow;
    private TextField steerInput;

    AgentsCard(AgentsBlock block, SessionHandle handle) {
        this.block = block;
        this.handle = handle;
        getStyleClass().add("flow-agents");
        header.getStyleClass().add("flow-agents-header");
        grid.setHgap(GAP);
        grid.setVgap(GAP);
        setSpacing(8);
        setPadding(new Insets(9, 12, 9, 12));
        getChildren().addAll(header, grid);
    }

    /** 排几列（纯函数，可单测）：卡片内容区够宽排两列，否则单列 */
    static int columns(double inner) {
        return inner >= TWO_COLUMN_MIN_WIDTH ? 2 : 1;
    }

    /**
     * 父容器每次布局都会按实际宽度来问高度。列数直接决定卡片多高（窄卡片两格上下叠），
     * 所以在回答高度之前先把列数对齐到这个宽度——同一轮布局里高度与排法就是一致的，
     * 不会出现按单列算好高度、排法却已是两列而留出一段空白的情况。
     */
    @Override protected double computePrefHeight(double width) {
        arrange(width);
        return super.computePrefHeight(width);
    }

    @Override protected double computeMinHeight(double width) {
        arrange(width);
        return super.computeMinHeight(width);
    }

    /** 按给定宽度排格子：列数变化时重建列约束并把每一格放到位 */
    private void arrange(double width) {
        if (width < 0) return;
        int wanted = columns(width - getPadding().getLeft() - getPadding().getRight());
        if (wanted == columns) return;
        columns = wanted;
        grid.getColumnConstraints().clear();
        for (int i = 0; i < columns; i++) {
            ColumnConstraints column = new ColumnConstraints();
            column.setPercentWidth(100.0 / columns);
            column.setHgrow(Priority.ALWAYS);
            column.setFillWidth(true);
            grid.getColumnConstraints().add(column);
        }
        placeTiles();
    }

    /** 每格按顺序放进网格：先横后纵 */
    private void placeTiles() {
        if (columns == 0) return;
        List<Node> tiles = grid.getChildren();
        for (int i = 0; i < tiles.size(); i++) grid.setConstraints(tiles.get(i), i % columns, i / columns);
    }

    @Override public void update() {
        int running = block.runningCount();
        header.setText(block.live && running > 0
                ? "子 Agent · " + running + " 个运行中 / 共 " + block.cells.size()
                : "子 Agent · 共 " + block.cells.size() + "，已全部返回");
        getStyleClass().remove("flow-agents-live");
        if (block.live && running > 0) getStyleClass().add("flow-agents-live");
        List<AgentCell> order = new ArrayList<AgentCell>(block.cells.values());
        for (int i = 0; i < order.size(); i++) {
            AgentCell cell = order.get(i);
            AgentRow row = rows.get(cell);
            if (row == null) {
                row = new AgentRow(cell);
                rows.put(cell, row);
                grid.getChildren().add(i, row);
            }
            row.refresh();
        }
        arrange(getWidth());
        placeTiles();
        syncClock();
        refreshDetails();
    }

    // ==================== 计时与状态灯 ====================

    private boolean onScreen() {
        Scene scene = getScene();
        Window window = scene == null ? null : scene.getWindow();
        return window != null && window.isShowing();
    }

    private void syncClock() {
        boolean needed = block.live && block.runningCount() > 0 && onScreen();
        if (needed && clock == null) {
            clock = new Timeline(new KeyFrame(Duration.seconds(1), e -> tick()));
            clock.setCycleCount(Timeline.INDEFINITE);
            clock.play();
        } else if (!needed && clock != null) {
            clock.stop();   // 动画强引用节点：卡片离屏或全部返回时必须停，防泄漏
            clock = null;
        }
    }

    private void tick() {
        if (!onScreen()) {     // 会话切走后卡片仍在缓存里：停表，回到屏上再有事件时重开
            syncClock();
            return;
        }
        blink = !blink;
        for (AgentRow row : rows.values()) row.refreshTime();
        refreshDetails();
    }

    private TaskState.Child child(String id) {
        if (handle == null || handle.session == null || handle.session.taskState == null) return null;
        List<TaskState.Child> children = handle.session.taskState.children;
        synchronized (handle.session.taskState) {
            for (TaskState.Child child : children) if (child.id.equals(id)) return child;
        }
        return null;
    }

    static String modeLabel(String mode) {
        return "explore".equals(mode) || "plan".equals(mode) ? "只读"
                : "worker".equals(mode) ? "读写" : mode == null ? "" : mode;
    }

    static String tokens(int count) {
        if (count <= 0) return "";
        return count >= 1000 ? String.format(Locale.ROOT, "%.1fk", count / 1000.0) : String.valueOf(count);
    }

    /** 用时与 Token 的一行（纯函数，可单测）：都没有时返回空串 */
    static String meter(long elapsedMillis, boolean running, int contextTokens) {
        String time = running || elapsedMillis >= TimelineCard.MIN_DURATION_MS
                ? TimelineCard.Format.duration(elapsedMillis) : "";
        String tokens = tokens(contextTokens);
        if (time.isEmpty()) return tokens.isEmpty() ? "" : tokens + " tok";
        return tokens.isEmpty() ? time : time + " · " + tokens + " tok";
    }

    private static long elapsed(AgentCell cell) {
        return (cell.running ? System.currentTimeMillis() : cell.endedAt) - cell.startedAt;
    }

    // ==================== 明细弹窗 ====================

    private void openDetails(AgentCell cell) {
        if (details == null) details = buildDetails();
        if (detailsCell != cell) steerInput.clear();   // 换了对象：上一份没发出去的草稿不能发给别的子 agent
        detailsCell = cell;
        details.setTitle("子 Agent " + shortId(cell.id));
        if (details.getOwner() == null && getScene() != null && getScene().getWindow() != null)
            details.initOwner(getScene().getWindow());
        details.show();
        refreshDetails();   // 弹出时按当前状态定一次“终止 / 补充指令”两行的可见性，不等下一秒
    }

    /** 测试用：补充指令输入行当前是否显示（只在子 agent 运行中显示）。 */
    boolean steerInputShown() { return steerRow != null && steerRow.isVisible(); }

    private Stage buildDetails() {
        Stage stage = new Stage();
        Label title = new Label("子 agent 的完整输出与工具记录（每秒刷新）。终止只影响这一个子 agent，保留断点与已产出的记录。");
        title.setWrapText(true);
        title.getStyleClass().add("flow-agent-detail-title");
        detailsText = new TextArea();
        detailsText.setEditable(false);
        detailsText.setWrapText(true);
        detailsText.getStyleClass().add("flow-agent-detail-text");
        detailsText.setPrefSize(680, 420);
        stopButton = new Button("终止这个子 Agent");
        stopButton.getStyleClass().add("btn-danger");
        stopButton.setTooltip(new Tooltip("中断这个子 agent；其他子 agent 与主任务不受影响"));
        stopButton.setOnAction(e -> stop(detailsCell));
        // 路线图 T15：运行中的子 agent 可以补一句指令，不用停掉重来；回车等同点「发送补充」
        steerInput = new TextField();
        steerInput.setPromptText("给这个子 agent 补充一句指令（回车发送）");
        HBox.setHgrow(steerInput, Priority.ALWAYS);
        Button sendSteer = new Button("发送补充");
        sendSteer.getStyleClass().add("btn-guide-now");
        sendSteer.setTooltip(new Tooltip("补充指令在它当前这批工具调用结束后、下一次请求前生效；不中断它正在做的事"));
        sendSteer.setOnAction(e -> steer(detailsCell));
        steerInput.setOnAction(e -> steer(detailsCell));
        steerInput.setOnKeyReleased(e -> { if (e.getCode() == KeyCode.ESCAPE) steerInput.clear(); });
        steerRow = new HBox(8, steerInput, sendSteer);
        steerRow.setAlignment(Pos.CENTER_LEFT);
        steerRow.setVisible(false);                    // 只在子 agent 运行中显示（refreshDetails 决定）
        steerRow.setManaged(false);
        Button close = new Button("关闭");
        close.getStyleClass().add("btn-ghost");
        close.setOnAction(e -> stage.hide());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox buttons = new HBox(8, stopButton, spacer, close);
        buttons.setAlignment(Pos.CENTER_LEFT);
        VBox root = new VBox(10, title, detailsText, steerRow, buttons);
        root.getStyleClass().addAll("runtime-workbench", "minion-workbench");
        root.setPadding(new Insets(12));
        com.minion.gui.theme.Theme.apply(root, com.minion.gui.theme.Theme.activeId());
        Scene scene = new Scene(root);
        scene.getStylesheets().addAll(com.minion.gui.theme.Theme.STYLESHEET, com.minion.gui.theme.Theme.WORKBENCH);
        stage.setScene(scene);
        stage.setOnHidden(e -> { steerInput.clear(); detailsCell = null; });
        return stage;
    }

    private void stop(AgentCell cell) {
        if (cell == null || handle == null || handle.deleted) return;
        boolean stopped = handle.loop != null && handle.loop.stopSubAgent(cell.id);
        handle.controller.onSystem(stopped ? "已请求停止子 Agent " + shortId(cell.id) + "，保留断点"
                : "子 Agent " + shortId(cell.id) + " 不在运行");
    }

    /** 发送补充指令（路线图 T15）；结果文案是纯函数，便于单测。 */
    private void steer(AgentCell cell) {
        if (cell == null || handle == null || handle.deleted) return;
        String text = steerInput.getText();
        boolean queued = !text.trim().isEmpty() && handle.loop != null && handle.loop.steerSubAgent(cell.id, text, true);
        handle.controller.onSystem(steerMessage(shortId(cell.id), text, queued));
        if (queued) steerInput.clear();
    }

    static String steerMessage(String shortId, String text, boolean queued) {
        if (text == null || text.trim().isEmpty()) return "请先输入要补充的指令";
        return queued ? "补充指令已排入子 Agent " + shortId + " 的待处理队列，会在它当前这批工具调用结束后生效"
                : "子 Agent " + shortId + " 不在运行或待处理的补充已满，指令未排入";
    }

    /** 弹窗正文（纯函数，可单测） */
    static String detailText(AgentCell cell, String mode, int contextTokens) {
        return detailText(cell, mode, contextTokens, null);
    }

    static String detailText(AgentCell cell, String mode, int contextTokens, List<String> steers) {
        return detailText(cell, mode, contextTokens, steers, null);
    }

    /** @param artifactSummary 子任务成果出处的只读摘要（2.4.45 B1）；没有清单时为 null，不显示这一段 */
    static String detailText(AgentCell cell, String mode, int contextTokens, List<String> steers, String artifactSummary) {
        StringBuilder out = new StringBuilder();
        out.append(cell.running ? "运行中" : "已返回").append(" · ").append(modeLabel(mode));
        String meter = meter(elapsed(cell), cell.running, contextTokens);
        if (!meter.isEmpty()) out.append(" · ").append(meter);
        out.append("\n分工：").append(cell.label).append("\n\n—— 输出 ——\n");
        out.append(cell.text.length() == 0 ? "（尚无输出）" : cell.text.toString());
        if (artifactSummary != null && !artifactSummary.trim().isEmpty())
            out.append("\n—— 成果出处 ——\n").append(artifactSummary.trim()).append('\n');
        out.append("\n\n—— 工具记录 ——\n");
        if (cell.toolLog.isEmpty()) out.append("（尚未调用工具）");
        for (String line : cell.toolLog) out.append("· ").append(line).append('\n');
        if (steers != null && !steers.isEmpty()) {
            out.append("\n—— 已排入的补充指令（").append(steers.size()).append(" 条）——\n");
            for (String line : steers) out.append("· ").append(line).append('\n');
        }
        return out.toString();
    }

    /** 每秒刷新时要不要跟着拉到底：只有本来就停在底部、且没有选中文字时才跟随 */
    static boolean followsOutput(boolean atBottom, boolean nothingSelected) {
        return atBottom && nothingSelected;
    }

    private void refreshDetails() {
        if (details == null || detailsCell == null || !details.isShowing()) return;
        TaskState.Child state = child(detailsCell.id);
        String next = detailText(detailsCell, state == null ? null : state.mode,
                state == null ? 0 : state.contextTokens, state == null ? null : state.steers,
                state == null ? null : state.artifactSummary);
        // 每秒刷新时：用户正在往上翻或选中了文字，就不再强行拉到底（以前每秒 setScrollTop(MAX)，运行期间没法看前面的输出）
        double height = detailsText.getHeight();
        javafx.scene.Node contentNode = detailsText.lookup(".content");
        double content = contentNode instanceof javafx.scene.layout.Region
                ? ((javafx.scene.layout.Region) contentNode).getHeight() : 0;
        boolean atBottom = height <= 0 || content <= 0 || content - detailsText.getScrollTop() - height < 48;
        boolean follow = followsOutput(atBottom, detailsText.getSelection().getLength() == 0);
        double previousTop = detailsText.getScrollTop();
        if (!next.equals(detailsText.getText())) detailsText.setText(next);
        if (follow) detailsText.setScrollTop(Double.MAX_VALUE);
        else detailsText.setScrollTop(previousTop);
        boolean running = detailsCell.running;
        stopButton.setVisible(running);
        stopButton.setManaged(running);
        steerRow.setVisible(running);
        steerRow.setManaged(running);
    }

    static String shortId(String id) {
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    // ==================== 单个子 agent 的格 ====================

    final class AgentRow extends VBox {
        private final AgentCell cell;
        private final SVGPath dot = IconFactory.dot();
        private final Label title = new Label();
        private final Label elapsed = new Label();
        private final Label tool = new Label();
        private final Label tail = new Label();
        private String lastSignature = "";

        AgentRow(AgentCell cell) {
            this.cell = cell;
            getStyleClass().add("flow-agent");
            IconFactory.size(dot, 10);
            dot.getStyleClass().add("flow-agent-dot");
            title.setMinWidth(0);
            title.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            title.getStyleClass().add("flow-agent-title");
            elapsed.setMinWidth(Region.USE_PREF_SIZE);
            elapsed.getStyleClass().add("flow-agent-elapsed");
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            HBox.setHgrow(title, Priority.ALWAYS);
            HBox top = new HBox(8, dot, title, spacer, elapsed);
            top.setAlignment(Pos.CENTER_LEFT);
            tool.setMinWidth(0);
            tool.setWrapText(true);
            tool.getStyleClass().add("flow-agent-tool");
            tail.setMinWidth(0);
            tail.setWrapText(true);
            tail.getStyleClass().add("flow-agent-tail");
            setSpacing(3);
            setCursor(Cursor.HAND);
            Tooltip.install(this, new Tooltip("查看完整输出与工具记录"));
            setOnMouseClicked(e -> openDetails(cell));
            setMaxWidth(Double.MAX_VALUE);   // 填满所在网格单元
            getChildren().addAll(top, tool, tail);
        }

        void refresh() {
            String toolText = cell.currentTool == null ? "" : "正在执行 " + ToolLabels.verb(cell.currentTool);
            TaskState.Child state0 = child(cell.id);
            String signature = cell.running + "|" + toolText + "|" + cell.text.length() + "|" + cell.label
                    + "|" + (state0==null?null:state0.mode) + "|" + (state0==null?null:state0.model)
                    + "|" + (state0==null?null:state0.modelTier) + "|" + cell.liveToolLine;
            if (signature.equals(lastSignature)) return;
            lastSignature = signature;
            getStyleClass().removeAll("flow-agent-running", "flow-agent-done");
            getStyleClass().add(cell.running ? "flow-agent-running" : "flow-agent-done");
            // 分工文字只在分工或模式变化时重写
            String badge = modeLabel(state0 == null ? null : state0.mode);
            if(state0!=null&&state0.model!=null&&!state0.model.trim().isEmpty())
                badge += (badge.isEmpty()?"":" · ")+state0.model;
            if(state0!=null&&state0.modelTier!=null&&!"inherit".equalsIgnoreCase(state0.modelTier))
                badge += " · "+state0.modelTier;
            title.setText(shortId(cell.id) + (badge.isEmpty() ? "" : " · " + badge) + "  " + cell.label);
            title.setTooltip(new Tooltip(cell.label));
            String live = cell.liveToolLine == null ? "" : cell.liveToolLine.trim();
            tool.setText(live.isEmpty() ? toolText : toolText + (toolText.isEmpty() ? "" : "\n") + live);
            tool.setVisible(!toolText.isEmpty());
            tool.setManaged(!toolText.isEmpty());
            boolean hasOutput = cell.text.length() > 0;
            tail.setText(hasOutput ? tailOf(cell.text.toString(), 3) : (cell.running ? "等待输出…" : ""));
            tail.setVisible(hasOutput || cell.running);
            tail.setManaged(hasOutput || cell.running);
            refreshTime();
        }

        void refreshTime() {
            TaskState.Child state = child(cell.id);
            elapsed.setText(meter(cell.startedAt > 0 ? elapsed(cell) : 0, cell.running,
                    state == null ? 0 : state.contextTokens));
            // 状态灯：运行中每秒明暗交替；软件渲染管线下按 Motion 规约降级为常亮
            dot.getStyleClass().remove("flow-agent-dot-idle");
            if (!cell.running) dot.getStyleClass().add("flow-agent-dot-idle");
            dot.setOpacity(cell.running && !com.minion.gui.Motion.reduced() && blink ? 0.45 : 1.0);
        }
    }

    /** 只保留最后几行，作为实时输出的微窗 */
    static String tailOf(String text, int lines) {
        String[] all = text.split("\n", -1);
        StringBuilder out = new StringBuilder();
        for (int i = Math.max(0, all.length - lines); i < all.length; i++) {
            if (out.length() > 0) out.append('\n');
            String line = all[i];
            out.append(line.length() > 160 ? line.substring(0, 160) + "…" : line);
        }
        return out.toString();
    }

}
