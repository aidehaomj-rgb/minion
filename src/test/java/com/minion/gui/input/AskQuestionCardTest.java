package com.minion.gui.input;

import com.google.gson.JsonParser;
import com.minion.core.tools.AskUserQuestionTool;
import com.minion.core.tools.AskUserQuestionTool.Ask;
import com.minion.gui.chat.CollapsibleText;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.input.KeyCode;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 点选问答卡（路线图 T04）：选项胶囊、单选/多选、批量提问、数字键、计划审批与提交，界面冒烟 */
public class AskQuestionCardTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static Ask ask(String json) { return AskUserQuestionTool.normalize(JsonParser.parseString(json).getAsJsonObject()); }

    private static final String SINGLE = "{\"header\":\"周报口径\",\"question\":\"周报按哪种口径统计？\","
            + "\"options\":[{\"label\":\"按大区汇总\",\"description\":\"三大区各自小计\"},{\"label\":\"按产品线汇总\",\"description\":\"每条产品线小计\"},"
            + "{\"label\":\"两种都要\",\"description\":\"先大区再产品线\"}]}";
    private static final String MULTI = "{\"question\":\"需要哪些附件？\",\"multiSelect\":true,"
            + "\"options\":[{\"label\":\"明细表\"},{\"label\":\"趋势图\"}]}";
    private static final String BATCH = "{\"questions\":["
            + "{\"question\":\"口径？\",\"options\":[{\"label\":\"大区\"},{\"label\":\"产品线\"}]},"
            + "{\"question\":\"周次？\",\"options\":[{\"label\":\"本周\"},{\"label\":\"上周\"}]},"
            + "{\"question\":\"备注？\"}]}";

    private static void pick(AskQuestionCard card, int question, int option) { card.chips(question).get(option).fire(); }

    @Test public void pickingAnOptionEnablesSubmitAndSendsTheNumberThroughTheExistingChannel() throws Exception {
        AskQuestionCard card = new AskQuestionCard();
        List<String> sent = new ArrayList<String>();
        card.setSubmit(sent::add);
        fx(() -> {
            assertFalse(card.isShowingCard());
            card.show(ask(SINGLE), false, null);
            assertTrue(card.isShowingCard() && card.isVisible() && card.isManaged());
            assertEquals("模型向你提问 · 周报口径", card.headerText());
            assertEquals(3, card.chips(0).size());
            assertEquals("1  按大区汇总", card.chips(0).get(0).getText());
            assertTrue("没作答不能提交", card.submitButton().isDisabled());
            pick(card, 0, 1);
            assertEquals("2", card.composed());
            assertFalse(card.submitButton().isDisabled());
            card.submitButton().fire();
            assertEquals(Collections.singletonList("2"), sent);
            assertFalse("提交成功后收起", card.isShowingCard());
            assertFalse(card.isManaged());
        });
    }

    @Test public void singleSelectKeepsOnlyTheLatestChoiceWhileMultiSelectKeepsThemAll() throws Exception {
        AskQuestionCard card = new AskQuestionCard();
        fx(() -> {
            card.show(ask(SINGLE), false, null);
            pick(card, 0, 0);
            pick(card, 0, 2);
            assertEquals("单选：后点的替换先点的", "3", card.composed());
            card.show(ask(MULTI), false, null);
            pick(card, 0, 0);
            pick(card, 0, 1);
            assertEquals("多选：按点选顺序都保留", "1、2", card.composed());
            card.note(0).setText("放到附录");
            assertEquals("明细表、趋势图。补充：放到附录", card.composed());
            pick(card, 0, 1);   // 再点一次取消
            assertEquals("明细表。补充：放到附录", card.composed());
        });
    }

    @Test public void digitKeysToggleTheOptionOfTheQuestionBeingOperated() throws Exception {
        AskQuestionCard card = new AskQuestionCard();
        fx(() -> {
            card.show(ask(SINGLE), false, null);
            assertTrue(card.handleDigit(2));
            assertEquals("2", card.composed());
            assertTrue("再按一次取消", card.handleDigit(2));
            assertNull(card.composed());
            assertFalse("没有第 4 个选项", card.handleDigit(4));
            assertFalse("0 不是选项", card.handleDigit(0));

            card.show(ask(BATCH), false, null);
            card.handleDigit(1);
            assertTrue("数字键作用于当前这一问（刚打开时是第一问）", card.chips(0).get(0).isSelected());
            assertNull("其余两问没答，仍不能提交", card.composed());
            pick(card, 1, 0);
            assertTrue(card.chips(1).get(0).isSelected());
            card.handleDigit(2);
            assertFalse("点过第二问之后数字键作用于第二问：旧选择被替换", card.chips(1).get(0).isSelected());
            assertTrue(card.chips(1).get(1).isSelected());
            card.note(2).setText("仅供内部参考");
            assertEquals("Q1: 1\nQ2: 2\nQ3: 仅供内部参考", card.composed());
            assertFalse(card.submitButton().isDisable());
        });
    }

    @Test public void batchQuestionsCannotBeSubmittedUntilEveryOneIsAnswered() throws Exception {
        AskQuestionCard card = new AskQuestionCard();
        List<String> sent = new ArrayList<String>();
        card.setSubmit(sent::add);
        fx(() -> {
            card.show(ask(BATCH), false, null);
            pick(card, 0, 0);
            pick(card, 1, 1);
            assertNull("第三问没答", card.composed());
            card.submitButton().fire();
            assertTrue("没答全时提交按钮无效", sent.isEmpty());
            assertTrue(card.isShowingCard());
            card.note(2).setText("无");
            card.submitButton().fire();
            assertEquals(Collections.singletonList("Q1: 1\nQ2: 2\nQ3: 无"), sent);
        });
    }

    @Test public void planApprovalShowsThePlanInsideTheCard() throws Exception {
        AskQuestionCard card = new AskQuestionCard();
        fx(() -> {
            card.show(ask(SINGLE), true, "## 实施计划\n1. 汇总大区数据\n2. 生成周报");
            assertTrue(card.headerText().startsWith("计划审批"));
            boolean plan = false;
            for (Node node : card.getChildren())
                for (Node child : ((javafx.scene.Parent) node).getChildrenUnmodifiable())
                    if (child instanceof CollapsibleText) plan = true;
            assertTrue("计划正文折叠在卡片里", plan);
        });
    }

    @Test public void aRejectedSubmissionKeepsTheCardSoTheAnswerIsNotLost() throws Exception {
        AskQuestionCard card = new AskQuestionCard();
        card.setSubmit(text -> false);
        fx(() -> {
            card.show(ask(SINGLE), false, null);
            pick(card, 0, 0);
            card.submitButton().fire();
            assertTrue("提问已结束时卡片保持显示，文字不丢", card.isShowingCard());
            assertEquals("1", card.composed());
        });
    }

    @Test public void withoutAUsableQuestionTheCardStaysHidden() throws Exception {
        AskQuestionCard card = new AskQuestionCard();
        fx(() -> {
            card.show(null, false, null);
            assertFalse(card.isShowingCard());
            card.show(ask("{\"bogus\":true}"), false, null);   // 提不出问题和选项：退回打字回答
            assertFalse(card.isShowingCard());
        });
    }

    @Test public void digitKeysAreRecognisedOnBothKeyboardRows() {
        assertEquals(3, InputView.digitOf(KeyCode.DIGIT3));
        assertEquals(7, InputView.digitOf(KeyCode.NUMPAD7));
        assertEquals(0, InputView.digitOf(KeyCode.DIGIT0));
        assertEquals(0, InputView.digitOf(KeyCode.A));
        assertEquals(0, InputView.digitOf(KeyCode.ENTER));
    }
}
