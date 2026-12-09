package com.minion.core.skills;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.PatternSyntaxException;

/**
 * §7.1 paths 条件激活：带 paths glob 的技能初始不入清单（conditionalSkills），
 * Read/Edit/Write 触碰匹配文件时激活进 dynamicSkills 并提示模型；同时从被操作文件
 * 目录向上动态发现嵌套 .minion/skills（被忽略的目录跳过——不可见目录的技能不生效）。
 *
 * <p>glob 采用 gitignore 风格子集（{@code PathMatcher glob:} 语法）：裸名匹配文件名任意
 * 段、含 / 锚定路径、* 与 ** 通配。线程安全：会话线程触碰、注册表读并发。
 *
 * <p>嵌套发现的上界是工作区根（2026-12-07）：没有条件技能的工作区也要有这个激活器，否则嵌套技能
 * 永远发现不了；向上扫描到工作区根即停，绝不越出工作区。
 */
public final class SkillPathActivation {

    /** 目录是否被版本库忽略（.gitignore 规则）。由装配方注入，本包不反向依赖 tools.search 的实现 */
    public interface IgnoreCheck {
        boolean ignored(Path directory);
    }

    private final List<Skill> conditional;
    private final List<Skill> activated = new CopyOnWriteArrayList<Skill>();
    /** 向上发现嵌套技能时不越过的工作区根；null = 不设上界（旧行为） */
    private final Path workDir;
    private final IgnoreCheck ignore;
    /** 嵌套技能目录的扫描缓存：目录树（路径、mtime、大小）没变就不重新解析 SKILL.md */
    private final ConcurrentMap<Path, CachedScan> nested = new ConcurrentHashMap<Path, CachedScan>();
    private final AtomicInteger scans = new AtomicInteger();

    private static final class CachedScan {
        final String fingerprint;
        final List<Skill> skills;
        CachedScan(String fingerprint, List<Skill> skills) {
            this.fingerprint = fingerprint;
            this.skills = skills;
        }
    }

    /** 不设上界、只按目录名判断是否被忽略（兼容旧调用） */
    public SkillPathActivation(List<Skill> conditionalSkills) {
        this(conditionalSkills, null, null);
    }

    /** workDir：嵌套发现的工作区上界；ignore：目录是否被 .gitignore 忽略，null = 只按固定目录名判断 */
    public SkillPathActivation(List<Skill> conditionalSkills, Path workDir, IgnoreCheck ignore) {
        this.conditional = conditionalSkills == null
                ? Collections.<Skill>emptyList() : new ArrayList<Skill>(conditionalSkills);
        this.workDir = workDir == null ? null : workDir.toAbsolutePath().normalize();
        this.ignore = ignore;
    }

    /** 嵌套发现的工作区上界；null = 不设上界 */
    public Path workDir() { return workDir; }

    /** 触碰文件：激活所有 paths 匹配的未激活技能；返回本次新激活列表（提示注入用） */
    public List<Skill> onFileTouched(String path) {
        if (path == null || path.trim().isEmpty() || conditional.isEmpty())
            return Collections.emptyList();
        List<Skill> newly = new ArrayList<Skill>();
        for (Skill s : conditional) {
            if (activated.contains(s) || !matchesAny(s, path)) continue;
            activated.add(s);
            newly.add(s);
        }
        return newly;
    }

    /** 已激活技能（只读快照；并入会话可用技能表） */
    public List<Skill> dynamicSkills() {
        return new ArrayList<Skill>(activated);
    }

    /** 收纳嵌套发现的技能（去重；返回 true=本次新收纳） */
    public boolean adopt(Skill skill) {
        if (skill == null) return false;
        for (Skill s : activated) if (s.name.equalsIgnoreCase(skill.name)) return false;
        activated.add(skill);
        return true;
    }

    /** gitignore 风格子集匹配：任一 pattern 命中即激活 */
    public static boolean matchesAny(Skill skill, String path) {
        for (String pattern : skill.paths) {
            String p = pattern == null ? "" : pattern.trim();
            if (p.isEmpty() || p.startsWith("!")) continue;   // 否定模式不支持（保守不激活）
            if (matches(p, path)) return true;
        }
        return false;
    }

    private static boolean matches(String pattern, String path) {
        String normalized = path.replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        // 裸名（无 /）：匹配任意目录下的文件名/目录名段
        if (!pattern.contains("/")) {
            if (matchesGlob(pattern, name)) return true;
            for (String segment : normalized.split("/"))
                if (matchesGlob(pattern, segment)) return true;
            return false;
        }
        String anchored = pattern.startsWith("/") ? pattern.substring(1) : pattern;
        // 尾部 /**：目录前缀匹配（gitignore 语义——任意目录边界对齐，不要求路径开头）
        if (anchored.endsWith("/**")) {
            String prefix = anchored.substring(0, anchored.length() - 2);   // 如 "docs/"
            return normalized.startsWith(prefix) || normalized.contains("/" + prefix);
        }
        return matchesGlob(anchored, normalized)
                || matchesGlob("**/" + anchored, normalized);
    }

