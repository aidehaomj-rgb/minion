package com.minion.gui.command;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 2.4.44 M6：/preset office 办公推荐预设。
 *
 * <p>白名单 12 项：config.properties 9 项（含组合 A P0-3 的工具结果预算 4 项与组合 A P1-3 的只读并行调度 1 项）+ tools.json 的 browser 段 3 项。
 * 预算项只取 ToolBudgetPolicy 对应的安全键（开关、字符上限、外置开关）：不碰微压缩、不碰 token 上限与档位、不清正文。
 * preview 只读（不调用 Config.load / ToolStore.load，因为那两个在缺文件时会顺手建文件）；
 * apply 先原字节备份到 {@code <jarDir>/.minion/backup-preset-office-<yyyyMMdd-HHmmss>/} 再原子写入；
 * reset 从最近一次备份恢复字节（apply 前不存在的文件在 reset 时删除）。</p>
 */
public final class OfficePreset {
    static final String BACKUP_PREFIX = "backup-preset-office-";
    static final String CONFIG_FILE = "config.properties";
    static final String TOOLS_FILE = "tools.json";

    /** 所属文件、键、目标值、生效时机说明、缺键时的默认值（与代码回落一致）；顺序固定便于展示 */
    private static final String[][] ITEMS = {
            {TOOLS_FILE, "browser.tabAuditEnabled", "true", "页签审计开关（tools.json；浏览器重连/新会话后按新 BrowserConfig 生效）", "false"},
            {TOOLS_FILE, "browser.fileReceiptEnabled", "true", "文件回执开关（tools.json；浏览器重连/新会话后按新 BrowserConfig 生效）", "false"},
            {TOOLS_FILE, "browser.mirrorByteBudgetEnabled", "true", "画面镜像单帧字节预算（tools.json；浏览器重连/新会话后按新 BrowserConfig 生效）", "false"},
            {CONFIG_FILE, "cost.ledger.enabled", "true", "成本台账（config.properties，立即）", "false"},
            {CONFIG_FILE, "deliverable.manifest.enabled", "true", "交付物清单（config.properties，立即）", "false"},
            {CONFIG_FILE, "diagnostic.ring.enabled", "true", "诊断 ring buffer 开关（config.properties，立即）", "false"},
            {CONFIG_FILE, "agent.noProgressReminder", "ui", "子 Agent 无进展提醒只界面提示（config.properties，新会话生效；取值 off/ui/model）", "off"},
            // 组合 A P0-3：当前生效的工具结果预算（ToolBudgetPolicy 对应的安全键；目标值 = 出厂默认值）
            {CONFIG_FILE, "context.toolBudget.enabled", "true", "工具结果预算开关：超限部分外置到会话目录并给回执，会话原文不动（config.properties，新会话生效）", "true"},
            {CONFIG_FILE, "context.toolBudget.singleMaxChars", "12000", "单次工具结果字符上限（config.properties，新会话生效；512..2000000）", "12000"},
            {CONFIG_FILE, "context.toolBudget.batchMaxChars", "60000", "一批工具结果字符总上限（config.properties，新会话生效；512..8000000）", "60000"},
            {CONFIG_FILE, "context.toolExternalize.enabled", "true", "超限工具结果外置开关：关掉只做有界首尾折叠（config.properties，新会话生效）", "true"},
            // 组合 A P1-3：只读工具并行执行、写动作互斥、回执按调用序（出厂默认 false；只改调度方式，不改语义、不提高子 Agent 并发）
            {CONFIG_FILE, "tools.orderedConcurrency.enabled", "true", "只读工具并行执行、写动作互斥且回执按调用序（config.properties，新会话生效；出厂默认 false）", "false"},
    };

    private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().create();

    private OfficePreset() { }

