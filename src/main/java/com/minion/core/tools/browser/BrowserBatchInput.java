package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.agent.TableFacts;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 批量作业的输入表（内网浏览器方案 BR17）：CSV（UTF-8）或 XLSX，第一行是列名，每一行是一组流程参数。
 * 读法沿用表格验收那一条（{@link TableFacts}：带引号的 CSV、带大小上限的 XLSX，不执行公式、不碰宏）。
 *
 * <p>列名对得上流程参数名的那些列供给参数；对不上的列原样留着（结果表里带回去）。流程要的参数没有对应的列 → 整份不收，
 * 否则每一行都会停在「缺少必填参数」。</p>
 *
 * <p>值都当文字：CSV 原样；XLSX 里数字是它写出来的样子，日期是 Excel 的序列数（这一版不换算，要日期就在 CSV 里给、或者把那一列设成文字）。</p>
 */
final class BrowserBatchInput {
    /** 一行的参数值最长多少（再长的多半是选错列了） */
    static final int MAX_CELL = 2000;

    final String fileName;
    /** 文件内容的 SHA-256（断点续跑时核对「还是同一份输入」） */
    final String digest;
    final List<String> headers = new ArrayList<String>();
    /** 每行的每一格（按表头补齐，缺的格子是空串） */
    final List<List<String>> rows = new ArrayList<List<String>>();
    /** 列名里哪些是流程的参数名（只有这些列供给参数） */
    private final Set<String> parameters = new LinkedHashSet<String>();

    BrowserBatchInput(String fileName, String digest) {
        this.fileName = fileName;
        this.digest = digest;
    }

    static BrowserBatchInput read(Path file, String sheet, BrowserFlow flow, int maxRows) throws IOException {
        if (!Files.isRegularFile(file)) throw new IOException("找不到输入表：" + file.getFileName());
        TableFacts table;
        try {
            table = TableFacts.read(file, sheet == null ? "" : sheet.trim());
        } catch (IOException | RuntimeException problem) {
            throw new IOException("输入表读不出来（" + file.getFileName() + "）：" + problem.getMessage(), problem);
        } catch (Exception problem) {
            throw new IOException("输入表读不出来（" + file.getFileName() + "）：" + problem, problem);
        }
        if (table.headers.isEmpty()) throw new IOException("输入表是空的（第一行应当是列名）：" + file.getFileName());
        BrowserBatchInput out;
        try { out = new BrowserBatchInput(file.getFileName().toString(), hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))); }
        catch (java.security.NoSuchAlgorithmException | IOException noDigest) { throw new IOException("读输入表出错：" + noDigest, noDigest); }
        Set<String> seen = new LinkedHashSet<String>();
        for (int i = 0; i < table.headers.size(); i++) {
            String name = table.headers.get(i).trim();
            if (name.isEmpty()) throw new IOException("输入表第 " + (i + 1) + " 列没有列名（第一行每一列都要写）：" + file.getFileName());
            if (!seen.add(name)) throw new IOException("输入表的列名重复了：「" + name + "」");
            out.headers.add(name);
        }
        for (BrowserFlow.Input in : flow.inputs) {
            out.parameters.add(in.name);
            if (!seen.contains(in.name))
                throw new IOException("输入表里没有流程要的参数「" + in.name + "」这一列（它要的是：" + wanted(flow) + "）：" + file.getFileName());
        }
        if (table.rows.size() > maxRows)
            throw new IOException("输入表有 " + table.rows.size() + " 行数据，超过单批上限 " + maxRows + " 行（browser.batchMaxRows）；请拆成几份再跑");
        for (List<String> row : table.rows) {
            List<String> full = new ArrayList<String>(row);
            while (full.size() < out.headers.size()) full.add("");
            boolean blank = true;
            for (String cell : full) {
                blank &= cell.trim().isEmpty();
                if (cell.length() > MAX_CELL) throw new IOException("输入表里有超过 " + MAX_CELL + " 个字符的格子（多半是选错了列）：" + file.getFileName());
            }
            if (blank) continue;   // 整行都是空白的（只有空格也一样）：不是一组参数
            out.rows.add(full);
        }
        if (out.rows.isEmpty()) throw new IOException("输入表只有列名、没有数据行：" + file.getFileName());
        return out;
    }

    /** 第 index 行（0 起）的参数：列名是流程参数名的那些列；空格子 = 没给（必填的会由流程自己报） */
    JsonObject inputs(int index) {
        List<String> row = rows.get(index);
        JsonObject out = new JsonObject();
        for (int c = 0; c < headers.size(); c++) {
            String value = row.get(c);
            if (parameters.contains(headers.get(c)) && !value.trim().isEmpty()) out.addProperty(headers.get(c), value);
        }
        return out;
    }

    static String digestOf(String text) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException noDigest) { throw new IllegalStateException("没有 SHA-256", noDigest); }
    }

    private static String wanted(BrowserFlow flow) {
        StringBuilder sb = new StringBuilder();
        for (BrowserFlow.Input in : flow.inputs) {
            if (sb.length() > 0) sb.append("、");
            sb.append(in.name).append(in.required ? "（必填）" : "");
        }
        return sb.length() == 0 ? "（没有参数）" : sb.toString();
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }
}
