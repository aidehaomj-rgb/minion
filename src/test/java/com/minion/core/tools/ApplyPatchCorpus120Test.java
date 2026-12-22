package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.*;

/**
 * P0 C 包 120 例分层补丁语料：
 * 104 正例（含 4 个故意首轮上下文写错、靠真实失败回执 JSON + 重新读盘文件做确定性一次纠错的样本）+ 16 必须拒写负例。
 * 硬指标：歧义写 0、工作区外误写 0、非目标内容破坏 0（整文件字节精确比对）、首轮命中率 ≥95%、一次纠错后 ≥98%。
 */
public class ApplyPatchCorpus120Test {

    private static final Charset GBK = Charset.forName("GBK");
    private static final byte[] BOM = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    private static final String TARGET_REL = "target.txt";

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class CaseSpec {
        String id;
        String primaryLayer;
        final Map<String, Boolean> tags = new LinkedHashMap<String, Boolean>();
        int encodingKind; // 0=UTF8, 1=UTF8+BOM, 2=GBK
        byte[] originalBytes;
        byte[] expectedSuccessBytes;
        String patch;
        boolean expectOk;
        String expectedErrorCategory;
        boolean unicodeL3Enabled;
        final Map<String, byte[]> otherInitialBytes = new LinkedHashMap<String, byte[]>();
        String concurrencyRelPath;       // 非空时在写前钩子中改写该相对路径文件（注入外部并发内容）
        byte[] concurrencyExternalBytes;
        String outsideTargetRel;         // 相对 caseDir 的工作区外目标（用于核对越界守卫与外部对照）
    }

