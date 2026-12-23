package com.minion.core.p2.nativecua;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 离线可复现的原生 helper 协议契约序列化微基准（纯 Java/Gson 进程内往返，不代表 C++ IPC 或 Win7 实机时延）。 */
public final class NativeHelperProtocolBench {
    public final int iterations;
    public final double avgMicros, p95Micros;
    public final int avgJsonBytes;

    private NativeHelperProtocolBench(int n, double avg, double p95, int bytes) {
        this.iterations = n; this.avgMicros = avg; this.p95Micros = p95; this.avgJsonBytes = bytes;
    }

    public static NativeHelperProtocolBench run(int iterations) {
        int n = Math.max(100, iterations);
        NativeCuaHelperContract.Request req = new NativeCuaHelperContract.Request();
        req.requestId = "bench-req-0001"; req.operation = "ui_invoke"; req.targetHwnd = 0x12345L;
        req.observationId = "obs-bench-1"; req.timeoutMs = 1500L;
        req.arguments.addProperty("ref", "@c12");
        for (int i = 0; i < 200; i++) once();
        long[] samples = new long[n];
        long bytesTotal = 0L;
        for (int i = 0; i < n; i++) {
            long t0 = System.nanoTime();
            String json = once();
            samples[i] = System.nanoTime() - t0;
            bytesTotal += json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }
        List<Long> sorted = new ArrayList<Long>();
        for (long v : samples) sorted.add(v);
        Collections.sort(sorted);
        long sum = 0L; for (long v : samples) sum += v;
        double avg = sum / (double) n / 1000.0;
        double p95 = sorted.get((int) Math.min(n - 1, Math.ceil(n * 0.95) - 1)) / 1000.0;
        return new NativeHelperProtocolBench(n, avg, p95, (int) (bytesTotal / n));
    }

    private static String once() {
        NativeCuaHelperContract.Request r = NativeCuaHelperContract.decodeRequest(
                NativeCuaHelperContract.encodeRequest(sample()));
        return NativeCuaHelperContract.encodeRequest(r);
    }

    private static NativeCuaHelperContract.Request sample() {
        NativeCuaHelperContract.Request req = new NativeCuaHelperContract.Request();
        req.requestId = "bench-req-0001"; req.operation = "ui_invoke"; req.targetHwnd = 0x12345L;
        req.observationId = "obs-bench-1"; req.timeoutMs = 1500L;
        req.arguments.addProperty("ref", "@c12");
        return req;
    }
}
