package com.minion.gui.input;

import com.google.gson.JsonParser;
import com.minion.core.tools.AskUserQuestionTool;
import com.minion.core.tools.AskUserQuestionTool.Ask;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/** 点选问答卡的回答文本（路线图 T04）：与现在用户打字回答同一口径，交给 AskUserQuestionTool 展开 */
public class AskAnswerTest {
    private static Ask ask(String json) { return AskUserQuestionTool.normalize(JsonParser.parseString(json).getAsJsonObject()); }

    private static final String SINGLE = "{\"header\":\"周报口径\",\"question\":\"周报按哪种口径统计？\","
            + "\"options\":[{\"label\":\"按大区汇总\",\"description\":\"三大区各自小计\"},{\"label\":\"按产品线汇总\",\"description\":\"每条产品线小计\"},"
            + "{\"label\":\"两种都要\",\"description\":\"先大区再产品线\"}]}";
    private static final String MULTI = "{\"question\":\"需要哪些附件？\",\"multiSelect\":true,"
            + "\"options\":[{\"label\":\"明细表\"},{\"label\":\"趋势图\"}]}";
    private static final String FREE = "{\"question\":\"报告标题用什么？\"}";
    private static final String BATCH = "{\"questions\":["
            + "{\"question\":\"口径？\",\"options\":[{\"label\":\"大区\"},{\"label\":\"产品线\"}]},"
            + "{\"question\":\"周次？\",\"options\":[{\"label\":\"本周\"},{\"label\":\"上周\"}]},"
            + "{\"question\":\"备注？\"}]}";

    private static Set<Integer> picked(Integer... indexes) {
        return new LinkedHashSet<Integer>(Arrays.asList(indexes));
    }

    @Test public void pickingOnlySendsOptionNumbersSoTheToolExpandsTheirMeaning() {
        assertEquals("2", AskAnswer.compose(ask(SINGLE), Collections.<Set<Integer>>singletonList(picked(1)), Collections.<String>singletonList("")));
        assertEquals("点选顺序保留，多选用顿号分隔", "2、1", AskAnswer.compose(ask(MULTI), Collections.<Set<Integer>>singletonList(picked(1, 0)), Collections.<String>singletonList("")));
        assertEquals("没有可点选的选项时原样发输入的文字", "11 月第三周周报", AskAnswer.compose(ask(FREE), Collections.<Set<Integer>>singletonList(picked()), Collections.singletonList("  11 月第三周周报 ")));
    }

    @Test public void pickingAndTypingSendsTheLabelsTogetherWithTheNote() {
        assertEquals("按产品线汇总。补充：再附一页说明", AskAnswer.compose(ask(SINGLE),
                Collections.<Set<Integer>>singletonList(picked(1)), Collections.singletonList("再附一页说明")));
        assertEquals("明细表、趋势图。补充：放到附录", AskAnswer.compose(ask(MULTI),
                Collections.<Set<Integer>>singletonList(picked(0, 1)), Collections.singletonList("放到附录")));
    }

    @Test public void nothingCanBeSubmittedUntilEveryQuestionIsAnswered() {
        assertNull("什么都没选也没写", AskAnswer.compose(ask(SINGLE), Collections.<Set<Integer>>singletonList(picked()), Collections.<String>singletonList("")));
        assertNull("只写了空白不算作答", AskAnswer.compose(ask(SINGLE), Collections.<Set<Integer>>singletonList(picked()), Collections.singletonList("   ")));
        assertNull(AskAnswer.compose(null, Collections.<Set<Integer>>emptyList(), Collections.<String>emptyList()));
    }

    @Test public void batchQuestionsAreListedOnePerLineAndAllMustBeAnswered() {
        List<Set<Integer>> chosen = Arrays.<Set<Integer>>asList(picked(0), picked(1), picked());
        List<String> notes = Arrays.asList("", "", "仅供内部参考");
        assertEquals("Q1: 1\nQ2: 2\nQ3: 仅供内部参考", AskAnswer.compose(ask(BATCH), chosen, notes));
        assertNull("第三问没答就不能提交", AskAnswer.compose(ask(BATCH), chosen, Arrays.asList("", "", "")));
        assertEquals(3, AskAnswer.questions(ask(BATCH)).size());
        assertEquals(1, AskAnswer.questions(ask(SINGLE)).size());
    }

    /** 拼出来的文本交给工具自己的展开逻辑：序号被展开成带含义的 selectedOptions */
    @Test public void theComposedTextIsExpandedByTheToolExactlyLikeATypedAnswer() {
        Ask single = ask(SINGLE);
        String typed = "2";
        String pickedText = AskAnswer.compose(single, Collections.<Set<Integer>>singletonList(picked(1)), Collections.<String>singletonList(""));
        assertEquals(AskUserQuestionTool.answerForModel(single, typed), AskUserQuestionTool.answerForModel(single, pickedText));

        Ask batch = ask(BATCH);
        String composed = AskAnswer.compose(batch, Arrays.<Set<Integer>>asList(picked(0), picked(1), picked()), Arrays.asList("", "", "仅供内部参考"));
        String expanded = AskUserQuestionTool.answerForModel(batch, composed);
        // 第二问选的是第 2 项“上周”：序号被展开成带含义的选项，而不是留给模型自己猜
        for (String expected : new String[] {"batchAnswers", "大区", "上周", "仅供内部参考"})
            assertTrue("展开结果缺少「" + expected + "」: " + expanded, expanded.contains(expected));
    }

    @Test public void outOfRangeChoicesAreIgnoredInsteadOfCrashing() {
        assertEquals("补充说明", AskAnswer.compose(ask(SINGLE), Collections.<Set<Integer>>singletonList(picked(9, -1)), Collections.singletonList("补充说明")));
    }
}
