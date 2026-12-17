package com.minion.core.agent;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Conservative, deterministic minimum evidence for clearly operational user requests. */
final class CompletionContract {
    private static final Pattern QUESTION = Pattern.compile("^(?:如何|怎么|为什么|能否|是否|可否|是不是|介绍|解释|说明|比较|对比|什么是|有哪些|what|how|why|can |is |explain|compare).*");
    private static final Pattern OPERATION = Pattern.compile("(?:开发|修改|修复|修好|改好|解决(?!方案)|落实|落地|补全|完善|生成|制作|构建|创建|搭建|写入|导出|下载|安装|克隆|运行|执行|删除|更新|交付|核对|验证|补齐|补上|实现|处理|读取|检查|比对|匹配|交叉验证|汇总|整理|完成(?:任务|整表|工作|报告|文件|全部|这些|当前|后续|交付)|完成.{0,12}(?:报告|方案|文件|表格|数据|结果)|分析.{0,20}(?:文件|表格|excel|数据|数据库)|build|create|implement|fix|modify|generate|export|install|clone|run )",Pattern.CASE_INSENSITIVE);
    private static final Pattern MUTATION = Pattern.compile("(?:开发|修改|修复|修好|改好|解决(?!方案)|落实|落地|补全|完善|生成|制作|构建|创建|搭建|写入|导出|下载|安装|克隆|删除|更新|补齐|补上|实现|交付(?:文件|代码|程序|网页|报告|表格|excel|项目)|完成.{0,12}(?:报告|文件|整表|结果文件)|build|create|implement|fix|modify|generate|export|install|clone)",Pattern.CASE_INSENSITIVE);
    final boolean action;
    final boolean mutation;

    private CompletionContract(boolean action, boolean mutation) { this.action = action; this.mutation = mutation; }

    CompletionContract withoutMutation() {
        return mutation ? new CompletionContract(action, false) : this;
    }

    static CompletionContract from(String goal, List<String> guidance) {
        CompletionContract current = single(goal);
        if (guidance != null) for (String item : guidance) {
            if(item==null||item.trim().isEmpty())continue;
            CompletionContract next=single(item);
            current=explicitScopeReplacement(item)?next:new CompletionContract(current.action||next.action,current.mutation||next.mutation);
        }
        return current;
    }

    /** 只处理明确缩小/替代范围的措辞；普通补充不能静默删掉原要求。 */
    static boolean explicitScopeReplacement(String text) {
        if(text==null)return false;
        String value=text.trim().toLowerCase(Locale.ROOT);
        boolean laterWork=value.matches("(?s).*(?:然后|之后|再|并且).*(?:开发|修改|修复|生成|创建|执行|写入).*" );
        return !laterWork && (value.matches("(?s)^(?:(?:现在|这次|本次|接下来)?(?:任务|目标|要求)?(?:改为|改成|改做)|取消(?:之前|原来|当前|这个|本次|这项).*(?:任务|开发|修改)).*")
                || value.matches("(?s).*(?:只|仅)(?:回答|解释|分析|检查|核对|查看|阅读|给出方案|给出建议|告诉我结论).*"));
    }

    /** 这次补充是否让此前修订下的回执不再能直接当作交付证据（2026-12-17 审计 P1-1）。只用于证据适用性，
     *  不改变交付合同（{@link #from}）的推导。比 {@link #explicitScopeReplacement} 多认两种写法——
     *  句中另起「改成 / 换成 / 改为 / 改用…」；先取消再说新做法（「不要 A 了，生成 B」「不用写报告了，直接给结论」）。
     *  单纯的约束（「不要修改原始数据」）不算。 */
    static boolean supersedesPriorEvidence(String text) {
        if(text==null)return false;
        if(explicitScopeReplacement(text))return true;
        boolean cancelled=false,operated=false;
        for(String raw:text.toLowerCase(Locale.ROOT).split("[，,。；;\\r\\n]")) {
            String clause=raw.trim();
            if(clause.matches("^(?:那|那么|就|请|还是|而是|现在|这次|接下来|目标|任务|要求)?(?:改为|改成|改做|换成|换做|替换为|替换成|改用).*"))return true;
            if(clause.matches("^(?:不要|不用|不需要|无需|别|取消|放弃|去掉|删掉|去除|撤销).*"))cancelled=true;
            if(clause.matches("^(?:请|现在|这次|接下来|那么|那|就|直接|改成|改为|换成)?(?:生成|创建|写|做|开发|实现|修改|修复|执行|运行|输出|导出|保存|交付|给我|告诉我).*"))operated=true;
        }
        return cancelled&&operated;
    }

