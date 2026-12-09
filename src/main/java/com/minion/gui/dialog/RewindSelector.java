package com.minion.gui.dialog;

import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import java.util.ArrayList;
import java.util.List;

/**
 * v2.4 §9.3 Rewind 选择器（双击 Esc 入口）：列出可回退的用户消息（eventId+预览），
 * 按 both/conversation/code/summarize 恢复；恢复前自动建「rewind 前」恢复点
 * （RewindService 语义），冲突不静默覆盖（结果文本回显）。FX 薄壳：数据与执行
 * 全部走 SessionManager.rewind*（唯一真源），本类只收集选择。
 *
 * <p>2026-12-07 W4：回退点行的解析只有一份（{@link #parseRewindEntries}），初始化与回退后的刷新共用——
 * 以前刷新时另写了一套“e 开头才算”的过滤，而 eventId 是随机 UUID，只有约 1/16 以 e 开头，
 * 回退一次后列表几乎清空。回退本身挪到后台线程（要恢复的文件多时不能卡住 FX 线程），
 * 期间禁用「回退」与「关闭」防连点、防半途退出。
 */
public final class RewindSelector {

    private RewindSelector() { }

    /** 可回退点一行的形状：eventId（至少 16 位十六进制/横线）+ 至少两个空白 + 预览 */
    private static final String ENTRY_PATTERN = "[0-9a-fA-F-]{16,}\\s{2,}.*";

    public static void show(Stage owner, SessionManager manager, SessionHandle handle) {
        Stage stage = build(owner, manager, handle);
        if (stage != null) stage.show();
    }

    /** 装配选择器窗口（不显示；单测据此检查装配与回退流程）；会话不可回退（已删/未装载/运行中）时返回 null */
    static Stage build(Stage owner, SessionManager manager, SessionHandle handle) {
        if (handle == null || handle.deleted || handle.session == null || handle.running) return null;
        Stage stage = new Stage();
        stage.initOwner(owner);
        // 对主窗口模态：选择器开着时不能再发新一轮（回退期间会话历史正在被改）
        stage.initModality(Modality.WINDOW_MODAL);
        stage.setTitle("回退选择器 — " + (handle.title == null ? handle.id : handle.title));

        List<String> entries = parseRewindEntries(manager.rewindListFor(handle.session));
        ListView<String> list=new ListView<String>(javafx.collections.FXCollections.observableArrayList(entries));
        list.setPrefHeight(260);
        String[] ids={null};
        list.getSelectionModel().selectedItemProperty().addListener((o,a,b)->{
            if(b!=null)ids[0]=b.split("\\s+",2)[0];
        });
        ToggleGroup modes=new ToggleGroup();
        RadioButton conversation=mode("仅回退对话","conversation",modes,true);
        RadioButton code=mode("仅回退代码","code",modes,false);
        RadioButton both=mode("代码和对话","both",modes,false);
        RadioButton summarize=mode("截断到该点（不生成摘要）","summarize",modes,false);
        HBox modeRow=new HBox(12,new Label("范围"),conversation,code);
        HBox secondaryModeRow=new HBox(12,both,summarize);
        secondaryModeRow.setAlignment(Pos.CENTER_LEFT);
        VBox modeRows=new VBox(6,modeRow,secondaryModeRow);
        Label result = new Label();
        result.setWrapText(true);

        Button execute = new Button("回退");
        execute.getStyleClass().add("btn-approve");
        execute.setDefaultButton(true);
        Button close = new Button("关闭");
        close.getStyleClass().add("btn-ghost");
        execute.setOnAction(e -> {
            String refused = refusal(manager, handle);
            if (refused != null) { result.setText(refused); return; }
            String id=ids[0];
            if (id==null) { result.setText("先选择一个回退点"); return; }
            String selected=((RadioButton)modes.getSelectedToggle()).getUserData().toString();
            rewind(manager, handle, id, selected, execute, close, list, result, new Runnable() {
                @Override public void run() { ids[0] = null; }   // 选中项已随列表刷新清掉
            });
        });
        close.setOnAction(e -> stage.close());
        // 回退进行中不许关窗：磁盘恢复做到一半被退出，代码可能与对话对不上
        stage.setOnCloseRequest(e -> { if (execute.isDisabled()) e.consume(); });
        HBox row = new HBox(8, execute, close);
        row.setAlignment(Pos.CENTER_LEFT);

        Label note = new Label("任何恢复前自动创建「rewind 前」恢复点；外部修改冲突将逐项列出，不会静默覆盖。");
        note.setWrapText(true);

        VBox root = new VBox(10, note, modeRows, list, row, result);
        root.getStyleClass().addAll("minion-workbench","runtime-workbench");
        root.setPadding(new Insets(12));
        VBox.setVgrow(list, javafx.scene.layout.Priority.ALWAYS);
        Theme.apply(root, Theme.activeId());
        Scene scene = new Scene(root, 560, 420);
        scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
        stage.setScene(scene);
        return stage;
    }

