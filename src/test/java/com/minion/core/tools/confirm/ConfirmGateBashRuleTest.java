package com.minion.core.tools.confirm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

import static org.junit.Assert.*;

/**
 * 2026-12-10 复核 P0（DangerousCommands.effectiveToken 引入的零确认绕过）及同族问题。
 *
 * <p>旧引擎（permission.engine.v2=false）的白名单走 {@link CommandWhitelist}，口径见 CommandWhitelistWrapperTest。
 * 这里测的是门的两条路径：
 * <ul>
 *   <li>默认引擎（v2）的放行规则 {@code Bash(首词:*)}：以前按原命令全文的字符串前缀匹配，
 *       规则 {@code Bash(env:*)} 放行 {@code env X=1 rm -rf /}，规则 {@code Bash(git:*)} 放行 {@code git status $(calc)}；</li>
 *   <li>后台子 Agent 的非交互路径（只拦带告警的命令）：包装换几种形式就没有告警。</li>
 * </ul>
 */
public class ConfirmGateBashRuleTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private com.minion.core.config.Config config;
    private com.minion.core.tools.Tool bash;

    @Before
    public void setup() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        bash = new com.minion.core.tools.BashTool(
                new com.minion.core.tools.Workspace(tmp.getRoot().getAbsolutePath()));
    }

    private JsonObject command(String text) {
        JsonObject args = new JsonObject();
        args.addProperty("command", text);
        return args;
    }

    /** 每次询问都拒绝。FakeConfirmUi 的决定是一次性的：队列空了以后默认批准，循环里连着问会混进「批准」 */
    private static final class RejectingUi extends FakeConfirmUi {
        @Override public Decision ask(String message) { asked.add(message); return Decision.REJECT; }
    }

    /** 规则写在项目 settings.json 里 */
    private ConfirmGate gate(ConfirmUi ui, String[] allow, String[] deny) throws Exception {
        return gate(ui, allow, deny, new String[0]);
    }

    private ConfirmGate gate(ConfirmUi ui, String[] allow, String[] deny, String[] ask) throws Exception {
        JsonObject permissions = new JsonObject();
        permissions.add("allow", rules(allow));
        if (deny.length > 0) permissions.add("deny", rules(deny));
        if (ask.length > 0) permissions.add("ask", rules(ask));
        JsonObject settings = new JsonObject();
        settings.add("permissions", permissions);
        Path file = tmp.getRoot().toPath().resolve("settings.json");
        Files.write(file, settings.toString().getBytes(StandardCharsets.UTF_8));
        ConfirmGate g = new ConfirmGate(config, ui);
        g.setProjectSettings(file, tmp.getRoot().toPath().resolve("settings.local.json"));
        return g;
    }

    private ConfirmGate gate(ConfirmUi ui, String... allow) throws Exception {
        return gate(ui, allow, new String[0]);
    }

    private static JsonArray rules(String[] list) {
        JsonArray array = new JsonArray();
        for (String rule : list) array.add(rule);
        return array;
    }

    // ==================== 默认引擎（v2）：放行规则按真正要执行的命令认 ====================

    /** 用户对任意一条 env … 点过「允许并写规则」就会存下 Bash(env:*)（确认卡上建议的规则是命令的首词）。
     *  以前它把所有被 env 包住的命令都放行了，包括黑名单里的 */
    @Test
    public void anAllowRuleNamedAfterAWrapperDoesNotCoverTheWrappedCommand() throws Exception {
        FakeConfirmUi ui = new RejectingUi();
        ConfirmGate g = gate(ui, "Bash(env:*)", "Bash(command:*)", "Bash(nice:*)", "Bash(timeout:*)");
        for (String wrapped : new String[]{"env X=1 rm -rf /", "env X=/a/mvn rm -rf /", "command git push",
                "nice -n 10 rm -rf x", "timeout 5 rm -rf x", "env a-b=1 rm -rf x"})
            assertFalse(wrapped, g.check(bash, command(wrapped)));
        assertEquals("每条都要问一次", 6, ui.asked.size());

        // 规则写的是真正要执行的命令：照常放行（和旧引擎的白名单同口径）
        FakeConfirmUi quiet = new RejectingUi();
        ConfirmGate byTarget = gate(quiet, "Bash(mvn:*)", "Bash(rm:*)");
        for (String covered : new String[]{"env X=1 mvn clean", "env a-b=1 rm -rf x", "FOO=1 rm -rf x",
                "timeout 5 rm -rf x", "mvn clean package", "rm -rf x"})
            assertTrue(covered, byTarget.check(bash, command(covered)));
        assertTrue(quiet.asked.toString(), quiet.asked.isEmpty());
    }

    /** 前缀规则只排除了 && ; | 和换行：git status $(calc)、mvn test > 任意文件 也被 Bash(git:*) / Bash(mvn:*) 放行 */
    @Test
    public void allowRulesDoNotCoverCommandsWithSubstitutionOrFileRedirects() throws Exception {
        FakeConfirmUi ui = new RejectingUi();
        ConfirmGate g = gate(ui, "Bash(git:*)", "Bash(mvn:*)", "Bash(git status)", "Bash(echo:*)");
        String[] notCovered = {
                "git status $(calc)", "git status `calc`", "git status <(calc)", "git status > out.txt",
                "git status >> out.txt", "git status &> out.txt", "mvn clean package > build.log", "mvn -q test 2> err.log",
                "mvn test $OPTS", "git commit -m \"$(calc)\"", "mvn test >NUL.txt", "echo pwned > .bashrc",
                "git status; calc", "env X=1 git status > out.txt"};
        for (String command : notCovered)
            assertFalse(command + " 不该被放行规则放行", g.check(bash, command(command)));
        assertEquals(ui.asked.toString(), notCovered.length, ui.asked.size());

        // 精确写下的规则、描述符复制和丢进黑洞的输出照常；引号里的 > 是数据
        FakeConfirmUi quiet = new RejectingUi();
        ConfirmGate fine = gate(quiet, "Bash(git:*)", "Bash(mvn:*)", "Bash(echo:*)");
        for (String command : new String[] {
                "git status", "git commit -m \"fix: a > c\"", "git log --grep=\"a && b\" -n 3", "git status --porcelain",
                "mvn test 2>&1", "mvn -q test > /dev/null 2>&1", "mvn -q test >nul 2>&1", "mvn -q test > NUL", "echo pwned"})
            assertTrue(command, fine.check(bash, command(command)));
        assertTrue(quiet.asked.toString(), quiet.asked.isEmpty());
    }

    /** 看不清包装里是什么（env -S "…"、剥到底还是包装）：内容级放行规则一律不生效 */
    @Test
    public void anUnreadableWrapperIsNotCoveredByContentAllowRules() throws Exception {
        FakeConfirmUi ui = new RejectingUi();
        ConfirmGate g = gate(ui, "Bash(env:*)", "Bash(rm:*)");
        assertFalse(g.check(bash, command("env -S \"rm -rf x\"")));
        assertFalse(g.check(bash, command("env A=1 env B=2 env C=3 env D=4 env E=5 rm -rf x")));
        assertEquals(2, ui.asked.size());
    }

    /** 拒绝规则两种写法都管：按原命令写的、按真正要执行的命令写的 */
    @Test
    public void denyRulesAreCheckedAgainstBothForms() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g = gate(ui, new String[]{"Bash(env:*)", "Bash(mvn:*)"},
                new String[]{"Bash(rm:*)", "Bash(env X=1 git:*)"});
        assertFalse("被 env 包住的 rm 按真正要执行的命令判", g.check(bash, command("env X=1 rm -rf x")));
        assertFalse("按原命令全文写的拒绝规则也管用", g.check(bash, command("env X=1 git push")));
        assertTrue("拒绝规则没拦的照常由放行规则放行", g.check(bash, command("env X=1 mvn clean")));
        assertTrue("规则拒绝的不问用户", ui.asked.isEmpty());
    }

    /** 整工具放行和 bypass 是用户明确的信任，不受影响 */
    @Test
    public void wholeToolAllowAndBypassAreNotAffected() throws Exception {
        FakeConfirmUi quiet = new RejectingUi();
        ConfirmGate whole = gate(quiet, "Bash");
        assertTrue(whole.check(bash, command("env X=1 rm -rf /")));
        assertTrue(whole.check(bash, command("git status $(calc)")));
        assertTrue(quiet.asked.isEmpty());
        FakeConfirmUi ui = new RejectingUi();
        ConfirmGate bypass = gate(ui);
        assertTrue(bypass.setSessionPermissionMode("bypassPermissions"));
        assertTrue(bypass.check(bash, command("env X=1 rm -rf /")));
        assertTrue(ui.asked.isEmpty());
    }

    /** 确认卡上建议的规则按真正要执行的命令取：env X=1 mvn clean 建议 Bash(mvn:*)，
     *  建议 Bash(env:*) 的话存下来对被 env 包住的命令一条都不生效 */
    @Test
    public void theSuggestedRuleNamesTheCommandThatActuallyRuns() {
        com.minion.core.security.permission.PermissionEngine.Verdict ask =
                com.minion.core.security.permission.PermissionEngine.Verdict.allow(13, "x");
        assertEquals("Bash(mvn:*)", PermissionExplainer.explain(ask, bash, command("env X=1 mvn clean"), "env X=1 mvn clean").suggestedRule);
        assertEquals("Bash(git:*)", PermissionExplainer.explain(ask, bash, command("git status"), "git status").suggestedRule);
        assertEquals("mvn", BashRuleTarget.prefixWord("nice -n 10 mvn test"));
        assertEquals("env", BashRuleTarget.prefixWord("env -S \"rm -rf x\""));   // 看不清就退回原命令的首词
    }

    // ==================== 旧引擎（permission.engine.v2=false）====================

    /** 复核原文的那条路径：旧引擎 + 用户白名单里有 mvn */
    @Test
    public void legacyWhitelistWithMvnDoesNotLetAnAssignmentValueLaunderRm() throws Exception {
        Files.write(Paths.get(config.externalFile().toString()),
                "permission.engine.v2=false\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        config.appendWhitelist("confirm.whitelist.commands", "mvn");
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new RejectingUi();
        ConfirmGate g = new ConfirmGate(config, ui);
        assertFalse(g.check(bash, command("env X=/a/mvn rm -rf /")));
        assertEquals("必须问一次", 1, ui.asked.size());
        assertTrue("白名单里的 mvn 照常放行 mvn", g.check(bash, command("mvn clean package")));
        assertTrue("规则 mvn 也放行被 env 包住的 mvn", g.check(bash, command("env X=1 mvn clean")));
        assertEquals(1, ui.asked.size());
    }

    // ==================== dontAsk（headless --permission-mode dontAsk：问 = 拒）====================

    /** dontAsk 把第 13 步的默认询问收紧成 DENY@13。那不是哪条规则要拒，以前却在解包放行之前就返回了：
     *  配了 Bash(mvn:*)，env X=1 mvn test 在 dontAsk 下照样被拒，同一条命令在交互模式下是放行的 */
    @Test
    public void dontAskStillLetsAllowRulesCoverWrappedCommands() throws Exception {
        FakeConfirmUi ui = new RejectingUi();
        ConfirmGate g = gate(ui, "Bash(mvn:*)");
        assertTrue(g.setSessionPermissionMode("dontAsk"));
        for (String covered : new String[]{"env X=1 mvn test", "timeout 60 mvn test", "nice -n 10 mvn test",
                "FOO=1 mvn test", "mvn test"})
            assertTrue(covered, g.check(bash, command(covered)));
        // 没有规则说了算的照旧拒（默认询问在 dontAsk 下就是拒）
        for (String refused : new String[]{"env X=1 git push", "git push", "env X=1 mvn test > out.txt",
                "env -S \"mvn test\"", "mvn test $(calc)"})
            assertFalse(refused, g.check(bash, command(refused)));
        assertTrue("dontAsk 下不问用户", ui.asked.isEmpty());
    }

    /** dontAsk 下拒绝规则、询问规则照样先于解包放行：原命令全文的、去掉包装之后的那条都算 */
    @Test
    public void dontAskStillHonoursDenyAndAskRulesOnBothForms() throws Exception {
        FakeConfirmUi ui = new RejectingUi();
        ConfirmGate g = gate(ui, new String[]{"Bash(mvn:*)", "Bash(git:*)"},
                new String[]{"Bash(rm:*)", "Bash(env X=1 git:*)"}, new String[]{"Bash(mvn deploy:*)"});
        assertTrue(g.setSessionPermissionMode("dontAsk"));
        assertTrue("放行规则没被拒绝规则碰到的照常", g.check(bash, command("env X=1 mvn test")));
        assertTrue(g.check(bash, command("env Y=2 git status")));
        assertFalse("被 env 包住的 rm 按真正要执行的命令判", g.check(bash, command("env X=1 rm -rf x")));
        assertFalse("按原命令全文写的拒绝规则连放行规则都盖住", g.check(bash, command("env X=1 git status")));
        assertFalse("询问规则在 dontAsk 下就是拒", g.check(bash, command("mvn deploy")));
        assertFalse("去掉包装之后的那条撞上询问规则也是拒", g.check(bash, command("env X=1 mvn deploy")));
        assertTrue(ui.asked.isEmpty());
    }

    // ==================== 后台子 Agent（非交互：问 = 拒）====================

    /** 这些包装以前不带告警，在后台子 Agent 里零确认就执行了 */
    @Test
    public void backgroundSubAgentsRejectBlacklistCommandsBehindOtherWrapperForms() throws Exception {
        String[] blocked = {
                "env a-b=1 rm -rf x", "X=1 rm -rf x", "\"bash\" -c \"calc\"", "bash.exe -c \"calc\"",
                "nice -n 10 rm -rf x", "timeout 5 rm -rf x", "/usr/bin/env X=1 rm -rf x",
                "env A=1 env B=2 env C=3 env D=4 env E=5 rm -rf x",
                "rg --pre calc x", "git --git-dir=/tmp/fake status", "git -c core.fsmonitor=calc status",
                // 终审：带路径的 sed / rg / find / awk，和 sed 脚本的几种边角写法
                "/usr/bin/sed 'e calc' f", "/usr/bin/rg --pre calc x", "/usr/bin/find . -exec calc ;",
                "/usr/bin/awk 'BEGIN{system(\"calc\")}'",
                "sed -n 'ecalc' f", "sed -n 'w.bashrc' f", "sed -n '/HI/I e echo YES' f", "sed --ex='e calc' f",
                "sed -n '/a[/]b/,/c/ e echo X' f", "sed 's,a[/]b,X,e' f"};
        for (String bad : blocked) {
            FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
            ConfirmGate g = new ConfirmGate(config, ui);
            Boolean allowed = ConfirmGate.nonInteractive(() -> g.check(bash, command(bad)));
            assertFalse(bad, allowed);
            assertTrue(bad + " 拒绝必须在界面之外完成", ui.asked.isEmpty());
        }
        // 不带告警的命令照旧能跑（不然后台连 mvn test 都跑不了）
        for (String fine : new String[]{"env A=1 mvn test", "nice -n 10 mvn test", "timeout 5 mvn test",
                "mvn test", "git status", "rg pattern src", "env X=1 git status",
                "/usr/bin/sed -n '1,5p' f", "sed -n '/foo/Ip' f", "sed -n '/foo/i e echo is just text' f",
                "sed -e 's/a/b/' errors.log", "sed -n -e 'p' readme.txt", "sed -n '/x/=;p' f"}) {
            FakeConfirmUi ui = new RejectingUi();
            ConfirmGate g = new ConfirmGate(config, ui);
            assertTrue(fine, ConfirmGate.nonInteractive(() -> g.check(bash, command(fine))));
            assertTrue(fine, ui.asked.isEmpty());
        }
    }
}
