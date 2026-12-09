package com.minion.core.skills;

import com.minion.core.tools.search.GitignoreFilter;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W3-1：嵌套 .minion/skills 的向上发现——以工作区根为上界（越不出工作区）、
 * 被 .gitignore 忽略的目录不进、目录树没变不重扫。
 */
public class SkillPathActivationNestedTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path work() throws IOException { return tmp.newFolder("work").toPath(); }

    private Path skill(Path skills, String name) throws IOException {
        Path file = skills.resolve(name).resolve("SKILL.md");
        Files.createDirectories(file.getParent());
        Files.write(file, ("---\nname: " + name + "\ndescription: desc of " + name + "\n---\n\n正文\n")
                .getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static List<String> names(List<Skill> skills) {
        List<String> out = new ArrayList<String>();
        for (Skill s : skills) out.add(s.name);
        return out;
    }

    private static SkillPathActivation bounded(Path work) {
        return new SkillPathActivation(Collections.<Skill>emptyList(), work,
                dir -> GitignoreFilter.isIgnoredDirectory(work, dir));
    }

    /** 没有条件技能的工作区也能发现子目录里的技能（以前 conditional 为空就没有激活器，这一步根本不会跑） */
    @Test public void nestedSkillsAreFoundWithoutAnyConditionalSkills() throws Exception {
        Path work = work();
        skill(work.resolve("sub").resolve("pkg").resolve(".minion").resolve("skills"), "pkg-rules");
        SkillPathActivation activation = bounded(work);
        assertTrue(activation.dynamicSkills().isEmpty());
        List<Skill> found = activation.discoverNestedWithin(work.resolve("sub").resolve("pkg").resolve("src").resolve("Main.java"));
        assertEquals(Arrays.asList("pkg-rules"), names(found));
        assertTrue(activation.adopt(found.get(0)));
        assertEquals(Arrays.asList("pkg-rules"), names(activation.dynamicSkills()));
    }

    /** 向上扫描到工作区根即停：工作区之外的技能不生效（旧行为能一直往上找到上级目录） */
    @Test public void discoveryStopsAtTheWorkspaceRoot() throws Exception {
        Path outer = tmp.newFolder("outer").toPath();
        skill(outer.resolve(".minion").resolve("skills"), "outer-rules");
        Path work = Files.createDirectories(outer.resolve("proj"));
        Path touched = work.resolve("a.txt");
        assertTrue("工作区根下的文件不能带出上级目录的技能", bounded(work).discoverNestedWithin(touched).isEmpty());
        assertEquals("旧行为（不设上界）会越出工作区", Arrays.asList("outer-rules"),
                names(SkillPathActivation.discoverNested(touched)));
    }

    /** 文件本身在工作区之外：什么都不发现 */
    @Test public void filesOutsideTheWorkspaceDiscoverNothing() throws Exception {
        Path work = work();
        skill(work.resolve(".minion").resolve("skills"), "inside-rules");
        Path elsewhere = tmp.newFolder("elsewhere").toPath();
        Path touched = Files.write(elsewhere.resolve("b.txt"), "x".getBytes(StandardCharsets.UTF_8));
        assertTrue(bounded(work).discoverNestedWithin(touched).isEmpty());
        assertEquals(Arrays.asList("inside-rules"), names(bounded(work).discoverNestedWithin(work.resolve("x.txt"))));
    }

    /** 上界可以由调用方给当前值：工作区根挪了，按新根算 */
    @Test public void theBoundCanBeRefreshedByTheCaller() throws Exception {
        Path old = work(), moved = tmp.newFolder("moved").toPath();
        skill(moved.resolve(".minion").resolve("skills"), "moved-rules");
        SkillPathActivation activation = bounded(old);
        assertTrue(activation.discoverNestedWithin(moved.resolve("a.txt")).isEmpty());
        assertEquals(Arrays.asList("moved-rules"), names(activation.discoverNestedWithin(moved.resolve("a.txt"), moved)));
    }

    /** 被 .gitignore 忽略的目录里的技能不生效；.minion 自己被忽略不算（项目常把 .minion/ 写进 .gitignore，技能照样可用） */
    @Test public void gitignoredDirectoriesAreSkippedButAnIgnoredMinionDirIsFine() throws Exception {
        Path work = work();
        Files.write(work.resolve(".gitignore"), "vendor/\n.minion/\n".getBytes(StandardCharsets.UTF_8));
        skill(work.resolve("vendor").resolve("lib").resolve(".minion").resolve("skills"), "vendored-rules");
        skill(work.resolve("app").resolve(".minion").resolve("skills"), "app-rules");
        SkillPathActivation activation = bounded(work);
        assertTrue(activation.discoverNestedWithin(work.resolve("vendor").resolve("lib").resolve("x.java")).isEmpty());
        assertEquals(Arrays.asList("app-rules"),
                names(activation.discoverNestedWithin(work.resolve("app").resolve("x.java"))));
    }

    /** 固定名单里的目录（node_modules / target …）同样不进，有没有注入 .gitignore 检查都一样 */
    @Test public void buildAndDependencyDirectoriesAreAlwaysSkipped() throws Exception {
        Path work = work();
        skill(work.resolve("node_modules").resolve("pkg").resolve(".minion").resolve("skills"), "dep-rules");
        skill(work.resolve("target").resolve("gen").resolve(".minion").resolve("skills"), "generated-rules");
        assertTrue(bounded(work).discoverNestedWithin(work.resolve("node_modules").resolve("pkg").resolve("index.js")).isEmpty());
        assertTrue(bounded(work).discoverNestedWithin(work.resolve("target").resolve("gen").resolve("X.java")).isEmpty());
    }

    /** 固定名单（node_modules / target / build / dist）只作用于上界之下的目录：工作区根自己叫 build 也要能发现技能 */
    @Test public void aWorkspaceRootNamedLikeABuildDirectoryIsNotSkipped() throws Exception {
        Path work = Files.createDirectories(tmp.newFolder("parent").toPath().resolve("build"));
        skill(work.resolve(".minion").resolve("skills"), "root-rules");
        skill(work.resolve("app").resolve(".minion").resolve("skills"), "app-rules");
        assertEquals(Arrays.asList("app-rules", "root-rules"),
                names(bounded(work).discoverNestedWithin(work.resolve("app").resolve("x.java"))));
        assertEquals(Arrays.asList("root-rules"),
                names(bounded(work).discoverNestedWithin(work.resolve("x.java"))));
    }

    /** 每次 Read 都会走到这里：目录树没变就不重新解析 SKILL.md；改了内容立刻重扫 */
    @Test public void unchangedSkillsDirectoryIsNotRescanned() throws Exception {
        Path work = work();
        Path file = skill(work.resolve("pkg").resolve(".minion").resolve("skills"), "pkg-rules");
        SkillPathActivation activation = bounded(work);
        Path touched = work.resolve("pkg").resolve("x.java");
        assertEquals("desc of pkg-rules", activation.discoverNestedWithin(touched).get(0).description);
        activation.discoverNestedWithin(touched);
        activation.discoverNestedWithin(touched);
        assertEquals("没改过不重扫", 1, activation.scansPerformed());
        Files.write(file, new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                .replace("desc of pkg-rules", "changed description").getBytes(StandardCharsets.UTF_8));
        assertEquals("changed description", activation.discoverNestedWithin(touched).get(0).description);
        assertEquals(2, activation.scansPerformed());
    }
}
