package com.minion.core.agent;

import com.minion.core.llm.ImagePart;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 意图守卫给界面的通知（路线图 T16）：只用于输入舱上方的非阻塞建议条，绝不自动切换执行模式。
 *  带上原请求的图片，用户点“停止并进入计划模式”时才能原样重发。 */
public final class IntentGuardNotice {
    public final String sessionId, taskId, input, reason;
    public final boolean ambiguous, complex;
    public final List<String> missing, questions;
    /** 原请求附带的图片；没有附件时为空列表 */
    public final List<ImagePart> images;

    public IntentGuardNotice(String sessionId, String taskId, String input, boolean ambiguous, boolean complex,
                             List<String> missing, List<String> questions, String reason) {
        this(sessionId, taskId, input, ambiguous, complex, missing, questions, reason, null);
    }

    public IntentGuardNotice(String sessionId, String taskId, String input, boolean ambiguous, boolean complex,
                             List<String> missing, List<String> questions, String reason, List<ImagePart> images) {
        this.sessionId = sessionId; this.taskId = taskId; this.input = input;
        this.ambiguous = ambiguous; this.complex = complex;
        this.missing = Collections.unmodifiableList(new ArrayList<String>(missing));
        this.questions = Collections.unmodifiableList(new ArrayList<String>(questions));
        this.reason = reason == null ? "" : reason;
        this.images = images == null || images.isEmpty() ? Collections.<ImagePart>emptyList()
                : Collections.unmodifiableList(new ArrayList<ImagePart>(images));
    }

    /** 建议条的文案依据：歧义与“复杂”用不同的措辞。 */
    public boolean suggestPlan() { return ambiguous || complex; }

    public IntentGuardNotice copy() {
        return new IntentGuardNotice(sessionId, taskId, input, ambiguous, complex, missing, questions, reason, images);
    }

    @Override public String toString() {
        return "IntentGuardNotice{ambiguous=" + ambiguous + ", complex=" + complex + ", missing=" + missing
                + ", reason=" + reason + "}";
    }
}