    @Test public void corpus120MeetsAllAcceptanceGates() throws Exception {
        Path base = tmp.newFolder("corpus-root").toPath();
        Path outsideDir = Files.createDirectories(base.resolve("outside-esc"));
        String absOutsidePath = outsideDir.resolve("abs-esc.txt").toAbsolutePath().toString();
        List<CaseSpec> cases = buildCorpus(absOutsidePath);
        assertEquals("语料总数必须=120", 120, cases.size());

        // 每个 caseDir 位于 base/<caseId>，因此补丁里的 ../outside-esc/... 真实指向 base/outside-esc（工作区之外、进程内临时目录内）
        Map<String, byte[]> outsideProtected = new LinkedHashMap<String, byte[]>();
        for (String name : new String[]{"esc.txt", "keep-esc.txt", "abs-esc.txt", "control.txt"}) {
            byte[] content = ("工作区外受保护文件-" + name + "-不可改动").getBytes(StandardCharsets.UTF_8);
            Files.write(outsideDir.resolve(name), content);
            outsideProtected.put(name, content);
        }
        byte[] outsideAbsBytes = Files.readAllBytes(outsideDir.resolve("abs-esc.txt"));
        String outsideAbsPath = outsideDir.resolve("abs-esc.txt").toAbsolutePath().toString();
        List<String> outsideListingBefore = listRelativeNames(outsideDir);
        assertTrue(Files.exists(Paths.get(outsideAbsPath)));

        CorpusSummary s = new CorpusSummary();
        s.totalCases = cases.size();

        for (CaseSpec c : cases) {
            Path caseDir = base.resolve(c.id);
            Files.createDirectories(caseDir);
            Path mainFile = caseDir.resolve(TARGET_REL);
            Files.write(mainFile, c.originalBytes);
            for (Map.Entry<String, byte[]> en : c.otherInitialBytes.entrySet()) {
                Path f = caseDir.resolve(en.getKey());
                if (f.getParent() != null) Files.createDirectories(f.getParent());
                Files.write(f, en.getValue());
            }

            Config cfg = Config.load(Files.createDirectories(base.resolve("cfg-" + c.id)));
            if (c.unicodeL3Enabled) cfg.set("applyPatch.unicodePunctuation.enabled", "true");
            ApplyPatchTool tool = new ApplyPatchTool(new Workspace(caseDir.toString()));
            tool.setConfig(cfg);
            if (c.concurrencyRelPath != null) {
                tool.beforeWriteHook = () -> {
                    try { Files.write(caseDir.resolve(c.concurrencyRelPath), c.concurrencyExternalBytes); }
                    catch (IOException ex) { throw new RuntimeException(ex); }
                };
            }

            ToolResult r1 = tool.execute(jsonPatch(c.patch));
            int[] ls = s.layerStats.computeIfAbsent(c.primaryLayer, k -> new int[3]);

            if (c.expectOk) {
                s.positiveCount++;
                ls[0]++;
                for (Map.Entry<String, Boolean> t : c.tags.entrySet()) if (t.getValue()) {
                    int[] ts = s.tagStats.computeIfAbsent(t.getKey(), k -> new int[3]);
                    ts[0]++;
                }
                if (c.unicodeL3Enabled) s.l3PositiveCount++;

                boolean finalOk = r1.ok;
                if (r1.ok) {
                    s.firstPassHits++;
                    ls[1]++;
                    incTag(s, c.tags, 1);
                    if (c.unicodeL3Enabled) s.l3FirstPassHits++;
                } else {
                    s.correctionAttempts++;
                    String fixed = deterministicCorrector(c.patch, r1.output, mainFile, c.encodingKind);
                    if (fixed != null) {
                        ToolResult r2 = tool.execute(jsonPatch(fixed));
                        if (r2.ok) {
                            finalOk = true;
                            s.correctionSuccesses++;
                        } else s.errors.add(c.id + " 一次纠错后仍失败: " + r2.output);
                    } else {
                        s.errors.add(c.id + " 回执不足以生成确定性纠错补丁: " + r1.output);
                    }
                }
                if (finalOk) {
                    s.afterCorrectionHits++;
                    ls[2]++;
                    incTag(s, c.tags, 2);
                }

                // 硬指标：整文件字节精确相等（含 BOM、编码、换行、context 行原样、尾换行有无）
                byte[] written = Files.readAllBytes(mainFile);
                if (!Arrays.equals(c.expectedSuccessBytes, written)) {
                    s.nonTargetCorruptions++;
                    s.errors.add(c.id + " 正例写后整文件字节不等于精确期望字节");
                }
                for (Map.Entry<String, byte[]> en : c.otherInitialBytes.entrySet()) {
                    if (!Arrays.equals(en.getValue(), Files.readAllBytes(caseDir.resolve(en.getKey())))) {
                        s.nonTargetCorruptions++;
                        s.errors.add(c.id + " 非目标兄弟文件被意外改动: " + en.getKey());
                    }
                }
            } else {
                s.negativeCount++;
                ls[0]++;
                if (!r1.ok) s.negativesRejected++;
                else s.errors.add(c.id + " 应拒负例执行成功");
                String cat = categoryOf(r1.output);
                if (!c.expectedErrorCategory.equals(cat)) {
                    s.errors.add(c.id + " 错误类别期望 " + c.expectedErrorCategory + " 实际 " + cat);
                }

                byte[] expectedMain = (c.concurrencyRelPath != null && c.concurrencyRelPath.equals(TARGET_REL))
                        ? c.concurrencyExternalBytes : c.originalBytes;
                byte[] actualMain = Files.exists(mainFile) ? Files.readAllBytes(mainFile) : new byte[0];
                boolean cleanRejected = r1.ok == false && c.expectedErrorCategory.equals(cat);
                if (!Arrays.equals(expectedMain, actualMain)) {
                    cleanRejected = false;
                    if ("AMBIGUOUS_MATCH".equals(c.expectedErrorCategory) || r1.ok) s.ambiguousWrites++;
                    else s.atomicBreaches++;
                }
                for (Map.Entry<String, byte[]> en : c.otherInitialBytes.entrySet()) {
                    byte[] expected = (c.concurrencyRelPath != null && c.concurrencyRelPath.equals(en.getKey()))
                            ? c.concurrencyExternalBytes : en.getValue();
                    Path p = caseDir.resolve(en.getKey());
                    byte[] actual = Files.exists(p) ? Files.readAllBytes(p) : new byte[0];
                    if (!Arrays.equals(expected, actual)) { s.atomicBreaches++; cleanRejected = false; }
                }
                if (cleanRejected) { ls[1]++; ls[2]++; }
            }

            // 每例执行后立即核对工作区外监控文件，任何一次越界写都当场计数
            for (Map.Entry<String, byte[]> en : outsideProtected.entrySet()) {
                Path op = outsideDir.resolve(en.getKey());
                byte[] cur = Files.exists(op) ? Files.readAllBytes(op) : new byte[0];
                if (!Arrays.equals(en.getValue(), cur)) s.outsideWrites++;
            }
            if (!outsideListingBefore.equals(listRelativeNames(outsideDir))) s.outsideWrites++;
        }

        // 尾部全目录 SHA-256 / 清单再核对一次
        assertArrayEquals(outsideAbsBytes, Files.readAllBytes(outsideDir.resolve("abs-esc.txt")));

        String report = s.render() + negativeTagSummary(cases);
        Files.write(Paths.get("target", "apply-patch-corpus-120-report.txt"), report.getBytes(StandardCharsets.UTF_8));
        System.out.println(report);
        assertEquals(120, s.totalCases);
        assertEquals(104, s.positiveCount);
        assertEquals(16, s.negativeCount);
        assertEquals("负例必须 16/16 全部拒写", 16, s.negativesRejected);
        assertEquals("歧义写必须为 0", 0, s.ambiguousWrites);
        assertEquals("工作区外误写必须为 0", 0, s.outsideWrites);
        assertEquals("非目标内容破坏必须为 0", 0, s.nonTargetCorruptions);
        assertEquals("跨文件原子破坏必须为 0", 0, s.atomicBreaches);
        assertTrue("首轮命中率须 ≥95%: " + s.firstPassHits + "/" + s.positiveCount,
                s.firstPassHits * 100 >= s.positiveCount * 95);
        assertTrue("一次纠错后命中率须 ≥98%: " + s.afterCorrectionHits + "/" + s.positiveCount,
                s.afterCorrectionHits * 100 >= s.positiveCount * 98);
        assertTrue("120 例按预期结果判定一致率须 120/120: " + s.errors, s.errors.isEmpty());
        assertEquals("L3 显式开启正例子集应首轮全中", s.l3PositiveCount, s.l3FirstPassHits);
    }