    public static String usage() {
        return "用法: /preset office [preview | apply | reset]\n"
                + "  /preset office（或 preview）  只读预览 12 项办公推荐值：当前值 → 目标值、生效时机，不写任何文件\n"
                + "  /preset office apply         先原字节备份 config.properties 与 tools.json，再原子写入白名单键（幂等）\n"
                + "  /preset office reset         从最近一次备份把两个文件恢复原字节（回退 /preset office apply）";
    }

    public static String preview(Path jarDir) {
        Path configFile = jarDir.resolve(CONFIG_FILE);
        Path toolsFile = jarDir.resolve(TOOLS_FILE);
        Map<String, String> props;
        JsonObject browser;
        try {
            props = Files.isRegularFile(configFile)
                    ? parseProperties(new String(Files.readAllBytes(configFile), StandardCharsets.UTF_8))
                    : Collections.<String, String>emptyMap();
        } catch (IOException e) {
            return "预览失败：读取 config.properties 出错（未修改任何文件）：" + e.getMessage();
        }
        String toolsProblem = null;
        try {
            browser = Files.isRegularFile(toolsFile)
                    ? browserObject(readJsonObject(Files.readAllBytes(toolsFile)))
                    : null;
        } catch (RuntimeException | IOException e) {
            browser = null;
            toolsProblem = e.getMessage();
        }
        StringBuilder sb = new StringBuilder("办公推荐预设预览（只读，尚未修改任何文件）：");
        sb.append("\nconfig.properties：").append(Files.isRegularFile(configFile) ? configFile : "（不存在，apply 时新建）");
        sb.append("\ntools.json：").append(Files.isRegularFile(toolsFile) ? toolsFile : "（不存在，apply 时新建）");
        for (String[] item : ITEMS) {
            boolean inTools = TOOLS_FILE.equals(item[0]);
            String shortKey = inTools ? item[1].substring("browser.".length()) : item[1];
            String current;
            if (inTools) {
                if (toolsProblem != null) current = "读取失败(" + trimOneLine(toolsProblem) + ")";
                else current = browser == null || !browser.has(shortKey) || browser.get(shortKey).isJsonNull()
                        ? "未配置（默认 " + defaultOf(item) + "）" : primitiveText(browser, shortKey);
            } else {
                current = props.containsKey(shortKey) ? props.get(shortKey) : "未配置（默认 " + defaultOf(item) + "）";
            }
            sb.append("\n  [").append(item[0]).append("] ").append(item[1]).append("：").append(current).append(" → ").append(item[2])
                    .append("（").append(item[3]).append("）");
        }
        sb.append("\n说明：只改以上 12 个白名单键；不碰权限模式、truthReceiptStrict/truthReceiptEnabled、resumeOnChildReturn、坐标兜底或 batchRetries，")
                .append("也不碰微压缩、工具预算的 token 上限与档位。")
                .append("\n尚未修改任何文件，确认后执行 /preset office apply");
        return sb.toString();
    }

