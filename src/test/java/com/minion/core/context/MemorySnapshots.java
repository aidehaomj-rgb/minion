package com.minion.core.context;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 测试用：写一份和 SessionStore 同构的会话快照（id / title / messages[].role / origin / userAuthored / content） */
public final class MemorySnapshots {
    private MemorySnapshots() { }

    public static Path write(Path dir, String id, String title, List<String> userTexts, String reply) throws IOException {
        JsonArray messages = new JsonArray();
        for (String text : userTexts) {
            JsonObject m = new JsonObject();
            m.addProperty("role", "USER"); m.addProperty("origin", "real_user");
            m.addProperty("userAuthored", true); m.addProperty("content", text);
            messages.add(m);
        }
        if (reply != null) {
            JsonObject m = new JsonObject();
            m.addProperty("role", "ASSISTANT"); m.addProperty("content", reply);
            messages.add(m);
        }
        JsonObject root = new JsonObject();
        root.addProperty("id", id); root.addProperty("title", title); root.add("messages", messages);
        Files.createDirectories(dir);
        Path file = dir.resolve(id + ".json");
        Files.write(file, root.toString().getBytes(StandardCharsets.UTF_8));
        return file;
    }

    public static List<String> repeat(String text, int times) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < times; i++) out.add(text + " 第 " + (i + 1) + " 次");
        return out;
    }
}
