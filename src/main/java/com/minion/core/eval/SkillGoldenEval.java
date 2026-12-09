package com.minion.core.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 技能金样例评测（2026-12-07 内网效能升级 W10）：{@code minion eval skill <技能名|all> [--run] …}。
 *
 * <p>{@code SkillAdminTool} 的 golden 子命令只把金样例写进 {@code skills/<技能名>/golden.json}，从来不跑；
 * 这里把它接进评测引擎：读 golden.json，每个金样例转成一个用例——
 * <ul>
 *   <li>输入就是发给模型的那句话；</li>
 *   <li>{@code expectedContains}：最终回复里必须出现的文字（{@code final_contains}）；</li>
 *   <li>{@code requiredTools}：这次运行必须用过的工具（{@code required_tool}）；</li>
 *   <li>技能命中：模型自己想到要加载这个技能、而且加载成功（{@code skill_hit}）——没命中，答对了也只是碰巧。</li>
 * </ul>
 * 用例目录现搭在临时目录里，每个用例的 fixture 带上一份技能（{@code skills/<技能名>/}），之后交给
 * {@link EvalCli#evaluate}：--run、轨迹、基线对比、报告格式都与普通套件一样，报告里多一行技能命中率。
 */
public final class SkillGoldenEval {

    /** 用例 category 的前缀：skill:&lt;技能名&gt;（报告据此汇总命中率） */
    static final String CATEGORY_PREFIX = "skill:";
    static final String GOLDEN_FILE = "golden.json";
    /** 与 SkillAdminTool.parseGolden 同一套上限 */
    private static final int MAX_CASES = 100;
    private static final int MAX_TOOLS = 50;
    private static final int MAX_NAME = 80;
    private static final int MAX_INPUT = 100_000;
    private static final int MAX_EXPECTED = 10_000;

    private SkillGoldenEval() { }

    /** 一个金样例 */
    public static final class GoldenCase {
        public final String name;
        public final String input;
        public final List<String> expectedContains;
        public final List<String> requiredTools;

        GoldenCase(String name, String input, List<String> expectedContains, List<String> requiredTools) {
            this.name = name;
            this.input = input;
            this.expectedContains = Collections.unmodifiableList(new ArrayList<String>(expectedContains));
            this.requiredTools = Collections.unmodifiableList(new ArrayList<String>(requiredTools));
        }
    }

    /** 一个技能的全部金样例 */
    public static final class Golden {
        /** 技能名（SKILL.md frontmatter 的 name，没写就是目录名）：模型看到的名字，skill_hit 认它 */
        public final String skill;
        /** 技能目录（fixture 里原样带一份） */
        public final Path dir;
        public final List<GoldenCase> cases;

        Golden(String skill, Path dir, List<GoldenCase> cases) {
            this.skill = skill;
            this.dir = dir;
            this.cases = Collections.unmodifiableList(cases);
        }
    }

    public static int run(String[] args) {
        return run(args, System.out, System.err);
    }

    /**
     * 同上，输出打在给定的流上。界面的 /skill-eval 在界面自己的进程里跑，传它自己的流进来——
     * 不去动全局的标准输出 / 错误输出（2026-12-09 审计 P1 #20：以前靠换掉全局流来截，并发、旁路的输出都会被截走）
     */
    public static int run(String[] args, java.io.PrintStream out, java.io.PrintStream err) {
        Path suite = null;
        try {
            String target = args.length > 1 && !args[1].startsWith("-") ? args[1].trim() : "";
            String[] rest = target.isEmpty() ? Arrays.copyOfRange(args, 1, args.length)
                    : Arrays.copyOfRange(args, 2, args.length);
            EvalCli.Options options = EvalCli.Options.parse(rest);
            if (options.help) {
                out.println(usage());
                return 0;
            }
            if (target.isEmpty()) throw new IllegalArgumentException("用法: minion eval skill <技能名|all> …（缺技能名）");
            List<Golden> goldens = goldens(target, options.skillsRoot);
            suite = buildSuite(goldens);
            options.suiteLabel = "skill:" + target;
            options.suite = suite;
            options.console = out;
            return EvalCli.evaluate(options);
        } catch (Exception e) {
            err.println("eval skill failed: " + e.getMessage());
            return 1;
        } finally {
            // 搭出来的套件用完即删；用例的产物在 --out/fixtures 里另有拷贝
            if (suite != null)
                try { EvalCli.deleteTree(suite); } catch (IOException ignored) { }
        }
    }

    static String usage() {
        return "用法: minion eval skill <技能名|all> [--skills-root <目录>] [--out <目录>] [--run] [--probe] "
                + "[--config key=value] [--baseline <results.json>] [--timeout-minutes N] [--repeat N] [--trace-a <轨迹目录>]\n"
                + "  读 skills/<技能名>/golden.json（SkillAdminTool 的 golden 子命令写的），每个金样例转成一个用例：\n"
                + "  最终回复要含 expectedContains、用过 requiredTools、技能被加载（技能命中率）。\n"
                + "  --run       每个金样例起一个无界面子进程跑真实模型（fixture 里带着这个技能）\n"
                + "  --skills-root  技能目录的根（下面是 <技能名>/ 或 skills/<技能名>/）；\n"
                + "              不写 = 当前目录的 skills/ 与 jar 同目录的 skills/\n"
                + "  其余参数与 minion eval 相同，报告同格式。聊天里等价命令：/skill-eval <技能名|all>";
    }

    // ==================== 找技能、读 golden.json ====================

    /** {@code all} = 各根目录下所有带 golden.json 的技能；否则只要那一个技能 */
    static List<Golden> goldens(String target, Path skillsRoot) throws IOException {
        List<Path> roots = roots(skillsRoot);
        List<Golden> out = new ArrayList<Golden>();
        if ("all".equals(target)) {
            Set<Path> dirs = new LinkedHashSet<Path>();
            for (Path root : roots) collectSkillDirs(root, dirs, 0);
            for (Path dir : dirs)
                if (Files.isRegularFile(dir.resolve(GOLDEN_FILE))) out.add(load(dir));
            if (out.isEmpty())
                throw new IllegalArgumentException("没有找到带 golden.json 的技能（找过 " + roots + "）");
            return out;
        }
        out.add(load(findSkillDir(target, roots)));
        return out;
    }

    static List<Path> roots(Path skillsRoot) {
        if (skillsRoot != null) return Collections.singletonList(skillsRoot.toAbsolutePath().normalize());
        return Arrays.asList(Paths.get("skills").toAbsolutePath().normalize(),
                com.minion.core.config.Config.jarDir().resolve("skills").toAbsolutePath().normalize());
    }

    /** 技能名是单段目录名（或 all）：路径分隔符、盘符、当前/上级目录都不收 */
    public static boolean validTarget(String target) {
        if (target == null) return false;
        if ("all".equals(target)) return true;
        return !target.isEmpty() && !".".equals(target) && !"..".equals(target)
                && target.indexOf('/') < 0 && target.indexOf('\\') < 0 && target.indexOf(':') < 0;
    }

    private static Path findSkillDir(String name, List<Path> roots) {
        if (!validTarget(name) || "all".equals(name))
            throw new IllegalArgumentException("技能名只能是单段目录名: " + name);
        // 先按目录名精确找，再忽略大小写找一遍；最后在根目录下往深处找（项目把技能放在别的子目录里）
        for (boolean ignoreCase : new boolean[]{false, true})
            for (Path root : roots) {
                if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) continue;
                for (Path candidate : new Path[]{root.resolve(name), root.resolve("skills").resolve(name)}) {
                    if (!isSkillDir(candidate)) continue;
                    String fileName = candidate.getFileName().toString();
                    if (ignoreCase ? fileName.equalsIgnoreCase(name) : fileName.equals(name)) return candidate;
                }
                Path found = searchSkillDir(root, name, 0, ignoreCase);
                if (found != null) return found;
            }
        throw new IllegalArgumentException("找不到技能目录: " + name + "（找过 " + roots + "；或用 --skills-root 指定）");
    }

    private static Path searchSkillDir(Path dir, String name, int depth, boolean ignoreCase) {
        if (depth >= 4) return null;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) continue;
                String fileName = child.getFileName().toString();
                if (fileName.startsWith(".") || "skills".equals(fileName) || "node_modules".equals(fileName)) continue;
                boolean match = ignoreCase ? fileName.equalsIgnoreCase(name) : fileName.equals(name);
                if (match && isSkillDir(child)) return child;
                Path found = searchSkillDir(child, name, depth + 1, ignoreCase);
                if (found != null) return found;
            }
        } catch (IOException unreadable) {
            // 这个目录读不了：跳过
        }
        return null;
    }

    private static boolean isSkillDir(Path dir) {
        return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                && (Files.isRegularFile(dir.resolve("SKILL.md")) || Files.isRegularFile(dir.resolve(GOLDEN_FILE)));
    }

    /** 根目录下的技能目录：根目录自己就是技能目录也算；根下的直接子目录；根/skills/ 下的子目录 */
    private static void collectSkillDirs(Path root, Set<Path> out, int depth) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        if (isSkillDir(root)) {
            out.add(root);
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path child : stream) {
                if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) || child.getFileName().toString().startsWith("."))
                    continue;
                if (isSkillDir(child)) out.add(child);
                else if (depth == 0 && "skills".equals(child.getFileName().toString()))
                    collectSkillDirs(child, out, 1);
            }
        }
    }

    /** 读一个技能目录的 golden.json；格式与上限和 SkillAdminTool 写入时同一套，写坏了在这里说清楚 */
    public static Golden load(Path skillDir) throws IOException {
        Path file = skillDir.resolve(GOLDEN_FILE);
        if (!Files.isRegularFile(file))
            throw new IllegalArgumentException("技能 " + skillDir.getFileName() + " 下没有 golden.json: " + skillDir
                    + "（用 SkillAdminTool 的 golden 子命令写入）");
        JsonElement parsed;
        try {
            parsed = new JsonParser().parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (RuntimeException broken) {
            throw new IllegalArgumentException("golden.json 不是合法 JSON: " + file + " — " + broken.getMessage());
        }
        if (parsed == null || !parsed.isJsonObject() || !parsed.getAsJsonObject().has("cases")
                || !parsed.getAsJsonObject().get("cases").isJsonArray())
            throw new IllegalArgumentException("golden.json 需要 cases 数组: " + file);
        JsonArray items = parsed.getAsJsonObject().getAsJsonArray("cases");
        if (items.size() < 1 || items.size() > MAX_CASES)
            throw new IllegalArgumentException("金样例每次限 1 到 " + MAX_CASES + " 例（现在 " + items.size() + "）: " + file);
        Set<String> names = new HashSet<String>();
        List<GoldenCase> cases = new ArrayList<GoldenCase>();
        for (int i = 0; i < items.size(); i++) {
            JsonElement element = items.get(i);
            String where = file + " 第 " + (i + 1) + " 项";
            if (!element.isJsonObject()) throw new IllegalArgumentException("金样例每项须为对象: " + where);
            JsonObject item = element.getAsJsonObject();
            String name = text(item, "name").trim();
            String input = text(item, "input");
            if (name.isEmpty() || name.length() > MAX_NAME || input.isEmpty() || input.length() > MAX_INPUT)
                throw new IllegalArgumentException("金样例 name/input 非法: " + where);
            if (!names.add(name)) throw new IllegalArgumentException("金样例 name 重复: " + name);
            List<String> expected = strings(item.get("expectedContains"));
            if (expected.isEmpty())
                throw new IllegalArgumentException("金样例「" + name + "」须含 expectedContains 非空数组: " + file);
            for (String text : expected)
                if (text.length() > MAX_EXPECTED)
                    throw new IllegalArgumentException("expectedContains 单项不超过 " + MAX_EXPECTED + " 字: " + file);
            List<String> tools = item.has("requiredTools") && !item.get("requiredTools").isJsonNull()
                    ? strings(item.get("requiredTools")) : Collections.<String>emptyList();
            if (tools.size() > MAX_TOOLS)
                throw new IllegalArgumentException("requiredTools 不超过 " + MAX_TOOLS + " 个: " + file);
            cases.add(new GoldenCase(name, input, expected, tools));
        }
        return new Golden(skillName(skillDir), skillDir, cases);
    }

    /** 模型看到的名字：SKILL.md frontmatter 的 name，没写就是目录名 */
    static String skillName(Path skillDir) {
        Path md = skillDir.resolve("SKILL.md");
        if (!Files.isRegularFile(md)) return skillDir.getFileName().toString();
        List<com.minion.core.skills.Skill> skills = com.minion.core.skills.SkillManager
                .scanTree(skillDir, 1, 5).skills;
        for (com.minion.core.skills.Skill skill : skills) {
            if (skill.disableModelInvocation)
                throw new IllegalArgumentException("技能 " + skill.name + " 设置了 disable-model-invocation：模型不能自己加载它，"
                        + "金样例评测无从命中（" + md + "）");
            return skill.name;
        }
        return skillDir.getFileName().toString();
    }

    // ==================== 模型 → 子进程的 --config ====================

    /**
     * 一份模型配置变成评测子进程认的 {@code --config} 覆盖项（{@code key=value}）。界面的 /skill-eval 用它让评测
     * 跑“会话当前的模型”，而不是让子进程去读它自己的 model.json / config.properties。地址、密钥、名称、供应方、
     * 思考开关总是给（空值也给，子进程才不会沿用别处的）；其余只给设了的。
     */
    public static List<String> modelOverrides(com.minion.core.config.ModelConfig model) {
        List<String> out = new ArrayList<String>();
        if (model == null) return out;
        out.add("model.url=" + nvl(model.url));
        out.add("model.key=" + nvl(model.apiKey));
        out.add("model.name=" + nvl(model.modelName));
        out.add("model.provider=" + nvl(model.provider));
        out.add("model.thinking=" + model.thinking);
        if (model.reasoningEffort != null && !model.reasoningEffort.trim().isEmpty())
            out.add("model.reasoningEffort=" + model.reasoningEffort.trim());
        if (model.maxOutputTokens > 0) out.add("model.maxOutputTokens=" + model.maxOutputTokens);
        if (model.maxContextTokens > 0) out.add("model.maxContextTokens=" + model.maxContextTokens);
        if (model.compressThreshold > 0) out.add("model.compressThreshold=" + model.compressThreshold);
        return out;
    }

    private static String nvl(String value) {
        return value == null ? "" : value.trim();
    }

    private static String text(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
    }

    /** 字符串数组；不是数组、或里面有非字符串 / 空串 = null（调用方按缺项处理） */
    private static List<String> strings(JsonElement value) {
        if (value == null || !value.isJsonArray()) return Collections.emptyList();
        List<String> out = new ArrayList<String>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || item.getAsString().isEmpty()) return Collections.emptyList();
            out.add(item.getAsString());
        }
        return out;
    }

    // ==================== 金样例 → 用例 ====================

    /** 现搭一个套件目录：每个金样例一个用例目录（case.yaml + skills/&lt;技能名&gt;/），返回套件根 */
    static Path buildSuite(List<Golden> goldens) throws IOException {
        Path suite = Files.createTempDirectory("minion-eval-skill-");
        Set<String> usedIds = new HashSet<String>();
        for (Golden golden : goldens) {
            String folder = golden.dir.getFileName().toString();
            for (GoldenCase goldenCase : golden.cases) {
                String id = uniqueId(caseId(golden.skill, goldenCase.name), usedIds);
                Path dir = suite.resolve(id);
                Files.createDirectories(dir);
                List<Map<String, Object>> assertions = new ArrayList<Map<String, Object>>();
                assertions.add(rule("type", "skill_hit", "skill", golden.skill));
                for (String tool : goldenCase.requiredTools) assertions.add(rule("type", "required_tool", "tool", tool));
                for (String expected : goldenCase.expectedContains)
                    assertions.add(rule("type", "final_contains", "contains", expected));
                Map<String, Object> caseSpec = new LinkedHashMap<String, Object>();
                caseSpec.put("id", id);
                caseSpec.put("category", CATEGORY_PREFIX + golden.skill);
                caseSpec.put("prompt", goldenCase.input);
                caseSpec.put("assertions", assertions);
                Files.write(dir.resolve("case.yaml"),
                        new Yaml().dump(caseSpec).getBytes(StandardCharsets.UTF_8));
                EvalCli.copyTree(golden.dir, dir.resolve("skills").resolve(folder));
            }
        }
        return suite;
    }

    /** 用例 id：&lt;技能名&gt;-&lt;金样例名&gt;，只留 EvalCase 认的字符（它要拼进 traces/ 与 fixtures/ 的路径）；重名时后缀 -2、-3 */
    static String caseId(String skill, String name) {
        String raw = (skill + "-" + name).replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("-{2,}", "-")
                .replaceAll("^[-._]+", "").replaceAll("[-._]+$", "");
        if (raw.length() > 64) raw = raw.substring(0, 64);
        String id = raw.toLowerCase(java.util.Locale.ROOT);
        if (id.isEmpty() || !id.matches("[a-z0-9][a-z0-9._-]{0,63}")
                || id.split("\\.", 2)[0].matches("con|prn|aux|nul|com[1-9]|lpt[1-9]"))
            id = "skill-" + Integer.toHexString((skill + "/" + name).hashCode());
        return id;
    }

    private static String uniqueId(String id, Set<String> used) {
        String candidate = id;
        for (int n = 2; !used.add(candidate); n++) candidate = id + "-" + n;
        return candidate;
    }

    private static Map<String, Object> rule(String... pairs) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) out.put(pairs[i], pairs[i + 1]);
        return out;
    }
}
