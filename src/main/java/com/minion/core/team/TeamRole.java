package com.minion.core.team;

import java.util.Locale;

/**
 * 团队成员的三种角色工具集（W13）：reviewer 只读；coder 改代码 + 构建 + Git（只读）；
 * office 文档 / Excel / PDF 批处理。以前所有成员只有读工具和发消息，coder / drafter 这些名字名不副实。
 */
public final class TeamRole {
    public static final String REVIEWER = "reviewer", CODER = "coder", OFFICE = "office";

    /** 认不出角色时按只读处理：宁可少做事，不替它放开写权限 */
    static final String DEFAULT = REVIEWER;

    private TeamRole() { }

    /** 关键词按“整个词”匹配（名字按非字母数字切开、去掉结尾的序号）：docker 不会因为带 doc 被当成文档角色 */
    private static final String[] CODER_WORDS = {"coder", "developer", "dev", "programmer", "implementer", "engineer"};
    private static final String[] OFFICE_WORDS = {"draft", "drafter", "office", "doc", "docs", "document", "writer", "author",
            "format", "formatter", "report", "excel", "pdf", "secretary", "clerk"};

    /** 按成员名推断角色：两套预设里的名字优先，其次按名字里的词；认不出来按只读处理 */
    public static String of(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.equals("coder")) return CODER;
        if (n.equals("drafter") || n.equals("formatter")) return OFFICE;
        if (n.equals("reviewer") || n.equals("verifier") || n.equals("fact-checker") || n.equals("lead")) return REVIEWER;
        for (String token : n.split("[^a-z]+")) {
            String word = token.replaceFirst("[0-9]+$", "");
            if (matches(word, CODER_WORDS)) return CODER;
        }
        for (String token : n.split("[^a-z]+")) {
            String word = token.replaceFirst("[0-9]+$", "");
            if (matches(word, OFFICE_WORDS)) return OFFICE;
        }
        return DEFAULT;
    }

    private static boolean matches(String word, String... words) {
        for (String candidate : words) if (word.equals(candidate)) return true;
        return false;
    }

    /** 工具角色的说明：拼进成员每一轮的提示里，让它知道自己能做什么、边界在哪 */
    static String brief(String role) {
        if (CODER.equals(role))
            return "只处理被派发的代码任务：可以在自己的隔离 git worktree 里读写代码，用 Bash / Build 跑编译和测试自测，"
                    + "Git 只用于查看（不 commit / push，联网 / 装包 / 后台进程 / 改系统一律不行）。"
                    + "做完在回执里列出改动的文件（绝对路径）和实际跑过的验证及结果，由 lead 决定怎么合入；没验证就说没验证。";
        if (OFFICE.equals(role))
                return "起草和处理文档、表格、PDF：可以读取项目里的输入文件，产物只能写进自己的输出目录（回执里给出绝对路径）。"
                        + "保留来源和待核实的事实，不替别人下结论。";
        return "只读：查看文件、检索代码、核对事实，通过 SendMessage 回执。不能改任何文件，也不能执行命令。";
    }
}
