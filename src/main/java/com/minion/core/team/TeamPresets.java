package com.minion.core.team;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Built-in role pipelines for the local Team mailbox runtime. */
public final class TeamPresets {

    private static final List<String> DEV_REVIEW = Collections.unmodifiableList(
            Arrays.asList("lead", "coder", "reviewer", "verifier"));
    private static final List<String> DOC_AUDIT = Collections.unmodifiableList(
            Arrays.asList("lead", "drafter", "fact-checker", "formatter"));

    private TeamPresets() { }

    public static List<String> names() {
        return Arrays.asList("dev-review", "doc-audit");
    }

    public static List<String> roles(String preset) {
        if ("doc-audit".equalsIgnoreCase(preset)) return DOC_AUDIT;
        return DEV_REVIEW;
    }

    public static String rolePrompt(String role) {
        if ("reviewer".equals(role)) return "审查实现、指出具体缺陷并用 PASS 或 REVISE 回执。";
        if ("verifier".equals(role)) return "只做验证，运行可用的确定性检查并返回证据路径；不得宣称主任务已完成。";
        if ("coder".equals(role)) return "只实现被派发的代码任务，完成后返回改动路径和未解决项。";
        if ("drafter".equals(role)) return "起草文档内容，保留来源和待核实事实。";
        if ("fact-checker".equals(role)) return "核对草稿中的事实、引用和口径，返回通过项与需修订项。";
        if ("formatter".equals(role)) return "按输出格式整理最终交付，保持事实和证据不变。";
        return "协调分工、汇总证据、检查验收；不得替代其他成员虚构结果。";
    }

    public static List<String> workerRoles(String preset) {
        List<String> out = new ArrayList<String>();
        for (String role : roles(preset)) if (!"lead".equals(role)) out.add(role);
        return out;
    }
}
