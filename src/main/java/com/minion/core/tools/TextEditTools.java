package com.minion.core.tools;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Shared classification and target-path extraction for text mutation tools. */
public final class TextEditTools {

    private TextEditTools() { }

    public static boolean isTextEdit(String name) {
        return name != null && ("Write".equals(name) || "Edit".equals(name)
                || "MultiEdit".equals(name) || "ApplyPatch".equals(name));
    }

    public static List<String> targetPaths(String name, JsonObject args) {
        if (name == null || args == null) return Collections.emptyList();
        if ("ApplyPatch".equals(name)) {
            return ApplyPatchTool.targetPaths(string(args, "patch"));
        }
        if (!isTextEdit(name)) return Collections.emptyList();
        String path = string(args, "path");
        return path.trim().isEmpty() ? Collections.<String>emptyList()
                : Collections.singletonList(path);
    }

    public static boolean hasSinglePath(String name) {
        return "Write".equals(name) || "Edit".equals(name) || "MultiEdit".equals(name);
    }

    private static String string(JsonObject args, String key) {
        return args.has(key) && !args.get(key).isJsonNull() && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : "";
    }
}
