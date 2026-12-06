package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/** Split a large real Git snapshot into complete, independently reviewable file batches. */
final class IndependentReviewBatches {
    static final int MAX_DIFF_CHARS = 60_000;

    interface Snapshot {
        JsonObject load(List<String> paths) throws Exception;
    }

    private IndependentReviewBatches() { }

    static List<JsonObject> plan(JsonObject initial, Snapshot loader) throws Exception {
        List<JsonObject> batches = new ArrayList<JsonObject>();
        requireCompleteInventory(initial);
        JsonArray files = initial.getAsJsonArray("files");
        if (files == null || files.size() == 0) return batches;
        if (usable(initial)) {
            batches.add(initial);
            return batches;
        }

        List<String> currentPaths = new ArrayList<String>();
        JsonObject current = null;
        for (JsonElement element : files) {
            String path = element.getAsJsonObject().get("path").getAsString();
            List<String> candidatePaths = new ArrayList<String>(currentPaths);
            candidatePaths.add(path);
            JsonObject candidate = loader.load(candidatePaths);
            if (usable(candidate)) {
                currentPaths = candidatePaths;
                current = candidate;
                continue;
            }
            if (current == null)
                throw new IllegalArgumentException("文件 " + path + " 的单文件差异仍超过 "
                        + MAX_DIFF_CHARS + " 字符，或内容被截断/省略；不能宣称完整审查");
            batches.add(current);
            currentPaths = new ArrayList<String>();
            currentPaths.add(path);
            current = loader.load(currentPaths);
            if (!usable(current))
                throw new IllegalArgumentException("文件 " + path + " 的单文件差异仍超过 "
                        + MAX_DIFF_CHARS + " 字符，或内容被截断/省略；不能宣称完整审查");
        }
        if (current != null) batches.add(current);
        return batches;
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
}
