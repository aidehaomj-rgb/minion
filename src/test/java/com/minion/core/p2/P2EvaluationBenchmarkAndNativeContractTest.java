package com.minion.core.p2;

import com.minion.core.p2.bench.CodeModeBenchmark;
import com.minion.core.p2.code.WhitelistDslInterpreter;
import com.minion.core.p2.nativecua.CuaFailureClassifier;
import com.minion.core.p2.nativecua.NativeCuaHelperContract;
import com.minion.core.p2.nativecua.NativeCuaHelperGateway;
import com.minion.core.p2.nativecua.NativeHelperProtocolBench;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.computeruse.ComputerBatch;
import com.minion.core.tools.computeruse.ComputerUseSession;
import com.minion.core.tools.mcp.trust.McpSchemaFingerprint;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** P2-E 评估基准与原生 C++ helper 契约/分类器离线测试：全部确定性可复现，不起进程、不弹窗。 */
public class P2EvaluationBenchmarkAndNativeContractTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void codeModeBenchmarkDeterministicAndMeetsLedgerTraceabilityBar() throws Exception {
        Path d1 = tmp.newFolder("b1").toPath();
        Path d2 = tmp.newFolder("b2").toPath();
        CodeModeBenchmark b1 = new CodeModeBenchmark(d1);
        CodeModeBenchmark b2 = new CodeModeBenchmark(d2);
        List<CodeModeBenchmark.Row> r1 = b1.runAndKeep();
        List<CodeModeBenchmark.Row> r2 = b2.runAndKeep();

        assertEquals(5, r1.size());
        assertEquals("两次离线复跑指标必须完全一致", b1.toJson(), b2.toJson());

        for (int i = 0; i < r1.size(); i++) {
            CodeModeBenchmark.Row a = r1.get(i), c = r2.get(i);
            assertTrue(a.runs >= 10);
            assertEquals(a.declLedgerCoverage, c.declLedgerCoverage, 0.0);
            assertEquals(a.declLlmRounds, c.declLlmRounds, 0.0);
            assertEquals(a.declResultTokens, c.declResultTokens, 0.0);
            assertEquals("声明式非幂等/写步 100% 纳入 P0 ActionLedger 且状态一致", 1.0, a.declLedgerCoverage, 0.0);
            assertEquals("声明式回执 100% 携带可追 actionId", 1.0, a.declActionIdCoverage, 0.0);
            assertEquals("声明式失败不自动重放非幂等写", 0.0, a.declNonIdemAutoReplay, 0.0);
            assertTrue(a.declSchemaTokensPerReq > 0 && a.codeSchemaTokensPerReq > 0);
            assertTrue(a.codeOpaqueSteps > 0.0);
            assertFalse(a.declArbitraryCode);
            assertTrue(a.codeArbitraryCode);
            assertTrue(a.declUnmediatedHostApis < a.codeUnmediatedHostApis);
        }
        CodeModeBenchmark.Row assertCase = r1.get(2);
        assertEquals("两侧同一真值世界下脚本断言失败抛回模型需诊断往返", 4.0, assertCase.codeLlmRounds, 0.0);
        assertTrue("脚本重跑诊断脚本的返回也计入回传 token", assertCase.codeResultTokens > 0);
        CodeModeBenchmark.Row unknown = r1.get(4);
        assertTrue("脚本内直连 HTTP 写绕开回调账本时覆盖率低于声明式", unknown.codeLedgerCoverage < 1.0);
        assertTrue("脚本 catch 盲重发非幂等写风险被测出", unknown.codeNonIdemAutoReplay > 0.0);
        CodeModeBenchmark.Row stale = r1.get(3);
        assertTrue(stale.codeNonIdemAutoReplay > 0.0);

