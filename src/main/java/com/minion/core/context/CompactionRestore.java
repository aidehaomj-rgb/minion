package com.minion.core.context;

import com.minion.core.llm.Message;
import com.minion.core.security.ReadStateStore;
import com.minion.core.tools.TextFiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 压缩后恢复（开发说明 v2.4 §5.3，compact.restore.enabled 默认 true）：
 * adoptCompaction 成功后按 {@link ReadStateStore} 时间倒序<b>重读最近 ≤5 个文件</b>，
 * 单文件 ≤5000 token、总预算 50k；已在保留尾部出现同路径 Read 结果的跳过；
 * 重读同时刷新 ReadStateStore。todo/skills 状态再注入由既有 compactionHandoff/
 * WorkingSetProjection 通道承担；transcript 路径由摘要层附带。
 * 路线图 T17：用户固定到上下文的文件排在最近文件之前，用同一份预算；没有读状态也照常重读固定的文件。
 * 子代理压缩不调用本类（不得触碰主线程共享状态）。
 */
public final class CompactionRestore {

    private static final int MAX_FILES = 5;
    private static final int PER_FILE_TOKENS = 5000;
    private static final int TOTAL_TOKEN_BUDGET = 50_000;

    private CompactionRestore() { }

    /** 只重读最近文件（固定的文件为空）。 */
    public static List<Message> restoreRecentFiles(ReadStateStore store, List<Message> retainedTail) {
        return restoreRecentFiles(store, retainedTail, null);
    }

    /**
     * 生成重读注入消息（追加进压缩后历史尾部）。返回空列表 = 无可重读/全部不可读。
     *
     * @param store 会话读状态（倒序取最近文件；重读成功后回写刷新）；null = 只处理固定的文件
     * @param retainedTail 保留尾部（当前实现不做内容级去重：Read 回执不含路径，
     *                     以路径集合内去重 + 预算上限兜底；重复注入一次无害且有界）
     * @param pinned 用户固定到上下文的文件（绝对路径），排在最近文件之前
     */
    public static List<Message> restoreRecentFiles(ReadStateStore store, List<Message> retainedTail, List<String> pinned) {
        List<Message> out = new ArrayList<Message>();
        Set<String> injected = new HashSet<String>();
        List<String> sections = new ArrayList<String>();
        int[] usedTokens = {0};
        boolean fromPinned = false;
        for (String path : pinned == null ? java.util.Collections.<String>emptyList() : pinned) {
            if (sections.size() >= MAX_FILES || usedTokens[0] >= TOTAL_TOKEN_BUDGET) break;
            if (path == null || !injected.add(normalize(path))) continue;
            fromPinned |= inject(Paths.get(path), "固定到上下文，压缩后重读", usedTokens, sections) != null;
        }
        if (store != null && store.size() > 0)
            for (ReadStateStore.Entry e : store.recentEntries()) {
                if (sections.size() >= MAX_FILES || usedTokens[0] >= TOTAL_TOKEN_BUDGET) break;
                if (e.path == null || !injected.add(normalize(e.path))) continue;
                String body = inject(Paths.get(e.path), "压缩后重读", usedTokens, sections);
                if (body != null) refresh(store, Paths.get(e.path), body);
            }
        if (sections.isEmpty()) return out;
        StringBuilder sb = new StringBuilder("[压缩后文件重读] 以下")
                .append(fromPinned ? "固定到上下文的文件与最近工作文件" : "最近工作文件")
                .append("的当前内容已重新注入（历史 Read 结果已被摘要压缩，需要更多内容请用 Read 工具）：\n\n");
        for (String s : sections) sb.append(s).append("\n\n");
        out.add(Message.taskControl(sb.toString()));
        return out;
    }

    private static String normalize(String path) {
        try { return Paths.get(path).toAbsolutePath().normalize().toString(); }
        catch (RuntimeException invalid) { return path; }
    }

    /** 读一个文件（整文件装得下才注入，不注入半截）并计预算；返回注入的正文，读不了或装不下返回 null。 */
    private static String inject(Path file, String label, int[] usedTokens, List<String> sections) {
        String body = readFileBounded(file, PER_FILE_TOKENS);
        if (body == null) return null;
        int tokens = TokenCounter.estimate(body);
        if (usedTokens[0] + tokens > TOTAL_TOKEN_BUDGET) return null;   // 装不下整文件则跳过，不注入半截
        usedTokens[0] += tokens;
        sections.add("=== " + file + "（" + label + "） ===\n" + body);
        return body;
    }

    private static void refresh(ReadStateStore store, Path file, String body) {
        try {
            store.record(ReadStateStore.keyOf(file), body, ReadStateStore.sha256(file), null,
                    Files.getLastModifiedTime(file).toMillis(), 0, 0, false, false);
        } catch (Exception refreshFailure) { /* 刷新失败不阻断恢复注入 */ }
    }

    private static String readFileBounded(Path file, int maxTokens) {
        try {
            if (!Files.isRegularFile(file)) return null;
            if (Files.size(file) > 4L * 1024 * 1024) return null;   // >4MB 不整读
            TextFiles.Lines lines = TextFiles.readAllLines(file);
            StringBuilder sb = new StringBuilder();
            for (String line : lines.lines) {
                sb.append(line).append('\n');
                if (TokenCounter.estimate(sb.toString()) > maxTokens)
                    return sb.substring(0, Math.max(0, sb.length() - line.length() - 1))
                            + "\n…[单文件预算 " + maxTokens + " token 截断]";
            }
            return sb.length() == 0 ? null : sb.toString();
        } catch (Exception unreadable) {
            return null;
        }
    }
}
