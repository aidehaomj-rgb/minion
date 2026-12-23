package com.minion.core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 旧 config.properties 导入/导出兼容：保留未知键、已弃用键与注释行，合并导入不丢未出现的键。
 * 回滚说明：导入前导出原文件即得完整备份；恢复时把备份写回 config.properties 重启即可，九项旧键原样兼容读取。
 */
public final class ConfigMigration {
    private ConfigMigration() { }

    /** 解析 properties 文本为键值（忽略注释和空行，保留未知/弃用键；后出现的同名键覆盖先出现的）。 */
    public static Map<String, String> parse(String text) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (text == null) return out;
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
        for (int i = 0; i < count; i++) {
            String raw = lines.get(i);
            String trimmed = raw.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith("!")) {
                int eq = trimmed.indexOf('=');
                if (eq > 0) {
                    String key = trimmed.substring(0, eq).trim();
                    if (updates.containsKey(key)) {
                        sb.append(key).append('=').append(updates.get(key)).append('\n');
                        updates.remove(key);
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
