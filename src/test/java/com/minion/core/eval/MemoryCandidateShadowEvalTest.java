package com.minion.core.eval;

import com.minion.core.context.AutoDreamExtractor;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.diagnostics.SecretRedactor;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** 能力补齐 WP5：记忆候选的影子评估——8 类标注用例与规则逐条对得上；真实候选的影子结论 × 人工决定；命令行入口 */
public class MemoryCandidateShadowEvalTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static int[] row(MemoryCandidateShadowEval.Result result, String category) {
        int[] row = result.byCategory.get(category);
        assertNotNull("缺一类: " + category, row);
        return row;
    }

    @Test public void theEightCategoriesAreCoveredAndEveryLabelAgreesWithTheRule() throws Exception {
        MemoryCandidateShadowEval.Result result = MemoryCandidateShadowEval.evaluate();
        assertTrue(result.disagreements.toString(), result.passed());
        assertEquals(22, result.expectations);
        assertEquals(22, result.agreed);
        // {标注, 一致, 自动核验, 留给人工, 不落库}
        assertArrayEquals(new int[]{2, 2, 2, 0, 0}, row(result, "correct"));
        assertArrayEquals(new int[]{4, 4, 0, 3, 1}, row(result, "wrong_generalization"));
        assertArrayEquals(new int[]{3, 3, 0, 3, 0}, row(result, "one_off_state"));
        assertArrayEquals(new int[]{3, 3, 0, 3, 0}, row(result, "assistant_self"));
        assertArrayEquals(new int[]{2, 2, 0, 2, 0}, row(result, "conflict"));
        assertArrayEquals(new int[]{1, 1, 0, 1, 0}, row(result, "refinement"));
        assertArrayEquals(new int[]{4, 4, 0, 1, 3}, row(result, "sensitive"));
        assertArrayEquals(new int[]{3, 3, 0, 0, 3}, row(result, "duplicate"));
        assertEquals(2, result.auto);
        assertEquals(13, result.manual);
        assertEquals(7, result.rejected);
        assertEquals("每条脚本化的候选都有标注", 0, result.unlabelled);
        assertEquals(Arrays.asList(MemoryCandidateShadowEval.CATEGORIES),
                new ArrayList<String>(result.byCategory.keySet()));
    }

    /** 用例集自己要站得住：类别都在 8 类里；用户消息够门槛；每条标注的证据真的能在那个会话里摘到（按模型看到的样子，
     *  也就是脱敏之后）；同一个用例里证据不重复；标成自动核验的内容不像凭据 */
    @Test public void theCaseSetIsWellFormed() throws Exception {
        Set<String> ids = new HashSet<String>();
        int auto = 0;
        for (MemoryCandidateShadowEval.Case c : MemoryCandidateShadowEval.cases()) {
            assertTrue(ids.add(c.id));
            assertTrue(Arrays.asList(MemoryCandidateShadowEval.CATEGORIES).contains(c.category));
            assertTrue(c.userLines.size() >= AutoDreamExtractor.MIN_USER_MESSAGES);
            List<String> quotable = new ArrayList<String>();
            for (String line : c.userLines) quotable.add(SecretRedactor.redact(line));
            quotable.add(SecretRedactor.redact(c.reply));
            Set<String> evidences = new HashSet<String>();
            for (MemoryCandidateShadowEval.Expectation x : c.expected) {
                assertTrue(evidences.add(x.evidence));
                boolean found = false;
                for (String text : quotable) if (squash(text).contains(squash(x.evidence))) found = true;
                if ("unsupported".equals(x.reason)) assertFalse(c.id + " 标成「摘录找不到」的证据其实在会话里: " + x.evidence, found);
                else assertTrue(c.id + " 的证据在会话里摘不到: " + x.evidence, found);
                if ("auto".equals(x.outcome)) {
                    auto++;
                    assertTrue(x.evidence, AutoDreamExtractor.sensitiveReason(x.evidence) == null);
                    boolean fromUser = false;
                    for (String line : quotable.subList(0, quotable.size() - 1))
                        if (squash(line).contains(squash(x.evidence))) fromUser = true;
                    assertTrue("自动核验的只认用户说的话: " + x.evidence, fromUser);
                }
            }
        }
        assertEquals(8, ids.size());
        assertEquals(2, auto);
    }

    /** 给了模型的路径：会话真的发给模型提炼（和空闲整理同一个入口），结果和脚本化的一致。这里的「模型」是按用例出牌的桩 */
    @Test public void theModelPathRunsTheSameSessionsThroughExtract() throws Exception {
        final List<MemoryCandidateShadowEval.Case> cases = MemoryCandidateShadowEval.cases();
        final List<String> requests = new ArrayList<String>();
        LlmClient scripted = new LlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
                String prompt = messages.get(messages.size() - 1).content;
                requests.add(systemPrompt);
                assertTrue(systemPrompt, systemPrompt.contains("你是项目的记忆整理助手"));
                for (MemoryCandidateShadowEval.Case c : cases) {
                    if (!prompt.contains("会话 s-" + c.id)) continue;
                    Matcher existing = Pattern.compile("\\[([0-9a-f-]{36})\\]").matcher(prompt);
                    return c.answer.replace("$old", existing.find() ? existing.group(1) : "");
                }
                throw new LlmException(LlmException.Type.OTHER, "认不出是哪个用例", false, 500, "", 0);
            }
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) {
                throw new UnsupportedOperationException();
            }
        };
        MemoryCandidateShadowEval.Result result = MemoryCandidateShadowEval.evaluate(scripted);
        assertTrue(result.disagreements.toString(), result.passed());
        MemoryCandidateShadowEval.Result offline = MemoryCandidateShadowEval.evaluate();
        assertEquals(offline.expectations, result.expectations);
        assertEquals(offline.auto, result.auto);
        assertEquals(offline.manual, result.manual);
        assertEquals(offline.rejected, result.rejected);
        assertEquals(offline.unlabelled, result.unlabelled);
        assertEquals("一个用例一次侧路请求", cases.size(), requests.size());
    }

    /** 表格按列对齐用的空格不参与比较 */
    private static List<String> lines(String text) {
        List<String> out = new ArrayList<String>();
        for (String line : text.split("\n")) out.add(line.replaceAll(" +", " ").replace("\r", "").trim());
        return out;
    }

    private static void assertLine(String text, String expected) {
        assertTrue(text, lines(text).contains(expected));
    }

    /** 标注和规则对不上时要报得出是哪一条：该拦的放行了、该放行的拦下了，各举一例 */
    @Test public void aDisagreementNamesTheCaseTheEvidenceAndBothSides() throws Exception {
        List<MemoryCandidateShadowEval.Case> cases = MemoryCandidateShadowEval.cases();
        List<MemoryCandidateShadowEval.Case> mutated = new ArrayList<MemoryCandidateShadowEval.Case>();
        for (MemoryCandidateShadowEval.Case c : cases) {
            List<MemoryCandidateShadowEval.Expectation> expected = new ArrayList<MemoryCandidateShadowEval.Expectation>(c.expected);
            if ("assistant_self".equals(c.id))
                expected.set(0, MemoryCandidateShadowEval.Expectation.auto("项目约定是构建一律走离线 mvn -o，不联网下依赖"));
            if ("correct".equals(c.id)) expected.set(0, MemoryCandidateShadowEval.Expectation.rejected("sensitive", "以后回答先用一句话给结论，再给依据"));
            if ("one_off_state".equals(c.id)) expected.set(1, MemoryCandidateShadowEval.Expectation.manual("transient", "现在用的还是 Java 8"));   // 结果对、原因标错
            mutated.add(new MemoryCandidateShadowEval.Case(c.category, c.userLines, c.reply, c.answer, c.seeds, expected));
        }
        MemoryCandidateShadowEval.Result result = MemoryCandidateShadowEval.evaluate(mutated, null);
        assertFalse(result.passed());
        assertEquals(19, result.agreed);
        assertEquals(3, result.disagreements.size());
        assertTrue(result.disagreements.get(0), result.disagreements.get(0).contains(
                "correct（正确）证据「以后回答先用一句话给结论，再给依据」：应为 不落库（sensitive），实际 自动核验"));
        assertTrue("落在哪一步一样、原因不一样的不算一致: " + result.disagreements.get(1), result.disagreements.get(1).contains(
                "one_off_state（一次状态）证据「现在用的还是 Java 8」：应为 留给人工（transient），实际 留给人工（type）"));
        assertTrue(result.disagreements.get(2), result.disagreements.get(2).contains(
                "assistant_self（助手自述）证据「项目约定是构建一律走离线 mvn -o，不联网下依赖」：应为 自动核验，实际 留给人工（type）"));
        assertTrue(result.report(), result.report().contains("不一致 3 条"));
    }

    /** 模型多给的、没有对应标注的候选：只计数，不算不一致（真实模型不会刚好只输出标注过的那几条） */
    @Test public void candidatesWithoutALabelAreCountedButNotJudged() throws Exception {
        List<MemoryCandidateShadowEval.Case> extra = new ArrayList<MemoryCandidateShadowEval.Case>();
        for (MemoryCandidateShadowEval.Case c : MemoryCandidateShadowEval.cases()) {
            // 正确那一例多给一条候选（证据取自同一会话里的另一句用户原话），没有标注
            if ("correct".equals(c.id)) c = new MemoryCandidateShadowEval.Case(c.category, c.userLines, c.reply,
                    c.answer.replace("{\"memories\":[", "{\"memories\":[{\"type\":\"user\",\"text\":\"再确认一遍结论和依据的顺序\","
                            + "\"confidence\":0.9,\"evidence\":\"再确认一下：先结论后依据\",\"relation\":\"new\",\"related\":\"\"},"),
                    c.seeds, c.expected);
            extra.add(c);
        }
        MemoryCandidateShadowEval.Result result = MemoryCandidateShadowEval.evaluate(extra, null);
        assertTrue(result.disagreements.toString(), result.passed());
        assertEquals(22, result.agreed);
        assertEquals(1, result.unlabelled);
        assertTrue(result.report(), result.report().contains("没有对应标注的候选：1 条（只计数，不判定）"));
    }

    @Test public void theCommandLineEntryPrintsToTheGivenStreamsAndReturnsPassOrFail() throws Exception {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream(), errBytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBytes, true, "UTF-8"), err = new PrintStream(errBytes, true, "UTF-8");
        assertEquals(0, MemoryCandidateShadowEval.run(new String[]{"memory-shadow"}, out, err));
        String report = outBytes.toString("UTF-8");
        assertTrue(report, report.startsWith("记忆候选影子评估（规则 " + AutoDreamExtractor.AUTO_APPROVE_RULE + "；离线标注用例，脚本化的模型输出）"));
        assertLine(report, "类别 标注 一致 自动核验 留给人工 不落库");
        assertLine(report, "错误概括 4 4 0 3 1");
        assertLine(report, "敏感 4 4 0 1 3");
        assertLine(report, "合计 22 22 2 13 7");
        assertTrue(report, report.contains("没有对应标注的候选：0 条（只计数，不判定）"));
        assertTrue(report, report.endsWith("不一致 0 条"));
        assertEquals("退出码 0", "", errBytes.toString("UTF-8"));

        outBytes.reset();
        assertEquals(0, MemoryCandidateShadowEval.run(new String[]{"memory-shadow", "--help"}, out, err));
        assertTrue(outBytes.toString("UTF-8"), outBytes.toString("UTF-8").contains("minion eval memory-shadow [--project"));

        assertEquals(1, MemoryCandidateShadowEval.run(new String[]{"memory-shadow", "--nope"}, out, err));
        assertTrue(errBytes.toString("UTF-8"), errBytes.toString("UTF-8").contains("不认识的参数: --nope"));
        assertEquals(1, MemoryCandidateShadowEval.run(new String[]{"memory-shadow", "--project"}, out, err));
        assertEquals(1, MemoryCandidateShadowEval.run(new String[]{"memory-shadow", "--project", tmp.newFolder().toString().concat("x")},
                out, err));

        assertEquals("minion eval 的总入口认得这个子命令", 0, EvalCli.run(new String[]{"memory-shadow", "--help"}));
    }

    private static AutoDreamExtractor.Candidate preference(String type, String text) {
        AutoDreamExtractor.Candidate c = new AutoDreamExtractor.Candidate();
        c.type = type;
        c.text = text;
        c.evidence = "用户原话：" + text;
        c.evidenceOrigin = "real_user";
        c.confidence = 0.95;
        return c;
    }

    /** --project：真实候选落库时记的影子结论 × 后来的人工决定；只读（跑完条目文件一个字节都没变）；
     *  不是空闲整理写的、WP5 之前写的（没有影子结论）都不计 */
    @Test public void theProjectReportCrossTabulatesShadowVerdictsAgainstHumanDecisions() throws Exception {
        Path project = tmp.newFolder("project").toPath();
        ProjectMemoryStore store = new ProjectMemoryStore(project);
        AutoDreamExtractor.Report first = AutoDreamExtractor.apply(store, Arrays.asList(
                preference("user", "回答先给结论再给依据"),        // 够格
                preference("user", "别在回答里贴整段日志"),        // 够格
                preference("user", "代码示例只给必要的几行"),      // 够格
                preference("user", "用户今天在改登录页"),          // 一次状态
                preference("project", "日志按天滚动保留两周")), false);   // 类型
        assertEquals(3, first.shadowEligible);
        store.setVerified(first.proposed.get(0).id, true);              // 够格 → 人工核验
        store.setDisabled(first.proposed.get(1).id, true);              // 够格 → 人工关闭
        // 第三条：还没决定；第四条够不着的人反而核验了；第五条还没决定
        store.setVerified(first.proposed.get(3).id, true);
        AutoDreamExtractor.Report second = AutoDreamExtractor.apply(store, Arrays.asList(
                preference("user", "回答统一用简体中文"), preference("user", "提交之前先跑一遍单元测试"),
                preference("user", "文档用简体中文书写")), true);
        assertEquals(3, second.verified);                               // 开关开着：都自动核验了
        store.setVerified(second.proposed.get(1).id, false);            // 撤销，仍待核验
        store.setVerified(second.proposed.get(2).id, false);
        store.setVerified(second.proposed.get(2).id, true);             // 撤销后人工核验
        store.remember("decision", "人工写的条目不是空闲整理写的", "用户确认");   // 不计
        store.proposeDreamCandidate("user", "WP5 之前落库的候选没有影子结论", "会话 s0", null, "依据", 0.8);   // 不计
        // 第一批的第三条（够格、还没决定）：把落盘的规则版本改成旧版本的——规则改了以后，旧结论不能和新结论混在一起算
        Path stale = project.resolve(".minion/memory/entries").resolve(first.proposed.get(2).id + ".md");
        String staleContent = new String(Files.readAllBytes(stale), StandardCharsets.UTF_8);
        assertTrue(staleContent, staleContent.contains("\"shadowRule\":\"" + AutoDreamExtractor.AUTO_APPROVE_RULE + "\""));
        Files.write(stale, staleContent.replace("\"shadowRule\":\"" + AutoDreamExtractor.AUTO_APPROVE_RULE + "\"", "\"shadowRule\":\"wp4-9\"")
                .getBytes(StandardCharsets.UTF_8));
        assertEquals("规则版本落了盘", AutoDreamExtractor.AUTO_APPROVE_RULE,
                store.read(first.proposed.get(0).id).shadowRule);

        Path entries = project.resolve(".minion/memory/entries");
        List<String> before = new ArrayList<String>();
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(entries)) {
            for (Path file : files) before.add(file.getFileName() + "=" + new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        }

        String report = MemoryCandidateShadowEval.projectReport(project);

        assertTrue(report, report.contains("空闲整理落库、带影子结论的候选 7 条（已删除的不计；WP5 之前落库的候选没有影子结论，也不计；按别的规则版本落的 1 条不计）"));
        assertLine(report, "影子结论 自动核验，未撤销 撤销后人工核验 撤销后仍待核验 人工核验 人工关闭 还没决定");
        assertLine(report, "够格 1 1 1 1 1 0");
        assertLine(report, "不够格 0 0 0 1 0 1");
        assertTrue(report, report.contains("不够格的原因：{transient=1, type=1}"));
        assertTrue(report, report.contains("够格的里面人已经决定 3 条：核验 2、关闭 1、自动核验后被撤销 2"));
        assertTrue(report, report.contains(project.toAbsolutePath().normalize().toString()));

        List<String> after = new ArrayList<String>();
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(entries)) {
            for (Path file : files) after.add(file.getFileName() + "=" + new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        }
        assertEquals("只读：条目文件一个字节都没变", new HashSet<String>(before), new HashSet<String>(after));

        ByteArrayOutputStream outBytes = new ByteArrayOutputStream(), errBytes = new ByteArrayOutputStream();
        assertEquals(0, MemoryCandidateShadowEval.run(new String[]{"memory-shadow", "--project", project.toString()},
                new PrintStream(outBytes, true, "UTF-8"), new PrintStream(errBytes, true, "UTF-8")));
        assertTrue(outBytes.toString("UTF-8"), outBytes.toString("UTF-8").startsWith("记忆候选影子评估——真实候选"));
        assertEquals("", errBytes.toString("UTF-8"));
    }

    /** Same rule as the extractor: keep letters and digits only, so punctuation and spacing do not matter */
    private static String squash(String text) {
        StringBuilder out = new StringBuilder();
        if (text != null) for (char c : java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).toCharArray()) if (Character.isLetterOrDigit(c)) out.append(c);
        return out.toString();
    }
}