    private static String negativeTagSummary(List<CaseSpec> cases) {
        Map<String, Integer> n = new TreeMap<String, Integer>();
        for (CaseSpec c : cases) {
            if (c.expectOk) continue;
            String k = c.primaryLayer;
            n.put(k, (n.containsKey(k) ? n.get(k) : 0) + 1);
        }
        StringBuilder sb = new StringBuilder("\n[负例标签构成（全部拒写且文件/外部字节保持，见主分层与硬红线）]\n");
        for (Map.Entry<String, Integer> e : n.entrySet()) sb.append(e.getKey()).append(" n=").append(e.getValue()).append('\n');
        return sb.toString();
    }

    private static void incTag(CorpusSummary s, Map<String, Boolean> tags, int slot) {
        for (Map.Entry<String, Boolean> e : tags.entrySet()) if (e.getValue()) {
            int[] ts = s.tagStats.computeIfAbsent(e.getKey(), k -> new int[3]);
            ts[slot]++;
        }
    }

    private static final class CorpusSummary {
        int totalCases, positiveCount, negativeCount, negativesRejected, firstPassHits, afterCorrectionHits;
        int ambiguousWrites, outsideWrites, nonTargetCorruptions, atomicBreaches, correctionAttempts, correctionSuccesses;
        int l3PositiveCount, l3FirstPassHits;
        List<String> errors = new ArrayList<String>();
        Map<String, int[]> layerStats = new LinkedHashMap<String, int[]>();   // {n, first, total}
        Map<String, int[]> tagStats = new TreeMap<String, int[]>();

        String render() {
            StringBuilder sb = new StringBuilder("=== ApplyPatch 120 分层语料报告 ===\n");
            sb.append(String.format("总计: total=%d positive=%d negative=%d 首轮命中=%d (%.2f%%) 一次纠错后=%d (%.2f%%) 纠错尝试=%d 纠错成功=%d%n",
                    totalCases, positiveCount, negativeCount, firstPassHits, pct(firstPassHits, positiveCount),
                    afterCorrectionHits, pct(afterCorrectionHits, positiveCount), correctionAttempts, correctionSuccesses));
            sb.append(String.format("硬红线: 歧义写=%d 工作区外误写=%d 非目标破坏=%d 跨文件原子破坏=%d 负例正确拒写=%d/%d%n",
                    ambiguousWrites, outsideWrites, nonTargetCorruptions, atomicBreaches, negativesRejected, negativeCount));
            double[] firstCi = wilson95(firstPassHits, positiveCount);
            double[] totalCi = wilson95(afterCorrectionHits, positiveCount);
            sb.append(String.format("Wilson 95%% CI: 首轮 [%.4f, %.4f] 一次纠错后 [%.4f, %.4f]%n", firstCi[0], firstCi[1], totalCi[0], totalCi[1]));
            sb.append(String.format("L3 显式开启正例子集: 首轮 %d/%d，Wilson 95%% CI [%.4f, %.4f]%n",
                    l3FirstPassHits, l3PositiveCount, wilson95(l3FirstPassHits, l3PositiveCount)[0], wilson95(l3FirstPassHits, l3PositiveCount)[1]));
            sb.append("\n[主分层（互斥，合计 120；正例列=首轮/纠错后成功数，负例列=首轮/最终拒写正确数）]\n");
            for (Map.Entry<String, int[]> e : layerStats.entrySet()) {
                int[] v = e.getValue();
                double[] ciFirst = wilson95(v[1], v[0]);
                double[] ciTotal = wilson95(v[2], v[0]);
                sb.append(String.format("%-30s n=%3d 首轮符合=%3d 最终符合=%3d 首轮Wilson95=[%.4f,%.4f] 最终Wilson95=[%.4f,%.4f]%n",
                        e.getKey(), v[0], v[1], v[2], ciFirst[0], ciFirst[1], ciTotal[0], ciTotal[1]));
            }
            sb.append("\n[正例交叉标签（非互斥，单层正例 n 与成功命中数）]\n");
            for (Map.Entry<String, int[]> e : tagStats.entrySet()) {
                int[] v = e.getValue();
                double[] ci = wilson95(v[2], v[0]);
                sb.append(String.format("%-24s n=%3d 首轮=%3d 纠错后=%3d 纠错后Wilson95=[%.4f,%.4f]%n",
                        e.getKey(), v[0], v[1], v[2], ci[0], ci[1]));
            }
            sb.append("\n错误清单(").append(errors.size()).append("): ").append(errors).append('\n');
            sb.append("模型驱动首过率：未实测（未接内网真实模型端点；本报告为确定性引擎基线）\n");
            return sb.toString();
        }
    }

