package com.minion.core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 旧 config.properties 导入/导出兼容：保留未知键、已弃用键与注释行，合并导入不丢未出现的键。
 * 回滚说明：导入前导出原文件即得完整备份；恢复时把备份写回 config.properties 重启即可，九项旧键原样兼容读取。
 */
public final class ConfigMigration {
    private ConfigMigration() { }

    /** 解析 properties 文本为键值：结构按 java.util.Properties 的规则来——k=v、k: v、k v 都认，# / ! 是注释，行尾反斜杠续行，
     *  后出现的同名键覆盖先出现的（位置按第一次出现），未知 / 弃用键照留。
     *  值里的反斜杠保留字面量：本程序的 config.properties 是逐行取原文读的（见 Config.loadLines），Windows 路径就这么写；
     *  按 Properties 的转义去解会把 C:\Program Files 读成 C:Program Files。行尾的反斜杠只在下一行确实像续行时才当续行，
     *  不然值以反斜杠结尾（目录路径）的那一行会把下一行吞掉。 */
    public static Map<String, String> parse(String text) {
        LinkedHashMap<String, String> out = new LinkedHashMap<String, String>();
        if (text == null) return out;
        try {
            new OrderedProperties(out).load(new java.io.StringReader(shieldLiteralBackslashes(text)));
        } catch (IOException | RuntimeException unreadable) {
            out.clear();
            return parseByEquals(text);   // 预料之外读不了：退回逐行按第一个 = 切分的旧读法，宁可少认也不整份丢掉
        }
        out.remove("");
        return out;
    }

    /** Properties.load 按文件顺序逐条 put：借它记下账面顺序（Properties 自己是哈希表，不保序）。值的头尾空白照旧去掉。 */
    private static final class OrderedProperties extends Properties {
        private static final long serialVersionUID = 1L;
        private final Map<String, String> sink;
        OrderedProperties(Map<String, String> sink) { this.sink = sink; }

        @Override public synchronized Object put(Object key, Object value) {
            sink.put(String.valueOf(key), String.valueOf(value).trim());
            return super.put(key, value);
        }
    }

