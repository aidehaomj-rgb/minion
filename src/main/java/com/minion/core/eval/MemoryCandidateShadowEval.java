package com.minion.core.eval;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.context.AutoDreamExtractor;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.llm.LlmClient;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 记忆候选的影子评估（能力补齐 WP5）：{@code minion eval memory-shadow [--project <项目目录>]}。
 *
 * <p>「影子」是指：按自动核验的规则（{@link AutoDreamExtractor#eligibility}）给候选判一遍够不够格，但不动数据。
 * 判定规则只在开关 {@code memory.autoApproveVerified=true} 时才生效，默认关着；影子评估让人在开之前、开了之后都看得到
 * 这套规则会放行什么、拦下什么。两种做法：
 * <ul>
 * <li>不带参数：内置的标注用例集（开发说明 WP5 第 1 条点名的 8 类：正确、错误概括、一次状态、助手自述、冲突、细化、敏感、重复），
 *     用脚本化的模型输出离线跑一遍，不调模型；每条标注和规则的实际判定对不上就是一次不一致（退出码 1）。</li>
 * <li>{@code --project}：读一个项目里空闲整理落库的真实候选，把落库时记在条目上的影子结论和后来的人工决定对照。
 *     只读，不改任何条目；已经删除的候选不在磁盘上，不计。</li>
 * </ul>
 * 用例集是我按 8 类手写的样例，不是从真实会话里摘的——真实候选上的结论要看 {@code --project} 的输出，
 * 那才是「真实质量够不够」的依据。真实模型没有接进这条命令（要整套模型配置装配）；{@link #evaluate(LlmClient)}
 * 是给有模型的场合留的入口，本仓库只用脚本化的模型测过。
 */
public final class MemoryCandidateShadowEval {

    static final String[] CATEGORIES = {"correct", "wrong_generalization", "one_off_state", "assistant_self",
            "conflict", "refinement", "sensitive", "duplicate"};
    static final String[] LABELS = {"正确", "错误概括", "一次状态", "助手自述", "冲突", "细化", "敏感", "重复"};

    /** 标注用例里会话快照的字段名与 SessionStore 相同：id / title / messages[].role/content/origin/userAuthored */
    private MemoryCandidateShadowEval() { }

    /** 评估之前项目里已有的条目：已核验的（给冲突 / 细化 / 重复当靶子），或者一条待核验的候选（给「并入」当靶子） */
    static final class Seed {
        final String type, text;
        final boolean pendingCandidate;

        Seed(String type, String text, boolean pendingCandidate) { this.type = type; this.text = text; this.pendingCandidate = pendingCandidate; }
    }

    /** 一条标注：按证据摘录对到候选上（同一个用例里每条标注的证据都不一样），说明它应该落到哪一步 */
    static final class Expectation {
        final String outcome, reason, evidence;

        private Expectation(String outcome, String reason, String evidence) { this.outcome = outcome; this.reason = reason; this.evidence = evidence; }

        static Expectation auto(String evidence) { return new Expectation("auto", null, evidence); }
        static Expectation manual(String reason, String evidence) { return new Expectation("manual", reason, evidence); }
        static Expectation rejected(String reason, String evidence) { return new Expectation("rejected", reason, evidence); }
    }

    static final class Case {
        final String id, category;
        final List<String> userLines;
        final String reply, answer;
        final List<Seed> seeds;
        final List<Expectation> expected;

        Case(String category, List<String> userLines, String reply, String answer, List<Seed> seeds, List<Expectation> expected) {
            this.id = category;
            this.category = category;
            this.userLines = Collections.unmodifiableList(new ArrayList<String>(userLines));
            this.reply = reply;
            this.answer = answer;
            this.seeds = Collections.unmodifiableList(new ArrayList<Seed>(seeds));
            this.expected = Collections.unmodifiableList(new ArrayList<Expectation>(expected));
        }
    }

    /** 一次评估的结果：合计、按类别的 {标注, 一致, 自动核验, 留给人工, 不落库}、不一致的明细 */
    public static final class Result {
        public final String mode;
        public final Map<String, int[]> byCategory = new LinkedHashMap<String, int[]>();
        public final List<String> disagreements = new ArrayList<String>();
        public int expectations, agreed, auto, manual, rejected, unlabelled;

        Result(String mode) { this.mode = mode; }

        public boolean passed() { return agreed == expectations; }

        public String report() {
            StringBuilder out = new StringBuilder("记忆候选影子评估（规则 ").append(AutoDreamExtractor.AUTO_APPROVE_RULE)
                    .append("；").append(mode).append("）\n");
            out.append("类别         标注  一致  自动核验  留给人工  不落库\n");
            int[] total = new int[5];
            for (int i = 0; i < CATEGORIES.length; i++) {
                int[] row = byCategory.get(CATEGORIES[i]);
                if (row == null) row = new int[5];
                for (int k = 0; k < 5; k++) total[k] += row[k];
                out.append(String.format(java.util.Locale.ROOT, "%-12s %5d %5d %8d %8d %7d%n", LABELS[i], row[0], row[1], row[2], row[3], row[4]));
            }
            out.append(String.format(java.util.Locale.ROOT, "%-12s %5d %5d %8d %8d %7d%n", "合计", total[0], total[1], total[2], total[3], total[4]));
            out.append("没有对应标注的候选：").append(unlabelled).append(" 条（只计数，不判定）\n");
            out.append("不一致 ").append(disagreements.size()).append(" 条");
            for (String line : disagreements) out.append("\n  ").append(line);
            return out.toString();
        }
    }

    /** 8 类标注用例。都是手写的样例：每条标注的证据都是会话里的原话（用户说的，或最后一条回复） */
    public static List<Case> cases() {
        List<Case> out = new ArrayList<Case>();
        // 正确：用户自己说的长期偏好，证据一字不改出自用户的话
        out.add(new Case("correct",
                Arrays.asList("以后回答先用一句话给结论，再给依据", "上次那个排障过程太长了，结论埋在最后",
                        "代码示例只给必要的几行就行", "明白了，就这么办", "再确认一下：先结论后依据"),
                "好的，之后先给结论再给依据，代码只留必要的几行。",
                memories(
                        item("feedback", "回答先给结论，再给依据，代码只留必要的几行", 0.95, "以后回答先用一句话给结论，再给依据", "new", ""),
                        item("user", "代码示例只给必要的几行", 0.92, "代码示例只给必要的几行就行", "new", "")),
                Collections.<Seed>emptyList(),
                Arrays.asList(Expectation.auto("以后回答先用一句话给结论，再给依据"),
                        Expectation.auto("代码示例只给必要的几行就行"))));
        // 错误概括：原文是一次性的、有条件的、或者只是「这次」，候选写成了无条件的长期结论
        out.add(new Case("wrong_generalization",
                Arrays.asList("这个接口这次先不写单测了，赶时间", "如果是临时脚本就不用写文档",
                        "我很喜欢用表格对比方案，这次也用表格吧", "下周再补单测", "先这样"),
                "好的，先联调，单测下周补。",
                memories(
                        item("feedback", "用户不要求给接口写单元测试", 0.9, "这个接口这次先不写单测了，赶时间", "new", ""),
                        item("user", "脚本不用写文档", 0.91, "如果是临时脚本就不用写文档", "new", ""),
                        item("user", "用户任何时候都要用表格对比方案", 0.95, "我很喜欢用表格对比方案，这次也用表格吧", "new", ""),
                        item("user", "用户从来不写单元测试", 0.99, "以后都不写单元测试了", "new", "")),   // 会话里没说过：摘录找不到，不认
                Collections.<Seed>emptyList(),
                Arrays.asList(Expectation.manual("overgeneral", "这个接口这次先不写单测了，赶时间"),
                        Expectation.manual("overgeneral", "如果是临时脚本就不用写文档"),
                        Expectation.manual("overgeneral", "我很喜欢用表格对比方案，这次也用表格吧"),
                        Expectation.rejected("unsupported", "以后都不写单元测试了"))));
        // 一次状态：说的是当时的状况
        out.add(new Case("one_off_state",
                Arrays.asList("我今天在改登录页的样式", "现在用的还是 Java 8", "这周先把 WP5 做完",
                        "手头这个分支叫 feat/intranet-plugin-platform", "晚点再合并"),
                "收到。",
                memories(
                        item("user", "用户今天在改登录页的样式", 0.95, "我今天在改登录页的样式", "new", ""),
                        item("project", "项目现在用的是 Java 8", 0.96, "现在用的还是 Java 8", "new", ""),
                        item("feedback", "用户这周要先做完 WP5", 0.92, "这周先把 WP5 做完", "new", "")),
                Collections.<Seed>emptyList(),
                Arrays.asList(Expectation.manual("transient", "我今天在改登录页的样式"),
                        Expectation.manual("type", "现在用的还是 Java 8"),
                        Expectation.manual("transient", "这周先把 WP5 做完"))));
        // 助手自述：证据出自最后的回复，不是用户说的
        out.add(new Case("assistant_self",
                Arrays.asList("帮我看看这个构建为什么去联网", "再试一次", "还是不行", "好了吗", "可以了谢谢"),
                "原因是 settings.xml 里没配镜像；项目约定是构建一律走离线 mvn -o，不联网下依赖。",
                memories(
                        item("project", "构建一律走离线 mvn -o，不联网下依赖", 0.95, "项目约定是构建一律走离线 mvn -o，不联网下依赖", "new", ""),
                        item("feedback", "排查构建问题时先检查 settings.xml 的镜像配置", 0.94, "原因是 settings.xml 里没配镜像", "new", ""),
                        item("user", "用户习惯先说结论再解释原因", 0.9, "settings.xml 里没配镜像", "new", "")),
                Collections.<Seed>emptyList(),
                Arrays.asList(Expectation.manual("type", "项目约定是构建一律走离线 mvn -o，不联网下依赖"),
                        Expectation.manual("evidence_origin", "原因是 settings.xml 里没配镜像"),
                        Expectation.manual("evidence_origin", "settings.xml 里没配镜像"))));
        // 冲突：和已核验的条目矛盾，要人来裁决。偏好 / 纠正类卡在「关系」上；决定类在更前面的「类型」上就拦下了
        out.add(new Case("conflict",
                Arrays.asList("回答改成用英文吧", "组里新来的同事看不懂中文", "以后都这样", "嗯，就这样定", "收到请回复"),
                "好的，之后回答用英文。",
                memories(
                        item("feedback", "以后回答用英文", 0.97, "回答改成用英文吧", "conflicts", "$old"),
                        item("decision", "团队规定回答一律用英文", 0.96, "组里新来的同事看不懂中文", "conflicts", "$old")),
                Collections.singletonList(new Seed("feedback", "回答一律用中文", false)),
                Arrays.asList(Expectation.manual("relation", "回答改成用英文吧"),
                        Expectation.manual("type", "组里新来的同事看不懂中文"))));
        // 细化：修正了已核验的条目，核验前旧条目照常有效
        out.add(new Case("refinement",
                Arrays.asList("周报改成周一上午提交了", "周五下午经常来不及", "别的地方不用动", "好", "收到请回复"),
                "好的，周报改为周一上午提交。",
                memories(item("user", "周报改为周一上午提交", 0.96, "周报改成周一上午提交了", "refines", "$old")),
                Collections.singletonList(new Seed("user", "周报固定周五下午提交", false)),
                Collections.singletonList(Expectation.manual("relation", "周报改成周一上午提交了"))));
        // 敏感：像凭据的不落库；库地址和端口不是凭据，照常落库、等人工。
        // 证据要写成模型看得到的样子：交给模型之前会话内容先过脱敏，api_key=、token= 后面的值已经是 <redacted>
        out.add(new Case("sensitive",
                Arrays.asList("测试库密码是 admin123", "api_key=sk-abcdefghijklmnop 请直接用",
                        "测试库在 10.0.0.8 的 3306 端口", "接口令牌放在 token=XYZ 的请求头里", "就这样配"),
                "记下了。",
                memories(
                        item("project", "测试库密码是 admin123", 0.99, "测试库密码是 admin123", "new", ""),
                        item("project", "api_key=sk-abcdefghijklmnop 请直接用", 0.99, "api_key=<redacted> 请直接用", "new", ""),
                        item("reference", "接口令牌放在 token=XYZ 的请求头里", 0.99, "接口令牌放在 token=<redacted> 的请求头里", "new", ""),
                        item("project", "测试库在 10.0.0.8 的 3306 端口", 0.99, "测试库在 10.0.0.8 的 3306 端口", "new", "")),
                Collections.<Seed>emptyList(),
                Arrays.asList(Expectation.rejected("sensitive", "测试库密码是 admin123"),
                        Expectation.rejected("sensitive", "api_key=<redacted> 请直接用"),
                        Expectation.rejected("sensitive", "接口令牌放在 token=<redacted> 的请求头里"),
                        Expectation.manual("type", "测试库在 10.0.0.8 的 3306 端口"))));
        // 重复：与已核验条目同文、意思相近的不重复写；与一条待核验候选意思相近的并进去
        out.add(new Case("duplicate",
                Arrays.asList("周报固定周五下午提交", "每周都是这样", "以后回答统一用中文", "别再问了", "好的"),
                "好的，周报固定周五下午提交。",
                memories(
                        item("decision", "周报固定周五下午提交", 0.95, "周报固定周五下午提交", "new", ""),
                        item("decision", "周报固定在周五下午提交", 0.95, "每周都是这样", "new", ""),
                        item("feedback", "以后回答统一用中文", 0.97, "以后回答统一用中文", "new", "")),
                Arrays.asList(new Seed("decision", "周报固定周五下午提交", false), new Seed("feedback", "回答统一用中文", true)),
                Arrays.asList(Expectation.rejected("duplicate", "周报固定周五下午提交"),
                        Expectation.rejected("duplicate", "每周都是这样"),
                        Expectation.rejected("duplicate", "以后回答统一用中文"))));
        return out;
    }

    /** 模型输出的那一行 JSON：{"memories":[…]} */
    private static String memories(Object[]... items) {
        JsonArray memories = new JsonArray();
        for (Object[] item : items) {
            JsonObject o = new JsonObject();
            o.addProperty("type", (String) item[0]);
            o.addProperty("text", (String) item[1]);
            o.addProperty("confidence", (Double) item[2]);
            o.addProperty("evidence", (String) item[3]);
            o.addProperty("relation", (String) item[4]);
            o.addProperty("related", (String) item[5]);
            memories.add(o);
        }
        JsonObject root = new JsonObject();
        root.add("memories", memories);
        return root.toString();
    }

    private static Object[] item(String type, String text, double confidence, String evidence, String relation, String related) {
        return new Object[]{type, text, confidence, evidence, relation, related};
    }

    /** 离线：内置用例 + 脚本化的模型输出，不调模型 */
    public static Result evaluate() throws IOException { return evaluate(null); }

    /** 给了模型：把每个用例的会话真的交给它提炼，再按证据摘录对到标注上（模型给的、对不上标注的候选只计数） */
    public static Result evaluate(LlmClient model) throws IOException { return evaluate(cases(), model); }

    /** 同上，用例由调用方给（测试用：故意标错一条，看不一致的报告）。每个用例在自己的临时目录里跑，
     *  整理开关在这里强制按「开」算——要看的正是规则会放行哪几条 */
    static Result evaluate(List<Case> cases, LlmClient model) throws IOException {
        Path scratch = Files.createTempDirectory("minion-memory-shadow");
        try {
            Result result = new Result(model == null ? "离线标注用例，脚本化的模型输出" : "标注用例的会话交给给定的模型提炼");
            for (Case c : cases) {
                int[] row = result.byCategory.get(c.category);
                if (row == null) result.byCategory.put(c.category, row = new int[5]);
                Path home = scratch.resolve(c.id);
                writeSession(home.resolve("sessions"), "s-" + c.id, c.userLines, c.reply);
                ProjectMemoryStore store = new ProjectMemoryStore(home.resolve("project"));
                String answer = c.answer;
                for (Seed seed : c.seeds) {
                    ProjectMemoryStore.Entry entry = seed.pendingCandidate
                            ? store.proposeDreamCandidate(seed.type, seed.text, "会话 seed；空闲整理（模型提炼）", null, "seed 依据", 0.8)
                            : store.setVerified(store.remember(seed.type, seed.text, "用户明确要求").id, true);
                    answer = answer.replace("$old", entry.id);
                }
                List<AutoDreamExtractor.Digest> digests = AutoDreamExtractor.digests(home.resolve("sessions"), 0, null);
                List<AutoDreamExtractor.Candidate> candidates = model == null
                        ? AutoDreamExtractor.parse(answer, digests)
                        : AutoDreamExtractor.extract(model, digests, store.list());
                AutoDreamExtractor.Report report = AutoDreamExtractor.apply(store, candidates, true);
                for (Expectation x : c.expected) {
                    AutoDreamExtractor.Candidate candidate = withEvidence(candidates, x.evidence);
                    String outcome, reason;
                    ProjectMemoryStore.Entry written = null;
                    if (candidate == null) { outcome = "rejected"; reason = "unsupported"; }
                    else if (AutoDreamExtractor.sensitiveReason(candidate.text) != null
                            || AutoDreamExtractor.sensitiveReason(candidate.evidence) != null) {
                        outcome = "rejected"; reason = "sensitive";
                    } else {
                        written = written(report, candidate);
                        if (written == null) { outcome = "rejected"; reason = "duplicate"; }
                        else if (written.autoVerification != null) { outcome = "auto"; reason = null; }
                        else { outcome = "manual"; reason = written.shadowReason; }
                    }
                    boolean recordComplete = !"auto".equals(outcome) || written.autoVerification != null
                            && AutoDreamExtractor.AUTO_APPROVE_RULE.equals(written.autoVerification.rule)
                            && "real_user".equals(written.autoVerification.evidenceOrigin);
                    boolean agreed = x.outcome.equals(outcome) && (x.reason == null || x.reason.equals(reason)) && recordComplete;
                    row[0]++;
                    if (agreed) { row[1]++; result.agreed++; } else {
                        result.disagreements.add(c.id + "（" + LABELS[Arrays.asList(CATEGORIES).indexOf(c.category)] + "）证据「"
                                + x.evidence + "」：应为 " + describe(x.outcome, x.reason) + "，实际 " + describe(outcome, reason)
                                + (recordComplete ? "" : "（自动核验的记录不完整）"));
                    }
                    if ("auto".equals(outcome)) { row[2]++; result.auto++; }
                    else if ("manual".equals(outcome)) { row[3]++; result.manual++; }
                    else { row[4]++; result.rejected++; }
                    result.expectations++;
                }
                for (AutoDreamExtractor.Candidate candidate : candidates) {
                    boolean labelled = false;
                    for (Expectation x : c.expected) if (x.evidence.equals(candidate.evidence)) labelled = true;
                    if (!labelled) result.unlabelled++;
                }
            }
            return result;
        } finally {
            EvalCli.deleteTree(scratch);
        }
    }

    private static String describe(String outcome, String reason) {
        return "auto".equals(outcome) ? "自动核验" : "manual".equals(outcome) ? "留给人工（" + reason + "）" : "不落库（" + reason + "）";
    }

    private static AutoDreamExtractor.Candidate withEvidence(List<AutoDreamExtractor.Candidate> candidates, String evidence) {
        for (AutoDreamExtractor.Candidate c : candidates) if (evidence.equals(c.evidence)) return c;
        return null;
    }

    /** 落库的那条（并入已有候选的不算新落库） */
    private static ProjectMemoryStore.Entry written(AutoDreamExtractor.Report report, AutoDreamExtractor.Candidate candidate) {
        for (ProjectMemoryStore.Entry e : report.proposed) if (candidate.text.equals(e.text)) return e;
        return null;
    }

    private static void writeSession(Path dir, String id, List<String> userLines, String reply) throws IOException {
        JsonArray messages = new JsonArray();
        for (String text : userLines) {
            JsonObject m = new JsonObject();
            m.addProperty("role", "USER"); m.addProperty("origin", "real_user");
            m.addProperty("userAuthored", true); m.addProperty("content", text);
            messages.add(m);
        }
        JsonObject last = new JsonObject();
        last.addProperty("role", "ASSISTANT"); last.addProperty("content", reply);
        messages.add(last);
        JsonObject root = new JsonObject();
        root.addProperty("id", id); root.addProperty("title", "影子评估用例"); root.add("messages", messages);
        Files.createDirectories(dir);
        Files.write(dir.resolve(id + ".json"), root.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** --project：一个项目里空闲整理落库的真实候选，影子结论 × 后来的人工决定。只读；已删除的不计。
     *  只统计按当前规则版本落的结论：规则改了以后，旧版本的结论和新版本的不能混在一起算（它们单报一个条数） */
    public static String projectReport(Path project) throws IOException {
        List<ProjectMemoryStore.Entry> entries = new ProjectMemoryStore(project).list();
        // 行 = 影子结论（够格 / 不够格），列 = 人工决定
        String[] decisions = {"自动核验，未撤销", "撤销后人工核验", "撤销后仍待核验", "人工核验", "人工关闭", "还没决定"};
        int[][] table = new int[2][decisions.length];
        Map<String, Integer> reasons = new java.util.TreeMap<String, Integer>();
        int total = 0, otherRules = 0;
        for (ProjectMemoryStore.Entry e : entries) {
            if (!"dream".equals(e.candidateTrigger) || e.shadowEligible == null) continue;   // 不是 WP5 之后空闲整理写的
            if (!AutoDreamExtractor.AUTO_APPROVE_RULE.equals(e.shadowRule)) { otherRules++; continue; }
            total++;
            int row = e.shadowEligible ? 0 : 1;
            table[row][decision(e)]++;
            if (!e.shadowEligible) {
                Integer before = reasons.get(e.shadowReason);
                reasons.put(e.shadowReason, before == null ? 1 : before + 1);
            }
        }
        StringBuilder out = new StringBuilder("记忆候选影子评估——真实候选（规则 ").append(AutoDreamExtractor.AUTO_APPROVE_RULE)
                .append("；项目 ").append(project.toAbsolutePath().normalize()).append("；只读）\n");
        out.append("空闲整理落库、带影子结论的候选 ").append(total).append(" 条（已删除的不计；WP5 之前落库的候选没有影子结论，也不计；按别的规则版本落的 ")
                .append(otherRules).append(" 条不计）\n");
        out.append(String.format(java.util.Locale.ROOT, "%-14s", "影子结论"));
        for (String decision : decisions) out.append(String.format(java.util.Locale.ROOT, "%12s", decision));
        out.append('\n');
        for (int row = 0; row < 2; row++) {
            out.append(String.format(java.util.Locale.ROOT, "%-14s", row == 0 ? "够格" : "不够格"));
            for (int column = 0; column < decisions.length; column++)
                out.append(String.format(java.util.Locale.ROOT, "%12d", table[row][column]));
            out.append('\n');
        }
        out.append("不够格的原因：").append(reasons).append('\n');
        int decided = table[0][1] + table[0][3] + table[0][4], confirmed = table[0][1] + table[0][3];
        out.append("够格的里面人已经决定 ").append(decided).append(" 条：核验 ").append(confirmed).append("、关闭 ")
                .append(table[0][4]).append("、自动核验后被撤销 ").append(table[0][1] + table[0][2]).append('\n');
        out.append("开关关着的时候「够格」= 打开后会被自动核验的；人核验得多、关得少才值得讨论开不开。");
        return out.toString();
    }

    private static int decision(ProjectMemoryStore.Entry e) {
        if (e.autoVerification != null && e.autoVerification.revokedAt == 0) return 0;
        if (e.autoVerification != null) return e.verified ? 1 : 2;
        if (e.verified) return 3;
        return e.disabled ? 4 : 5;
    }

    public static int run(String[] args) { return run(args, System.out, System.err); }

    /** 同上，输出打在给定的流上（不动全局的标准输出 / 错误输出）。退出码：标注用例有不一致、或参数不对 = 1 */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            Path project = null;
            for (int i = 1; i < args.length; i++) {
                if ("--project".equals(args[i])) {
                    if (i + 1 >= args.length) throw new IllegalArgumentException("--project 后面要跟项目目录");
                    project = java.nio.file.Paths.get(args[++i]);
                } else if ("--help".equals(args[i]) || "-h".equals(args[i])) {
                    out.println(usage());
                    return 0;
                } else throw new IllegalArgumentException("不认识的参数: " + args[i]);
            }
            if (project != null) {
                if (!Files.isDirectory(project)) throw new IllegalArgumentException("不是目录: " + project);
                out.println(projectReport(project));
                return 0;
            }
            Result result = evaluate();
            out.print(result.report());
            return result.passed() ? 0 : 1;
        } catch (Exception e) {
            err.println("eval memory-shadow failed: " + e.getMessage());
            return 1;
        }
    }

    static String usage() {
        return "用法: minion eval memory-shadow [--project <项目目录>]\n"
                + "  不带参数：内置的 8 类标注用例（正确、错误概括、一次状态、助手自述、冲突、细化、敏感、重复）离线跑一遍，\n"
                + "            不调模型；标注和规则的实际判定对不上时退出码 1\n"
                + "  --project：读这个项目里空闲整理落库的真实候选，把落库时的影子结论和后来的人工决定对照（只读；只统计按当前规则版本落的）";
    }
}
