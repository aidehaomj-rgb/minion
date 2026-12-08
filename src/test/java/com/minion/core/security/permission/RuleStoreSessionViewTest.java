package com.minion.core.security.permission;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/** W14：规则库的会话视图——本会话的临时规则只在自己这份里，落盘的项目规则全项目共享。 */
public class RuleStoreSessionViewTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static PermissionRule rule(PermissionRule.Behavior behavior, String tool, PermissionRule.Source source) {
        return new PermissionRule(behavior, tool, null, source);
    }

    @Test public void aViewKeepsItsOwnRulesAndFallsThroughToTheProject() {
        RuleStore project = new RuleStore();
        project.addRule(rule(PermissionRule.Behavior.DENY, "Bash", PermissionRule.Source.PROJECT));
        RuleStore a = project.sessionView(), b = project.sessionView();
        a.sessionAllow("Write", null);

        assertTrue(a.has("write", null, PermissionRule.Behavior.ALLOW));
        assertFalse("b 看不到 a 的临时允许", b.has("write", null, PermissionRule.Behavior.ALLOW));
        assertFalse("项目规则库自己不会被会话规则污染", project.has("write", null, PermissionRule.Behavior.ALLOW));
        assertTrue("项目规则两边都看得到", a.has("bash", null, PermissionRule.Behavior.DENY));
        assertTrue(b.has("bash", null, PermissionRule.Behavior.DENY));
        assertEquals(2, a.size());
        assertEquals(1, b.size());
        assertEquals(1, project.size());
    }

    @Test public void aViewFollowsARebuiltProjectStoreAndKeepsItsOwnRules() {
        RuleStore first = new RuleStore();
        RuleStore a = first.sessionView();
        a.sessionAllow("Write", null);
        RuleStore rebuilt = new RuleStore();
        rebuilt.addRule(rule(PermissionRule.Behavior.DENY, "Git", PermissionRule.Source.PROJECT));
        a.follow(rebuilt);

        assertTrue("上级换成了重建后的规则库", a.has("git", null, PermissionRule.Behavior.DENY));
        assertTrue("自己的临时规则还在", a.has("write", null, PermissionRule.Behavior.ALLOW));
    }

    @Test public void denyWinsAcrossTheTwoLayers() {
        RuleStore project = new RuleStore();
        project.addRule(rule(PermissionRule.Behavior.ALLOW, "Write", PermissionRule.Source.PROJECT));
        RuleStore a = project.sessionView();
        a.sessionDeny("Write", null);
        assertTrue("项目放行、本会话拒绝：拒绝先于放行被查到", a.has("write", null, PermissionRule.Behavior.DENY));

        RuleStore strict = new RuleStore();
        strict.addRule(rule(PermissionRule.Behavior.DENY, "Write", PermissionRule.Source.PROJECT));
        RuleStore c = strict.sessionView();
        c.sessionAllow("Write", null);
        assertTrue("项目拒绝不会被会话的临时允许盖掉", c.has("write", null, PermissionRule.Behavior.DENY));
    }

    @Test public void managedOnlyDropsSessionRulesInViewsToo() throws Exception {
        Path policy = tmp.newFolder("policy").toPath().resolve("settings.json");
        Files.write(policy, "{\"permissions\":{\"managedOnly\":true,\"allow\":[\"Read\"]}}".getBytes(StandardCharsets.UTF_8));
        RuleStore project = new RuleStore().addSource(policy, PermissionRule.Source.POLICY);
        RuleStore a = project.sessionView();
        a.sessionAllow("Write", null);

        assertTrue("视图沿用上级的 managedOnly 声明", a.managedOnly());
        assertFalse("策略只认自己：临时规则失效", a.has("write", null, PermissionRule.Behavior.ALLOW));
        assertTrue(a.has("read", null, PermissionRule.Behavior.ALLOW));
    }

    @Test public void theSnapshotOfAViewListsSessionRulesFirstThenTheProjectOnes() {
        RuleStore project = new RuleStore();
        project.addRule(rule(PermissionRule.Behavior.ALLOW, "Read", PermissionRule.Source.PROJECT));
        RuleStore a = project.sessionView();
        a.sessionAllow("Write", null);

        List<PermissionRule> snapshot = a.snapshot();
        assertEquals(2, snapshot.size());
        assertEquals(PermissionRule.Source.SESSION, snapshot.get(0).source);
        assertEquals("Write", snapshot.get(0).toolName);
        assertEquals(PermissionRule.Source.PROJECT, snapshot.get(1).source);
        assertEquals("项目规则库的快照只有自己的", 1, project.snapshot().size());
    }
}
