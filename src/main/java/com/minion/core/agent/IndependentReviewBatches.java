package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Split a large real Git snapshot into complete, independently reviewable file batches.
 * 一个文件自己的差异就超过 {@link #MAX_DIFF_CHARS} 时按 hunk 切开（未跟踪文件的原样内容按行块切开）；
 * 整体放不下时生成物（锁文件、压缩产物）默认不送审，并在 {@link Plan#skipped} 里标明。
 */
final class IndependentReviewBatches {
    static final int MAX_DIFF_CHARS = 60_000;
    /** 切出来的每份给头部（节标题 + 文件头）和 JSON 外壳留的余量 */
    private static final int PART_MARGIN = 1024;
    /** 没有 hunk 的原样内容（未跟踪文件）按行块切分的目标大小 */
    private static final int LINE_BLOCK_CHARS = 8_000;

    interface Snapshot {
        JsonObject load(List<String> paths) throws Exception;
    }

    /** 分批结果：batches 是逐批送审的快照；skipped 是没有送审、必须在报告里标明的文件 */
    static final class Plan {
        final List<JsonObject> batches = new ArrayList<JsonObject>();
        final List<Skipped> skipped = new ArrayList<Skipped>();
    }

    static final class Skipped {
        final String path, reason;
        Skipped(String path, String reason) { this.path = path; this.reason = reason; }
    }

    private IndependentReviewBatches() { }

    /** 只要批次（调用方不关心跳过项）；要把跳过项写进报告时用 {@link #planWithSkips} */
    static List<JsonObject> plan(JsonObject initial, Snapshot loader) throws Exception {
        return planWithSkips(initial, loader).batches;
    }

    static Plan planWithSkips(JsonObject initial, Snapshot loader) throws Exception {
        Plan plan = new Plan();
        requireCompleteInventory(initial);
        JsonArray files = initial.getAsJsonArray("files");
        if (files == null || files.size() == 0) return plan;
        if (usable(initial)) {
            plan.batches.add(initial);
            return plan;
        }

        // 整体放不下：先把生成物摘出去（不送审，报告里标明），剩下的按文件装批。
        // 调用方用 paths 点了名的生成物不跳：明确要审锁文件时就照常审（放不下照样按份切）
        List<String> reviewable = new ArrayList<String>();
        List<String> requested = requestedPaths(initial);
        for (JsonElement element : files) {
            String path = element.getAsJsonObject().get("path").getAsString();
            if (isGenerated(path) && !explicitlyRequested(path, requested))
                plan.skipped.add(new Skipped(path, "生成物（锁文件 / 压缩产物 / source map），默认不送审；要审它请在 paths 里点名"));
            else reviewable.add(path);
        }
        if (reviewable.isEmpty()) return plan;

        List<String> currentPaths = new ArrayList<String>();
        JsonObject current = null;
        for (String path : reviewable) {
            List<String> candidatePaths = new ArrayList<String>(currentPaths);
            candidatePaths.add(path);
            JsonObject candidate = loader.load(candidatePaths);
            if (usable(candidate)) {
                currentPaths = candidatePaths;
                current = candidate;
                continue;
            }
            if (current != null) {
                plan.batches.add(current);
                current = null;
            }
            JsonObject single = loader.load(java.util.Collections.singletonList(path));
            if (usable(single)) {
                currentPaths = new ArrayList<String>();
                currentPaths.add(path);
                current = single;
                continue;
            }
            // 这个文件自己就放不下：拿得到完整内容就按 hunk / 行块切开，拿不到就照旧拒绝
            plan.batches.addAll(splitSingleFile(single, path));
        }
        if (current != null) plan.batches.add(current);
        return plan;
    }

    private static void requireCompleteInventory(JsonObject snapshot) {
        if (snapshot != null && snapshot.has("inventoryComplete")
                && !snapshot.get("inventoryComplete").getAsBoolean())
            throw new IllegalArgumentException("Git 文件清单被截断或超过文件数上限，存在未知变更；请收窄 paths 后重试，不能宣称完整审查");
    }

    private static boolean usable(JsonObject snapshot) {
        requireCompleteInventory(snapshot);
        if (snapshot == null || !snapshot.has("diffText") || !snapshot.has("truncated")
                || snapshot.get("truncated").getAsBoolean()
                || snapshot.get("diffText").getAsString().length() > MAX_DIFF_CHARS) return false;
        JsonArray files = snapshot.getAsJsonArray("files");
        if (files == null || files.size() == 0) return false;
        for (JsonElement file : files)
            if (file.getAsJsonObject().has("omitted") && file.getAsJsonObject().get("omitted").getAsBoolean()) return false;
        return true;
    }

    /** 生成物：锁文件、压缩后的脚本 / 样式、source map。体量大、没人逐行审，整份放不下时默认跳过 */
    static boolean isGenerated(String path) {
        if (path == null) return false;
        String name = path.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return name.endsWith(".min.js") || name.endsWith(".min.css")
                || name.endsWith(".js.map") || name.endsWith(".css.map")
                || name.endsWith(".lock") || name.endsWith("-lock.json") || name.endsWith("-lock.yaml")
                || name.endsWith(".lockb") || name.equals("go.sum");
    }

    /** 快照里记下的调用方 paths 过滤条件（GitTool 原样记录；没点名任何路径时为空） */
    private static List<String> requestedPaths(JsonObject snapshot) {
        List<String> out = new ArrayList<String>();
        try {
            JsonArray paths = snapshot.getAsJsonObject("scope").getAsJsonArray("paths");
            if (paths != null) for (JsonElement element : paths) out.add(element.getAsString());
        } catch (RuntimeException noScope) { /* 旧快照 / 单元测试里的快照没有 scope：当作没点名 */ }
        return out;
    }

    /** 路径是否被点名：过滤条件就是它本身，或是它所在的目录 */
    private static boolean explicitlyRequested(String path, List<String> requested) {
        String normalized = path.replace('\\', '/');
        for (String raw : requested) {
            String filter = raw == null ? "" : raw.replace('\\', '/').trim();
            while (filter.endsWith("/")) filter = filter.substring(0, filter.length() - 1);
            while (filter.startsWith("./")) filter = filter.substring(2);
            if (filter.isEmpty() || ".".equals(filter)) continue;
            if (normalized.equals(filter) || normalized.startsWith(filter + "/")) return true;
        }
        return false;
    }

    /** 单文件快照切成若干份：头部（节标题 + 文件头）每份都带，正文按单元装到不超过上限为止 */
    private static List<JsonObject> splitSingleFile(JsonObject single, String path) throws Exception {
        if (single == null || single.get("truncated").getAsBoolean())
            throw new IllegalArgumentException("文件 " + path + " 的单文件差异被截断，拿不到完整内容；不能宣称完整审查");
        JsonArray files = single.getAsJsonArray("files");
        JsonObject file = files == null || files.size() == 0 ? new JsonObject() : files.get(0).getAsJsonObject();
        if (file.has("omitted") && file.get("omitted").getAsBoolean())
            throw new IllegalArgumentException("文件 " + path + " 的单文件差异被省略（文件过大 / 非普通文件），拿不到完整内容；不能宣称完整审查");

        String[] all = single.get("diffText").getAsString().split("\n", -1);
        // 文本以换行结尾时最后一个元素是空串：不算一行
        int end = all.length;
        while (end > 0 && all[end - 1].isEmpty()) end--;
        String[] lines = java.util.Arrays.copyOf(all, end);
        int firstHunk = -1;
        for (int i = 0; i < lines.length; i++) if (lines[i].startsWith("@@ ")) { firstHunk = i; break; }
        boolean byHunk = firstHunk >= 0;
        if (!byHunk) {
            // 没有 hunk：未跟踪文件的原样内容。头部到节标题（### …）为止
            firstHunk = 0;
            while (firstHunk < lines.length && (lines[firstHunk].isEmpty() || lines[firstHunk].startsWith("### "))) firstHunk++;
            if (firstHunk >= lines.length)
                throw new IllegalArgumentException("文件 " + path + " 的单文件差异没有可切分的内容；不能宣称完整审查");
        }
        List<String> header = new ArrayList<String>();
        for (int i = 0; i < firstHunk; i++) header.add(lines[i]);

        List<List<String>> pieces = byHunk ? hunks(lines, firstHunk) : lineBlocks(lines, firstHunk);
        for (List<String> piece : pieces)
            if (lengthOf(piece) > MAX_DIFF_CHARS - PART_MARGIN)
                throw new IllegalArgumentException("文件 " + path + " 的单文件差异仍超过 " + MAX_DIFF_CHARS
                        + " 字符（单个 hunk / 单行过长，无法再切），或内容被截断/省略；不能宣称完整审查");

        List<JsonObject> out = new ArrayList<JsonObject>();
        List<List<String>> batch = new ArrayList<List<String>>();
        for (List<String> piece : pieces) {
            batch.add(piece);
            if (batch.size() > 1 && lengthOf(header) + lengthOfBatch(batch) > MAX_DIFF_CHARS - PART_MARGIN / 2) {
                batch.remove(batch.size() - 1);
                out.add(part(single, header, batch, path, byHunk));
                batch = new ArrayList<List<String>>();
                batch.add(piece);
            }
        }
        if (!batch.isEmpty()) out.add(part(single, header, batch, path, byHunk));
        int total = out.size();
        for (int i = 0; i < total; i++) {
            JsonObject split = out.get(i).getAsJsonObject("split");
            split.addProperty("part", i + 1);
            split.addProperty("parts", total);
        }
        return out;
    }

    /** 以 @@ 行为界切成 hunk；单个 hunk 超过一份的预算时，把它的正文按行再切，续块前重复它自己的 @@ 行头 */
    private static List<List<String>> hunks(String[] lines, int from) {
        List<List<String>> units = new ArrayList<List<String>>();
        List<String> unit = null;
        for (int i = from; i < lines.length; i++) {
            if (lines[i].startsWith("@@ ")) { unit = new ArrayList<String>(); units.add(unit); }
            unit.add(lines[i]);
        }
        long budget = MAX_DIFF_CHARS - PART_MARGIN;
        List<List<String>> out = new ArrayList<List<String>>();
        for (List<String> hunk : units) {
            List<String> piece = new ArrayList<String>();
            for (String line : hunk) {
                if (piece.size() > 1 && lengthOf(piece) + line.length() + 1 > budget) {
                    out.add(piece);
                    piece = new ArrayList<String>();
                    piece.add(hunk.get(0));
                }
                piece.add(line);
            }
            out.add(piece);
        }
        return out;
    }

    /** 没有差异结构的内容按行块切：从不把一行劈开 */
    private static List<List<String>> lineBlocks(String[] lines, int from) {
        List<List<String>> out = new ArrayList<List<String>>();
        List<String> block = new ArrayList<String>();
        for (int i = from; i < lines.length; i++) {
            block.add(lines[i]);
            if (lengthOf(block) >= LINE_BLOCK_CHARS) {
                out.add(block);
                block = new ArrayList<String>();
            }
        }
        if (!block.isEmpty()) out.add(block);
        return out;
    }

    private static long lengthOf(List<String> lines) {
        long length = 0;
        for (String line : lines) length += line.length() + 1L;
        return length;
    }

    private static long lengthOfBatch(List<List<String>> batch) {
        long length = 0;
        for (List<String> piece : batch) length += lengthOf(piece);
        return length;
    }

    private static JsonObject part(JsonObject single, List<String> header, List<List<String>> batch, String path, boolean byHunk) throws Exception {
        StringBuilder text = new StringBuilder();
        for (String line : header) text.append(line).append('\n');
        int hunks = 0, bodyLines = 0;
        for (List<String> piece : batch)
            for (String line : piece) {
                text.append(line).append('\n');
                if (line.startsWith("@@ ")) hunks++;
                else bodyLines++;
            }
        String body = text.toString();
        JsonObject out = single.deepCopy();
        out.addProperty("diffText", body);
        out.addProperty("diffHash", com.minion.core.tools.dev.GitTool.snapshotHash(body));
        JsonArray files = out.getAsJsonArray("files");
        if (files != null && files.size() > 0) {
            JsonObject file = files.get(0).getAsJsonObject();
            file.addProperty("hunks", hunks);
            file.addProperty("lines", bodyLines);
        }
        JsonObject split = new JsonObject();
        split.addProperty("path", path);
        split.addProperty("by", byHunk ? "hunk" : "lines");
        out.add("split", split);
        out.addProperty("guidance", "该文件差异过大，已按 " + (byHunk ? "hunk" : "行块") + " 切成多份送审；每份只含原文的连续片段，"
                + "结论须结合同文件的其它份与实际代码核对，不能凭一份认定整个文件");
        return out;
    }
}
