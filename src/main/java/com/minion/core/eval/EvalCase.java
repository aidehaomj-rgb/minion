package com.minion.core.eval;

import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Offline eval case loaded from case.yaml. */
public final class EvalCase {

    public final Path file;
    public final String id;
    public final String category;
    public final String fixtureDir;
    public final String prompt;
    public final List<Map<String, Object>> assertions;

    private EvalCase(Path file, String id, String category, String fixtureDir,String prompt,
                     List<Map<String, Object>> assertions) {
        this.file = file;
        this.id = id;
        this.category = category;
        this.fixtureDir = fixtureDir;
        this.prompt = prompt;
        this.assertions = assertions;
    }

    @SuppressWarnings("unchecked")
    public static EvalCase load(Path file) throws Exception {
        Object raw = new Yaml().load(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        if (!(raw instanceof Map)) throw new IllegalArgumentException("case.yaml 顶层必须是对象: " + file);
        Map<String, Object> map = (Map<String, Object>) raw;
        String id = string(map.get("id"));
        if (id.isEmpty()) id = file.getParent().getFileName().toString();
        String category = string(map.get("category"));
        String fixture = string(map.get("fixtureDir"));
        String prompt = string(map.get("prompt"));
        List<Map<String, Object>> assertions = new ArrayList<Map<String, Object>>();
        Object rules = map.get("assertions");
        if (rules instanceof List) {
            for (Object item : (List<Object>) rules) {
                if (item instanceof Map) {
                    assertions.add((Map<String, Object>) item);
                }
            }
        }
        return new EvalCase(file, id, category, fixture,prompt, Collections.unmodifiableList(assertions));
    }

    public Path fixtureRoot() {
        if (fixtureDir == null || fixtureDir.trim().isEmpty()) return file.getParent();
        Path base=file.getParent().toAbsolutePath().normalize();
        Path fixture=base.resolve(fixtureDir).normalize();
        if(!fixture.startsWith(base))throw new IllegalArgumentException("fixtureDir 不能越出 case 目录: "+fixtureDir);
        return fixture;
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
