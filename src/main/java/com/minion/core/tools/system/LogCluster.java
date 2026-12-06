package com.minion.core.tools.system;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Deterministic local log clustering; no model or network required. */
final class LogCluster {
    private LogCluster() { }

    static String summarize(List<String> lines) {
        Map<String, Group> groups = new LinkedHashMap<String, Group>();
        for (String line : lines) {
            String signature = signature(line);
            Group group = groups.get(signature);
            if (group == null) { group = new Group(signature, line); groups.put(signature, group); }
            group.count++;
        }
        List<Group> sorted = new ArrayList<Group>(groups.values());
        Collections.sort(sorted, new Comparator<Group>() {
            @Override public int compare(Group left, Group right) {
                int count = Integer.compare(right.count, left.count);
                return count != 0 ? count : left.signature.compareTo(right.signature);
            }
        });
        StringBuilder out = new StringBuilder("日志聚类：总行数 ").append(lines.size()).append("，模板 ").append(groups.size())
                .append(" 个；已脱数字/时间/长十六进制ID，只用于定位，仍需查看原始日志。");
        for (int i = 0; i < Math.min(20, sorted.size()); i++) {
            Group group = sorted.get(i); out.append("\n\n[").append(i + 1).append("] 次数=").append(group.count)
                    .append("\n模板: ").append(group.signature).append("\n样本: ").append(group.sample);
        }
        if (sorted.size() > 20) out.append("\n\n仅显示频次最高的20个模板。");
        return out.toString();
    }

    static String signature(String line) {
        if (line == null) return "";
        String value = line.trim()
                .replaceAll("\\b\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?\\b", "<time>")
                .replaceAll("\\b\\d{4}-\\d{2}-\\d{2}\\b", "<date>")
                .replaceAll("\\b\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?\\b", "<time>")
                .replaceAll("\\b[0-9a-fA-F]{8,}\\b", "<hex>")
                .replaceAll("\\b\\d+(?:\\.\\d+)?\\b", "<n>");
        value = value.replaceAll("(?:<n>[/-]?)+", "<n>").replaceAll("[ \\t]+", " ").trim();
        return value.length() > 500 ? value.substring(0, 500) + "…" : value;
    }

    private static final class Group {
        final String signature, sample; int count;
        Group(String signature, String sample) { this.signature = signature; this.sample = sample == null ? "" : sample; }
    }
}
