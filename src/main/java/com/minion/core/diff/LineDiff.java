package com.minion.core.diff;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 行级差异（路线图 T08，纯函数、不依赖 JavaFX）：最长公共子序列求出未改动 / 删除 / 新增，
 * 每个变更块里按顺序把删除行与新增行配成“替换”并给出行内变化区间，供界面高亮。
 * 很长的未改动段落折叠成一行，对照行数有上限（增删统计不受影响）；
 * 中段规模过大时不再逐行对齐、按整段替换处理，保证大文件也有结果。
 */
public final class LineDiff {

    /** 最长公共子序列的单元格上限（约 2000×2000）；超过就按整段替换 */
    static final long MAX_CELLS = 4_000_000L;
    /** 每个变更块前后各保留这么多行未改动内容 */
    public static final int CONTEXT = 3;
    /** 对照最多给出这么多行 */
    public static final int MAX_ROWS = 3000;

    /** 对照里的一行 */
    public static final class Row {
        /** ' ' 未改动，'-' 删除，'+' 新增，'.' 折叠行 */
        public final char sign;
        /** 旧文件行号；新增行与折叠行为 0 */
        public final int oldNumber;
        /** 新文件行号；删除行与折叠行为 0 */
        public final int newNumber;
        public final String text;
        /** 行内变化区间 [changeStart, changeEnd)；没有行内变化时为 -1 */
        public final int changeStart;
        public final int changeEnd;
        /** 折叠行省略的未改动行数；其它行为 0 */
        public final int skipped;

        Row(char sign, int oldNumber, int newNumber, String text, int changeStart, int changeEnd, int skipped) {
            this.sign = sign;
            this.oldNumber = oldNumber;
            this.newNumber = newNumber;
            this.text = text;
            this.changeStart = changeStart;
            this.changeEnd = changeEnd;
            this.skipped = skipped;
        }

        public boolean changed() { return sign == '-' || sign == '+'; }
    }

    /** 一份对照 */
    public static final class Result {
        public final List<Row> rows;
        /** 新增行数（完整的，不受对照行数上限影响） */
        public final int added;
        /** 删除行数（完整的） */
        public final int removed;
        /** 对照行数超出了上限、被截断 */
        public final boolean truncated;
        /** 全部变更块，按出现顺序（W14，块级回滚用；不受折叠与截断影响） */
        public final List<Hunk> hunks;

        Result(List<Row> rows, int added, int removed, boolean truncated, List<Hunk> hunks) {
            this.rows = rows;
            this.added = added;
            this.removed = removed;
            this.truncated = truncated;
            this.hunks = Collections.unmodifiableList(new ArrayList<Hunk>(hunks));
        }

        public boolean identical() { return added == 0 && removed == 0; }
    }

    /** 对照里的一个变更块：两段未改动内容之间连着的一组删除 / 新增行（W14）。
     *  位置都是 0 起的半开区间，可以直接当按行切开的数组的下标用。 */
    public static final class Hunk {
        /** 旧内容里被删掉的行 [oldStart, oldStart + oldCount)；只新增时 oldCount = 0，oldStart 是新行插在旧内容第几行之后 */
        public final int oldStart, oldCount;
        /** 新内容里新增的行 [newStart, newStart + newCount)；只删除时 newCount = 0 */
        public final int newStart, newCount;

        Hunk(int oldStart, int oldCount, int newStart, int newCount) {
            this.oldStart = oldStart;
            this.oldCount = oldCount;
            this.newStart = newStart;
            this.newCount = newCount;
        }

        public boolean insertionOnly() { return oldCount == 0; }
        public boolean deletionOnly() { return newCount == 0; }

        @Override public String toString() {
            return "-" + (oldStart + 1) + "," + oldCount + " +" + (newStart + 1) + "," + newCount;
        }
    }

    private static final int NONE = -1;

    private LineDiff() { }

    /** 两段文本的对照：每个变更块前后各留 3 行，最多 3000 行 */
    public static Result of(String before, String after) {
        return of(lines(before), lines(after), CONTEXT, MAX_ROWS);
    }

    /** 已按行拆好的两份内容的对照（上下文与行数上限同上） */
    public static Result of(List<String> before, List<String> after) {
        return of(before, after, CONTEXT, MAX_ROWS);
    }

