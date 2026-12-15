package com.minion.core.tools.browser;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** 不把相同数据页/重复唯一键计为新增覆盖。 */
final class PaginationEvidence {
    private final Set<String> fingerprints = new HashSet<String>(), markers = new HashSet<String>(), keys = new HashSet<String>();
    private final JsonArray pages = new JsonArray(), records = new JsonArray(), duplicates = new JsonArray();
    private final Set<Integer> pageNumbers = new TreeSet<Integer>();
    private String failure = "";
    static String fingerprint(JsonObject page) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(page.getAsJsonArray("rows").toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder(); for (byte b : hash) out.append(String.format("%02x",b & 255)); return out.toString();
    }
    boolean add(JsonObject page) throws Exception {
        String fingerprint = fingerprint(page), marker = BrowserReliability.text(page,"marker");
        if (!fingerprints.add(fingerprint) || (!marker.isEmpty() && !markers.add(marker))) { failure="duplicate_page"; return false; }
        JsonArray rows = page.getAsJsonArray("rows");
        if (rows==null || rows.size()==0) { failure="empty_page"; return false; }
        JsonObject meta = page.deepCopy(); meta.remove("rows"); meta.addProperty("dataSha256",fingerprint); meta.addProperty("rowCount",rows.size()); pages.add(meta);
        if (marker.matches("[0-9]+")) try { pageNumbers.add(Integer.parseInt(marker)); } catch (NumberFormatException ignored) { }
        for (JsonElement item : rows) {
            JsonObject row = item.getAsJsonObject(); String key = BrowserReliability.text(row,"key");
            if (key.trim().isEmpty()) { failure="missing_unique_key"; continue; }
            if (!keys.add(key)) { duplicates.add(key); failure="duplicate_record"; continue; }
            JsonObject record = row.deepCopy();   // 带上这一页的表头：合并成 CSV 时按它对齐列（内网浏览器方案 BR7）
            record.add("header", page.has("header") && page.get("header").isJsonArray() ? page.get("header") : new JsonArray());
            records.add(record);
        }
        return failure.isEmpty();
    }
    JsonObject report(boolean exhausted, int expectedPages, int expectedRecords, int firstPage) {
        boolean countMatches=(expectedPages<0||pages.size()==expectedPages)&&(expectedRecords<0||records.size()==expectedRecords);
        boolean numericCoverage=true;
        if (firstPage>=0) {
            numericCoverage=pageNumbers.size()==pages.size();
            for(int i=0;i<pages.size();i++) numericCoverage &= pageNumbers.contains(firstPage+i);
        }
        String status=!failure.isEmpty()||!countMatches||!numericCoverage?"failed"
                :exhausted&&(expectedPages>=0||expectedRecords>=0||firstPage>=0)?"passed":"partial";
        JsonObject out=new JsonObject(); out.addProperty("status",status); out.addProperty("reason",failure);
        out.addProperty("exhausted",exhausted); out.addProperty("expectedPages",expectedPages); out.addProperty("expectedRecords",expectedRecords);
        out.addProperty("observedPages",pages.size()); out.addProperty("uniqueRecords",records.size()); out.addProperty("numericCoverage",numericCoverage);
        out.addProperty("coverage", "passed".equals(status)?"asserted_range_observed":"not_proven_complete");
        out.add("pages",pages); out.add("records",records); out.add("duplicateKeys",duplicates); return out;
    }

    /**
     * 各页收下来的记录合并成一张二维表（第一行是表头），给 CSV 用：列按表头的名字对齐——前面几页没有的列留空、后面新出现的列接在最后。
     * 重复的主键在 add 的时候就没收进来，所以这里每一行都是不重复的。
     */
    static JsonArray csvTable(JsonArray records) throws IOException {
        List<String> columns = new ArrayList<String>();
        for (JsonElement item : records) for (String name : strings(item.getAsJsonObject(), "header")) if (!columns.contains(name)) columns.add(name);
        if (columns.isEmpty()) throw new IOException("format=csv 要求是真正的表格（表头是一行 th）；容器里没有表头，没法按列合并");
        JsonArray table = new JsonArray();
        table.add(line(columns));
        for (JsonElement item : records) {
            JsonObject record = item.getAsJsonObject();
            List<String> header = strings(record, "header"), cells = strings(record, "cells");
            if (header.isEmpty() || header.size() != cells.size())
                throw new IOException("这一页的表头和格子的个数对不上，没法按列合并（主键 " + BrowserReliability.text(record, "key") + "）");
            List<String> aligned = new ArrayList<String>();
            for (String column : columns) { int at = header.indexOf(column); aligned.add(at < 0 ? "" : cells.get(at)); }
            table.add(line(aligned));
        }
        return table;
    }
    private static List<String> strings(JsonObject record, String key) {
        List<String> out = new ArrayList<String>();
        if (record.has(key) && record.get(key).isJsonArray()) for (JsonElement e : record.getAsJsonArray(key)) out.add(e.isJsonNull() ? "" : e.getAsString());
        return out;
    }
    private static JsonArray line(List<String> cells) {
        JsonArray line = new JsonArray();
        for (String cell : cells) line.add(new JsonPrimitive(cell));
        return line;
    }
}