    public static String apply(Path jarDir) {
        Path configFile = jarDir.resolve(CONFIG_FILE);
        Path toolsFile = jarDir.resolve(TOOLS_FILE);
        try {
            byte[] configBefore = Files.isRegularFile(configFile) ? Files.readAllBytes(configFile) : null;
            byte[] toolsBefore = Files.isRegularFile(toolsFile) ? Files.readAllBytes(toolsFile) : null;

            String configText = configBefore == null ? "" : new String(configBefore, StandardCharsets.UTF_8);
            Map<String, String> props = parseProperties(configText);

            JsonObject root = null;
            if (toolsBefore != null) {
                try {
                    root = readJsonObject(toolsBefore);
                } catch (RuntimeException broken) {
                    return "已取消 apply：tools.json 解析失败（" + trimOneLine(broken.getMessage())
                            + "），未修改任何文件，也未备份。请先修复或备份 tools.json。";
                }
            } else {
                root = new JsonObject();
            }
            JsonObject browser = browserObject(root);
            if (browser == null) browser = new JsonObject();

            List<String> changedConfig = new ArrayList<String>();
            for (String[] item : ITEMS) {
                if (CONFIG_FILE.equals(item[0])) {
                    String value = props.get(item[1]);
                    if (!item[2].equals(value)) changedConfig.add(item[1]);
                }
            }
            List<String> changedTools = new ArrayList<String>();
            for (String[] item : ITEMS) {
                if (TOOLS_FILE.equals(item[0])) {
                    String key = item[1].substring("browser.".length());
                    if (!item[2].equals(primitiveOrNull(browser, key))) changedTools.add(key);
                }
            }

            if (changedConfig.isEmpty() && changedTools.isEmpty()) {
                return "办公预设 12 项白名单已是最新目标值，未修改任何文件，也未生成新备份（幂等）。\n"
                        + "如需回退此前 apply 写入的值，执行 /preset office reset";
            }

            Path backupDir = createBackupDir(jarDir);
            writeBackup(backupDir, CONFIG_FILE, configBefore);
            writeBackup(backupDir, TOOLS_FILE, toolsBefore);

            List<String> applied = new ArrayList<String>();
            if (!changedTools.isEmpty()) {
                for (String key : changedTools) browser.addProperty(key, "true");
                if (!root.has("browser") || !root.get("browser").isJsonObject()) root.add("browser", browser);
                byte[] toolsAfter = (PRETTY.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
                AtomicFiles.writeBytes(toolsFile, toolsAfter);
                verifyTools(toolsFile, changedTools);
                for (String key : changedTools) {
                    for (String[] item : ITEMS)
                        if (item[0].equals(TOOLS_FILE) && item[1].equals("browser." + key))
                            applied.add(item[1] + " → true（原值：" + describeOld(item, props, toolsBefore) + "）");
                }
            }
            if (!changedConfig.isEmpty()) {
                String updated = rewriteProperties(configText);
                byte[] configAfter = updated.getBytes(StandardCharsets.UTF_8);
                AtomicFiles.writeBytes(configFile, configAfter);
                Map<String, String> verify = parseProperties(new String(Files.readAllBytes(configFile), StandardCharsets.UTF_8));
                for (Map.Entry<String, String> want : configUpdates().entrySet())
                    if (!want.getValue().equals(verify.get(want.getKey())))
                        throw new IOException("config.properties 写后校验未通过: " + want.getKey());
                for (String key : changedConfig)
                    applied.add(key + " → " + configUpdates().get(key) + "（原值：" + oldConfigText(props, key) + "）");
            }

            StringBuilder sb = new StringBuilder("已应用办公预设（apply 完成，写入已读回校验）：");
            sb.append("\n实际修改 ").append(applied.size()).append(" 项（其余未变的白名单键未重复列出）：");
            for (String line : applied) sb.append("\n  ").append(line);
            sb.append("\n未改动的白名单键其余值、tools.json 其它段/自定义字段、config.properties 注释与其它行均保持原样。");
            sb.append("\n原文件备份目录：").append(backupDir);
            sb.append("\n生效时机：cost.ledger.enabled / deliverable.manifest.enabled / diagnostic.ring.enabled 立即；")
                    .append("agent.noProgressReminder、工具结果预算 4 项与 tools.orderedConcurrency.enabled 新会话生效；tools.json 的 browser 三项在浏览器重连或新会话按新配置读取。");
            sb.append("\n回退命令：/preset office reset（从最近一次备份恢复原字节）");
            return sb.toString();
        } catch (Exception e) {
            return "apply 失败：" + trimOneLine(e.getMessage()) + "（如部分文件已写入，可执行 /preset office reset 从最近备份恢复）";
        }
    }

    public static String reset(Path jarDir) {
        Path minionDir = jarDir.resolve(".minion");
        Path backup = latestBackup(minionDir);
        if (backup == null) return "未找到办公预设备份（.minion/" + BACKUP_PREFIX + "* 目录不存在），未修改任何文件。";
        List<String> lines = new ArrayList<String>();
        try {
            for (String name : new String[]{CONFIG_FILE, TOOLS_FILE}) {
                Path saved = backup.resolve(name);
                Path absentMarker = backup.resolve(".absent-" + name);
                Path target = jarDir.resolve(name);
                if (Files.isRegularFile(saved)) {
                    byte[] expected = Files.readAllBytes(saved);
                    AtomicFiles.writeBytes(target, expected);
                    byte[] actual = Files.readAllBytes(target);
                    if (!Arrays.equals(expected, actual)) throw new IOException(name + " 恢复后字节校验不一致");
                    lines.add("已恢复原字节：" + name + "（" + actual.length + " 字节）");
                } else if (Files.exists(absentMarker)) {
                    boolean removed = Files.deleteIfExists(target);
                    if (removed) lines.add("已移除 apply 时新建的文件（apply 前不存在）：" + name);
                    else lines.add("apply 前不存在的文件当前也不存在，无需处理：" + name);
                } else {
                    lines.add("备份中无此文件记录，跳过：" + name);
                }
            }
        } catch (Exception e) {
            return "reset 失败（备份目录 " + backup + "）：" + trimOneLine(e.getMessage());
        }
        StringBuilder sb = new StringBuilder("已从最近一次备份恢复办公预设修改前的文件：\n备份目录：").append(backup);
        for (String line : lines) sb.append("\n  ").append(line);
        sb.append("\n生效说明：config.properties 的写入结果已落盘校验；进程内已读入内存的配置在对应键下次重读或新会话/重启后按恢复值生效。");
        return sb.toString();
    }

    /** 最近一次备份目录（目录名时间戳 + 零填充序号，按名字倒序即时间倒序；找不到返回 null） */
    static Path latestBackup(Path minionDir) {
        if (!Files.isDirectory(minionDir)) return null;
        List<Path> dirs = new ArrayList<Path>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(minionDir, BACKUP_PREFIX + "*")) {
            for (Path p : stream) if (Files.isDirectory(p)) dirs.add(p);
        } catch (IOException e) {
            return null;
        }
        if (dirs.isEmpty()) return null;
        Collections.sort(dirs, new Comparator<Path>() {
            @Override public int compare(Path a, Path b) { return b.getFileName().toString().compareTo(a.getFileName().toString()); }
        });
        return dirs.get(0);
    }

