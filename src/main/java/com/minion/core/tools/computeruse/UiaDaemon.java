package com.minion.core.tools.computeruse;

import com.minion.core.tools.ProcessCleanup;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 单请求占用的常驻 UIA 桥；调用方串行化，超时即销毁，空闲两分钟自动回收。 */
final class UiaDaemon {
    private static final long IDLE_MS = 120000;
    private final String powershell, script;
    private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<String>();
    private Process process;
    private BufferedWriter input;
    private volatile long lastUsed;
    private volatile boolean closing;
    private volatile String stderr = "";

    UiaDaemon(String powershell, String script) { this.powershell = powershell; this.script = script; }

    synchronized void start() throws IOException {
        if (process != null && process.isAlive()) { lastUsed = System.currentTimeMillis(); return; }
        close();
        closing = false;
        ProcessBuilder builder = new ProcessBuilder(powershell, "-NoProfile", "-NonInteractive", "-EncodedCommand",
                Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE)));
        process = builder.start();
        ProcessCleanup.track(process);
        input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.US_ASCII));
        lastUsed = System.currentTimeMillis();
        Thread stdout = new Thread(this::readStdout, "minion-uia-daemon-out");
        stdout.setDaemon(true); stdout.start();
        Thread errors = new Thread(this::readStderr, "minion-uia-daemon-err");
        errors.setDaemon(true); errors.start();
        Thread idle = new Thread(this::idleWatch, "minion-uia-daemon-idle");
        idle.setDaemon(true); idle.start();
    }

    synchronized UiaBridge.Result roundTrip(UiaBridge.Request request, long timeoutMs) {
        Process mine = process;
        try {
            if (process == null || !process.isAlive() || input == null) {
                close();
                return UiaBridge.Result.failure("UIA 常驻桥未运行");
            }
            lines.clear();
            stderr = "";
            input.write(encode(request)); input.newLine(); input.flush();
            lastUsed = System.currentTimeMillis();
        } catch (IOException | RuntimeException failed) {
            close();
            return UiaBridge.Result.failure("UIA 常驻桥请求发送失败，动作结果未知，不自动重发: " + failed.getMessage());
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        StringBuilder output = new StringBuilder();
        try {
            while (System.currentTimeMillis() < deadline) {
                long remaining = Math.max(1, deadline - System.currentTimeMillis());
                String line = lines.poll(Math.min(remaining, 100), TimeUnit.MILLISECONDS);
                if (line == null) {
                    if (mine == null || !mine.isAlive()) {
                        close(); return UiaBridge.Result.failure("UIA 常驻桥已退出，动作结果未知，不自动重发"
                                + (stderr.isEmpty() ? "" : "；PowerShell：" + stderr));
                    }
                    continue;
                }
                output.append(line).append('\n');
                if (output.length() > 4 * 1024 * 1024) {
                    close(); return UiaBridge.Result.failure("UIA 常驻桥输出超过 4MB，已终止");
                }
                if ("Z".equals(line)) {
                    lastUsed = System.currentTimeMillis();
                    UiaBridge.Result result = UiaBridge.parse(output.toString());
                    if (result.error != null && !stderr.isEmpty()) result.error += "；PowerShell：" + stderr;
                    return result;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            close();
            return UiaBridge.Result.failure("UIA 常驻桥被中断，动作结果未知，不自动重发");
        }
        close();
        return UiaBridge.Result.failure("UIA 常驻桥超时（" + timeoutMs + " 毫秒），已终止；动作结果未知，不自动重发");
    }

    String encode(UiaBridge.Request request) {
        String[] values = {request.op, Long.toString(request.hwnd), Integer.toString(request.depth), Integer.toString(request.maxControls),
                request.runtimeId, request.typeId, request.automationId, request.className, request.value, request.scroll};
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (out.length() > 0) out.append('\t');
            out.append(Base64.getEncoder().encodeToString((value == null ? "" : value).getBytes(StandardCharsets.UTF_8)));
        }
        return out.toString();
    }

    private void readStdout() {
        Process mine = process;
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(mine.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while (!closing && (line = reader.readLine()) != null) lines.offer(line);
        } catch (IOException | RuntimeException closed) { }
    }

    private void readStderr() {
        Process mine = process;
        StringBuilder text = new StringBuilder();
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(mine.getErrorStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#< CLIXML") || line.startsWith("<Objs")) continue;
                if (text.length() < 400) text.append(line).append(' ');
            }
        } catch (IOException | RuntimeException closed) { }
        stderr = text.toString().trim();
    }

    private void idleWatch() {
        Process mine = process;
        while (mine != null && mine.isAlive() && !closing) {
            try { Thread.sleep(2000); }
            catch (InterruptedException stopped) { return; }
            if (System.currentTimeMillis() - lastUsed >= IDLE_MS) { close(); return; }
        }
    }

    synchronized void close() {
        closing = true;
        Process mine = process;
        process = null;
        if (input != null) try { input.close(); } catch (IOException ignored) { }
        input = null;
        if (mine != null) {
            ProcessCleanup.terminate(mine);
            ProcessCleanup.release(mine);
        }
        lines.clear();
    }
}
