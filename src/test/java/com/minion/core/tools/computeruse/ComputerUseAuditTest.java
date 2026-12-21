package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.PermissionCheck;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 三批 C5：computeruse 审计 + 可选动作上限。默认 0=不限（旧行为不变）；
 * 设限第 N+1 次拒绝且不触达底层工具；审计条目（tool/action/参数/前台标题）可捕获；
 * 分类/校验/权限元数据全量委托（ConfirmGate 看到的仍是原工具）。
 */
public class ComputerUseAuditTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /**  distinctive 元数据的 fake 底层工具：验证包装器全量委托 */
    private static final class FakeTool implements Tool {
        int calls;
        RuntimeException toThrow;
        ToolResult result = ToolResult.success("ok");
        final JsonObject schema = new JsonObject();

        @Override public String name() { return "FakeAudited"; }
        @Override public String description() { return "fake"; }
        @Override public JsonObject schema() { return schema; }
        @Override public ToolResult execute(JsonObject args) {
            calls++;
            if (toThrow != null) throw toThrow;
            return result;
        }
        @Override public boolean isHighRisk(JsonObject args) { return true; }
        @Override public boolean isReadOnly(JsonObject args) { return true; }
        @Override public boolean isConcurrencySafe(JsonObject args) { return true; }
        @Override public boolean isDestructive(JsonObject args) { return false; }
        @Override public boolean isEnabled() { return false; }
        @Override public ValidationResult validateInput(JsonObject args) { return ValidationResult.invalid("fake-invalid"); }
        @Override public PermissionCheck checkPermissions(JsonObject args,
                com.minion.core.security.permission.PermissionContext ctx) { return PermissionCheck.deny("fake-deny"); }
        @Override public int maxResultSizeChars() { return 123; }
        @Override public String riskDetail(JsonObject args) { return "fake-risk"; }
    }

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    /** 默认 0=不限：多少次都放行，底层逐次执行（旧行为不变） */
    @Test
    public void defaultZeroUnlimited() throws Exception {
        ComputerUseConfig config = new ComputerUseConfig();
        assertEquals(0, config.maxActionsPerSessionSafe());
        FakeTool fake = new FakeTool();
        ComputerUseAuditor auditor = new ComputerUseAuditor(fake, config);
        for (int i = 0; i < 50; i++) assertTrue(auditor.execute(args("{\"action\":\"click\"}")).ok);
        assertEquals(50, fake.calls);
        config.maxActionsPerSession = -3;
        assertEquals("负数按不限处理", 0, config.maxActionsPerSessionSafe());
        assertTrue(auditor.execute(args("{\"action\":\"click\"}")).ok);
    }

    /** 设限 N：第 N+1 次可操作拒绝，且不触达底层工具 */
    @Test
    public void limitRejectsNPlus1WithoutExecuting() throws Exception {
        ComputerUseConfig config = new ComputerUseConfig();
        config.maxActionsPerSession = 2;
        FakeTool fake = new FakeTool();
        ComputerUseAuditor auditor = new ComputerUseAuditor(fake, config);
        assertTrue(auditor.execute(args("{\"action\":\"click\"}")).ok);
        assertTrue(auditor.execute(args("{\"action\":\"type\"}")).ok);
        ToolResult third = auditor.execute(args("{\"action\":\"click\"}"));
        assertFalse(third.ok);
        assertTrue("拒绝应可操作: " + third.output, third.output.contains("maxActionsPerSession"));
        assertTrue(third.output.contains("tools.json"));
        assertEquals("超限动作不得执行", 2, fake.calls);
    }

    /** 计数跨工具共享（Screen/Mouse/Keyboard… 合计） */
    @Test
    public void counterSharedAcrossTools() throws Exception {
        ComputerUseConfig config = new ComputerUseConfig();
        config.maxActionsPerSession = 3;
        FakeTool a = new FakeTool(), b = new FakeTool();
        ComputerUseAuditor wa = new ComputerUseAuditor(a, config);
        ComputerUseAuditor wb = new ComputerUseAuditor(b, config);
        assertTrue(wa.execute(args("{\"action\":\"screenshot\"}")).ok);
        assertTrue(wa.execute(args("{\"action\":\"diff\"}")).ok);
        assertTrue(wb.execute(args("{\"action\":\"click\"}")).ok);
        assertFalse("合计第 4 次应拒绝", wb.execute(args("{\"action\":\"type\"}")).ok);
        assertEquals(2, a.calls);
        assertEquals(1, b.calls);
    }

    /** 元数据全量委托：门禁/调度/截断层看到的仍是原工具 */
    @Test
    public void allMetadataDelegated() {
        FakeTool fake = new FakeTool();
        ComputerUseAuditor auditor = new ComputerUseAuditor(fake, new ComputerUseConfig());
        JsonObject a = args("{\"action\":\"click\"}");
        assertEquals("FakeAudited", auditor.name());
        assertEquals(fake.description(), auditor.description());
        assertSame(fake.schema(), auditor.schema());
        assertTrue(auditor.isHighRisk(a));
        assertTrue(auditor.isReadOnly(a));
        assertTrue(auditor.isConcurrencySafe(a));
        assertFalse(auditor.isDestructive(a));
        assertFalse(auditor.isEnabled());
        assertFalse(auditor.validateInput(a).ok);
        assertEquals(PermissionCheck.Outcome.DENY, auditor.checkPermissions(a, null).outcome);
        assertEquals(123, auditor.maxResultSizeChars());
        assertEquals("高危确认卡上的具体理由也要原样带过去", "fake-risk", auditor.riskDetail(a));
    }

    /** 假的 Screen / Mouse：只走会话的观察账本，不截屏、不点鼠标 */
    private static Tool fake(final String name, final ComputerUseSession session, final String[] latest) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "fake"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) {
                if ("Screen".equals(name)) {
                    latest[0] = session.observe(new java.awt.Rectangle(0, 0, 10, 10), 1.0).id;
                    return ToolResult.success("observationId=" + latest[0]);
                }
                return session.observation(latest[0]) != null ? ToolResult.success("clicked")
                        : ToolResult.error("缺少有效的 observationId，或该截图已被后续操作作废");
            }
        };
    }

    /** Screen 自己产出新的观察：经审计包装后这份观察必须还在，下一次 Mouse 才能用它。
     *  W12 改写 keepsObservation 时把 Screen 漏了，Screen → Mouse 整条链路都报「截图已被作废」 */
    @Test
    public void screenObservationSurvivesTheAuditorSoTheNextClickIsAccepted() throws Exception {
        ComputerUseSession session = new ComputerUseSession();
        String[] latest = {null};
        ComputerUseConfig config = new ComputerUseConfig();
        Tool screen = new ComputerUseAuditor(fake("Screen", session, latest), config, session);
        Tool mouse = new ComputerUseAuditor(fake("Mouse", session, latest), config, session);

        assertTrue(screen.execute(args("{\"action\":\"screenshot\"}")).ok);
        assertTrue("Screen 刚产出的观察不能被审计包装器作废", mouse.execute(args("{\"action\":\"click\"}")).ok);
        assertFalse("会改界面的动作之后，旧观察照旧作废", mouse.execute(args("{\"action\":\"click\"}")).ok);
    }

    /** 经 ComputerUsePlugin.createTools() 包装的真实 Screen：截图成功后会话里那份观察必须还在。
     *  需要能截屏的桌面（无头环境跳过）；只截图，不点鼠标、不按键 */
    @Test
    public void pluginWrappedScreenKeepsItsObservation() throws Exception {
        Assume.assumeFalse(java.awt.GraphicsEnvironment.isHeadless());
        Tool screen = null;
        for (Tool tool : new com.minion.core.tools.plugin.ComputerUsePlugin(new ComputerUseConfig(), () -> { })
                .createTools(new com.minion.core.tools.plugin.ToolContext(null, null, null, null)))
            if ("Screen".equals(tool.name())) screen = tool;
        ToolResult shot = screen.execute(args("{\"action\":\"screenshot\"}"));
        Assume.assumeTrue("这台机器截不了屏，跳过: " + shot.output, shot.ok);

        java.lang.reflect.Field field = ComputerUseAuditor.class.getDeclaredField("session");
        field.setAccessible(true);
        ComputerUseSession session = (ComputerUseSession) field.get(screen);
        int at = shot.output.indexOf("observationId=");
        String id = shot.output.substring(at + "observationId=".length(), shot.output.indexOf('；', at));
        assertNotNull("Screen 刚产出的观察不能被审计包装器作废", session.observation(id));
    }

    /** 审计条目捕获：tool/action/参数摘要/前台标题 */
    @Test
    public void auditEntryCaptured() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        FakeTool fake = new FakeTool();
        new ComputerUseAuditor(fake, new ComputerUseConfig())
                .execute(args("{\"action\":\"click\",\"x\":5,\"y\":6}"));
        List<String> tail = DiagnosticLog.tail(50);
        boolean found = false;
        for (String line : tail) {
            if (line.contains("FakeAudited") && line.contains("action=click")
                    && line.contains("\"x\":5") && line.contains("前台=")) { found = true; break; }
        }
        assertTrue("审计行应含 tool/action/参数/前台: " + tail, found);
    }

    /** 底层异常：照常上抛且记失败审计（不吞异常） */
    @Test
    public void exceptionRethrownAndAudited() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        FakeTool fake = new FakeTool();
        fake.toThrow = new IllegalStateException("boom");
        try {
            new ComputerUseAuditor(fake, new ComputerUseConfig()).execute(args("{\"action\":\"pressKey\"}"));
            fail("底层异常应上抛");
        } catch (IllegalStateException expected) {
            assertEquals("boom", expected.getMessage());
        }
        boolean found = false;
        for (String line : DiagnosticLog.tail(50)) {
            if (line.contains("FakeAudited") && line.contains("exception=IllegalStateException")) { found = true; break; }
        }
        assertTrue("异常应留审计", found);
    }

    /** 超限拒绝也留审计；前台标题接口永不返回 null（非 Windows 为空串） */
    @Test
    public void rejectionAuditedAndForegroundTitleNeverNull() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        ComputerUseConfig config = new ComputerUseConfig();
        config.maxActionsPerSession = 1;
        ComputerUseAuditor auditor = new ComputerUseAuditor(new FakeTool(), config);
        auditor.execute(args("{\"action\":\"click\"}"));
        auditor.execute(args("{\"action\":\"click\"}"));
        boolean found = false;
        for (String line : DiagnosticLog.tail(50)) {
            if (line.contains("rejected=action_limit(1)")) { found = true; break; }
        }
        assertTrue("拒绝应留审计", found);
        assertNotNull(Win32Gui.foregroundTitle());
    }

    /** Gson 回环：transient 计数器不落盘，反序列化后惰性重建可用 */
    @Test
    public void gsonRoundtripCounterRebuilt() {
        ComputerUseConfig config = new ComputerUseConfig();
        config.maxActionsPerSession = 5;
        config.actionCounter().incrementAndGet();
        com.google.gson.Gson gson = new com.google.gson.Gson();
        ComputerUseConfig back = gson.fromJson(gson.toJson(config), ComputerUseConfig.class);
        assertNull("transient 不应落盘", back.actionCount);
        assertEquals(5, back.maxActionsPerSession);
        assertEquals("惰性重建从 0 计", 1, back.actionCounter().incrementAndGet());
    }

    /** P2-7：text 与除 ui_set_range 外的 value 无论是字符串还是数字都脱敏；ui_set_range 数值保持可见。 */
    @Test
    public void numericPinAndValueAreRedactedInAuditSummary() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        ComputerUseAuditor auditor = new ComputerUseAuditor(new FakeTool(), new ComputerUseConfig());
        auditor.execute(args("{\"action\":\"ui_set_value\",\"text\":918273,\"value\":645342,\"observationId\":\"obs-1\"}"));
        auditor.execute(args("{\"action\":\"ui_set_range\",\"value\":55,\"observationId\":\"obs-2\"}"));
        List<String> tail = DiagnosticLog.tail(50);
        boolean valueLine = false, rangeLine = false;
        for (String line : tail) {
            if (line.contains("action=ui_set_value") && line.contains("\"text\":\"<redacted:6>\"")
                    && line.contains("\"value\":\"<redacted:6>\"")) {
                valueLine = true;
                assertFalse("数字 PIN 不能明文进审计", line.contains("918273") || line.contains("645342"));
            }
            if (line.contains("action=ui_set_range") && line.contains("\"value\":55")) rangeLine = true;
        }
        assertTrue("数字 text/value 脱敏审计行缺失: " + tail, valueLine);
        assertTrue("ui_set_range 的数值参数应保留: " + tail, rangeLine);
        // 字符串型 text/value 同样脱敏
        auditor.execute(args("{\"action\":\"ui_set_value\",\"text\":\"字符串口令\",\"value\":\"abc123\"}"));
        boolean stringLine = false;
        for (String line : DiagnosticLog.tail(50)) {
            if (line.contains("action=ui_set_value") && line.contains("\"text\":\"<redacted:5>\"")
                    && line.contains("\"value\":\"<redacted:6>\"")) {
                stringLine = true;
                assertFalse(line.contains("字符串口令") || line.contains("abc123"));
            }
        }
        assertTrue("字符串 text/value 脱敏审计行缺失", stringLine);
    }

    /** P3-5：Screen 的 activate 是非标量（单元素数组/对象）时 blocked 不能抛，解析差统一走 ToolArguments.bool。 */
    @Test
    public void screenActivateNonScalarDoesNotThrowFromAuditorBlocked() {
        ComputerUseConfig config = new ComputerUseConfig();
        final String[] latest = {""};
        ComputerUseSession session = new ComputerUseSession();
        session.markUncertain("Mouse.click");
        ComputerUseAuditor auditor = new ComputerUseAuditor(fake("Screen", session, latest), config, session);
        for (String bad : new String[]{"{\"action\":\"screenshot\",\"activate\":[\"true\"]}",
                "{\"action\":\"screenshot\",\"activate\":{\"v\":true}}",
                "{\"action\":\"screenshot\",\"activate\":1}"}) {
            try {
                PermissionCheck check = auditor.checkPermissions(args(bad), null);
                assertNotNull("非标量 activate 不抛异常，交回统一权限管线: " + bad, check);
            } catch (RuntimeException unexpected) {
                fail("非标量 activate 不得解析抛异常（" + bad + "）: " + unexpected);
            }
        }
    }
}