    /** 把字面量的反斜杠写成 Properties 的转义形式（两个反斜杠），只留真正的续行标记——交给 Properties 之后前者原样回来，
     *  后者把下一行接上来。 */
    static String shieldLiteralBackslashes(String text) {
        String[] lines = text.split("\\r\\n|\\n|\\r", -1);
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int run = 0;
            while (run < line.length() && line.charAt(line.length() - 1 - run) == '\\') run++;   // 行尾连续反斜杠的个数
            boolean continuation = (run & 1) == 1 && looksLikeContinuation(lines, i + 1);
            for (int k = 0; k < line.length(); k++) {
                char c = line.charAt(k);
                if (c != '\\') { out.append(c); continue; }
                if (continuation && k == line.length() - 1) out.append('\\');   // 行尾奇数个的最后一个：续行标记
                else out.append("\\\\");                                              // 其余都是字面量
            }
            if (i < lines.length - 1) out.append('\n');
        }
        return out.toString();
    }

    /** 下一行是不是续行：以空白开头（手写续行的常见写法），或者整行里没有分隔符（裸续行）。像 key=value / key: value 的独立属性行、
     *  注释、空行都不算——本程序自己的文件里值以反斜杠结尾（目录路径）时，后面就是这种行。 */
    private static boolean looksLikeContinuation(String[] lines, int index) {
        if (index >= lines.length) return false;
        String next = lines[index];
        String trimmed = next.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) return false;
        if (next.charAt(0) == ' ' || next.charAt(0) == '\t') return true;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\\') { i++; continue; }
            if (c == '=' || c == ':' || c == ' ' || c == '\t') return false;
        }
        return true;
    }

    /** 每一行是不是上一行的续行（口径同 {@link #looksLikeContinuation}） */
    private static boolean[] continuationLines(List<String> lines) {
        boolean[] tails = new boolean[lines.size()];
        String[] array = lines.toArray(new String[0]);
        for (int i = 1; i < lines.size(); i++) {
            String previous = lines.get(i - 1);
            int run = 0;
            while (run < previous.length() && previous.charAt(previous.length() - 1 - run) == '\\') run++;
            tails[i] = (run & 1) == 1 && looksLikeContinuation(array, i);
        }
        return tails;
    }

    private static Map<String, String> parseByEquals(String text) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            out.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        return out;
    }

    /** 把 patch 合并进 base 文本：base 原有键值（含未知键、弃用键）与注释全部保留，patch 同名键原位替换，新键追加。 */
    public static String mergePreservingUnknown(String baseText, Map<String, String> patch) {
        Map<String, String> updates = new LinkedHashMap<String, String>(patch);
        StringBuilder sb = new StringBuilder();
        String rawBase = baseText == null ? "" : baseText;
        List<String> lines = new java.util.ArrayList<String>(java.util.Arrays.asList(rawBase.split("\\r?\\n", -1)));
        int count = lines.size();
        while (count > 0 && lines.get(count - 1).isEmpty()) count--;
        boolean[] tails = continuationLines(lines);
        boolean replacedHead = false;
        for (int i = 0; i < count; i++) {
            String raw = lines.get(i);
            if (tails[i]) {   // 上一行的续行：上一行被整条换掉时跟着去掉，否则原样保留
                if (!replacedHead) sb.append(raw).append('\n');
                continue;
            }
            replacedHead = false;
            String trimmed = raw.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith("!")) {
                int eq = trimmed.indexOf('=');
                if (eq > 0) {
                    String key = trimmed.substring(0, eq).trim();
                    if (updates.containsKey(key)) {
                        sb.append(key).append('=').append(updates.get(key)).append('\n');
                        updates.remove(key);
                        replacedHead = true;
                        continue;
                    }
                }
            }
            sb.append(raw).append('\n');
        }
        for (Map.Entry<String, String> e : updates.entrySet())
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        return sb.toString();
    }

    /** 导入外部 config.properties 文本到目标目录：与磁盘已有内容合并（不丢磁盘独有键）后原子写回，返回合并后的完整文本。 */
    public static String importInto(Path configDir, String incomingText) throws IOException {
        Path file = configDir.resolve(Config.EXTERNAL_FILE_NAME);
        String base = Files.exists(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8) : "";
        String merged = mergePreservingUnknown(base, parse(incomingText));
        com.minion.core.tools.AtomicFiles.writeText(file, merged, StandardCharsets.UTF_8);
        return merged;
    }

    /** 导出当前外部 config.properties 完整文本（含注释、未知键、全部九项键，未出现的键导出解析值但不改文件）。 */
    public static String exportAll(Path configDir) throws IOException {
        Path file = configDir.resolve(Config.EXTERNAL_FILE_NAME);
        String raw = Files.exists(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8) : "";
        Map<String, String> vals = parse(raw);
        StringBuilder extra = new StringBuilder();
        for (FeatureWiringStatusCatalog.Row r : FeatureWiringStatusCatalog.rows(Config.load(configDir))) {
            if (!vals.containsKey(r.key)) extra.append(r.key).append('=').append(r.value).append('\n');
        }
        return raw + (extra.length() > 0 ? extra.toString() : "");
    }

    /** 管理员一键回滚指引。 */
    public static String rollbackInstructions() {
        return "回滚 P1-D/P2 新行为：紧急全停所有 Hook 请用 hooks.disableAll=true（hooks.enabled 只管项目 Hook）；"
                + "备份后用导入前导出的 config.properties 覆盖当前文件并重启；"
                + "九项旧键全部兼容保留（未知/弃用键导入与 Config.set 均不删行）。单项回滚：hooks.timeoutBehavior 改回 ask；"
                + "删除 hooks.enabled 显式行恢复项目 hook 旧行为；mcp.trustedConcurrencyServers 清空（信任目录全删或删 mcp-readonly-trust.json 即恢复 MCP 恒 false）；"
                + "skills.shellInjection 设 false；session.cleanupPeriodDays 设 0；tools.batch.extendedSchema.enabled 设 false；"
                + "bash.autoBackground、bash.sessionEnv.enabled 两个未接线延期项与 glob.ccSemantics 保留原值即可（当前版本均不生效）；"
                + "tools.maxConcurrency 仅在 tools.orderedConcurrency.enabled=true 时生效，设 legacy 或关闭该开关即回滚。";
    }
}
