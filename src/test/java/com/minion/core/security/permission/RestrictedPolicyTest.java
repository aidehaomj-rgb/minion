package com.minion.core.security.permission;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 2026-12-17 审计：企业策略文件在、却读不了 → 受限模式。以前按空来源处理（注释里却写着 fail-closed）：
 * 企业写下的 deny / managedOnly 静默失效，用户点「允许」就能绕过。口径和 LockedKeys 一致——受管控的机器上策略坏了不等于没有策略。
 */
public class RestrictedPolicyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final PermissionEngine engine = new PermissionEngine();

    private Path settings(String folder, String body) throws Exception {
        Path file = tmp.newFolder(folder).toPath().resolve("settings.json");
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return file;
    }
    private static PermissionContext tool(PermissionContext.Mode mode, PermissionContext.ToolCheck check) {
        return new PermissionContext(mode, check, false, false, null, null, null);
    }
    /** 一份坏掉的企业策略：deny 还读得出半截，整个文件不是合法 JSON */
    private RuleStore corrupted() throws Exception {
        RuleStore store = new RuleStore();
        store.addSource(settings("policy", "{\"permissions\":{\"deny\":[\"Bash(git push*)\"],\"managedOnly\":true"),
                PermissionRule.Source.POLICY);
        return store;
    }
    private static PermissionRule rule(String spec, PermissionRule.Behavior behavior, PermissionRule.Source source) {
        return PermissionRule.parse(spec, behavior, source);
    }

    @Test public void aCorruptEnterprisePolicyPutsTheStoreIntoRestrictedMode() throws Exception {
        RuleStore store = corrupted();
        assertTrue(store.restricted());
        assertTrue("要能看出是哪份文件、什么问题: " + store.policyProblem(), store.policyProblem() != null && !store.policyProblem().isEmpty());
        assertEquals("坏掉的那一份整份不生效", 0, store.snapshot().size());
        assertFalse(store.has("bash", null, PermissionRule.Behavior.DENY));
        assertFalse("没读出来的 managedOnly 不算声明过", store.managedOnly());
    }

    @Test public void restrictedModeDeniesWhateverWouldBeAskedEvenUnderBypassOrAcceptEdits() throws Exception {
        RuleStore store = corrupted();
        for (PermissionContext.Mode mode : new PermissionContext.Mode[]{PermissionContext.Mode.DEFAULT,
                PermissionContext.Mode.BYPASS, PermissionContext.Mode.DONT_ASK})
            assertEquals(mode.name(), PermissionEngine.Verdict.Outcome.DENY,
                    engine.evaluate("Bash", "echo hi", store, tool(mode, PermissionContext.ToolCheck.PASSTHROUGH)).outcome);
        Path root = tmp.newFolder("ws").toPath();
        Path file = Files.write(root.resolve("a.txt"), "x".getBytes(StandardCharsets.UTF_8));
        PermissionEngine.Verdict edit = engine.evaluate("Edit", null, store,
                new PermissionContext(PermissionContext.Mode.ACCEPT_EDITS, PermissionContext.ToolCheck.PASSTHROUGH,
                        false, false, file, file, root));
        assertEquals("acceptEdits 不能替读不到的策略放行", PermissionEngine.Verdict.Outcome.DENY, edit.outcome);
        assertTrue(edit.reason, edit.reason.contains("受限模式") && edit.reason.contains("修好策略文件后恢复"));
        assertEquals("工具自检要询问的同样拒绝", PermissionEngine.Verdict.Outcome.DENY,
                engine.evaluate("Write", null, store, tool(PermissionContext.Mode.DEFAULT, PermissionContext.ToolCheck.ASK)).outcome);
        PermissionEngine.Verdict read = engine.evaluate("Read", null, store, tool(PermissionContext.Mode.BYPASS, PermissionContext.ToolCheck.ALLOW));
        assertTrue("只读工具照旧", read.allowed());
        assertEquals(10, read.step);
    }

    @Test public void restrictedModeIgnoresRulesFromEveryOtherSource() throws Exception {
        RuleStore store = corrupted();
        store.addRule(rule("Bash", PermissionRule.Behavior.ALLOW, PermissionRule.Source.USER));
        store.addSource(settings("user", "{\"permissions\":{\"allow\":[\"Read\",\"Bash\"],\"ask\":[\"WebFetch\"]}}"), PermissionRule.Source.USER);
        store.sessionAllow("Bash", null);
        assertEquals("用户 / 项目 / 本地 / 会话的规则一概不认", 0, store.snapshot().size());
        assertTrue(engine.evaluate("Bash", "echo hi", store, tool(PermissionContext.Mode.BYPASS, PermissionContext.ToolCheck.PASSTHROUGH)).denied());
    }

    /** 以前是边读边入表：deny 已经进了表、后面一处坏掉只告警——半份策略照样生效 */
    @Test public void aPolicyThatBreaksHalfwayIsNotAppliedHalfway() throws Exception {
        RuleStore store = new RuleStore();
        store.addSource(settings("half", "{\"permissions\":{\"deny\":[\"Bash\"],\"managedOnly\":{\"x\":1}}}"),
                PermissionRule.Source.POLICY);
        assertTrue("problem=" + store.policyProblem() + " size=" + store.snapshot().size(), store.restricted());
        assertEquals(0, store.snapshot().size());
        assertFalse(store.has("bash", null, PermissionRule.Behavior.DENY));
    }

    /** 字段类型写错也是坏了：以前悄悄跳过 / 当成 false——写成字符串的 deny、写成 "yes" 的 managedOnly 就这样没了 */
    @Test public void mistypedPolicyFieldsCountAsABrokenPolicy() throws Exception {
        String[] bodies = {
                "{\"permissions\":{\"deny\":\"Bash(git push*)\"}}",
                "{\"permissions\":{\"managedOnly\":\"yes\",\"deny\":[\"Bash\"]}}",
                "{\"permissions\":{\"deny\":[\"Bash\",42]}}",
                "{\"permissions\":[\"Bash\"]}",
                "{\"permissions\":{\"managedOnly\":null,\"deny\":[\"Bash\"]}}"};
        for (String body : bodies) {
            RuleStore store = new RuleStore();
            store.addSource(settings("typed" + Math.abs(body.hashCode()), body), PermissionRule.Source.POLICY);
            assertTrue(body, store.restricted());
            assertEquals(body, 0, store.snapshot().size());
        }
        // 同样的写法出在用户自己的文件里：照旧宽容（不是受限模式，那一段当没有）
        RuleStore user = new RuleStore();
        user.addSource(settings("user-typed", "{\"permissions\":{\"allow\":\"Bash\",\"deny\":[\"Read\",{\"x\":1}]}}"), PermissionRule.Source.USER);
        assertFalse(user.restricted());
        assertEquals("类型不对的 allow 当没有；deny 里不是字符串的元素跳过、字符串的照收", 1, user.snapshot().size());
    }

    @Test public void aBrokenUserFileIsStillJustAnEmptySource() throws Exception {
        RuleStore store = new RuleStore();
        store.addSource(settings("user-broken", "{\"permissions\":{\"allow\":[\"Bash\""), PermissionRule.Source.USER);
        assertFalse("用户自己的文件坏了不是受限模式", store.restricted());
        assertEquals(0, store.snapshot().size());
        assertEquals("少掉的放行规则只会让人多确认一次", PermissionEngine.Verdict.Outcome.ASK,
                engine.evaluate("Bash", "echo hi", store, PermissionContext.of(PermissionContext.Mode.DEFAULT)).outcome);
    }

    @Test public void anIntactPolicyBehavesAsBefore() throws Exception {
        RuleStore store = new RuleStore();
        store.addSource(settings("ok", "{\"permissions\":{\"managedOnly\":true,\"deny\":[\"Bash(git push*)\"],\"allow\":[\"Bash(git status)\"]}}"),
                PermissionRule.Source.POLICY);
        store.addRule(rule("Bash", PermissionRule.Behavior.ALLOW, PermissionRule.Source.USER));
        assertFalse(store.restricted());
        assertTrue(store.managedOnly());
        assertEquals("bypass 也越不过策略的 deny", PermissionEngine.Verdict.Outcome.DENY,
                engine.evaluate("Bash", "git push origin main", store, tool(PermissionContext.Mode.BYPASS, PermissionContext.ToolCheck.PASSTHROUGH)).outcome);
        assertEquals("managedOnly：用户级的整工具 allow 不认，照旧询问", PermissionEngine.Verdict.Outcome.ASK,
                engine.evaluate("Bash", "echo hi", store, PermissionContext.of(PermissionContext.Mode.DEFAULT)).outcome);
        assertTrue(engine.evaluate("Bash", "git status", store, PermissionContext.of(PermissionContext.Mode.DEFAULT)).allowed());
        assertTrue("bypass 在完好的策略下照旧起作用",
                engine.evaluate("Write", null, store, tool(PermissionContext.Mode.BYPASS, PermissionContext.ToolCheck.PASSTHROUGH)).allowed());
    }

    @Test public void theSessionViewInheritsRestrictedMode() throws Exception {
        RuleStore view = corrupted().sessionView();
        view.sessionAllow("Bash", null);
        assertTrue(view.restricted());
        assertNotNull(view.policyProblem());
        assertEquals(0, view.snapshot().size());
        assertTrue(engine.evaluate("Bash", "echo hi", view, tool(PermissionContext.Mode.BYPASS, PermissionContext.ToolCheck.PASSTHROUGH)).denied());
    }
}