    /**
     * 从 {@code rewindListFor} 的文本里取出可回退点行。初始化与回退后的刷新都走这里
     * （以前刷新时写死 {@code line.trim().startsWith("e")}，与加载时的正则是两套口径）。
     */
    static List<String> parseRewindEntries(String raw) {
        List<String> entries = new ArrayList<String>();
        if (raw == null) return entries;
        for (String line : raw.split("\\r?\\n")) {
            String trim = line.trim();
            if (trim.matches(ENTRY_PATTERN)) entries.add(trim);
        }
        return entries;
    }

    /** 回退点行里的 eventId（第一个空白串之前的部分） */
    static String eventIdOf(String entry) {
        return entry == null ? null : entry.split("\\s+", 2)[0];
    }

    /**
     * 执行一次回退：磁盘恢复放会话自己的工作线程，期间「回退」「关闭」禁用；结果文本与刷新后的列表回 FX 线程写。
     * 列表刷新与初始化用同一个解析，回退点的事件 ID 不以 e 开头也不会从界面消失。
     *
     * <p>2026-12-09 审计 P0-8：先在 FX 线程上占住派发权（{@link SessionHandle#beginDispatch}），再把回退提交到
     * {@code handle.pool}。以前另起一个野线程、也不占派发权——回退改写这份历史的同时，定时任务 / IDE 桥 / 队列任务
     * 看会话是空闲的，照样进来改同一份 messages；而且后台线程没有 try/finally，一抛异常「回退 / 关闭」按钮和
     * 关窗拦截就永久禁用，对主窗口模态的选择器再也关不掉。
     *
     * @param selectionCleared 列表刷新、选中项清掉之后在 FX 线程回调（调用方据此复位自己记的 eventId）
     */
    static void rewind(final SessionManager manager, final SessionHandle handle, final String eventId,
                       final String mode, final Button execute, final Button close,
                       final ListView<String> list, final Label result, final Runnable selectionCleared) {
        execute.setDisable(true);
        close.setDisable(true);
        result.setText("正在回退…");
        final long generation = handle.beginDispatch();
        Runnable work = new Runnable() {
            @Override public void run() {
                String output = null;
                try {
                    output = manager.rewindExecuteDispatched(handle.session, eventId, mode);
                    final List<String> refreshed = parseRewindEntries(manager.rewindListFor(handle.session));
                    Platform.runLater(new Runnable() {
                        @Override public void run() {
                            list.getItems().setAll(refreshed);
                            list.getSelectionModel().clearSelection();
                            if (selectionCleared != null) selectionCleared.run();
                        }
                    });
                } catch (Exception e) {
                    output = "回退失败，代码与对话可能未改动: " + e.getMessage();
                } finally {
                    // 不管成败都归还派发权、放开窗口：不能把一个关不掉的模态窗留给用户
                    handle.finishDispatch(generation);
                    final String text = output == null
                            ? "回退失败（后台异常），请查看诊断日志后重试" : output;
                    Platform.runLater(new Runnable() {
                        @Override public void run() {
                            execute.setDisable(false);
                            close.setDisable(false);
                            result.setText(text);
                        }
                    });
                }
            }
        };
        try {
            handle.pool.submit(work);
        } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            handle.finishDispatch(generation);
            execute.setDisable(false);
            close.setDisable(false);
            result.setText("会话正在关闭，回退未执行");
        }
    }

    /** 点“回退”前复核：选择器开着期间会话可能被删、切走或开始运行。返回不能执行的原因，可执行返回 null */
    static String refusal(SessionManager manager, SessionHandle handle) {
        if (handle.deleted || handle.session == null || handle.running || manager.currentSession() != handle)
            return "当前会话已切换或正在运行，请重新打开回退选择器";
        return null;
    }

    private static RadioButton mode(String label,String value,ToggleGroup group,boolean selected){
        RadioButton button=new RadioButton(label);button.setUserData(value);button.setToggleGroup(group);
        button.setSelected(selected);return button;
    }
}