    private static boolean matchesGlob(String glob, String value) {
        try {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + glob);
            return matcher.matches(Paths.get(value));
        } catch (PatternSyntaxException invalid) {
            return false;
        }
    }

    /** 向上发现嵌套 .minion/skills，上界取构造时的 workDir；没有上界时沿用旧行为（只按固定目录名判断） */
    public List<Skill> discoverNestedWithin(Path operatedFile) {
        return discoverNestedWithin(operatedFile, null);
    }

    /**
     * 从被操作文件目录向上发现嵌套 .minion/skills（至多 8 层）。有上界时在工作区根处截停，绝不越出工作区；
     * 碰到被忽略的目录（.git / node_modules / target … 或 .gitignore 规则命中）就停，那里的技能不生效。
     *
     * @param bound 本次使用的上界；null = 沿用构造时的 workDir。调用方可以传工作区根的当前值——
     *              根目录可热更新，会话也可能切进 worktree
     */
    public List<Skill> discoverNestedWithin(Path operatedFile, Path bound) {
        Path limit = bound != null ? bound.toAbsolutePath().normalize() : workDir;
        return walk(operatedFile, limit, ignore, nested, scans);
    }

    /** 旧行为：不设上界、只按固定目录名判断是否被忽略，每次都重新扫描（保留给既有调用方） */
    public static List<Skill> discoverNested(Path operatedFile) {
        return walk(operatedFile, null, null, null, null);
    }

    private static List<Skill> walk(Path operatedFile, Path limit, IgnoreCheck ignore,
                                    ConcurrentMap<Path, CachedScan> cache, AtomicInteger scans) {
        List<Skill> found = new ArrayList<Skill>();
        if (operatedFile == null) return found;
        Path dir = operatedFile.toAbsolutePath().normalize().getParent();
        for (int depth = 0; depth < 8 && dir != null; depth++) {
            if (limit != null && !dir.startsWith(limit)) break;   // 已在工作区上界之外：不越出工作区
            if (limit != null ? hiddenUnder(dir, limit, ignore) : isAlwaysSkipped(dir)) return found;
            Path skills = dir.resolve(".minion").resolve("skills");
            if (Files.isDirectory(skills))
                for (Skill s : scan(skills, cache, scans))
                    if (!containsName(found, s.name)) found.add(s);
            if (limit != null && dir.equals(limit)) break;
            dir = dir.getParent();
        }
        return found;
    }

    /**
     * 有上界时的“不可见”判断，自顶向下：dir 自己或它任一祖先在固定跳过名单里（node_modules/pkg 里的技能同样不生效），
     * 或者 dir 被 .gitignore 忽略（含祖先被忽略）。旧的无上界路径只看 dir 自己的名字，保持不动。
     */
    private static boolean hiddenUnder(Path dir, Path root, IgnoreCheck ignore) {
        Path current = root;
        for (Path part : root.relativize(dir)) {
            // JDK 8 的 Windows 路径：relativize 自己得到“空路径”却仍会迭代出一个空名，resolve 后 current 就是根——
            // 固定名单不能套到工作区根头上（根就叫 build / dist / target 时，根上的技能整棵失踪；2026-12-09 审计 P1 #8）
            if (part.toString().isEmpty()) continue;
            current = current.resolve(part);
            if (isAlwaysSkipped(current)) return true;
        }
        return ignore != null && ignore.ignored(dir);
    }

    /** 扫描嵌套技能目录；有缓存且目录树没变就用上一次的结果（每次 Read 都会走到这里，不能每次重新解析 SKILL.md） */
    private static List<Skill> scan(Path skillsDir, ConcurrentMap<Path, CachedScan> cache, AtomicInteger scans) {
        if (cache == null)
            return SkillManager.scanTree(skillsDir, SkillSet.MAX_SCAN_DEPTH, 32).skills;
        String fingerprint = fingerprint(skillsDir);
        CachedScan hit = cache.get(skillsDir);
        if (hit != null && hit.fingerprint.equals(fingerprint)) return hit.skills;
        scans.incrementAndGet();
        List<Skill> skills = SkillManager.scanTree(skillsDir, SkillSet.MAX_SCAN_DEPTH, 32).skills;
        cache.put(skillsDir, new CachedScan(fingerprint, skills));
        return skills;
    }

    /**
     * 技能文件的 (路径, mtime, 大小)：只 stat 不读内容。目录的时间戳不进指纹——NTFS 上目录的修改时间在新建之后
     * 还会再变一次，刚建好就比对必然失配；目录里多了少了技能文件，文件清单本身就变了。读不了的目录每次都重扫。
     */
    private static String fingerprint(Path dir) {
        final StringBuilder out = new StringBuilder();
        try {
            Files.walkFileTree(dir, EnumSet.noneOf(FileVisitOption.class), SkillSet.MAX_SCAN_DEPTH + 1,
                    new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    String name = f.getFileName().toString();
                    if ("SKILL.md".equalsIgnoreCase(name)
                            || name.toLowerCase(java.util.Locale.ROOT).endsWith(".skill.md"))
                        stamp(out, f, a);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException unreadable) {
            return "unreadable:" + System.nanoTime();
        }
        return out.toString();
    }

    private static void stamp(StringBuilder out, Path path, BasicFileAttributes attrs) {
        out.append(path).append('|').append(attrs.lastModifiedTime().toMillis())
           .append('|').append(attrs.size()).append('\n');
    }

    /** 实际解析 SKILL.md 的次数（测试用） */
    int scansPerformed() { return scans.get(); }

    /** 版本库、依赖、构建产物目录里的技能不生效（与 SkillManager.SKIP_DIRS、Glob/Grep 的跳过名单同源） */
    private static boolean isAlwaysSkipped(Path dir) {
        Path name = dir.getFileName();
        String n = name == null ? "" : name.toString();
        return n.equals(".git") || n.equals("node_modules") || n.equals("target")
                || n.equals("build") || n.equals("dist");
    }

    private static boolean containsName(List<Skill> list, String name) {
        for (Skill s : list) if (s.name.equalsIgnoreCase(name)) return true;
        return false;
    }
}
