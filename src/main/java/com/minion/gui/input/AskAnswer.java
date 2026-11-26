package com.minion.gui.input;

import com.minion.core.tools.AskUserQuestionTool.Ask;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 点选问答卡的回答文本拼装（路线图 T04，纯函数，可单测）。
 *
 * <p>回答仍然走既有的 answerAskUser 通道，由 AskUserQuestionTool 展开成模型可读的回执——所以这里拼出来的
 * 文本必须和现在用户打字回答是同一种写法：只点选时发选项序号（多选用顿号分隔，工具会展开成带含义的
 * selectedOptions）；只写了补充时原样发；又点选又写了补充时发选项文字加补充，模型能同时读到两者。
 * 批量提问按 “Q1: … / Q2: …” 逐行列出，任何一问没答都不能提交。
 */
public final class AskAnswer {
    private AskAnswer() { }

    /** 这一问实际包含的子问题：批量提问返回各项，否则只有它自己 */
    public static List<Ask> questions(Ask ask) {
        List<Ask> out = new ArrayList<Ask>();
        if (ask == null) return out;
        if (ask.batch != null && ask.batch.size() > 1) out.addAll(ask.batch);
        else out.add(ask);
        return out;
    }

    /**
     * @param chosen 每个问题被选中的选项下标（0 起，按点选顺序）
     * @param notes  每个问题的补充或自定义回答
     * @return 回答文本；有任何一问既没点选也没写字时返回 null（不能提交）
     */
    public static String compose(Ask ask, List<? extends Set<Integer>> chosen, List<String> notes) {
        List<Ask> questions = questions(ask);
        if (questions.isEmpty()) return null;
        List<String> segments = new ArrayList<String>();
        for (int i = 0; i < questions.size(); i++) {
            String segment = segment(questions.get(i), i < chosen.size() ? chosen.get(i) : null,
                    i < notes.size() ? notes.get(i) : null);
            if (segment == null) return null;
            segments.add(segment);
        }
        if (segments.size() == 1) return segments.get(0);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) out.append('\n');
            out.append('Q').append(i + 1).append(": ").append(segments.get(i));
        }
        return out.toString();
    }

    /** 单个问题的回答片段；null=没作答 */
    static String segment(Ask question, Set<Integer> chosen, String note) {
        String text = note == null ? "" : note.trim();
        boolean picked = chosen != null && !chosen.isEmpty();
        if (!picked && text.isEmpty()) return null;
        if (picked && text.isEmpty()) return numbers(chosen);
        String labels = labels(question, chosen);
        if (labels.isEmpty()) return text;
        return text.isEmpty() ? labels : labels + "。补充：" + text;
    }

    private static String numbers(Set<Integer> chosen) {
        StringBuilder out = new StringBuilder();
        for (Integer index : chosen) {
            if (out.length() > 0) out.append('、');
            out.append(index + 1);
        }
        return out.toString();
    }

    private static String labels(Ask question, Set<Integer> chosen) {
        StringBuilder out = new StringBuilder();
        if (chosen == null) return "";
        for (Integer index : chosen) {
            if (index == null || index < 0 || index >= question.options.size()) continue;
            if (out.length() > 0) out.append('、');
            out.append(question.options.get(index).label);
        }
        return out.toString();
    }
}