    /** 按行拆分：\n 与 \r\n 都算换行，末尾换行不产生空行，\r 不进入行内容 */
    public static List<String> lines(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null || text.isEmpty()) return out;
        int start = 0;
        int length = text.length();
        for (int i = 0; i < length; i++) {
            if (text.charAt(i) != '\n') continue;
            int end = i > start && text.charAt(i - 1) == '\r' ? i - 1 : i;
            out.add(text.substring(start, end));
            start = i + 1;
        }
        if (start < length) {
            int end = length > start && text.charAt(length - 1) == '\r' ? length - 1 : length;
            out.add(text.substring(start, end));
        }
        return out;
    }

    public static Result of(List<String> before, List<String> after, int context, int maxRows) {
        int[] ops = align(before, after);
        int added = 0, removed = 0;
        for (int op : ops) {
            if (op > 0) added++;
            else if (op < 0) removed++;
        }
        List<Row> rows = new ArrayList<Row>();
        collapse(rows(before, after, ops), Math.max(0, context), rows);
        boolean truncated = rows.size() > maxRows;
        if (truncated) rows = new ArrayList<Row>(rows.subList(0, Math.max(0, maxRows)));
        return new Result(rows, added, removed, truncated, hunks(ops));
    }

    /** 对齐结果 → 变更块：两段未改动内容之间连着的删除 / 新增算一块（删除与新增交错的也算同一块，与对照行的分块一致） */
    private static List<Hunk> hunks(int[] ops) {
        List<Hunk> out = new ArrayList<Hunk>();
        int oldIndex = 0, newIndex = 0, index = 0;
        while (index < ops.length) {
            if (ops[index] == 0) { oldIndex++; newIndex++; index++; continue; }
            int oldStart = oldIndex, newStart = newIndex, oldCount = 0, newCount = 0;
            while (index < ops.length && ops[index] != 0) {
                if (ops[index] < 0) { oldCount++; oldIndex++; } else { newCount++; newIndex++; }
                index++;
            }
            out.add(new Hunk(oldStart, oldCount, newStart, newCount));
        }
        return out;
    }

    /** 对齐：-1 删除旧行，0 未改动，+1 新增新行；按出现顺序排列（下标由调用方顺着数） */
    private static int[] align(List<String> before, List<String> after) {
        int n = before.size(), m = after.size();
        int prefix = 0;
        while (prefix < n && prefix < m && before.get(prefix).equals(after.get(prefix))) prefix++;
        int suffix = 0;
        while (suffix < n - prefix && suffix < m - prefix
                && before.get(n - 1 - suffix).equals(after.get(m - 1 - suffix))) suffix++;
        int midA = n - prefix - suffix, midB = m - prefix - suffix;
        int[] out = new int[n + m];
        int at = 0;
        for (int i = 0; i < prefix; i++) out[at++] = 0;
        if ((long) midA * midB > MAX_CELLS) {
            for (int i = 0; i < midA; i++) out[at++] = -1;
            for (int j = 0; j < midB; j++) out[at++] = 1;
        } else {
            at = longestCommon(before, after, prefix, midA, midB, out, at);
        }
        for (int i = 0; i < suffix; i++) out[at++] = 0;
        return Arrays.copyOf(out, at);
    }

    /** 旧 [prefix, prefix+midA) 与新 [prefix, prefix+midB) 的最长公共子序列回溯 */
    private static int longestCommon(List<String> before, List<String> after, int prefix, int midA, int midB, int[] out, int at) {
        int width = midB + 1;
        int[] table = new int[(midA + 1) * width];        // table[i][j] = 旧 i.. 与新 j.. 的公共子序列长度
        for (int i = midA - 1; i >= 0; i--) {
            String line = before.get(prefix + i);
            for (int j = midB - 1; j >= 0; j--) {
                table[i * width + j] = line.equals(after.get(prefix + j))
                        ? table[(i + 1) * width + j + 1] + 1
                        : Math.max(table[(i + 1) * width + j], table[i * width + j + 1]);
            }
        }
        int i = 0, j = 0;
        while (i < midA && j < midB) {
            if (before.get(prefix + i).equals(after.get(prefix + j))) {
                out[at++] = 0;
                i++;
                j++;
            } else if (table[(i + 1) * width + j] >= table[i * width + j + 1]) {
                out[at++] = -1;
                i++;
            } else {
                out[at++] = 1;
                j++;
            }
        }
        while (i < midA) { out[at++] = -1; i++; }
        while (j < midB) { out[at++] = 1; j++; }
        return at;
    }

    /** 对齐结果 → 对照行：每个变更块先列删除行、再列新增行，按顺序配对给出行内变化；此步不折叠 */
    private static List<Row> rows(List<String> before, List<String> after, int[] ops) {
        List<Row> out = new ArrayList<Row>();
        List<Integer> deletes = new ArrayList<Integer>(), inserts = new ArrayList<Integer>();
        int oldIndex = 0, newIndex = 0;
        for (int index = 0; index <= ops.length; index++) {
            int op = index < ops.length ? ops[index] : 0;
            if (op < 0) { deletes.add(oldIndex++); continue; }
            if (op > 0) { inserts.add(newIndex++); continue; }
            for (int k = 0; k < deletes.size(); k++) {
                int old = deletes.get(k);
                String text = before.get(old);
                int[] span = k < inserts.size() ? change(text, after.get(inserts.get(k))) : new int[] {NONE, NONE};
                out.add(new Row('-', old + 1, 0, text, span[0], span[1], 0));
            }
            for (int k = 0; k < inserts.size(); k++) {
                int fresh = inserts.get(k);
                String text = after.get(fresh);
                int[] span = k < deletes.size() ? change(text, before.get(deletes.get(k))) : new int[] {NONE, NONE};
                out.add(new Row('+', 0, fresh + 1, text, span[0], span[1], 0));
            }
            deletes.clear();
            inserts.clear();
            if (index < ops.length) out.add(new Row(' ', oldIndex + 1, newIndex + 1, before.get(oldIndex), NONE, NONE, 0));
            oldIndex++;
            newIndex++;
        }
        return out;
    }

    /** 行内变化区间（在 line 里的 [start, end)）：公共前缀之后、公共后缀之前；两行相同返回 -1,-1 */
    public static int[] change(String line, String other) {
        if (line.equals(other)) return new int[] {NONE, NONE};
        int start = 0;
        int shared = Math.min(line.length(), other.length());
        while (start < shared && line.charAt(start) == other.charAt(start)) start++;
        int end = line.length(), otherEnd = other.length();
        while (end > start && otherEnd > start && line.charAt(end - 1) == other.charAt(otherEnd - 1)) { end--; otherEnd--; }
        return new int[] {start, end};
    }

    /** 把每个变更块之外的长段未改动行折叠起来：开头只留末尾几行，结尾只留开头几行，中间两端各留几行 */
    private static void collapse(List<Row> kept, int context, List<Row> out) {
        int index = 0;
        while (index < kept.size()) {
            if (kept.get(index).sign != ' ') { out.add(kept.get(index)); index++; continue; }
            int from = index;
            while (index < kept.size() && kept.get(index).sign == ' ') index++;
            int run = index - from;
            boolean whole = from == 0 && index == kept.size();        // 两边完全一样：整段照列
            if (whole || run <= 2 * context) {
                for (int k = from; k < index; k++) out.add(kept.get(k));
                continue;
            }
            int head = from == 0 ? context : 2 * context;               // 开头（没有变更块在前）只留最后几行
            if (from == 0) {
                out.add(new Row('.', 0, 0, "", NONE, NONE, run - context));
                for (int k = index - context; k < index; k++) out.add(kept.get(k));
            } else if (index == kept.size()) {
                for (int k = from; k < from + context; k++) out.add(kept.get(k));
                out.add(new Row('.', 0, 0, "", NONE, NONE, run - context));
            } else {
                for (int k = from; k < from + context; k++) out.add(kept.get(k));
                out.add(new Row('.', 0, 0, "", NONE, NONE, run - head));
                for (int k = index - context; k < index; k++) out.add(kept.get(k));
            }
        }
    }

    /** 这段字节能不能当文本看：不超过上限、是合法 UTF-8、不含 NUL */
    public static boolean textual(byte[] data, int maxBytes) {
        if (data == null) return false;
        if (data.length == 0) return true;
        if (data.length > maxBytes) return false;
        for (byte value : data) if (value == 0) return false;
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data));
            return true;
        } catch (CharacterCodingException notText) {
            return false;
        }
    }
}