    private static Path createBackupDir(Path jarDir) throws IOException {
        Path base = jarDir.resolve(".minion");
        Files.createDirectories(base);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        for (int i = 0; i < 10000; i++) {
            String suffix = i == 0 ? "" : String.format(Locale.ROOT, "-%03d", i);
            Path candidate = base.resolve(BACKUP_PREFIX + stamp + suffix);
            try {
                return Files.createDirectory(candidate);
            } catch (java.nio.file.FileAlreadyExistsException exists) {
                // 同一秒重复 apply：换零填充序号目录，绝不覆盖上一份备份
            }
        }
        throw new IOException("无法创建不冲突的备份目录");
    }

    private static void writeBackup(Path backupDir, String name, byte[] original) throws IOException {
        if (original != null) Files.write(backupDir.resolve(name), original);
        else Files.write(backupDir.resolve(".absent-" + name), new byte[0]);
    }

    private static void verifyTools(Path toolsFile, List<String> changedKeys) throws IOException {
        JsonObject browser = browserObject(readJsonObject(Files.readAllBytes(toolsFile)));
        if (browser == null) throw new IOException("tools.json 写后校验失败：缺少 browser 对象");
        for (String key : changedKeys)
            if (!browser.has(key) || !"true".equals(primitiveText(browser, key)))
                throw new IOException("tools.json 写后校验失败: browser." + key);
    }

