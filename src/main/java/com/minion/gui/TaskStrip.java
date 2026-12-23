package com.minion.gui;

import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.agent.TaskBoardModel;
import com.minion.core.agent.TaskBoardModel.BoardRow;
import com.minion.core.agent.TodoList;
import com.minion.core.config.Config;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.List;

/** 对话框上方常驻任务条（Part E，纯展示层 additive）：与 TaskDashboard 同源
 *  TaskBoardModel.snapshot。折叠态单行摘要 + 进度徽标 n/m；点击展开 ≤8 行明细（再点进 TaskDashboard）；
 *  无 todo/task/background 时整条隐藏（managed=false，布局与现状逐像素一致）。
 *  只读展示——不做勾选交互，所有变更仍归 TaskV2/TodoWrite/TaskStop 工具。
 *  摘要/徽标/隐藏决策抽为纯静态方法，headless 可单测（TaskStripModelTest）。
 *
 *  <p>WP20 §9.4：刷新以事件为主——清单提交成功后的事件经 {@link TaskBoardRefresh} 排到 FX 线程、同一拍合并，
 *  不再等下一次 1 秒 tick；既有的 1 秒 Timeline 保留，兜底子任务状态与后台输出这些不走清单事件的变化。
 *  切换会话时立即从权威快照重画，不残留上一个会话。 */
public final class TaskStrip extends VBox {

    /** 展开态最多渲染的明细行数（超出滚动 + “共 N 项”提示） */
    static final int MAX_ROWS = 8;
    /** 当前行标题截断长度 */
    static final int TITLE_CLIP = 60;

    private final SessionManager manager;
    private final Config config;
    private final Runnable openDashboard;
    private final Label chevron = new Label("▸");
    private final Label summary = new Label();
    private final ProgressBar progress = new ProgressBar(0);
    private final VBox rowsBox = new VBox(3);
    private final ScrollPane rowsScroll = new ScrollPane(rowsBox);
    private final HBox summaryRow;
    private final Timeline timer;
    /** WP20：清单事件 → FX 线程合并重画 */
    private final TaskBoardRefresh pump;
    private final SessionManager.Listener boardListener;
    private boolean expanded;
    private String lastSignature = "";
    private Runnable afterRefresh;
    private volatile boolean stopped;
    private boolean listenerAttached;

