package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class ConfirmGateTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private com.minion.core.config.Config config;

    private ConfirmGate gate(ConfirmUi ui) throws Exception {
        Path work = tmp.getRoot().toPath();
        return new ConfirmGate(config, ui);
    }

    private com.minion.core.tools.Tool writeTool() {
        return new com.minion.core.tools.WriteTool(
                new com.minion.core.tools.Workspace(tmp.getRoot().getAbsolutePath()));
    }

    private com.minion.core.tools.Tool readTool() {
        return new com.minion.core.tools.ReadTool(
                new com.minion.core.tools.Workspace(tmp.getRoot().getAbsolutePath()));
    }

    private JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    @org.junit.Before
    public void setup() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        // T9 语义：WriteTool.isHighRisk 仅当目标文件已存在（覆盖）为真；
        // 预建 a.txt / b.txt 使测试中的写操作成为真实高危覆盖写，门才会询问
        Files.write(tmp.getRoot().toPath().resolve("a.txt"),
                "x".getBytes(StandardCharsets.UTF_8));
        Files.write(tmp.getRoot().toPath().resolve("b.txt"),
                "x".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void skipFlag_bypassesAsk_onlyInLegacyEngine() throws Exception {
        Files.write(java.nio.file.Paths.get(config.externalFile().toString()),
                "permission.engine.v2=false\nconfirm.skip=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        assertTrue(g.check(writeTool(), args("{\"path\":\"a.txt\"}")));
        assertTrue(ui.asked.isEmpty());
    }

    /** v2 管线不认 confirm.skip 全局旁路（安全收紧，v2.4 §4.1）：高危写入仍需交互 */
    @Test
    public void skipFlag_doesNotBypassInV2() throws Exception {
        Files.write(java.nio.file.Paths.get(config.externalFile().toString()),
                "confirm.skip=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate g = gate(ui);
        assertFalse(g.check(writeTool(), args("{\"path\":\"a.txt\"}")));
        assertFalse(ui.asked.isEmpty());
    }

    @Test
    public void approve_reject_whitelist() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g = gate(ui);
        assertTrue(g.check(writeTool(), args("{\"path\":\"a.txt\"}")));
        assertEquals(1, ui.asked.size());
        assertTrue(ui.asked.get(0).contains("Write"));
        // ⚠ 在 mintty 默认字体链中渲染为 ?，确认提示用 ASCII 的 !
        assertTrue(ui.asked.get(0).startsWith("! 高危操作 "));

        FakeConfirmUi ui2 = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        assertFalse(gate(ui2).check(writeTool(), args("{\"path\":\"a.txt\"}")));
    }

    @Test
    public void applyPatchTargetsAreResolvedAndSensitivePathsStillAskInWorkspaceWrite() throws Exception {
        com.minion.core.tools.Tool patchTool=new com.minion.core.tools.Tool(){
            public String name(){return "ApplyPatch";}
            public String description(){return "fixture";}
            public JsonObject schema(){return new JsonObject();}
            public boolean isHighRisk(JsonObject args){return true;}
            public com.minion.core.tools.ToolResult execute(JsonObject args){return com.minion.core.tools.ToolResult.success("ok");}
        };
        FakeConfirmUi ui=new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g=new ConfirmGate(config,ui);
        g.setWorkspaceRoot(tmp.getRoot().toPath());
        assertTrue(g.setSessionPermissionMode("workspace-write"));
        JsonObject safe=args("{\"patch\":\"*** Begin Patch\\n*** Update File: safe.txt\\n@@\\n-old\\n+new\\n*** End Patch\"}");
        assertTrue(g.check(patchTool,safe));
        assertTrue("工作区内 ApplyPatch 在 workspace-write 下不应被误拒",ui.asked.isEmpty());
        JsonObject sensitive=args("{\"patch\":\"*** Begin Patch\\n*** Update File: .minion/settings.json\\n@@\\n-old\\n+new\\n*** End Patch\"}");
        assertTrue(g.check(patchTool,sensitive));
        assertEquals("敏感路径仍必须询问一次",1,ui.asked.size());
    }

    @Test
    public void workspaceWriteDoesNotTurnCommandOrMcpPathArgumentIntoFileEditApproval() throws Exception {
        FakeConfirmUi ui=new FakeConfirmUi(ConfirmUi.Decision.REJECT,ConfirmUi.Decision.REJECT);
        ConfirmGate g=new ConfirmGate(config,ui);
        g.setWorkspaceRoot(tmp.getRoot().toPath());
        assertTrue(g.setSessionPermissionMode("workspace-write"));
        assertFalse("Bash 的 path 参数不能触发 acceptEdits 自动放行",
                g.check(bashTool(),args("{\"command\":\"rm -rf x\",\"path\":\"a.txt\"}")));
        assertFalse("MCP 的 path 参数不能触发 acceptEdits 自动放行",
                g.check(mcpTool("search","playwright",true),
                        args("{\"path\":\"a.txt\",\"query\":\"x\"}")));
        assertEquals(2,ui.asked.size());
    }

    /** ApplyPatch 一次改多个文件：针对其中一个目录的 deny 规则，不能因为补丁把无害文件排在首位就被绕过
     *  （2026-12-01 审查：路径规则以前只对第一个目标求值） */
    @Test
    public void pathRulesApplyToEveryTargetOfAMultiFilePatch() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g = new ConfirmGate(config, ui);
        g.setWorkspaceRoot(tmp.getRoot().toPath());
        assertTrue(g.setSessionPermissionMode("default"));   // 默认模式：工作区内的高危写入也要询问，便于区分“规则放行”和“询问”
        JsonObject deny = new JsonObject();
        deny.addProperty("behavior", "deny"); deny.addProperty("tool", "ApplyPatch"); deny.addProperty("pattern", "secret/**");
        com.google.gson.JsonArray rules = new com.google.gson.JsonArray(); rules.add(deny);
        g.applySessionPermissionUpdates(rules);

        JsonObject mixed = args("{\"patch\":\"*** Begin Patch\\n*** Update File: a.txt\\n@@\\n-x\\n+y\\n"
                + "*** Update File: secret/k.txt\\n@@\\n-x\\n+y\\n*** End Patch\"}");
        assertFalse("任一目标命中 deny 就整体拒绝", g.check(patchTool(), mixed));
        assertTrue("被 deny 的调用不询问", ui.asked.isEmpty());

        JsonObject safe = args("{\"patch\":\"*** Begin Patch\\n*** Update File: a.txt\\n@@\\n-x\\n+y\\n*** End Patch\"}");
        assertTrue(g.check(patchTool(), safe));
        assertEquals("只改无害文件时照常询问一次", 1, ui.asked.size());
    }

    /** 放行规则只覆盖一个目录时，同时改到目录外的补丁不能被整体放行 */
    @Test
    public void anAllowRuleForOneDirectoryDoesNotCoverAReachingBeyondIt() throws Exception {
        Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT, ConfirmUi.Decision.REJECT, ConfirmUi.Decision.REJECT);
        ConfirmGate g = new ConfirmGate(config, ui);
        g.setWorkspaceRoot(tmp.getRoot().toPath());
        assertTrue(g.setSessionPermissionMode("default"));
        JsonObject allow = new JsonObject();
        allow.addProperty("behavior", "allow"); allow.addProperty("tool", "ApplyPatch"); allow.addProperty("pattern", "src/*");
        com.google.gson.JsonArray rules = new com.google.gson.JsonArray(); rules.add(allow);
        g.applySessionPermissionUpdates(rules);
        assertTrue("只改 src 下的文件：规则放行", g.check(patchTool(), patchArgs(patch("src/A.java"))));
        assertTrue(ui.asked.isEmpty());
        assertFalse("改到 src 之外：规则覆盖不到，必须询问（这里拒绝）",
                g.check(patchTool(), patchArgs(patch("src/A.java", "b.txt"))));
        assertEquals(1, ui.asked.size());
        assertFalse("顺序反过来也一样：改到 src 之外的文件必须询问（拒绝）",
                g.check(patchTool(), patchArgs(patch("b.txt", "src/A.java"))));
        assertEquals(2, ui.asked.size());
    }

    /** 构造一份改动多个文件的补丁（真正的换行；不经 JSON 字符串转义） */
    private static String patch(String... files) {
        StringBuilder patch = new StringBuilder("*** Begin Patch\n");
        for (String file : files) patch.append("*** Update File: ").append(file).append("\n@@\n-x\n+y\n");
        return patch.append("*** End Patch").toString();
    }

    private static JsonObject patchArgs(String patch) {
        JsonObject args = new JsonObject(); args.addProperty("patch", patch); return args;
    }

    private com.minion.core.tools.Tool patchTool() {
        return new com.minion.core.tools.Tool() {
            public String name() { return "ApplyPatch"; }
            public String description() { return "fixture"; }
            public JsonObject schema() { return new JsonObject(); }
            public boolean isHighRisk(JsonObject args) { return true; }
            public com.minion.core.tools.ToolResult execute(JsonObject args) { return com.minion.core.tools.ToolResult.success("ok"); }
        };
    }

    /** 确认卡开着（用户还没回答）的时候，别的线程上不需要用户回答的检查不能被卡住：
     *  后台子 Agent 与主循环共用同一个确认门，以前它们的每一次工具调用都排在“等用户”的那把锁后面 */
    @Test
    public void aPendingConfirmationDoesNotBlockChecksThatNeedNoAnswer() throws Exception {
        final java.util.concurrent.CountDownLatch asked = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch answer = new java.util.concurrent.CountDownLatch(1);
        ConfirmUi waiting = new ConfirmUi() {
            @Override public ConfirmUi.Decision ask(String message) {
                asked.countDown();
                try { answer.await(15, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return ConfirmUi.Decision.REJECT;
            }
        };
        final ConfirmGate g = new ConfirmGate(config, waiting);
        final java.util.concurrent.atomic.AtomicBoolean readAllowed = new java.util.concurrent.atomic.AtomicBoolean();
        Thread foreground = new Thread(() -> g.check(writeTool(), args("{\"path\":\"a.txt\"}")), "gate-foreground");   // 高危覆盖写 → 询问 → 等用户
        Thread background = new Thread(() -> readAllowed.set(g.check(readTool(), args("{\"path\":\"a.txt\",\"limit\":5}"))), "gate-background");
        try {
            foreground.start();
            assertTrue("前台应进入询问", asked.await(5, java.util.concurrent.TimeUnit.SECONDS));
            background.start();
            background.join(3000);
            assertFalse("不需要用户回答的检查被等用户的锁卡住了", background.isAlive());
            assertTrue(readAllowed.get());
        } finally {
            answer.countDown();
            foreground.join(15000); background.join(15000);
        }
    }

    @Test
    public void whitelistWrite_persistsToExternalConfig() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE_WHITELIST);
        ConfirmGate g = gate(ui);
        assertTrue(g.check(writeTool(), args("{\"path\":\"a.txt\"}")));
        assertTrue(config.whitelistTools().contains("write"));
        // 重新加载后仍生效
        com.minion.core.config.Config reloaded =
                com.minion.core.config.Config.load(tmp.getRoot().toPath());
        assertTrue(reloaded.whitelistTools().contains("write"));
    }

    @Test
    public void whitelistedTool_noAsk() throws Exception {
        config.appendWhitelist("confirm.whitelist.tools", "write");
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        assertTrue(g.check(writeTool(), args("{\"path\":\"a.txt\"}")));
        assertTrue(ui.asked.isEmpty());
    }

    @Test
    public void whitelistedCommand_noAsk() throws Exception {
        config.appendWhitelist("confirm.whitelist.commands", "rm");
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        assertTrue(g.check(new com.minion.core.tools.BashTool(
                        new com.minion.core.tools.Workspace(tmp.getRoot().getAbsolutePath())),
                args("{\"command\":\"rm -rf x\"}")));
        assertTrue(ui.asked.isEmpty());
    }

    /** 2026-12-10 审计 P1 #25：团队成员的 Bash 外面包了一层角色口径，不是 BashTool 的实例。门按名字也认它是 Bash——
     *  按命令写的规则才匹配得上，确认卡上也才看得到要批准的是哪条命令 */
    @Test
    public void aWrappedToolStillCalledBashIsTreatedAsBashByCommandRules() throws Exception {
        Path settings = tmp.getRoot().toPath().resolve("settings.json");
        Files.write(settings, "{\"permissions\":{\"deny\":[\"Bash(git push:*)\"]}}".getBytes(StandardCharsets.UTF_8));
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        g.setProjectSettings(settings, tmp.getRoot().toPath().resolve("settings.local.json"));
        com.minion.core.tools.Tool wrapped = new com.minion.core.tools.Tool() {
            @Override public String name() { return "Bash"; }
            @Override public String description() { return "团队成员的 Bash"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public com.minion.core.tools.ToolResult execute(JsonObject args) { return com.minion.core.tools.ToolResult.success("ran"); }
        };
        assertFalse("项目里按命令写的 deny 管得到它", g.check(wrapped, args("{\"command\":\"git push origin main\"}")));
        assertTrue("规则拒绝的不问用户", ui.asked.isEmpty());
        assertTrue(g.check(wrapped, args("{\"command\":\"git status\"}")));
        assertEquals("规则没拦的照常问一次", 1, ui.asked.size());
        assertTrue("问的文案带上命令，而不是只有一个工具名: " + ui.asked.get(0), ui.asked.get(0).contains("git status"));
    }

    /** 2026-12-10 审计 P1 #27：「允许并写规则」带的是用户编辑的规则文本。界面上的那份文本是所有对话共用的，
     *  必须还在询问锁里就读出来——放了锁再读，中间可能已经排进别的对话的询问，读到的是别人卡上的文字 */
    @Test
    public void theEditedRuleIsReadWhileTheAskLockIsStillHeld() throws Exception {
        final ConfirmGate[] holder = new ConfirmGate[1];
        final StringBuilder log = new StringBuilder();
        ConfirmUi ui = new ConfirmUi() {
            @Override public Decision ask(String message) { return Decision.APPROVE_WHITELIST; }
            @Override public Decision askDetailed(PermissionExplainer.Explanation ex, String message) {
                log.append(holder[0].askLockHeldByCurrentThread() ? "ask[locked];" : "ask[unlocked];");
                return Decision.APPROVE_WHITELIST;
            }
            @Override public String editedRule() {
                log.append(holder[0].askLockHeldByCurrentThread() ? "edited[locked];" : "edited[unlocked];");
                return "Bash(git:*)";
            }
        };
        holder[0] = gate(ui);
        holder[0].setWorkspaceRoot(tmp.getRoot().toPath());
        assertTrue(holder[0].check(bashTool(), args("{\"command\":\"rm -rf build\"}")));
        assertTrue("询问和读编辑文本都发生在询问锁里: " + log, log.toString().equals("ask[locked];edited[locked];"));
    }

    // ---- 前缀规则（多词条目）：窄化危险命令，链式命令重新确认 ----

    private com.minion.core.tools.Tool bashTool() {
        return new com.minion.core.tools.BashTool(
                new com.minion.core.tools.Workspace(tmp.getRoot().getAbsolutePath()));
    }

    @Test
    public void prefixWhitelist_noAsk() throws Exception {
        config.appendWhitelist("confirm.whitelist.commands", "del /q");
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        assertTrue(g.check(bashTool(), args("{\"command\":\"del /q output\\\\*.tmp\"}")));
        assertTrue(ui.asked.isEmpty());
    }

    @Test
    public void prefixWhitelist_otherFlags_stillAsks() throws Exception {
        config.appendWhitelist("confirm.whitelist.commands", "del /q");
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate g = gate(ui);
        assertFalse(g.check(bashTool(), args("{\"command\":\"del /s x\"}")));
        assertEquals(1, ui.asked.size());
    }

    @Test
    public void prefixWhitelist_chainCommand_stillAsks() throws Exception {
        config.appendWhitelist("confirm.whitelist.commands", "del /q");
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate g = gate(ui);
        assertFalse(g.check(bashTool(), args("{\"command\":\"del /q x && rm -rf y\"}")));
        assertEquals(1, ui.asked.size());
    }

    @Test
    public void prefixWhitelist_legacyWordEntry_chainUnchanged() throws Exception {
        // V68 旧白名单对复合命令按首词放行（已知宽松点）——legacy 引擎下保持旧行为不收紧
        config.appendWhitelist("confirm.whitelist.commands", "del");
        Files.write(java.nio.file.Paths.get(config.externalFile().toString()),
                "permission.engine.v2=false\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        assertTrue(g.check(bashTool(), args("{\"command\":\"del /q x && rm -rf y\"}")));
        assertTrue(ui.asked.isEmpty());
    }

    /** v2.4 §4.1/§4.4 安全收紧：前缀规则不再放行复合命令（首段匹配≠整条安全），须逐子命令判定 */
    @Test
    public void prefixWhitelist_v2_chainCommandAsks() throws Exception {
        config.appendWhitelist("confirm.whitelist.commands", "del");
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate g = gate(ui);
        assertFalse(g.check(bashTool(), args("{\"command\":\"del /q x && rm -rf y\"}")));
        assertEquals(1, ui.asked.size());
    }

    @Test
    public void whitelistCommand_approveWhitelist_persistsAndBypasses() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE_WHITELIST);
        ConfirmGate g = gate(ui);
        com.minion.core.tools.BashTool bash =
                new com.minion.core.tools.BashTool(
                        new com.minion.core.tools.Workspace(tmp.getRoot().getAbsolutePath()));
        JsonObject danger = args("{\"command\":\"rm -rf x\"}");
        // W 键：确认危险命令并写入 confirm.whitelist.commands（外部文件落盘）
        assertTrue(g.check(bash, danger));
        String file = new String(Files.readAllBytes(config.externalFile()), StandardCharsets.UTF_8);
        assertTrue(file.contains("confirm.whitelist.commands=rm"));
        com.minion.core.config.Config reloaded =
                com.minion.core.config.Config.load(tmp.getRoot().toPath());
        assertTrue(reloaded.whitelistCommands().contains("rm"));
        // 同类危险命令下次直接放行，不再询问
        assertTrue(g.check(bash, danger));
        assertEquals(1, ui.asked.size());
    }

    @Test
    public void approveSession_bypassesRest() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(
                ConfirmUi.Decision.APPROVE_SESSION, ConfirmUi.Decision.REJECT);
        ConfirmGate g = gate(ui);
        assertTrue(g.check(writeTool(), args("{\"path\":\"a.txt\"}")));
        // 第二个本来会 REJECT，但会话已放行
        assertTrue(g.check(writeTool(), args("{\"path\":\"b.txt\"}")));
        assertEquals(1, ui.asked.size());
    }

    @Test
    public void readOutside_switchOn_skipsAsk() throws Exception {
        Files.write(java.nio.file.Paths.get(config.externalFile().toString()),
                "\npaths.read.allowOutside=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        assertTrue(g.checkReadOutside(readTool(), args("{\"path\":\"D:/x.txt\"}"), "D:/x.txt"));
        assertTrue(ui.asked.isEmpty());
    }

    @Test
    public void readOutside_approveReject() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g = gate(ui);
        assertTrue(g.checkReadOutside(readTool(), args("{\"path\":\"D:/x.txt\"}"), "D:/x.txt"));
        assertEquals(1, ui.asked.size());
        assertTrue(ui.asked.get(0).startsWith("! 越界读取 "));
        assertTrue(ui.asked.get(0).contains("D:/x.txt"));

        assertFalse(gate(new FakeConfirmUi(ConfirmUi.Decision.REJECT))
                .checkReadOutside(readTool(), args("{\"path\":\"D:/x.txt\"}"), "D:/x.txt"));
    }

    @Test
    public void readOutside_approveSession_bypassesHighRiskAndReads() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE_SESSION);
        ConfirmGate g = gate(ui);
        assertTrue(g.checkReadOutside(readTool(), args("{\"path\":\"D:/x.txt\"}"), "D:/x.txt"));
        // 会话放行后：高危操作与越界读均不再弹窗（与既有 sessionBypass 全局语义一致）
        assertTrue(g.check(writeTool(), args("{\"path\":\"a.txt\"}")));
        assertTrue(g.checkReadOutside(readTool(), args("{\"path\":\"D:/y.txt\"}"), "D:/y.txt"));
        assertEquals(1, ui.asked.size());
    }

    @Test
    public void readOutside_approveWhitelist_isSessionBypassNotPersisted() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE_WHITELIST);
        ConfirmGate g = gate(ui);
        assertTrue(g.checkReadOutside(readTool(), args("{\"path\":\"D:/x.txt\"}"), "D:/x.txt"));
        assertTrue(g.checkReadOutside(readTool(), args("{\"path\":\"D:/y.txt\"}"), "D:/y.txt"));
        assertEquals(1, ui.asked.size()); // W 按会话放行，不落持久化白名单
        assertFalse(config.whitelistTools().contains("read"));
    }

    // ---- 越界写审批（截图等输出类工具）----

    @Test
    public void writeOutside_approveReject() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g = gate(ui);
        assertTrue(g.checkWriteOutside(writeTool(), args("{\"path\":\"D:/x.png\"}"), "D:/x.png"));
        assertEquals(1, ui.asked.size());
        assertTrue(ui.asked.get(0).startsWith("! 越界写入 "));
        assertTrue(ui.asked.get(0).contains("D:/x.png"));

        assertFalse(gate(new FakeConfirmUi(ConfirmUi.Decision.REJECT))
                .checkWriteOutside(writeTool(), args("{\"path\":\"D:/x.png\"}"), "D:/x.png"));
    }

    @Test
    public void writeOutside_approveSession_bypassesRest() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE_SESSION);
        ConfirmGate g = gate(ui);
        assertTrue(g.checkWriteOutside(writeTool(), args("{\"path\":\"D:/x.png\"}"), "D:/x.png"));
        assertTrue(g.checkWriteOutside(writeTool(), args("{\"path\":\"D:/y.png\"}"), "D:/y.png"));
        assertEquals(1, ui.asked.size()); // 会话放行后不再弹窗
    }

    @Test
    public void writeOutside_switchOn_skipsAsk() throws Exception {
        Files.write(java.nio.file.Paths.get(config.externalFile().toString()),
                "\npaths.read.allowOutside=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi();
        ConfirmGate g = gate(ui);
        assertTrue(g.checkWriteOutside(writeTool(), args("{\"path\":\"D:/x.png\"}"), "D:/x.png"));
        assertTrue(ui.asked.isEmpty());
    }

    // ---- 空间外写（checkEscapeWrite）：关=直接拒绝；开=跳过/白名单/弹框链 ----

    /** 追加键值对到外部配置并重载（键=值成对传入；先 Config.load 保证文件存在） */
    private ConfirmGate gateWith(ConfirmUi ui, String... kv) throws Exception {
        java.nio.file.Path root = tmp.getRoot().toPath();
        com.minion.core.config.Config.load(root);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            sb.append('\n').append(kv[i]).append('=').append(kv[i + 1]);
        }
        Files.write(root.resolve("config.properties"), sb.toString().getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        config = com.minion.core.config.Config.load(root);
        return new ConfirmGate(config, ui);
    }

    @Test
    public void escapeWrite_switchOff_rejects_evenIfSkipOn() throws Exception {
        ConfirmGate g = gateWith(new FakeConfirmUi(ConfirmUi.Decision.REJECT),
                "paths.write.allowOutside", "false", "confirm.skip", "true");
        assertFalse("开关关应直接拒绝（跳过开关不生效）",
                g.checkEscapeWrite(writeTool(), args("{}"), "/tmp/x.txt"));
    }

    @Test
    public void escapeWrite_switchOn_skip_allows() throws Exception {
        ConfirmGate g = gateWith(new FakeConfirmUi(ConfirmUi.Decision.REJECT),
                "paths.write.allowOutside", "true", "confirm.skip", "true");
        assertTrue("确认跳过应放行且不弹框", g.checkEscapeWrite(writeTool(), args("{}"), "/tmp/x.txt"));
    }

    @Test
    public void escapeWrite_switchOn_whitelisted_allows() throws Exception {
        ConfirmGate g = gateWith(new FakeConfirmUi(ConfirmUi.Decision.REJECT),
                "paths.write.allowOutside", "true", "confirm.whitelist.tools", "Write");
        assertTrue("工具白名单应放行且不弹框", g.checkEscapeWrite(writeTool(), args("{}"), "/tmp/x.txt"));
    }

    @Test
    public void escapeWrite_switchOn_confirmApprove_allows() throws Exception {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g = gateWith(ui, "paths.write.allowOutside", "true");
        assertTrue(g.checkEscapeWrite(writeTool(), args("{}"), "/tmp/x.txt"));
        assertEquals(1, ui.asked.size());
        assertTrue("弹框文案应含越界写入: " + ui.asked.get(0), ui.asked.get(0).contains("越界写入"));
    }

    @Test
    public void escapeWrite_switchOn_confirmReject_rejects() throws Exception {
        ConfirmGate g = gateWith(new FakeConfirmUi(ConfirmUi.Decision.REJECT), "paths.write.allowOutside", "true");
        assertFalse("N 拒绝应返回 false", g.checkEscapeWrite(writeTool(), args("{}"), "/tmp/x.txt"));
    }

    @Test
    public void escapeWrite_switchOn_sessionApprove_allows() throws Exception {
        ConfirmGate g = gateWith(new FakeConfirmUi(ConfirmUi.Decision.APPROVE_SESSION),
                "paths.write.allowOutside", "true");
        assertTrue("W 会话放行应返回 true", g.checkEscapeWrite(writeTool(), args("{}"), "/tmp/x.txt"));
    }
    // ==================== v2.4 §3.7 P0：MCP 工具确认缺口修复 ====================

    private com.minion.core.tools.mcp.McpProxyTool mcpTool(String toolName, String server, boolean confirmRequired) {
        return new com.minion.core.tools.mcp.McpProxyTool(null, server,
                new com.minion.core.mcp.McpToolInfo(toolName, "test mcp tool", new JsonObject()), confirmRequired);
    }

    /** MCP 默认高危：必须弹确认，用户拒绝则拒绝（V68 旧行为是静默执行，本测试锁定新语义） */
    @Test public void mcpToolRequiresConfirmationByDefault() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        assertFalse(gate(ui).check(mcpTool("search", "playwright", true), new JsonObject()));
        assertTrue(!ui.asked.isEmpty());
    }

    /** 用户放行一次后允许执行 */
    @Test public void mcpToolApprovedOnceExecutes() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        assertTrue(gate(ui).check(mcpTool("search", "playwright", true), new JsonObject()));
        assertTrue(!ui.asked.isEmpty());
    }

    /** 整 server 白名单键 mcp:<server> 放行，不弹窗 */
    @Test public void mcpServerWhitelistSkipsPrompt() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        config.set("confirm.whitelist.tools", "mcp:playwright");
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);  // 若仍弹窗会被拒
        assertTrue(gate(ui).check(mcpTool("search", "playwright", true), new JsonObject()));
        assertFalse(!ui.asked.isEmpty());
    }

    /** 单工具名白名单同样放行（复用既有机制），不弹窗 */
    @Test public void mcpSingleToolWhitelistSkipsPrompt() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        config.set("confirm.whitelist.tools", "search");
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        assertTrue(gate(ui).check(mcpTool("search", "playwright", true), new JsonObject()));
        assertFalse(!ui.asked.isEmpty());
    }

    /** 其他 server 的白名单键不放行本 server（隔离） */
    @Test public void mcpServerWhitelistDoesNotLeakAcrossServers() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        config.set("confirm.whitelist.tools", "mcp:other-server");
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        assertFalse(gate(ui).check(mcpTool("search", "playwright", true), new JsonObject()));
        assertTrue(!ui.asked.isEmpty());
    }

    /** read-only 权限模式下 MCP 高危直接拒绝（与其它高危工具一致） */
    @Test public void mcpToolDeniedInReadOnlyMode() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        config.set("permission.mode", "read-only");
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        assertFalse(gate(ui).check(mcpTool("search", "playwright", true), new JsonObject()));
        assertFalse(!ui.asked.isEmpty());
    }

    /** mcp.confirm.skip=true 应急回退：confirmRequired=false 构造，恢复 V68 永不确认行为 */
    @Test public void mcpConfirmSkipFallbackRestoresLegacyBehavior() throws Exception {
        config = com.minion.core.config.Config.load(tmp.getRoot().toPath());
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        assertTrue(gate(ui).check(mcpTool("search", "playwright", false), new JsonObject()));
        assertFalse(!ui.asked.isEmpty());
    }

    /** serverWhitelistKey 键格式 */
    @Test public void mcpServerWhitelistKeyFormat() {
        assertEquals("mcp:playwright", mcpTool("search", "playwright", true).serverWhitelistKey());
    }
}