    private static JsonObject readJsonObject(byte[] bytes) {
        com.google.gson.JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
        if (!(parsed instanceof JsonObject)) throw new IllegalArgumentException("tools.json 顶层不是 JSON 对象");
        return (JsonObject) parsed;
    }

    private static JsonObject browserObject(JsonObject root) {
        if (root != null && root.has("browser") && root.get("browser").isJsonObject())
            return root.getAsJsonObject("browser");
        return null;
    }

    private static String primitiveOrNull(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) return null;
        return primitiveText(obj, key);
    }

    private static String primitiveText(JsonObject obj, String key) {
        try { return obj.get(key).getAsString(); } catch (RuntimeException e) { return String.valueOf(obj.get(key)); }
    }

    private static String defaultOf(String[] item) {
        return item[4];
    }

    /** 某个白名单键缺配置时的默认值（与代码回落一致；不是白名单键返回 off） */
    private static String defaultOfKey(String key) {
        for (String[] item : ITEMS) if (item[1].equals(key)) return defaultOf(item);
        return "off";
    }

    private static Map<String, String> configUpdates() {
        Map<String, String> map = new LinkedHashMap<String, String>();
        for (String[] item : ITEMS) if (CONFIG_FILE.equals(item[0])) map.put(item[1], item[2]);
        return map;
    }

    private static String describeOld(String[] item, Map<String, String> props, byte[] toolsBefore) throws IOException {
        String key = item[1].substring("browser.".length());
        JsonObject browser = toolsBefore == null ? null : browserObject(readJsonObject(toolsBefore));
        String v = primitiveOrNull(browser, key);
        return v == null ? "未配置，默认 " + defaultOf(item) : v;
    }

    private static String oldConfigText(Map<String, String> props, String key) {
        return props.containsKey(key) ? props.get(key) : "未配置，默认 " + defaultOfKey(key);
    }

    private static Map<String, String> parseProperties(String text) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        for (String raw : text.split("\\r\\n|\\r|\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int i = line.indexOf('=');
            if (i > 0) map.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
        }
        return map;
    }

    /** 只替换白名单内 9 个 config.properties 键的行值，保留其它行原文与各自的换行符（CRLF/LF 原样保留）；缺键追加到末尾 */
    static String rewriteProperties(String text) {
        Map<String, String> updates = configUpdates();
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        StringBuilder out = new StringBuilder(text.length() + 128);
        List<String> seen = new ArrayList<String>();
        int pos = 0, n = text.length();
        while (pos < n) {
            int eol = pos;
            while (eol < n && text.charAt(eol) != '\n' && text.charAt(eol) != '\r') eol++;
            String body = text.substring(pos, eol);
            String term = eol < n ? (text.charAt(eol) == '\r' && eol + 1 < n && text.charAt(eol + 1) == '\n' ? "\r\n" : String.valueOf(text.charAt(eol))) : "";
            pos = term.isEmpty() ? n : eol + term.length();

            String trimmed = body.trim();
            String replacedKey = null;
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                int eq = body.indexOf('=');
                if (eq > 0) {
                    String k = body.substring(0, eq).trim();
                    if (updates.containsKey(k)) replacedKey = k;
                }
            }
            if (replacedKey != null) {
                out.append(replacedKey).append('=').append(updates.get(replacedKey));
                if (!seen.contains(replacedKey)) seen.add(replacedKey);
            } else {
                out.append(body);
            }
            out.append(term);
        }
        boolean lastHasBreak = out.length() > 0 && (out.charAt(out.length() - 1) == '\n' || out.charAt(out.length() - 1) == '\r');
        for (Map.Entry<String, String> e : updates.entrySet()) {
            if (seen.contains(e.getKey())) continue;
            if (out.length() > 0 && !lastHasBreak) { out.append(newline); lastHasBreak = true; }
            out.append(e.getKey()).append('=').append(e.getValue()).append(newline);
        }
        return out.toString();
    }

    private static String trimOneLine(String s) {
        if (s == null) return "";
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }
}
