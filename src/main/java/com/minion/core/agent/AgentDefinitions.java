package com.minion.core.agent;

import com.minion.core.diagnostics.DiagnosticLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 自定义子代理定义（开发说明 v2.4 §7.3）：.minion/agents/*.md
 * frontmatter：name/description/tools/model/modelTier → Agent 工具 subagent_type 可选值。
 * tools 为逗号分隔白名单（该子代理只注册白名单内工具）；model 只记录，实际模型仍锁定为主会话模型，
 * 要换模型只能写 modelTier（inherit/fast/strong/vision，映射到设置里已有的模型层级，不接受任意外部模型名）。
 * 同名按项目层级就近优先。
 *
 * <p>2026-12-07（内网效能升级 W6）：frontmatter 之后的 Markdown 正文不再丢弃，作为该子代理的角色提示词
 * （{@link Definition#systemPrompt}，随 task subagent_type 派发时放在子 Agent 系统提示词最前面）；
 * 插件 agents/ 同样解析，并带来源标签（{@link Definition#source}）。
 */
public final class AgentDefinitions {

    /** 项目定义的来源标签（.minion/agents/*.md） */
    public static final String SOURCE_PROJECT = "project";
    /** 正文上限（字符）；超出部分截断，定义照常可用 */
    static final int MAX_SYSTEM_PROMPT_CHARS = 16 * 1024;
    private static final List<String> TIERS =
            Collections.unmodifiableList(java.util.Arrays.asList("inherit", "fast", "strong", "vision"));

    public static final class Definition {
        public final String name;
        public final String description;
        public final String tools;     // 逗号分隔白名单；空=不限制
        public final String model;     // 记录用（实际锁定主会话模型）
        public final Path path;
        /** frontmatter 之后的 Markdown 正文 = 该子代理的角色提示词（空 = 没写，子 Agent 用主提示词） */
        public final String systemPrompt;
        /** inherit / fast / strong / vision；没写 = inherit。写了清单以外的值会在派发时被拒绝 */
        public final String modelTier;
        /** 来源：{@link #SOURCE_PROJECT} 或 "plugin:&lt;插件名&gt;" */
        public final String source;

        Definition(String name, String description, String tools, String model, Path path,
                String systemPrompt, String modelTier, String source) {
            this.name = name;
            this.description = description;
            this.tools = tools;
            this.model = model;
            this.path = path;
            this.systemPrompt = systemPrompt;
            this.modelTier = modelTier;
            this.source = source;
        }

        /** 同一份定义换来源标签（插件装载时用） */
        Definition withSource(String newSource) {
            return new Definition(name, description, tools, model, path, systemPrompt, modelTier, newSource);
        }
    }

    private AgentDefinitions() { }

    /** 插件定义的来源标签 */
    public static String pluginSource(String pluginName) { return "plugin:" + pluginName; }

    /** 从 workDir 向上到盘根收集 .minion/agents/*.md（就近优先，同名去重） */
    public static List<Definition> loadAll(String workDir) {
        List<Definition> out = new ArrayList<Definition>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (Path dir = Paths.get(workDir).toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
            Path agentsDir = dir.resolve(".minion").resolve("agents");
            if (!Files.isDirectory(agentsDir)) continue;
            List<Path> files = new ArrayList<Path>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(agentsDir, "*.md")) {
                for (Path p : ds) files.add(p);
            } catch (IOException unreadable) {
                continue;
            }
            Collections.sort(files, (a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
            for (Path f : files) {
                Definition d = parse(f);
                if (d != null && seen.add(d.name.toLowerCase(Locale.ROOT))) out.add(d);
            }
        }
        return out;
    }

    public static Definition find(String workDir, String name) {
        if (name == null || name.trim().isEmpty()) return null;
        for (Definition d : loadAll(workDir))
            if (d.name.equalsIgnoreCase(name.trim())) return d;
        return null;
    }

    /** Parse one project or plugin agent definition; invalid input is ignored. */
    public static Definition parse(Path file) {
        return parse(file, SOURCE_PROJECT);
    }

    /** 同上，并打上来源标签（插件装载传 {@link #pluginSource}） */
    public static Definition parse(Path file, String source) {
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            if (!text.startsWith("---")) return null;
            int end = text.indexOf("\n---", 3);
            if (end < 0) return null;
            String name = null, description = "", tools = "", model = "", modelTier = "";
            for (String line : text.substring(3, end).split("\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String key = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim().replace("\"", "");
                if ("name".equals(key) && !value.isEmpty()) name = value;
                else if ("description".equals(key)) description = value;
                else if ("tools".equals(key)) tools = value;
                else if ("model".equals(key)) model = value;
                else if ("modelTier".equals(key)) modelTier = value;
            }
            if (name == null || !name.matches("[A-Za-z0-9_-]{1,64}")) {
                DiagnosticLog.warn("agents", "定义缺 name 或非法，跳过: " + file);
                return null;
            }
            return new Definition(name, description, tools, model, file, body(text, end),
                    tierOf(modelTier, model), source == null ? SOURCE_PROJECT : source);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * 优先级：显式 modelTier → model 恰好是层级名（老写法 model: inherit / fast）→ 没写。
     * 这里只做归一（去空白、转小写），不替用户改值：清单以外的值留给派发处的层级解析去拒绝，
     * 这样“写了外部模型名”得到的是一句明确的报错，而不是悄悄换成主模型。
     */
    static String tierOf(String declared, String model) {
        String tier = declared == null ? "" : declared.trim().toLowerCase(Locale.ROOT);
        if (tier.isEmpty() && model != null && TIERS.contains(model.trim().toLowerCase(Locale.ROOT)))
            tier = model.trim().toLowerCase(Locale.ROOT);
        return tier;
    }

    /** 闭合 --- 之后的内容：换行统一成 \n、跳过开头的空行、去掉末尾的空行，超过上限截断 */
    private static String body(String text, int closingIndex) {
        int lineEnd = text.indexOf('\n', closingIndex + 1);
        if (lineEnd < 0) return "";
        StringBuilder out = new StringBuilder();
        for (String raw : text.substring(lineEnd + 1).split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (out.length() == 0 && line.trim().isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        String body = out.toString().replaceAll("\n+$", "");
        if (body.length() > MAX_SYSTEM_PROMPT_CHARS) {
            body = body.substring(0, MAX_SYSTEM_PROMPT_CHARS);
            // 截断点切在代理对（emoji）中间时丢掉孤立的高代理，不留下非法字符
            if (Character.isHighSurrogate(body.charAt(body.length() - 1)))
                body = body.substring(0, body.length() - 1);
        }
        return body;
    }
}
