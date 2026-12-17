package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 两个真实进程同时写同一份账本（2026-12-17 复核：账本「核对通过、落盘之前」的跨进程覆盖窗口）。
 * 另起的进程是 {@link LedgerSecondWriter}（同一个测试类路径上的一个 main）：它在核对通过、落盘之前握着账本锁
 * （jobs.json.lock）停住，打印一行 AT-WRITE。这一边（扮演界面）这时去登记一项：要等那个进程放开账本，再按盘上的最新内容改——
 * 两边的修改最后都在盘上。以前（只核对、不加锁）这一边趁空当直接写了，那个进程落盘时核对不过，它那一次修改作废。
 *
 * <p>子进程的 HTTP / HTTPS 代理和 SOCKS 都指向本机绊线（{@link Tripwire}）：它出不了本机，也瞒不过断言。不用真实模型、不用真实密钥，
 * 只写用例给的临时目录；子进程用完就销毁，不会留在用例后面。进程里的停顿靠子进程自己打印的 AT-WRITE 和标准输入上的放行，不靠计时。 */
public class AutomationLedgerTwoProcessesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    static final String FP = "model-a";

    /**
     * 本机「绊线」代理：子进程里凡是走代理的连接（也就是所有非回路地址的请求）都会连到这里，记一笔后立刻断开。
     * 没有人来连过，就说明这个进程没有向任何外部地址发起过连接
     */
    private static final class Tripwire implements Closeable {
        private final ServerSocket server = new ServerSocket();
        private final AtomicInteger connections = new AtomicInteger();
        private final Thread acceptor;

        Tripwire() throws IOException {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            acceptor = new Thread(() -> {
                while (!server.isClosed()) {
                    Socket socket;
                    try { socket = server.accept(); }
                    catch (IOException closed) { return; }
                    connections.incrementAndGet();
                    try { socket.close(); } catch (IOException ignored) { }
                }
            }, "ledger-tripwire");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() { return server.getLocalPort(); }
        int connections() { return connections.get(); }

        @Override public void close() throws IOException {
            server.close();
            try { acceptor.join(TimeUnit.SECONDS.toMillis(5)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private interface Op { void run() throws Exception; }

    /** 发出一次改动。没抛异常返回 null；抛了返回异常原文 */
    private static String attempt(Op op) {
        try { op.run(); return null; }
        catch (Exception problem) { return problem.toString(); }
    }

    private static LocalJobs.Job form(String title) {
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = title; form.kind = "timer"; form.intervalMinutes = 5; form.prompt = "执行巡检正文";
        form.allowedTools = Collections.singletonList("Read");
        return form;
    }

    private static List<String> titles(Path file) throws IOException {
        JsonArray disk = JsonParser.parseString(new String(java.nio.file.Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonArray();
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < disk.size(); i++) out.add(disk.get(i).getAsJsonObject().get("title").getAsString());
        return out;
    }

    /** 另起 LedgerSecondWriter 进程：类路径就是这份测试的类路径，工作目录和临时目录都在用例的临时目录里 */
    private static Process spawn(Path root, Tripwire tripwire) throws IOException {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder pb = new ProcessBuilder(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dledger.second.writer=" + Long.toHexString(System.nanoTime()),
                "-Dfile.encoding=UTF-8",
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=" + tripwire.port(),
                "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=" + tripwire.port(),
                "-DsocksProxyHost=127.0.0.1", "-DsocksProxyPort=" + tripwire.port(),
                "-cp", classpath, LedgerSecondWriter.class.getName(), root.toString());
        pb.directory(root.toFile());
        pb.redirectErrorStream(true);
        return pb.start();
    }

    /** 等子进程打印以 expected 开头的一行并返回它；子进程报了错（FAILED / TIMEOUT）立刻按失败处理 */
    private static String awaitLine(BlockingQueue<String> lines, String expected, long seconds) throws Exception {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(seconds);
        StringBuilder seen = new StringBuilder();
        while (System.currentTimeMillis() < deadline) {
            String line = lines.poll(200, TimeUnit.MILLISECONDS);
            if (line == null) continue;
            if (line.startsWith(expected)) return line;
            seen.append(line).append(" | ");
            if (line.startsWith(LedgerSecondWriter.FAILED) || line.startsWith("TIMEOUT"))
                fail("另一个进程没有走完：" + line + "；已有的输出：" + seen);
        }
        fail("超时：没等到子进程打印 " + expected + "；已有的输出：" + seen);
        return null;
    }

    /** 界面这边登记一项的时候，另一个进程正握着账本停在落盘之前：界面这边要等它写完再改，两边的修改最后都在盘上 */
    @Test public void twoProcessesThatPassTheCheckAtTheSameTimeBothLandOnDisk() throws Exception {
        Path root = tmp.newFolder("project").toPath();
        Path file = Paths.get(root.toString(), ".minion", "reliability", "s1", "jobs.json");
        Tripwire tripwire = new Tripwire();
        Process child = null;
        AtomicReference<String> outcome = new AtomicReference<String>();
        CountDownLatch done = new CountDownLatch(1), contended = new CountDownLatch(1);
        try {
            LocalJobs gui = new LocalJobs(new Workspace(root.toString()), file.getParent());
            gui.saveJob(null, form("界面登记的"), FP);

            child = spawn(root, tripwire);
            final Process process = child;
            BlockingQueue<String> lines = new LinkedBlockingQueue<String>();
            Thread reader = new Thread(() -> {
                try (BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = out.readLine()) != null; ) lines.add(line);
                } catch (IOException closed) { }
            }, "ledger-child-output");
            reader.setDaemon(true);
            reader.start();
            awaitLine(lines, LedgerSecondWriter.AT_WRITE, 60);         // 另一个进程核对通过、握着账本停在落盘之前

            LedgerLock.onContention = contended::countDown;
            Thread ui = new Thread(() -> { outcome.set(attempt(() -> gui.saveJob(null, form("界面新登记的"), FP))); done.countDown(); },
                    "ledger-ui-writer");
            ui.start();
            assertTrue("界面这边要等另一个进程放开账本，不是趁空当往下写", contended.await(10, TimeUnit.SECONDS));
            assertEquals("等的时候没有写", 1, done.getCount());
            assertEquals("盘上这会儿还只有最先的那一项", Collections.singletonList("界面登记的"), titles(file));

            child.getOutputStream().write("go\n".getBytes(StandardCharsets.UTF_8));
            child.getOutputStream().flush();
            assertTrue("界面这边等到了就写", done.await(60, TimeUnit.SECONDS));
            assertTrue("另一个进程没有在限时内结束", child.waitFor(60, TimeUnit.SECONDS));
            awaitLine(lines, LedgerSecondWriter.DONE, 30);
            assertEquals("另一个进程：等到了也存上：" + lines, 0, child.exitValue());
        } finally {
            LedgerLock.onContention = null;
            if (child != null) child.destroyForcibly();
            tripwire.close();
        }
        assertNull("界面这边等到了也存上：" + outcome.get(), outcome.get());
        assertEquals("两边的修改都在盘上（先握着账本的那个先写）：" + titles(file),
                Arrays.asList("界面登记的", "另一个进程登记的", "界面新登记的"), titles(file));
        assertEquals("另一个进程没有向任何外部地址发起过连接", 0, tripwire.connections());
    }
}
