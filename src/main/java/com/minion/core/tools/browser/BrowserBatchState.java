package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 批量作业的断点（内网浏览器方案 BR17）：一个批次一份 {@code <批次id>.state.json}，记着哪一行做完了、哪一行是什么结果。
 * 崩了 / 被停了之后，凭它只跑**没跑过的行**——前提是输入表和流程都没变（各记一个指纹）。
 *
 * <p>做过一部分的行（失败 / 超时 / 中断）续跑时不自动重做：它可能已经提交过一半，重做就是把提交再做一遍。
 * 结果表里带着原来的列，要重做就把那几行单独放进一份新的输入表，由人来决定。</p>
 *
 * <p>单写者：只有跑这个批量的那条线程写它；每次整份原子覆盖写（{@link AtomicFiles}）。只存摘要：每行一个状态、一句截短的原因、
 * 流程交出来的东西（通常是文件位置）；不存页面内容、不存步骤参数。</p>
 *
 * <p>目录可以换（{@link #BrowserBatchState(Path)}）；默认在 {@code <程序目录>/.minion/browser/batches}，测试用自己的临时目录。</p>
 */
public final class BrowserBatchState {
    /** 每行的原因最多留这么长（整份的原因在结果表里） */
    static final int MAX_ERROR = 300;
    /** 留多少份断点（再旧的在新建时删掉；结果表在工作区里不受影响） */
    static final int MAX_BATCHES = 100;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /**
     * 批次的状态：running 在跑；completed 跑完了（有的行可能失败，看每行的状态）；failed 批次自己出了问题（结果表写不出来、浏览器命令卡住）；
     * cancelled 被停了；waiting 浏览器要人工处理（人工接管 / 登录 / 验证码 / 动作结果不确定），批次停在这里等，人工处理之后没跑过的行可以续跑；
     * interrupted 文件上写着在跑、其实没有在跑（程序关过）
     */
    public static final String RUNNING = "running", COMPLETED = "completed", FAILED = "failed", CANCELLED = "cancelled", WAITING = "waiting",
            INTERRUPTED = "interrupted";
    /** 行的状态：没跑 / 正在跑 / 完成 / 失败 / 超时 / 中断（做到一半被停或崩了；结果不确定，不自动重做） */
    public static final String PENDING = "pending", ROW_RUNNING = "running", ROW_COMPLETED = "completed", ROW_FAILED = "failed",
            ROW_TIMEOUT = "timeout", ROW_ABORTED = "aborted";

    /** 这份断点放在哪个目录（不进 JSON） */
    public transient Path dir;
    // 字段名即 JSON 键
    public String id = "", flowId = "", flowName = "", flowDigest = "", inputDigest = "", inputFile = "", resultFile = "", status = "", note = "";
    public long startedAt, updatedAt;
    public int total;
    public List<Row> rows = new ArrayList<Row>();

    public static final class Row {
        public int index;
        public String status = PENDING;
        public String error = "";
        /** 流程的 outputs（名字 → 替换过变量的文字，多半是文件位置） */
        public JsonObject outputs;
        /** 失败之后流程拍的那张截图在哪（没有就是空串） */
        public String screenshot = "";
        public long durationMs, at;
        public int attempts;
        /** P2 扩展步骤回执（仅批次开启扩展或有账本绑定时写入；null 时 Gson 默认不落字段，旧断点格式不变） */
        public com.google.gson.JsonArray stepReceipts;
    }

    public BrowserBatchState(Path dir) { this.dir = dir; }

    public static Path defaultDir() { return Config.jarDir().resolve(".minion").resolve("browser").resolve("batches"); }

    /** 新建一份：每行都是「没跑」 */
    public static BrowserBatchState create(Path dir, String id, BrowserFlow flow, String flowDigest, BrowserBatchInput input, String resultFile) {
        BrowserBatchState s = new BrowserBatchState(dir);
        s.id = id;
        s.flowId = flow.id;
        s.flowName = flow.name;
        s.flowDigest = flowDigest;
        s.inputDigest = input.digest;
        s.inputFile = input.fileName;
        s.resultFile = resultFile;
        s.total = input.rows.size();
        s.status = RUNNING;
        s.startedAt = s.updatedAt = System.currentTimeMillis();
        for (int i = 0; i < s.total; i++) {
            Row row = new Row();
            row.index = i;
            s.rows.add(row);
        }
        return s;
    }

    public Path file() { return fileOf(dir, id); }

    static Path fileOf(Path dir, String id) { return dir.resolve(id + ".state.json"); }

    /** 批次 id 能当文件名：小写字母 / 数字 / 下划线 / 连字符 */
    static boolean validId(String id) { return id != null && BrowserJsonStore.ID.matcher(id).matches(); }

    /** 整份原子写；原因按上限截短。调用方是跑批量的那条线程（单写者） */
    public synchronized void save() throws IOException {
        updatedAt = System.currentTimeMillis();
        note = clip(note);
        for (Row row : rows) row.error = clip(row.error);
        Files.createDirectories(dir);
        AtomicFiles.writeText(file(), GSON.toJson(this), StandardCharsets.UTF_8);
    }

    /** 读一份：文件不在 = null；坏了抛 IOException 说清是哪份。正在跑的那一行是崩的时候留下的：按「中断」记（做过一部分，不自动重做） */
    public static BrowserBatchState load(Path dir, String id) throws IOException {
        return load(dir, id, false);
    }

    /** 同上；live = true 是给「这个批次还在跑」的时候看的（status）：正在跑的那一行原样留着，不当成崩了 */
    public static BrowserBatchState load(Path dir, String id, boolean live) throws IOException {
        if (!validId(id)) throw new IOException("批次 id 写法不对：" + id);
        Path file = fileOf(dir, id);
        if (!Files.isRegularFile(file)) return null;
        BrowserBatchState state;
        try {
            state = GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), BrowserBatchState.class);
        } catch (RuntimeException broken) {
            throw new IOException("断点文件读不出来：" + file.getFileName() + "（" + broken.getMessage() + "）", broken);
        }
        // id 为空也落在「id 和文件名对不上」里（id.equals(null) 是 false），不用单独判
        if (state == null || !id.equals(state.id) || state.rows == null)
            throw new IOException("断点文件读不出来：" + file.getFileName() + "（不是一份批量断点，或者 id 和文件名对不上）");
        if (state.dir == null) state.dir = dir;
        for (Row row : state.rows) {
            if (row.status == null) row.status = PENDING;
            if (row.error == null) row.error = "";
            if (row.screenshot == null) row.screenshot = "";
            if (!live && ROW_RUNNING.equals(row.status)) {
                row.status = ROW_ABORTED;   // 上次写到一半崩了：这一行做过一部分，不能当成没跑过
                row.error = row.error.isEmpty() ? "程序中断的时候这一行正在跑，结果不确定；没有自动重做" : row.error;
            }
        }
        return state;
    }

    /** 目录里的断点，最近写过的在前（按文件的修改时间）；读不出来的不列（调用方要看原因的话自己再去读） */
    public static List<BrowserBatchState> list(Path dir) {
        List<BrowserBatchState> out = new ArrayList<BrowserBatchState>();
        if (!Files.isDirectory(dir)) return out;
        List<Path> files = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> kids = Files.newDirectoryStream(dir, "*.state.json")) { for (Path kid : kids) files.add(kid); }
        catch (IOException | RuntimeException unreadable) { return out; }
        final java.util.Map<Path, Long> written = new java.util.HashMap<Path, Long>();
        for (Path file : files) {
            String id = file.getFileName().toString();
            try {
                BrowserBatchState state = load(dir, id.substring(0, id.length() - ".state.json".length()));
                if (state == null) continue;
                out.add(state);
                written.put(file, Files.getLastModifiedTime(file).toMillis());
            } catch (IOException | RuntimeException broken) { /* 坏文件跳过 */ }
        }
        Collections.sort(out, new Comparator<BrowserBatchState>() {
            @Override public int compare(BrowserBatchState a, BrowserBatchState b) {
                return Long.compare(written.get(b.file()), written.get(a.file()));
            }
        });
        return out;
    }

    /** 新建时调用：只留最近的前 limit 份断点（删不掉就算了） */
    static void keepRecent(Path dir, int limit) {
        List<BrowserBatchState> all = list(dir);
        for (int i = limit; i < all.size(); i++) {
            try { Files.deleteIfExists(all.get(i).file()); } catch (IOException | RuntimeException left) { /* 留着就留着 */ }
        }
    }

    /** 这一批的线程是不是已经不跑了：跑完 / 停了 / 等人工 / 崩了都算；running 不算 */
    public boolean finished() {
        return COMPLETED.equals(status) || FAILED.equals(status) || CANCELLED.equals(status) || WAITING.equals(status) || INTERRUPTED.equals(status);
    }

    public int count(String rowStatus) {
        int n = 0;
        for (Row row : rows) if (rowStatus.equals(row.status)) n++;
        return n;
    }

    /** 还没跑过的行（续跑时只跑这些） */
    public int remaining() { return count(PENDING); }

    /** 「12 / 40 行，失败 1、超时 0、中断 0」 */
    public String progress() {
        return (total - remaining()) + " / " + total + " 行，失败 " + count(ROW_FAILED) + "、超时 " + count(ROW_TIMEOUT) + "、中断 " + count(ROW_ABORTED);
    }

    /** 能不能拿这份断点续跑：同一份输入、同一个流程，而且还有没跑过的行 */
    public String resumeProblem(BrowserFlow flow, String flowDigest, BrowserBatchInput input) {
        if (!flow.id.equals(flowId)) return "这份断点是流程「" + flowId + "」的，不是「" + flow.id + "」的";
        if (!flowDigest.equals(this.flowDigest)) return "流程「" + flow.id + "」在存下这份断点之后改过了，不能续跑（改过的流程从头跑一遍，免得前后两半对不上）";
        if (!input.digest.equals(inputDigest)) return "输入表和存下这份断点时不是同一份（内容变了），不能续跑";
        if (remaining() == 0) return "这个批次没有没跑过的行了（做完 " + count(ROW_COMPLETED) + "、失败 " + count(ROW_FAILED) + "、超时 " + count(ROW_TIMEOUT) + "、中断 " + count(ROW_ABORTED) + "；做过的行不自动重做）";
        return null;
    }

    static String clip(String text) {
        if (text == null) return "";
        String one = text.trim();
        return one.length() <= MAX_ERROR ? one : one.substring(0, MAX_ERROR) + "…";
    }

    /** 给结果表 / 状态里用的中文 */
    static String rowStatusText(String status) {
        switch (status == null ? "" : status) {
            case ROW_COMPLETED: return "完成";
            case ROW_FAILED: return "失败";
            case ROW_TIMEOUT: return "超时";
            case ROW_ABORTED: return "中断";
            case PENDING: return "未跑";
            default: return status;
        }
    }
}
