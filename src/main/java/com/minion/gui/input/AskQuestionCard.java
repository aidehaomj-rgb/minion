package com.minion.gui.input;

import com.minion.core.tools.AskUserQuestionTool.Ask;
import com.minion.gui.chat.CollapsibleText;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 点选问答卡（路线图 T04）：AskUserQuestion 挂起期间显示在输入舱上方，把问题渲染成可点选的选项——
 * 单选/多选胶囊按钮、每问一个“其他补充”输入框、一键回答；输入框为空时数字键 1–4 直接点选。
 * 批量提问（1–4 问）逐题排列；模型先提交计划再请求批准时，标题是“计划审批”，计划正文折叠在内。
 *
 * <p>卡片只负责收集答案：文本由 {@link AskAnswer} 拼装，提交走既有的 answerAskUser 通道，
 * 回答仍以用户消息进入对话，不改变提问的挂起、超时与中断语义。
 */
public final class AskQuestionCard extends VBox {

    /** 提交回答；返回 false=没有被接受（提问已结束或状态已改变），卡片保持显示 */
    public interface Submission {
        boolean submit(String answerText);
    }

    /** 数字键最多点到第几个选项（问题规范里选项 2–4 个） */
    static final int DIGIT_MAX = 4;

    private final Label header = new Label();
    private final VBox questions = new VBox(8);
    private final Button submit = new Button("回答");
    private final Label hint = new Label("输入框为空时按数字键 1–4 可直接点选");
    private final List<QuestionBlock> blocks = new ArrayList<QuestionBlock>();
    private Ask ask;
    private Submission submission;
    /** 数字键作用的问题下标：最近点选或正在输入的那一问 */
    private int current;
    private boolean showing;

    private static final class QuestionBlock {
        final Ask ask;
        final List<ToggleButton> chips = new ArrayList<ToggleButton>();
        final Set<Integer> chosen = new LinkedHashSet<Integer>();
        final TextField note = new TextField();

        QuestionBlock(Ask ask) { this.ask = ask; }
    }

    public AskQuestionCard() {
        getStyleClass().add("ask-card");
        header.getStyleClass().add("ask-card-header");
        submit.getStyleClass().addAll("btn-primary", "ask-submit");
        submit.setOnAction(e -> submit());
        hint.getStyleClass().add("ask-hint");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox footer = new HBox(8, submit, hint);
        footer.setAlignment(Pos.CENTER_LEFT);
        setSpacing(8);
        setPadding(new Insets(10, 12, 10, 12));
        getChildren().addAll(header, questions, footer);
        hide();
    }

    void setSubmit(Submission submission) { this.submission = submission; }

    boolean isShowingCard() { return showing; }

    /** 显示挂起中的提问；ask 为 null 或提不出问题和选项时保持隐藏，用户照旧打字回答 */
    void show(Ask ask, boolean planApproval, String planText) {
        reset();
        this.ask = ask;
        if (ask == null || ask.isEmpty()) {
            hide();
            return;
        }
        List<Ask> list = AskAnswer.questions(ask);
        String title = planApproval ? "计划审批" : "模型向你提问";
        if (ask.header != null && !ask.header.trim().isEmpty()) title += " · " + ask.header.trim();
        header.setText(title);
        if (planApproval && planText != null && !planText.trim().isEmpty()) {
            CollapsibleText plan = new CollapsibleText(new Label("查看计划"), planText, false);
            plan.getStyleClass().add("ask-plan");
            questions.getChildren().add(plan);
        }
        for (int i = 0; i < list.size(); i++) questions.getChildren().add(question(list.get(i), i, list.size() > 1));
        current = 0;
        showing = true;
        setVisible(true);
        setManaged(true);
        refresh();
    }

    void hide() {
        showing = false;
        setVisible(false);
        setManaged(false);
    }

    private VBox question(Ask question, int index, boolean numbered) {
        QuestionBlock block = new QuestionBlock(question);
        blocks.add(block);
        Label text = new Label(numbered ? "Q" + (index + 1) + "  " + question.question : question.question);
        text.setWrapText(true);
        text.getStyleClass().add("ask-question");
        VBox box = new VBox(6, text);
        if (!question.options.isEmpty()) {
            FlowPane chips = new FlowPane(6, 4);
            chips.getStyleClass().add("ask-chips");
            ToggleGroup group = question.multiSelect ? null : new ToggleGroup();
            for (int option = 0; option < question.options.size(); option++) {
                final int at = option;
                ToggleButton chip = new ToggleButton((option + 1) + "  " + question.options.get(option).label);
                chip.getStyleClass().add("ask-chip");
                if (!question.options.get(option).description.isEmpty())
                    chip.setTooltip(new Tooltip(question.options.get(option).description));
                if (group != null) chip.setToggleGroup(group);
                chip.selectedProperty().addListener((obs, was, selected) -> {
                    current = index;
                    if (selected) block.chosen.add(at);
                    else block.chosen.remove(at);
                    refresh();
                });
                block.chips.add(chip);
                chips.getChildren().add(chip);
            }
            box.getChildren().add(chips);
            if (question.multiSelect) {
                Label multi = new Label("可多选");
                multi.getStyleClass().add("ask-hint");
                box.getChildren().add(multi);
            }
        } else {
            Label free = new Label("这一问没有可点选的选项，请直接输入你的回答");
            free.getStyleClass().add("ask-hint");
            box.getChildren().add(free);
        }
        block.note.setPromptText(question.options.isEmpty() ? "输入你的回答" : "其他补充（可选）");
        block.note.getStyleClass().add("ask-note");
        block.note.focusedProperty().addListener((obs, was, focused) -> { if (focused) current = index; });
        block.note.textProperty().addListener((obs, was, text0) -> refresh());
        block.note.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ENTER && (e.isControlDown() || e.isShiftDown())) {
                e.consume();
                submit();
            }
        });
        box.getChildren().add(block.note);
        return box;
    }

    private void reset() {
        blocks.clear();
        questions.getChildren().clear();
        ask = null;
    }

    /** 当前拼得出的回答文本；null=还有问题没答，不能提交 */
    String composed() {
        if (ask == null) return null;
        List<Set<Integer>> chosen = new ArrayList<Set<Integer>>();
        List<String> notes = new ArrayList<String>();
        for (QuestionBlock block : blocks) {
            chosen.add(block.chosen);
            notes.add(block.note.getText());
        }
        return AskAnswer.compose(ask, chosen, notes);
    }

    private void refresh() {
        submit.setDisable(composed() == null);
    }

    /** 数字键点选：作用于最近操作的那一问；没有对应选项返回 false */
    boolean handleDigit(int digit) {
        if (!showing || blocks.isEmpty()) return false;
        QuestionBlock block = blocks.get(Math.min(current, blocks.size() - 1));
        int option = digit - 1;
        if (option < 0 || option >= block.chips.size() || option >= DIGIT_MAX) return false;
        block.chips.get(option).fire();
        return true;
    }

    void submit() {
        String answer = composed();
        if (answer == null) return;
        if (submission == null || submission.submit(answer)) hide();
    }

    // ==================== 供测试查看结构 ====================

    List<ToggleButton> chips(int questionIndex) { return new ArrayList<ToggleButton>(blocks.get(questionIndex).chips); }

    TextField note(int questionIndex) { return blocks.get(questionIndex).note; }

    Button submitButton() { return submit; }

    String headerText() { return header.getText(); }
}
