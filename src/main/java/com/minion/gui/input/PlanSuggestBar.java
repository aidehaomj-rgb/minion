package com.minion.gui.input;

import com.minion.core.agent.IntentGuardNotice;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;

/**
 * 意图守卫的建议条（路线图 T16 / 第三批 D5）：任务开始前发现歧义或“跨多文件、多阶段”时，出现在输入舱上方。
 * 只建议不强制——绝不自动切换执行模式；两个按钮都是用户的显式决定。
 */
final class PlanSuggestBar extends HBox {
    /** 两个按钮要做的事由宿主注入（InputView 转给 SessionManager），便于单测。 */
    interface Actions {
        void restartInPlanMode(IntentGuardNotice notice);
        void dismiss();
    }

    private final Label message = new Label();
    private final Button planButton = new Button("停止并进入计划模式");
    private final Button continueButton = new Button("继续执行");
    private final Actions actions;
    private IntentGuardNotice notice;

    PlanSuggestBar(Actions actions) {
        this.actions = actions;
        getStyleClass().add("pending-guide-row");          // 与“待引导”行同一套外观：输入舱上方的一细行
        setAlignment(Pos.CENTER_LEFT);
        message.getStyleClass().add("pending-guide-label");
        message.setWrapText(true);
        message.setMinWidth(0);
        HBox.setHgrow(message, Priority.ALWAYS);
        planButton.getStyleClass().add("btn-guide");
        planButton.setTooltip(new Tooltip("中断当前执行，把这条请求以计划模式重新开始：只读探索、产出计划供你审批"));
        planButton.setOnAction(e -> { if (notice != null) actions.restartInPlanMode(notice); hide(); });
        continueButton.getStyleClass().add("btn-guide-cancel");
        continueButton.setTooltip(new Tooltip("收起这条建议，任务照常进行"));
        continueButton.setOnAction(e -> { actions.dismiss(); hide(); });
        Region gap = new Region();
        gap.setMinWidth(8);
        getChildren().addAll(message, gap, planButton, continueButton);
        setVisible(false);
        setManaged(false);
    }

    void show(IntentGuardNotice notice) {
        this.notice = notice;
        message.setText(message(notice));
        setVisible(true);
        setManaged(true);
    }

    void hide() {
        notice = null;
        setVisible(false);
        setManaged(false);
    }

    IntentGuardNotice notice() { return notice; }
    Label messageLabel() { return message; }

    /** 建议文案（纯函数，可单测）：歧义与“复杂”用不同措辞。 */
    static String message(IntentGuardNotice notice) {
        StringBuilder out = new StringBuilder("建议先规划：");
        if (notice.ambiguous && notice.complex) out.append("这条请求有歧义，且可能跨多个文件或多个阶段。");
        else if (notice.ambiguous) out.append("这条请求可能有会导致返工的歧义。");
        else out.append("这条任务可能跨多个文件或多个阶段。");
        if (notice.ambiguous && !notice.missing.isEmpty()) out.append("可能缺失：").append(join(notice.missing)).append("。");
        return out.append("可先以只读规划模式对齐步骤。").toString();
    }

    private static String join(java.util.List<String> items) {
        StringBuilder out = new StringBuilder();
        for (String item : items) {
            if (out.length() > 0) out.append("、");
            out.append(item);
        }
        return out.toString();
    }
}