    private static CompletionContract single(String goal) {
        String source = goal == null ? "" : goal.trim();
        if (source.isEmpty()) return new CompletionContract(false, false);
        String lower = source.toLowerCase(Locale.ROOT);
        // Questions about how to do work are not permission to perform it.
        boolean chainedWork=lower.matches("(?s).*(?:然后|再|并|同时|之后).*(?:开发|修改|修复|完善|生成|创建|实现|撰写|编写|制作|导出|build|fix|implement).*" );
        boolean explicitDeliverable = !QUESTION.matcher(lower).matches()
                && lower.matches("(?s).*(?:生成|制作|撰写|编写|导出|写入|保存为|输出为)[^。！？!?]{0,24}(?:word|docx|ppt|pptx|excel|xlsx|pdf|markdown|报告|文档|表格|方案|幻灯片).*");
        if (questionOnly(lower,chainedWork,explicitDeliverable)) return new CompletionContract(false, false);
        String operative=withoutProhibitions(lower);
        boolean graphic = operative.matches("(?s).*(?:绘制|绘图|画图|出图|渲染|画.{0,8}(?:流程图|信息图|图表|封面|海报)).*");
        boolean action = graphic || OPERATION.matcher(operative).find();
        boolean activeRepair=operative.matches("(?s).*(?:修复|修好|修改|改正|实现|补全|补齐|更新|替换|重写|删除|安装|部署).*");
        boolean textualOnly=!explicitDeliverable&&!activeRepair
                &&operative.matches("(?s).*(?:生成|给出|整理|形成|输出)[^。！？!?]{0,16}(?:说明|解释|结论|摘要|建议|意见|答复).*");
        boolean mutation = action && !textualOnly && (graphic || MUTATION.matcher(operative).find());
        return new CompletionContract(action, mutation);
    }

    /**
     * 这一句是不是只在问、不是要人去做（2026-12-17 审计修复第三批从 {@link #single} 里原样提出来，判定没变）：
     * 问做法 / 是什么（「如何生成 report.xlsx？」——后面没再接要做的事、也没明说交付物），或开头就是「只解释 / 只回答」。
     * {@link DeliverableContract} 据此不把问到的文件名、测试当成点名要的交付物。
     */
    static boolean asksQuestion(String goal) {
        String source = goal == null ? "" : goal.trim();
        if (source.isEmpty()) return false;
        String lower = source.toLowerCase(Locale.ROOT);
        return questionOnly(lower,
                lower.matches("(?s).*(?:然后|再|并|同时|之后).*(?:开发|修改|修复|完善|生成|创建|实现|撰写|编写|制作|导出|build|fix|implement).*" ),
                !QUESTION.matcher(lower).matches()
                        && lower.matches("(?s).*(?:生成|制作|撰写|编写|导出|写入|保存为|输出为)[^。！？!?]{0,24}(?:word|docx|ppt|pptx|excel|xlsx|pdf|markdown|报告|文档|表格|方案|幻灯片).*"));
    }
    /** {@link #single} 里原来那两个判断，原样搬过来：问做法 / 是什么（后面没再接要做的事、也没明说交付物），或开头就是「只解释 / 只回答」 */
    private static boolean questionOnly(String lower,boolean chainedWork,boolean explicitDeliverable) {
        if (!chainedWork && !explicitDeliverable && (QUESTION.matcher(lower).matches() || lower.matches("(?s).*(?:需要|有哪些|是什么|是什么样的)(?:什么)?(?:步骤|方法|方式|条件|差距|风险).*")))
            return true;
        return lower.startsWith("只解释") || lower.startsWith("只回答");
    }

    private static String withoutProhibitions(String text) {
        StringBuilder out=new StringBuilder();
        for(String clause:text.split("[，,。；;\\r\\n]")) {
            String part=clause.trim();
            if(part.matches("^(?:不要|不需要|不用|无需|禁止|别|切勿|取消(?:之前|原来|当前|这个|本次|这项)).*"))continue;
            out.append(part).append(' ');
        }
        return out.toString();
    }
}