    public TaskStrip(SessionManager manager, Config config, Runnable openDashboard) {
        this.manager = manager;
        this.config = config;
        this.openDashboard = openDashboard;
        this.expanded = Boolean.parseBoolean(config.get("ui.taskStrip.expanded", "false"));
        getStyleClass().add("task-strip");
        setSpacing(3);

        chevron.getStyleClass().add("task-strip-chevron");
        summary.getStyleClass().add("task-strip-summary");
        summary.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(summary, Priority.ALWAYS);
        progress.getStyleClass().add("task-strip-progress");
        progress.setPrefWidth(84);
        progress.setMaxHeight(5);
        progress.setMinHeight(5);
        summaryRow = new HBox(8, chevron, summary, progress);
        summaryRow.setAlignment(Pos.CENTER_LEFT);
        summaryRow.getStyleClass().add("task-strip-header");
        summaryRow.setOnMouseClicked(e -> toggle());

        rowsBox.getStyleClass().add("task-strip-rows");
        rowsScroll.getStyleClass().add("task-strip-scroll");
        rowsScroll.setFitToWidth(true);
        rowsScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        rowsScroll.setMaxHeight(200);
        rowsScroll.setPrefHeight(Region.USE_COMPUTED_SIZE);
        rowsScroll.setVisible(expanded);
        rowsScroll.setManaged(expanded);

        getChildren().addAll(summaryRow, rowsScroll);
        setVisible(false);
        setManaged(false);

        timer = new Timeline(new KeyFrame(Duration.seconds(1), e -> refresh()));
        timer.setCycleCount(Timeline.INDEFINITE);
        refresh();
        // WP20 §9.4.4：清单事件一到就排到 FX 线程重画（合并、丢迟到）；轮询只做兜底
        pump = new TaskBoardRefresh(TaskStrip::onFx, h -> h == manager.currentSession(), this::refresh);
        boardListener = new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onError(String message) { }
            @Override public void onSessionDeleted(SessionHandle h) { pump.invalidate(); }
            @Override public void onWorkspaceChanged() { pump.invalidate(); }
            /** 切换会话：立即从新会话的权威快照重画，不残留上一个会话（也不等下一次 1 秒 tick） */
            @Override public void onSessionActivated(SessionHandle h) { pump.invalidate(); }
            @Override public void onTaskBoardChanged(SessionHandle h, TaskBoardEvent event) { pump.offer(h, event); }
        };
        manager.addListener(boardListener);
        listenerAttached = true;
        timer.play();
    }

    /** 排到 FX 线程；已经在 FX 线程上（比如会话切换回调）就直接做 */
    static void onFx(Runnable work) {
        if (Platform.isFxApplicationThread()) work.run();
        else Platform.runLater(work);
    }

    /** 窗口隐藏/会话宿主销毁时停轮询并摘掉监听（防 Timeline 泄漏，照 TaskDashboard 生命周期） */
    public void stop() {
        stopped = true;
        timer.stop();
        if (listenerAttached) {
            manager.removeListener(boardListener);
            listenerAttached = false;
        }
        pump.stop();
    }

    /** 窗口重显时恢复被 stop() 停掉的数据监听与轮询（幂等；与 pausePolling 测试语义互不干扰）。 */
    public void resume() {
        if (!stopped) return;
        onFx(new Runnable() {
            @Override public void run() {
                if (!stopped) return;
                stopped = false;
                pump.restart();
                if (!listenerAttached) {
                    manager.addListener(boardListener);
                    listenerAttached = true;
                }
                refresh();
                timer.play();
            }
        });
    }

    public boolean isStopped() { return stopped; }

    /** 只停 1 秒轮询、监听保留：测试用它证明刷新来自事件而不是 tick */
    void pausePolling() { timer.stop(); }

    /** 刷新完成回调（任务条隐藏挂载作数据引擎时供外层胶囊同步展示；始终在 FX 线程触发）。 */
    public void setAfterRefresh(Runnable afterRefresh) { this.afterRefresh = afterRefresh; }

    private void toggle() {
        expanded = !expanded;
        config.set("ui.taskStrip.expanded", Boolean.toString(expanded));
        chevron.setText(expanded ? "▾" : "▸");
        rowsScroll.setVisible(expanded);
        rowsScroll.setManaged(expanded);
    }

    private void refresh() {
        SessionHandle h = manager.currentSession();
        List<BoardRow> rows = (h == null || h.deleted || !h.isLoaded())
                ? new ArrayList<BoardRow>()
                : TaskBoardModel.currentSnapshot(h.session, manager.backgroundRegistryOf(h.id));
        boolean visible = !rows.isEmpty();
        setVisible(visible);
        setManaged(visible);
        if (!visible) { lastSignature = ""; if (afterRefresh != null) afterRefresh.run(); return; }
        // 对账状态（待确认 / 待重规划）也进签名：行没变、只是状态变了，摘要也要跟着变
        String state = TaskBoardModel.reconciliation(h.session);
        // 这个会话的浏览器正在动作时摘要后面多一句（内网浏览器方案 BR14）；动作名也进签名，一步换一步就重画
        String browser = browserAction(h);
        String sig = state + "|" + signature(rows) + "|" + browser;
        if (sig.equals(lastSignature)) return;   // 快照未变跳过重绘（防抖动）
        lastSignature = sig;
        summary.setText(summaryText(rows, state, browser));
        summary.setTooltip(new Tooltip(summaryText(rows, state, browser) + "　（清单版本 " + TaskBoardModel.listVersion(h.session) + "）"));
        progress.setProgress(progress(rows));
        chevron.setText(expanded ? "▾" : "▸");
        rowsBox.getChildren().clear();
        int shown = 0;
        for (BoardRow r : rows) {
            if (shown >= MAX_ROWS) break;
            Label icon = new Label(icon(r));
            icon.getStyleClass().addAll("task-strip-icon", "task-strip-icon-" + iconClass(r));
            Label title = new Label(clip(r.title, TITLE_CLIP));
            title.getStyleClass().add("task-strip-row-title");
            if (isDone(r)) title.getStyleClass().add("task-strip-row-title-done");
            else if (isFailed(r)) title.getStyleClass().add("task-strip-row-title-failed");
            else if (isClosed(r)) title.getStyleClass().add("task-strip-row-title-closed");
            else if (isActive(r)) title.getStyleClass().add("task-strip-row-title-active");
            else if (needsReview(r)) title.getStyleClass().add("task-strip-row-title-review");
            title.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(title, Priority.ALWAYS);
            HBox row = new HBox(6, icon, title);
            String chip = chipText(r);
            if (!chip.isEmpty()) {
                Label chipLabel = new Label(chip);
                chipLabel.getStyleClass().addAll("task-strip-chip", "task-strip-chip-" + chipClass(r));
                row.getChildren().add(chipLabel);
            }
            row.getStyleClass().add("task-strip-row");
            row.setAlignment(Pos.CENTER_LEFT);
            row.setMaxWidth(Double.MAX_VALUE);
            row.setOnMouseClicked(e -> openDashboard.run());
            Tooltip.install(row, new Tooltip(rowLabel(r)));
            rowsBox.getChildren().add(row);
            shown++;
        }
        if (rows.size() > MAX_ROWS) {
            Label more = new Label("…共 " + rows.size() + " 项，点击查看全部");
            more.getStyleClass().add("task-strip-more");
            more.setOnMouseClicked(e -> openDashboard.run());
            rowsBox.getChildren().add(more);
        }
        rowsScroll.setVisible(expanded);
        rowsScroll.setManaged(expanded);
        if (afterRefresh != null) afterRefresh.run();
    }

    // ---- 纯静态展示逻辑（headless 可单测） ----

    /** 这一行归到哪种状态（WP20 §9.5 的 outcome；旧快照里的行按 kind / status 现算） */
    public static String outcome(BoardRow r) {
        String stored = r == null ? null : r.outcome;
        return stored == null ? TaskBoardModel.outcome(r.kind, r.status) : stored;
    }

    /** 是否完成：只有 completed / reviewed / validated 算（WP20 §9.5）。待复核、失败、取消、未知都不是完成。
     *  方法名沿用旧的；语义变了——以前它把「不再推进」的行都算成 done，任务条会把失败、取消显示成 ✓。 */
    public static boolean isDone(BoardRow r) { return TaskBoardModel.OUTCOME_COMPLETED.equals(outcome(r)); }

    /** 失败、超时、失败或中断：✗ 没完成 */
    public static boolean isFailed(BoardRow r) { return TaskBoardModel.OUTCOME_FAILED.equals(outcome(r)); }

    /** 已取消 / 状态未知 / 中断待核对 / 已过期：不再推进，其中未知和中断要人核对 */
    public static boolean isClosed(BoardRow r) {
        String o = outcome(r);
        return TaskBoardModel.OUTCOME_CANCELLED.equals(o) || TaskBoardModel.OUTCOME_UNKNOWN.equals(o)
                || TaskBoardModel.OUTCOME_SUPERSEDED.equals(o);
    }

    /** 待复核 / 待联合验证：子 Agent 交回来了，还要主 Agent 复核——不算完成，也还是办中的事 */
    public static boolean needsReview(BoardRow r) { return TaskBoardModel.OUTCOME_NEEDS_REVIEW.equals(outcome(r)); }

    /** 在办（还在推进）：进行中、核验、重试 */
    public static boolean isActive(BoardRow r) {
        return TaskBoardModel.OUTCOME_IN_PROGRESS.equals(outcome(r)) || isWaiting(r);
    }

    /** 在办但暂停等待：受阻、等用户、等外部（WP20 之前后台的等待就算活跃，保持；图标区分「在跑」和「在等」） */
    public static boolean isWaiting(BoardRow r) { return TaskBoardModel.OUTCOME_WAITING.equals(outcome(r)); }

    public static String icon(BoardRow r) {
        if (isDone(r)) return "✓";
        if (isWaiting(r)) return "◔";
        if (isActive(r)) return "▶";
        if (needsReview(r)) return "◐";
        if (isFailed(r)) return "✗";
        if (isClosed(r)) return TaskBoardModel.OUTCOME_SUPERSEDED.equals(outcome(r)) ? "▨" : "⊘";
        return "○";
    }

    /** 取色后缀（CSS task-strip-icon-*）：done / active / review / failed / closed / pending */
    public static String iconClass(BoardRow r) { return chipClass(r); }

    /** 行尾徽标取色后缀（CSS task-strip-chip-*），与图标同一套 */
    public static String chipClass(BoardRow r) {
        if (isDone(r)) return "done";
        if (isActive(r)) return "active";
        if (needsReview(r)) return "review";
        if (isFailed(r)) return "failed";
        if (isClosed(r)) return "closed";
        return "pending";
    }

    /** 进度条比例：完成数 / 当前工作集总数（后台进程与已过期的旧项不混进来）；空=0 */
    public static double progress(List<BoardRow> rows) {
        if (rows.isEmpty()) return 0;
        int[] c = counts(rows);
        return c[1] == 0 ? 0 : (double) c[0] / c[1];
    }

    /** 行尾状态徽标：todo 只有进行中 / 已过期带徽标；background 已结束=exit=N；其余中文状态 */
    public static String chipText(BoardRow r) {
        if (TaskBoardModel.KIND_TODO.equals(r.kind)) {
            if (TaskBoardModel.OUTCOME_SUPERSEDED.equals(outcome(r))) return "已过期";
            return TaskBoardModel.OUTCOME_IN_PROGRESS.equals(outcome(r)) ? "进行中" : "";
        }
        if (TaskBoardModel.KIND_BACKGROUND.equals(r.kind) && r.exitCode != null) return "exit=" + r.exitCode;
        return zhStatus(r.status);
    }

    /** 状态中文文案；任务条与任务面板共用，避免两处漂移 */
    public static String zhStatus(String s) {
        if (s == null) return "";
        if ("running".equals(s) || "RUNNING".equals(s)) return "运行中";
        if ("returned_needs_review".equals(s)) return "待复核";
        if ("completed".equals(s) || "COMPLETED".equals(s)) return "已完成";
        if ("cancelled".equals(s) || "CANCELLED".equals(s)) return "已取消";
        if ("failed_or_interrupted".equals(s)) return "失败/中断";
        if ("interrupted_needs_review".equals(s)) return "中断待复核";
        if ("paused".equals(s)) return "已暂停";
        if ("QUEUED".equals(s)) return "排队中";
        if ("VERIFYING".equals(s)) return "核验中";
        if ("WAITING_EXTERNAL".equals(s)) return "等待外部";
        if ("WAITING_USER".equals(s)) return "等待用户";
        if ("FAILED".equals(s)) return "失败";
        if ("UNKNOWN".equals(s)) return "未知";
        // WP20：清单三态与子任务的其余状态
        if ("pending".equals(s)) return "待办";
        if ("in_progress".equals(s)) return "进行中";
        if ("queued".equals(s)) return "排队中";
        if ("reviewed".equals(s)) return "已复核";
        if ("validated".equals(s)) return "已验证";
        if ("merged_needs_validation".equals(s)) return "待联合验证";
        if ("blocked".equals(s)) return "受阻";
        if ("waiting_user".equals(s)) return "等待用户";
        if ("waiting_external".equals(s)) return "等待外部";
        if ("failed".equals(s)) return "失败";
        if ("timed_out".equals(s)) return "超时";
        if ("unknown".equals(s)) return "状态未知";
        if ("superseded".equals(s)) return "已过期";
        return s;
    }

    /** [完成数, 总数]：只数当前工作集里的行（清单项 + 子任务）。后台进程另算；被新修订取代的旧项只是历史，不进来；
     *  失败、取消、待复核、未知都留在分母里——它们没完成，不能把 n/m 推到 100%（WP20 §9.5） */
    public static int[] counts(List<BoardRow> rows) {
        int done = 0, total = 0;
        for (BoardRow r : rows) {
            if (!inWorkingSet(r)) continue;
            total++;
            if (isDone(r)) done++;
        }
        return new int[]{done, total};
    }

    /** 当前工作集：清单项与子任务，不含后台进程和已过期的历史项 */
    static boolean inWorkingSet(BoardRow r) {
        if (TaskBoardModel.KIND_BACKGROUND.equals(r.kind)) return false;
        return !TaskBoardModel.OUTCOME_SUPERSEDED.equals(outcome(r));
    }

    static int countOf(List<BoardRow> rows, String outcome) {
        int n = 0;
        for (BoardRow r : rows) if (inWorkingSet(r) && outcome.equals(outcome(r))) n++;
        return n;
    }

    /** 第一条没完成的工作集行标题（截断 TITLE_CLIP）：清单项进行中且有 activeForm 时显示 activeForm；全完成返回空串 */
    public static String currentTitle(List<BoardRow> rows) {
        for (BoardRow r : rows) {
            if (!inWorkingSet(r) || isDone(r)) continue;
            if (TaskBoardModel.KIND_TODO.equals(r.kind) && !r.activeForm.isEmpty()
                    && TaskBoardModel.OUTCOME_IN_PROGRESS.equals(outcome(r))) return clip(r.activeForm, TITLE_CLIP);
            return clip(r.title, TITLE_CLIP);
        }
        return "";
    }

    /** 折叠态摘要文案（不含 chevron）；对账状态按 current 处理 */
    public static String summaryText(List<BoardRow> rows) { return summaryText(rows, null); }

    /**
     * 这个会话的浏览器正在动作时（内网浏览器方案 BR14；主 Agent 直接调的，或它派出的 browser 子 Agent 调的），折叠态摘要后面多一句
     * 「浏览器操作中：<动作>」。清单是空的就不多这一句——任务条在清单空着时本来整条不显示，不能让每一句浏览器调用把整条叫出来又叫回去。
     */
    public static String summaryText(List<BoardRow> rows, String reconciliationState, String browserAction) {
        String text = summaryText(rows, reconciliationState);
        if (text.isEmpty() || browserAction == null || browserAction.trim().isEmpty()) return text;
        return text + " · 浏览器操作中：" + browserAction.trim();
    }

    /** 这个会话此刻正在跑的浏览器动作名；没有、会话没加载、浏览器插件没配，都是空串。只读内存里的一个字段，界面线程上调不卡 */
    private String browserAction(SessionHandle h) {
        if (h == null || h.deleted || !h.isLoaded()) return "";
        com.minion.core.tools.browser.BrowserTabHandle.Step step = manager.browserInFlight(h);
        return step == null || step.label() == null ? "" : step.label();
    }

    /**
     * 折叠态摘要文案（不含 chevron，GUI 按展开态前置 ▸/▾）；空态返回空串。
     * n/m 只数当前工作集（清单项 + 子任务）的完成数，后面分开列待复核、失败、已取消、待核对、进行中、等待；
     * 后台进程单独一个数，不混进 n/m（WP20 §9.5）。清单待确认 / 待重规划时开头说明；待重规划时旧项不算欠账，
     * 只报「上一版 k 项已过期」。
     */
    public static String summaryText(List<BoardRow> rows, String reconciliationState) {
        if (rows == null || rows.isEmpty()) return "";
        boolean pending = TodoList.PENDING_GUIDANCE.equals(reconciliationState);
        boolean required = TodoList.REQUIRED.equals(reconciliationState);
        int[] c = counts(rows);
        StringBuilder sb = new StringBuilder();
        int retired = 0;
        for (BoardRow r : rows)
            if (TaskBoardModel.KIND_TODO.equals(r.kind) && TaskBoardModel.OUTCOME_SUPERSEDED.equals(outcome(r))) retired++;
        if (c[1] > 0) {
            if (pending) sb.append("待确认 · ");
            else if (required) sb.append("待重规划 · ");
            if (c[0] == c[1]) sb.append("✓ 任务清单 ").append(c[0]).append("/").append(c[1]).append(" 已完成");
            else {
                sb.append("任务清单 ").append(c[0]).append("/").append(c[1]).append(" 完成");
                part(sb, rows, TaskBoardModel.OUTCOME_NEEDS_REVIEW, "待复核");
                part(sb, rows, TaskBoardModel.OUTCOME_FAILED, "失败");
                part(sb, rows, TaskBoardModel.OUTCOME_CANCELLED, "已取消");
                part(sb, rows, TaskBoardModel.OUTCOME_UNKNOWN, "待核对");
                part(sb, rows, TaskBoardModel.OUTCOME_IN_PROGRESS, "进行中");
                part(sb, rows, TaskBoardModel.OUTCOME_WAITING, "等待");
                String current = currentTitle(rows);
                if (!current.isEmpty()) sb.append("  当前：").append(current);
            }
        } else if (retired > 0) {
            sb.append(required ? "待重规划：上一版 " : "上一版 ").append(retired).append(" 项已过期");
        }
        int background = 0;
        for (BoardRow r : rows) if (TaskBoardModel.KIND_BACKGROUND.equals(r.kind)) background++;
        if (background > 0) sb.append(sb.length() == 0 ? "" : " · ").append("后台 ").append(background);
        return sb.toString();
    }

    private static void part(StringBuilder sb, List<BoardRow> rows, String outcome, String label) {
        int n = countOf(rows, outcome);
        if (n > 0) sb.append(" · ").append(n).append(' ').append(label);
    }

    /** 运行中的子 Agent 数：任务条的摘要徽章与一体顶栏的任务徽章共用同一判定 */
    public static int runningTasks(List<BoardRow> rows) {
        int running = 0;
        for (BoardRow r : rows)
            if (TaskBoardModel.KIND_TASK.equals(r.kind) && "running".equals(r.status)) running++;
        return running;
    }

    /** 展开态单行：[✓/▶/○/…] 标题（清单项附稳定 id 与进行中说法；task 附 owner·status；background 附 exit=N） */
    public static String rowLabel(BoardRow r) {
        StringBuilder sb = new StringBuilder(icon(r)).append(' ').append(clip(r.title, TITLE_CLIP));
        if (TaskBoardModel.KIND_TODO.equals(r.kind)) {
            if (TaskBoardModel.OUTCOME_SUPERSEDED.equals(outcome(r))) sb.append("（已过期：上一版清单，不再是欠账）");
            else if (!r.activeForm.isEmpty() && TaskBoardModel.OUTCOME_IN_PROGRESS.equals(outcome(r)))
                sb.append("（进行中：").append(r.activeForm).append('）');
            if (!r.superseded && "high".equals(r.priority)) sb.append("（高优先级）");
            if (r.id != null) sb.append("  [").append(r.id).append(']');
        } else if (TaskBoardModel.KIND_TASK.equals(r.kind)) {
            String owner = r.owner == null ? "" : r.owner;
            String status = r.status == null ? "" : r.status;
            if (!owner.isEmpty() || !status.isEmpty())
                sb.append("（").append(owner).append(owner.isEmpty() || status.isEmpty() ? "" : "·").append(status).append("）");
        } else if (TaskBoardModel.KIND_BACKGROUND.equals(r.kind) && r.exitCode != null) {
            sb.append(" exit=").append(r.exitCode);
        }
        return sb.toString();
    }

    /** 重绘签名：仅覆盖展示用字段（不含 recentOutput，避免后台输出尾部每秒抖动重绘） */
    public static String signature(List<BoardRow> rows) {
        StringBuilder sb = new StringBuilder();
        for (BoardRow r : rows)
            sb.append(r.kind).append('|').append(r.id).append('|').append(r.title).append('|')
                    .append(r.status).append('|').append(r.owner).append('|').append(r.exitCode).append('\n');
        return sb.toString();
    }

    public static String clip(String s, int max) {
        if (s == null) return "";
        String oneLine = s.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }
}