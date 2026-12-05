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
    /** 只给这个用例的 --config key=value（可空）：调小输出上限 / 上下文窗口等，让截断恢复、压缩在几百 token 内就能触发 */
    public final Map<String, String> config;
    public final List<Map<String, Object>> assertions;

    private EvalCase(Path file, String id, String category, String fixtureDir,String prompt,
                     Map<String, String> config, List<Map<String, Object>> assertions) {
        this.file = file;
        this.id = id;
        this.category = category;
        this.fixtureDir = fixtureDir;
        this.prompt = prompt;
        this.config = config;
        this.assertions = assertions;
    }

    @SuppressWarnings("unchecked")
    public static EvalCase load(Path file) throws Exception {
        Object raw = new Yaml().load(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        if (!(raw instanceof Map)) throw new IllegalArgumentException("case.yaml 顶层必须是对象: " + file);
        Map<String, Object> map = (Map<String, Object>) raw;
        String id = string(map.get("id"));
        if (id.isEmpty()) id = file.getParent().getFileName().toString();
        // id 会拼进 traces/ 与 fixtures/ 的路径（--run 还会按它删目录）：只放行字母数字开头的单段名，
        // 不再靠“不是 . / .. / 不含斜杠”这种排除法（Windows 上还有 ADS 冒号、设备名、通配符）
        if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
                || id.split("\\.", 2)[0].toUpperCase(java.util.Locale.ROOT).matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]"))
            throw new IllegalArgumentException("eval case id 只能含字母、数字、'.'、'_'、'-'（以字母数字开头，最长 64，"
                    + "不能是 Windows 设备名）: " + id);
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
        Map<String, String> config = new java.util.LinkedHashMap<String, String>();
        Object configValues = map.get("config");
        if (configValues instanceof Map) {
            for (Map.Entry<Object, Object> entry : ((Map<Object, Object>) configValues).entrySet())
                if (entry.getKey() != null && entry.getValue() != null)
                    config.put(String.valueOf(entry.getKey()).trim(), String.valueOf(entry.getValue()).trim());
        }
        return new EvalCase(file, id, category, fixture,prompt, Collections.unmodifiableMap(config),
                Collections.unmodifiableList(assertions));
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