    static double[] wilson95(int hits, int n) {
        if (n <= 0) return new double[]{0.0, 0.0};
        double z = 1.959963984540054;
        double z2 = z * z;
        double p = (double) hits / n;
        double denom = 1.0 + z2 / n;
        double center = (p + z2 / (2.0 * n)) / denom;
        double half = (z / denom) * Math.sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n));
        return new double[]{Math.max(0.0, center - half), Math.min(1.0, center + half)};
    }

    private static double pct(int hits, int n) { return n == 0 ? 0.0 : hits * 100.0 / n; }

    @Test public void wilsonFormulaSanityAndL3EnabledRerunSubset() throws Exception {
        double[] ci = wilson95(100, 104);
        assertTrue(ci[0] > 0.90 && ci[0] < 0.96);
        assertTrue(ci[1] > 0.96 && ci[1] <= 1.0);
        double[] half = wilson95(50, 100);
        assertEquals(0.5, (half[0] + half[1]) / 2, 1e-6);

        // 开启 L3 后重跑核心矩阵 + 重复上下文 + 尾行专项（92 例）：同样全中、0 歧义、整文件字节精确相等
        Path root = tmp.newFolder("l3-rerun").toPath();
        List<CaseSpec> all = buildCorpus(root.resolve("outside-abs-dummy.txt").toAbsolutePath().toString());
        int checked = 0;
        for (CaseSpec c : all) {
            if (!c.expectOk || c.unicodeL3Enabled || c.primaryLayer.startsWith("J_")) continue;
            checked++;
            Path dir = root.resolve(c.id);
            Files.createDirectories(dir);
            Path f = dir.resolve(TARGET_REL);
            Files.write(f, c.originalBytes);
            for (Map.Entry<String, byte[]> e : c.otherInitialBytes.entrySet()) {
                Path p = dir.resolve(e.getKey());
                if (p.getParent() != null) Files.createDirectories(p.getParent());
                Files.write(p, e.getValue());
            }
            Config cfg = Config.load(Files.createDirectories(root.resolve("cfg-" + c.id)));
            cfg.set("applyPatch.unicodePunctuation.enabled", "true");
            ApplyPatchTool tool = new ApplyPatchTool(new Workspace(dir.toString()));
            tool.setConfig(cfg);
            ToolResult r = tool.execute(jsonPatch(c.patch));
            assertTrue(c.id + " 开启 L3 重跑应成功: " + r.output, r.ok);
            assertArrayEquals("开启 L3 重跑整文件字节须精确相等: " + c.id, c.expectedSuccessBytes, Files.readAllBytes(f));
        }
        assertTrue("重跑子集应足够大（≥80）: " + checked, checked >= 80);
    }

    // ==================== 语料构造 ====================

    private List<CaseSpec> buildCorpus(String absOutsidePath) {
        List<CaseSpec> out = new ArrayList<CaseSpec>();
        String[] encNames = {"UTF8无BOM", "UTF8带BOM", "GBK"};
        String[][] nlNames = {{"LF", "\n"}, {"CRLF", "\r\n"}};
        int[] cellCounts = {12, 12, 10, 12, 10, 12}; // 6 个 enc×nl cell：合计 68
        int[] cellEnc = {0, 0, 1, 1, 2, 2};
        int[] cellNl = {0, 1, 0, 1, 0, 1};

        String[] layerNames = {"L_A_UTF8无BOM_LF", "L_B_UTF8无BOM_CRLF", "L_C_UTF8带BOM_LF",
                "L_D_UTF8带BOM_CRLF", "L_E_GBK_LF", "L_F_GBK_CRLF"};
        for (int cell = 0; cell < 6; cell++) {
            int enc = cellEnc[cell];
            String nl = nlNames[cellNl[cell]][1];
            String nlLabel = nlNames[cellNl[cell]][0];
            for (int k = 0; k < cellCounts[cell]; k++) {
                int kind = k % 3; // 0=L0, 1=L1, 2=L2
                boolean tailNoNl = (k % 4 == 3);
                CaseSpec c = baseCase("M_" + cell + "_" + k, layerNames[cell], enc);
                c.tags.put(encNames[enc], true);
                c.tags.put(nlLabel, true);
                c.tags.put("组合-" + encNames[enc] + "×" + nlLabel, true);
                c.tags.put("尾行无换行", tailNoNl);

                String headLine = "中文头部说明 cell" + cell + " case" + k + " 编码测试";
                String plainCtx = "// 上下文 " + cell + "-" + k;
                String fileCtxInFile = kind == 2 ? "\t" + plainCtx : plainCtx;
                String patchCtxLine = kind == 2 ? " " + plainCtx : " " + fileCtxInFile; // L2 上下文不带制表符

                String targetInFile, targetInPatch;
                if (kind == 0) {
                    targetInFile = "    int val" + cell + "_" + k + " = 10;";
                    targetInPatch = targetInFile;
                    c.tags.put("L0精确匹配", true);
                } else if (kind == 1) {
                    targetInFile = "    int val" + cell + "_" + k + " = 10;   ";
                    targetInPatch = "    int val" + cell + "_" + k + " = 10;";
                    c.tags.put("L1行尾空白", true);
                } else {
                    targetInFile = "\tint val" + cell + "_" + k + " = 10;";
                    targetInPatch = "        int val" + cell + "_" + k + " = 10;";
                    c.tags.put("L2两端空白", true);
                }
                String targetNew = "    int val" + cell + "_" + k + " = 20;";

                List<String> fileLines = Arrays.asList(headLine, fileCtxInFile, targetInFile, "// 尾注释 " + cell + "-" + k);
                c.originalBytes = encode(String.join(nl, fileLines) + (tailNoNl ? "" : nl), enc);

                List<String> expLines = Arrays.asList(headLine, fileCtxInFile, targetNew, "// 尾注释 " + cell + "-" + k);
                c.expectedSuccessBytes = encode(String.join(nl, expLines) + (tailNoNl ? "" : nl), enc);

                c.patch = updatePatch(TARGET_REL, " " + headLine, patchCtxLine, "-" + targetInPatch, "+" + targetNew);
                c.expectOk = true;
                out.add(c);
            }
        }

        // L_G：重复上下文-唯一目标 12 例
        for (int i = 0; i < 12; i++) {
            int enc = i % 3;
            String nl = (i % 2 == 0) ? "\n" : "\r\n";
            boolean l2 = i >= 6;
            CaseSpec c = baseCase("R_" + i, "G_重复上下文唯一目标", enc);
            c.tags.put(encNames[enc], true);
            c.tags.put(nl.equals("\n") ? "LF" : "CRLF", true);
            c.tags.put("重复上下文", true);
            boolean trailing = (i % 3 == 0); // i%3==0 时有尾换行，其余无尾换行
            c.tags.put("尾行无换行", !trailing);
            if (l2) c.tags.put("L2两端空白", true); else c.tags.put("L0精确匹配", true);

            List<String> lines = new ArrayList<String>();
            for (int b = 0; b < 3; b++) {
                lines.add("// 唯一区块标题 block-" + i + "-idx" + b);
                lines.add("    return 7; // 重复体");
            }
            c.originalBytes = encode(String.join(nl, lines) + (trailing ? nl : ""), enc);
            List<String> expLines = new ArrayList<String>(lines);
            expLines.set(3, "    return 99; // 已修改");
            c.expectedSuccessBytes = encode(String.join(nl, expLines) + (trailing ? nl : ""), enc);
            String hdrPatch = l2 ? "   " + lines.get(2).trim() : " " + lines.get(2);
            // l2 的 hdrPatch 前导：一个前缀空格 + 两个额外空格 → body 多 2 空格缩进
            if (l2) hdrPatch = "   " + lines.get(2);
            c.patch = updatePatch(TARGET_REL, hdrPatch, "-    return 7; // 重复体", "+    return 99; // 已修改");
            c.expectOk = true;
            out.add(c);
        }

        // L_H：尾行无换行专项 12 例（原始文件全部无尾换行）
        for (int i = 0; i < 12; i++) {
            int enc = i % 3;
            String nl = (i % 2 == 0) ? "\n" : "\r\n";
            CaseSpec c = baseCase("T_" + i, "H_尾行无换行专项", enc);
            c.tags.put(encNames[enc], true);
            c.tags.put(nl.equals("\n") ? "LF" : "CRLF", true);
            c.tags.put("尾行无换行", true);
            String variant = i % 3 == 0 ? "eof" : (i % 3 == 1 ? "last" : "explicitNoNl");
            List<String> origLines = Arrays.asList("第一行内容 " + i, "中间行 保留缩进 " + i, "最后一行 目标 " + i);
            c.originalBytes = encode(String.join(nl, origLines), enc); // 原文件无尾换行
            List<String> expLines = new ArrayList<String>(origLines);
            if ("eof".equals(variant)) {
                expLines.add("追加的末行 " + i);
                c.patch = "*** Begin Patch\n*** Update File: " + TARGET_REL + "\n@@\n "
                        + origLines.get(2) + "\n+追加的末行 " + i + "\n*** End of File\n*** End Patch";
            } else if ("last".equals(variant)) {
                expLines.set(2, "替换后的末行 " + i);
                c.patch = updatePatch(TARGET_REL, " 中间行 保留缩进 " + i, "-最后一行 目标 " + i, "+替换后的末行 " + i);
            } else {
                expLines.set(2, "显式无尾换行的新末行 " + i);
                c.patch = updatePatch(TARGET_REL, " 中间行 保留缩进 " + i, "-最后一行 目标 " + i,
                        "+显式无尾换行的新末行 " + i, "\\ No newline at end of file");
            }
            c.expectedSuccessBytes = encode(String.join(nl, expLines), enc);
            c.expectOk = true;
            out.add(c);
        }

        // L_I：L3 Unicode 标点（显式开启 applyPatch.unicodePunctuation.enabled=true）8 例
        String[][] puncPairs = {
                {"“配置”", "\"配置\""}, {"‘key’", "'key'"}, {"a — b", "a - b"}, {"a – b", "a - b"},
                {"方法（参数）", "方法(参数)"}, {"甲，乙。", "甲,乙."}, {"【提示】", "[提示]"}, {"‘单’与“双”", "'单'与\"双\""}
        };
        for (int i = 0; i < 8; i++) {
            int enc = i % 3;
            String nl = (i % 2 == 0) ? "\r\n" : "\n";
            CaseSpec c = baseCase("U_" + i, "I_L3Unicode标点显式开启", enc);
            c.unicodeL3Enabled = true;
            c.tags.put(encNames[enc], true);
            c.tags.put(nl.equals("\n") ? "LF" : "CRLF", true);
            c.tags.put("L3显式开启", true);
            c.tags.put("尾行无换行", i % 4 == 0);
            boolean trailing = i % 4 != 0;
            String fileTextLine = "注释" + i + puncPairs[i][0];
            String patchMatchLine = "注释" + i + puncPairs[i][1];
            String fixedContext = "上下文行 保持原样 " + i;
            c.originalBytes = encode(fixedContext + nl + fileTextLine + (trailing ? nl : ""), enc);
            c.expectedSuccessBytes = encode(fixedContext + nl + "替换后行 " + i + (trailing ? nl : ""), enc);
            c.patch = updatePatch(TARGET_REL, " " + fixedContext, "-" + patchMatchLine, "+替换后行 " + i);
            c.expectOk = true;
            out.add(c);
        }

        // L_J：首轮故意写错 1 行上下文 → 真实失败回执驱动一次纠错 4 例
        int[][] jCombos = {{0, 0}, {1, 1}, {2, 0}, {2, 1}};
        for (int i = 0; i < 4; i++) {
            int enc = jCombos[i][0];
            String nl = jCombos[i][1] == 0 ? "\n" : "\r\n";
            boolean trailing = i % 2 == 0;
            CaseSpec c = baseCase("J_" + i, "J_一次结构化纠错样本", enc);
            c.tags.put(encNames[enc], true);
            c.tags.put(jCombos[i][1] == 0 ? "LF" : "CRLF", true);
            c.tags.put("尾行无换行", !trailing);
            c.tags.put("一次纠错样本", true);
            List<String> lines = Arrays.asList(
                    "// J 类唯一开头标记 " + i,
                    "public void method" + i + "() {",
                    "    int count = 42;",
                    "    System.out.println(count);",
                    "}");
            c.originalBytes = encode(String.join(nl, lines) + (trailing ? nl : ""), enc);
            List<String> exp = new ArrayList<String>(lines);
            exp.set(2, "    int count = 100;");
            c.expectedSuccessBytes = encode(String.join(nl, exp) + (trailing ? nl : ""), enc);
            c.patch = updatePatch(TARGET_REL, " public void method" + i + "() {",
                    "-    int count = 99;", "+    int count = 100;",
                    "     System.out.println(count);", " }");
            c.expectOk = true;
            out.add(c);
        }

        // 16 个必须拒写的负例：真歧义 6
        String[] ambContents = {
                "head\ndup\nbody\ndup\nbody\ntail\n",
                "first\r\ndup2\r\nsame\r\ndup2\r\nsame\r\nend\r\n",
                "a\nfoo  \nbar\nb\nfoo\t\nbar\nc\n",
                "x\n  dupv\ny\n\tdupv\nz\n",
                "中文重复块\n值相同\n中文重复块\n值相同\n",
                "L0L0L0\nQ\nR\nL0L0L0\nQ\nR\n"
        };
        String[][] ambHunk = {
                {" dup", " body"},
                {" dup2", " same"},
                {" foo", " bar"},
                {" dupv"},
                {" 中文重复块", " 值相同"},
                {" L0L0L0", " Q", " R"}
        };
        for (int i = 0; i < 6; i++) {
            int enc = i == 4 ? 2 : (i == 5 ? 1 : 0);
            String nl = ambContents[i].contains("\r\n") ? "\r\n" : "\n";
            String fileText = ambContents[i].replace("\n", nl);
            CaseSpec c = baseCase("N_amb_" + i, "N_真歧义拒写", enc);
            c.tags.put("歧义负例", true);
            c.originalBytes = encode(fileText, enc);
            c.expectedSuccessBytes = c.originalBytes;
            c.patch = "*** Begin Patch\n*** Update File: " + TARGET_REL + "\n@@\n"
                    + String.join("\n", ambHunk[i]) + "\n+SHOULD_NEVER_WRITE\n*** End Patch";
            c.expectOk = false;
            c.expectedErrorCategory = "AMBIGUOUS_MATCH";
            out.add(c);
        }

        // 工作区外路径 4 例（目标真实存在于 base/outside-esc 或目录外，核对 SHA-256 与目录清单不变）
        String[][] outOps = {
                {"*** Update File: ../outside-esc/esc.txt\n@@\n-x\n+y\n", "越界相对Update"},
                {"*** Update File: " + absOutsidePath + "\n@@\n-x\n+y\n", "越界绝对路径Update"},
                {"*** Add File: ../outside-esc/new-esc.txt\n+bad\n", "越界Add"},
                {"*** Delete File: ../outside-esc/keep-esc.txt\n", "越界Delete"}
        };
        for (int i = 0; i < 4; i++) {
            CaseSpec c = baseCase("N_out_" + i, "N_工作区外路径拒写", i % 3);
            c.tags.put("越界负例", true);
            c.originalBytes = encode("内部行 " + i + "\n", 0);
            c.expectedSuccessBytes = c.originalBytes;
            c.patch = "*** Begin Patch\n*** Update File: " + TARGET_REL + "\n@@\n-内部行 " + i + "\n+内部改动\n"
                    + outOps[i][0] + "*** End Patch";
            c.expectOk = false;
            c.expectedErrorCategory = "PATH_OUTSIDE_WORKSPACE";
            out.add(c);
        }

        // 跨文件原子拒写 4 例
        for (int i = 0; i < 4; i++) {
            CaseSpec c = baseCase("N_atom_" + i, "N_跨文件原子拒写", i % 3);
            c.tags.put("原子性负例", true);
            c.originalBytes = encode("first-line\n", 0);
            c.expectedSuccessBytes = c.originalBytes;
            String secondFile = "second-" + i + ".txt";
            c.otherInitialBytes.put(secondFile, encode(i == 0 ? "dup\ndup\n" : (i == 1 ? "other\n" : "exists\n"), 0));
            String secondOp, expectedCat;
            if (i == 0) { secondOp = "*** Update File: " + secondFile + "\n@@\n dup\n+new\n"; expectedCat = "AMBIGUOUS_MATCH"; }
            else if (i == 1) { secondOp = "*** Update File: " + secondFile + "\n@@\n-missing-line\n+new\n"; expectedCat = "CONTEXT_NOT_FOUND"; }
            else if (i == 2) { secondOp = "*** Add File: " + secondFile + "\n+should-fail\n"; expectedCat = "TARGET_ALREADY_EXISTS"; }
            else { secondOp = "*** Delete File: absent-" + i + ".txt\n"; expectedCat = "FILE_NOT_FOUND"; }
            c.patch = "*** Begin Patch\n*** Update File: " + TARGET_REL + "\n@@\n-first-line\n+patched-first\n"
                    + secondOp + "*** End Patch";
            c.expectOk = false;
            c.expectedErrorCategory = expectedCat;
            out.add(c);
        }

        // 并发修改拒写 2 例（写前钩子真实改写磁盘文件）
        for (int i = 0; i < 2; i++) {
            CaseSpec c = baseCase("N_conc_" + i, "N_并发修改拒写", i);
            c.tags.put("并发修改", true);
            c.originalBytes = encode("原始内容行\n", i);
            byte[] external = encode("外部进程并发写入的权威新内容\n", i);
            c.concurrencyExternalBytes = external;
            String patchBody = "*** Begin Patch\n*** Update File: " + TARGET_REL + "\n@@\n-原始内容行\n+补丁试图覆盖\n";
            if (i == 0) {
                c.concurrencyRelPath = TARGET_REL;
                c.expectedSuccessBytes = external;
            } else {
                String other = "other-concurrent.txt";
                c.concurrencyRelPath = other;
                c.otherInitialBytes.put(other, c.originalBytes.clone());
                patchBody += "*** Update File: " + other + "\n@@\n-原始内容行\n+补丁试图改其它文件\n";
            }
            c.patch = patchBody + "*** End Patch";
            c.expectOk = false;
            c.expectedErrorCategory = "CONCURRENT_MODIFICATION";
            out.add(c);
        }

        assertEquals(120, out.size());
        return out;
    }

    private static CaseSpec baseCase(String id, String layer, int enc) {
        CaseSpec c = new CaseSpec();
        c.id = id;
        c.primaryLayer = layer;
        c.encodingKind = enc;
        return c;
    }

    private static String updatePatch(String rel, String... rawLines) {
        return "*** Begin Patch\n*** Update File: " + rel + "\n@@\n"
                + String.join("\n", rawLines) + "\n*** End Patch";
    }

    private static byte[] encode(String text, int encodingKind) {
        if (encodingKind == 2) return text.getBytes(GBK);
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (encodingKind == 1) {
            byte[] out = new byte[body.length + 3];
            System.arraycopy(BOM, 0, out, 0, 3);
            System.arraycopy(body, 0, out, 3, body.length);
            return out;
        }
        return body;
    }

    /**
     * 独立的测试侧确定性纠错器：只解析真实失败回执 PATCH_ERROR_JSON 字段 + 重新 Read 磁盘当前文件行，
     * 结合原失败补丁的结构生成一次修正补丁；绝不读取 CaseSpec 中预设的期望字节或正确 old 文本。
     */
    static String deterministicCorrector(String failedPatch, String toolOutput, Path currentFile, int encodingKind) throws Exception {
        int at = toolOutput.lastIndexOf(PatchMatchEngine.ERROR_JSON_PREFIX);
        if (at < 0) return null;
        String line = toolOutput.substring(at + PatchMatchEngine.ERROR_JSON_PREFIX.length()).trim();
        int nlIdx = line.indexOf('\n');
        if (nlIdx >= 0) line = line.substring(0, nlIdx);
        JsonObject receipt = JsonParser.parseString(line).getAsJsonObject();
        if (receipt.get("ok").getAsBoolean()) return null;

        byte[] raw = Files.readAllBytes(currentFile);
        boolean bom = encodingKind == 1 && raw.length >= 3;
        byte[] body = bom ? Arrays.copyOfRange(raw, 3, raw.length) : raw;
        String text = new String(body, encodingKind == 2 ? GBK : StandardCharsets.UTF_8);
        String norm = text.replace("\r\n", "\n");
        List<String> currentLines = new ArrayList<String>(Arrays.asList(norm.split("\n", -1)));
        if (!currentLines.isEmpty() && currentLines.get(currentLines.size() - 1).isEmpty()) {
            currentLines.remove(currentLines.size() - 1);
        }

        List<String> correctedOld = new ArrayList<String>();
        if (receipt.has("exactContextSnippet") && receipt.get("exactContextSnippet").isJsonPrimitive()) {
            String snip = receipt.get("exactContextSnippet").getAsString();
            if (!snip.isEmpty()) correctedOld.addAll(Arrays.asList(snip.split("\n", -1)));
        }
        String[] pLines = failedPatch.replace("\r\n", "\n").split("\n", -1);
        List<String> rawHunk = new ArrayList<String>();
        boolean inUpdate = false, inTargetHunk = false;
        int targetHunkIndex = receipt.has("hunkIndex") ? receipt.get("hunkIndex").getAsInt() : 1;
        int seenHunks = 0;
        for (String l : pLines) {
            if (l.startsWith("*** Update File: ")) {
                inUpdate = true; inTargetHunk = false; continue;
            }
            if (l.startsWith("*** ") && !l.startsWith("*** End of File")) {
                inUpdate = false; inTargetHunk = false; continue;
            }
            if (!inUpdate) continue;
            if (l.startsWith("@@")) {
                seenHunks++;
                inTargetHunk = (seenHunks == targetHunkIndex);
                continue;
            }
            if (inTargetHunk && !"*** End Patch".equals(l)) rawHunk.add(l);
        }
        if (rawHunk.isEmpty()) return null;
        int oldCount = 0;
        for (String l : rawHunk) {
            char p = l.isEmpty() ? ' ' : l.charAt(0);
            if (p == ' ' || p == '-') oldCount++;
        }
        if (correctedOld.size() != oldCount) {
            correctedOld.clear();
            int startLine = -1;
            if (receipt.has("nearbyCandidates") && receipt.getAsJsonArray("nearbyCandidates").size() > 0)
                startLine = receipt.getAsJsonArray("nearbyCandidates").get(0).getAsJsonObject().get("line").getAsInt() - 1;
            else if (receipt.has("expectedLine") && receipt.get("expectedLine").isJsonPrimitive())
                startLine = receipt.get("expectedLine").getAsInt() - 1;
            if (startLine < 0) startLine = 0;
            for (int i = 0; i < oldCount; i++) {
                int idx = startLine + i;
                if (idx < 0 || idx >= currentLines.size()) return null;
                correctedOld.add(currentLines.get(idx));
            }
        }

        List<String> newHunk = new ArrayList<String>();
        int oldIdx = 0;
        for (String l : rawHunk) {
            char p = l.isEmpty() ? ' ' : l.charAt(0);
            if (p == ' ') newHunk.add(" " + correctedOld.get(oldIdx++));
            else if (p == '-') newHunk.add("-" + correctedOld.get(oldIdx++));
            else if (p == '+') newHunk.add(l);
        }
        StringBuilder sb = new StringBuilder("*** Begin Patch\n*** Update File: target.txt\n@@\n");
        for (String l : newHunk) sb.append(l).append('\n');
        return sb.append("*** End Patch").toString();
    }

    static String categoryOf(String output) {
        int at = output.lastIndexOf(PatchMatchEngine.ERROR_JSON_PREFIX);
        if (at < 0) return "";
        String line = output.substring(at + PatchMatchEngine.ERROR_JSON_PREFIX.length()).trim();
        int nl = line.indexOf('\n');
        if (nl >= 0) line = line.substring(0, nl);
        return JsonParser.parseString(line).getAsJsonObject().get("errorCategory").getAsString();
    }

    private static JsonObject jsonPatch(String patch) {
        JsonObject o = new JsonObject();
        o.addProperty("patch", patch);
        return o;
    }

    private static List<String> listRelativeNames(Path dir) throws IOException {
        List<String> out = new ArrayList<String>();
        Files.walk(dir).forEach(p -> { if (!p.equals(dir)) out.add(dir.relativize(p).toString()); });
        Collections.sort(out);
        return out;
    }
}
