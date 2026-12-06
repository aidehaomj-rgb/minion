package com.minion.gui.dialog;

import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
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
import javafx.stage.Stage;
import java.util.List;

/**
 * v2.4 §9.3 Rewind 选择器（双击 Esc 入口）：列出可回退的用户消息（eventId+预览），
 * 按 both/conversation/code/summarize 恢复；恢复前自动建「rewind 前」恢复点
 * （RewindService 语义），冲突不静默覆盖（结果文本回显）。FX 薄壳：数据与执行
 * 全部走 SessionManager.rewind*（唯一真源），本类只收集选择。
 */
public final class RewindSelector {

    private RewindSelector() { }

    public static void show(Stage owner, SessionManager manager, SessionHandle handle) {
        if (handle == null || handle.deleted || handle.session == null || handle.running) return;
        Stage stage = new Stage();
        stage.initOwner(owner);
        stage.setTitle("回退选择器 — " + (handle.title == null ? handle.id : handle.title));

        List<String> entries=new java.util.ArrayList<String>();
        String[] ids={null};
        for(String line:manager.rewindListFor(handle.session).split("\\r?\\n")){
            String trim=line.trim();
            if(trim.matches("[0-9a-fA-F-]{16,}\\s{2,}.*")){entries.add(trim);}
        }
        ListView<String> list=new ListView<String>(javafx.collections.FXCollections.observableArrayList(entries));
        list.setPrefHeight(260);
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
        execute.setOnAction(e -> {
            String refused = refusal(manager, handle);
            if (refused != null) { result.setText(refused); return; }
            String id=ids[0];
            if (id==null) { result.setText("先选择一个回退点"); return; }
            String selected=((RadioButton)modes.getSelectedToggle()).getUserData().toString();
            String output = manager.rewindExecuteFor(handle.session, id, selected);
            result.setText(output);
            java.util.List<String> refreshed = new java.util.ArrayList<String>();
            for (String line : manager.rewindListFor(handle.session).split("\n"))
                if (line.trim().startsWith("e")) refreshed.add(line.trim());
            list.getItems().setAll(refreshed);
            list.getSelectionModel().clearSelection();
            ids[0] = null;
        });
        Button close = new Button("关闭");
        close.getStyleClass().add("btn-ghost");
        close.setOnAction(e -> stage.close());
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
        stage.show();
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