        Path outJson = java.nio.file.Paths.get("target", "p2-code-mode-benchmark.json");
        Files.createDirectories(outJson.getParent());
        Files.write(outJson, (b1.markdownTable() + "\n" + b1.toJson()).getBytes(StandardCharsets.UTF_8));
        System.out.println("=== P2 CODE MODE BENCHMARK TABLE ===\n" + b1.markdownTable());
    }

    @Test public void whitelistDslInterpreterDefaultOffAndRejectsNonWhitelistTools() {
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        tools.put("Window", new Tool() {
            @Override public String name() { return "Window"; }
            @Override public String description() { return "s"; }
            @Override public com.google.gson.JsonObject schema() { return new com.google.gson.JsonObject(); }
            @Override public ToolResult execute(com.google.gson.JsonObject args) { return ToolResult.success("{\"ok\":true}"); }
        });
        ComputerBatch batch = new ComputerBatch(tools, new ComputerUseSession(), x -> true, 50);
        WhitelistDslInterpreter interp = new WhitelistDslInterpreter(batch);
        String prop = WhitelistDslInterpreter.ENABLE_PROP;
        String prev = System.getProperty(prop);
        System.clearProperty(prop);
        try {
            com.google.gson.JsonObject req = com.google.gson.JsonParser.parseString(
                    "{\"steps\":[{\"tool\":\"Window\",\"args\":{\"action\":\"ui_tree\"}}]}").getAsJsonObject();
            ToolResult off = interp.execute(req);
            assertFalse(off.ok); assertTrue(off.noSideEffect);

            com.google.gson.JsonObject bad = com.google.gson.JsonParser.parseString(
                    "{\"steps\":[{\"tool\":\"Bash\",\"args\":{\"command\":\"rm -rf /\"}}]}").getAsJsonObject();
            try { interp.validate(bad); fail("非白名单工具必须拒绝"); }
            catch (BatchStepException e) { assertEquals("BATCH_SCHEMA_INVALID", e.code); }
            System.setProperty(prop, "true");
            assertTrue("显式开关打开后仅跑白名单编排", interp.execute(req).ok);
        } finally {
            if (prev == null) System.clearProperty(prop); else System.setProperty(prop, prev);
        }
    }

    @Test public void cuaFailureSpectrumSeparatesOsHardBoundariesFromBridgeAndWindowStates() {
        CuaFailureClassifier.Facts f = new CuaFailureClassifier.Facts();

        // OS 硬边界：换 C++ 进程单独解决不了
        f.targetIntegrityRid = CuaFailureClassifier.IL_HIGH; f.callerIntegrityRid = CuaFailureClassifier.IL_MEDIUM;
        CuaFailureClassifier.Assessment uiPi = CuaFailureClassifier.classify(f);
        assertEquals("OS_UIPI_CROSS_INTEGRITY", uiPi.code);
        assertTrue(uiPi.osHardBoundary); assertFalse(uiPi.cppProcessAloneSolves);

        f = new CuaFailureClassifier.Facts(); f.secureDesktop = true; f.bridgeRoundTripTimedOut = true;
        assertEquals("OS 硬边界优先于桥超时（防止误诊为桥慢）", "OS_SECURE_DESKTOP_LOCKSCREEN", CuaFailureClassifier.classify(f).code);

        f = new CuaFailureClassifier.Facts(); f.targetSessionId = 0; f.callerSessionId = 2;
        assertEquals("OS_SESSION0_ISOLATION", CuaFailureClassifier.classify(f).code);
        f = new CuaFailureClassifier.Facts(); f.rdpDisconnected = true;
        assertTrue(CuaFailureClassifier.classify(f).osHardBoundary);

        // 窗口/控件条件与桥能力缺口
        f = new CuaFailureClassifier.Facts(); f.minimized = true;
        assertEquals("WINDOW_MINIMIZED_BACKGROUND_LIMIT", CuaFailureClassifier.classify(f).code);
        assertFalse(CuaFailureClassifier.classify(f).cppProcessAloneSolves);

        f = new CuaFailureClassifier.Facts(); f.customDrawnWithoutUia = true;
        assertEquals("CONTROL_NO_UIA_PATTERN", CuaFailureClassifier.classify(f).code);
        assertFalse("自绘无 UIA provider 换 C++ UIA 同样拿不到", CuaFailureClassifier.classify(f).cppProcessAloneSolves);

        f = new CuaFailureClassifier.Facts(); f.occluded = true; f.coordinateFallbackUsed = true;
        assertEquals("OCCLUSION_COORDINATE_FALLBACK", CuaFailureClassifier.classify(f).code);
        assertEquals(CuaFailureClassifier.BRIDGE_CAPABILITY, CuaFailureClassifier.classify(f).boundaryType);

        f = new CuaFailureClassifier.Facts(); f.dpiScaleMismatch = true;
        CuaFailureClassifier.Assessment dpi = CuaFailureClassifier.classify(f);
        assertEquals("DPI_COORDINATE_SCALE_MISMATCH", dpi.code);
        assertTrue(dpi.cppProcessAloneSolves); // DPI 修坐标映射即可，无需 C++ 进程

        f = new CuaFailureClassifier.Facts(); f.hung = true;
        assertEquals("TARGET_PROCESS_HUNG", CuaFailureClassifier.classify(f).code);
        assertTrue(CuaFailureClassifier.classify(f).codeEvidence.contains("UiaBridge"));
    }

    @Test public void nativeHelperGatewayDefaultOffNeverCallsPeerAndProtocolContractRoundTrips() throws Exception {
        final AtomicInteger peerCalls = new AtomicInteger();
        NativeCuaHelperContract.Peer peer = req -> {
            peerCalls.incrementAndGet();
            NativeCuaHelperContract.Response r = NativeCuaHelperContract.Response.of("OK", "observed", "ok");
            return r;
        };
        NativeCuaHelperGateway gateway = new NativeCuaHelperGateway(peer);
        String prop = NativeCuaHelperGateway.ENABLE_PROP;
        String prev = System.getProperty(prop);
        System.clearProperty(prop);
        try {
            NativeCuaHelperContract.Request req = new NativeCuaHelperContract.Request();
            req.requestId = "r-1"; req.operation = "ui_invoke"; req.targetHwnd = 123L;
            NativeCuaHelperContract.Response off = gateway.invoke(req);
            assertEquals("DISABLED", off.status);
            assertEquals("not_sent", off.actionStatusWire);
            assertEquals(0, peerCalls.get());

            System.setProperty(prop, "true");
            assertTrue(gateway.invoke(req).status.equals("OK"));
            assertEquals(1, peerCalls.get());

            NativeCuaHelperContract.Request bad = new NativeCuaHelperContract.Request();
            bad.requestId = "r-2"; bad.operation = "ui_invoke"; bad.targetHwnd = -1L;
            assertEquals("INVALID_REQUEST", gateway.invoke(bad).status);
            assertEquals(1, peerCalls.get());

            String json = NativeCuaHelperContract.encodeRequest(req);
            NativeCuaHelperContract.Request back = NativeCuaHelperContract.decodeRequest(json);
            assertEquals(req.operation, back.operation);
            assertEquals(req.targetHwnd, back.targetHwnd);
            assertNull(back.validate());

            NativeHelperProtocolBench bench = NativeHelperProtocolBench.run(800);
            assertTrue(bench.avgMicros > 0.0);
            assertTrue(bench.avgJsonBytes > 50);
            Path out = java.nio.file.Paths.get("target", "p2-native-helper-bench.json");
            String summary = "{\"iterations\":" + bench.iterations + ",\"avgMicros\":" + bench.avgMicros
                    + ",\"p95Micros\":" + bench.p95Micros + ",\"avgJsonBytes\":" + bench.avgJsonBytes + "}";
            Files.write(out, summary.getBytes(StandardCharsets.UTF_8));
            System.out.println("NATIVE PROTOCOL BENCH: " + summary);

            // 确认生产启动路径完全未接入该网关
            Path mainSrc = java.nio.file.Paths.get("src/main/java/com/minion/Main.java");
            Path bootSrc = java.nio.file.Paths.get("src/main/java/com/minion/Boot.java");
            if (Files.exists(mainSrc)) assertFalse(new String(Files.readAllBytes(mainSrc), StandardCharsets.UTF_8).contains("NativeCuaHelperGateway"));
            if (Files.exists(bootSrc)) assertFalse(new String(Files.readAllBytes(bootSrc), StandardCharsets.UTF_8).contains("NativeCuaHelperGateway"));
        } finally {
            if (prev == null) System.clearProperty(prop); else System.setProperty(prop, prev);
        }
    }

    @Test public void schemaFingerprintClassUsableFromTests() {
        assertEquals(64, McpSchemaFingerprint.of(new com.google.gson.JsonObject()).length());
    }
}
