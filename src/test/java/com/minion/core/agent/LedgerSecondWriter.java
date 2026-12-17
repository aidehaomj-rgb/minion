package com.minion.core.agent;

import com.minion.core.tools.Workspace;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;

/**
 * 「两个真实进程同时写同一份账本」的用例里，另起的那个进程的入口（见 {@code AutomationLedgerTwoProcessesTest}）。
 * 用法：{@code java -cp ... com.minion.core.agent.LedgerSecondWriter <项目根目录>}。
 *
 * <p>它给 s1 这个对话的账本登记一项任务，并在「核对通过、还没落盘」那一步停住——那时它握着账本锁（jobs.json.lock）——
 * 往标准输出打印一行 {@code AT-WRITE}，等标准输入来一行才写；写完打印 {@code DONE}，退出码 0。
 * 出错打印 {@code FAILED <原因>}，退出码 2。只写用例给的临时目录，不出网、不用密钥；120 秒后无论如何自己退出（退出码 3），
 * 不会留在用例后面。 */
public final class LedgerSecondWriter {
    static final String AT_WRITE = "AT-WRITE", DONE = "DONE", FAILED = "FAILED";

    private LedgerSecondWriter() { }

    public static void main(String[] args) throws Exception {
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(120_000L); } catch (InterruptedException finished) { return; }
            System.out.println("TIMEOUT 宿主没有在限时内放行");
            System.out.flush();
            System.exit(3);
        }, "ledger-second-writer-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        try { run(Paths.get(args[0])); }
        catch (Throwable problem) {
            System.out.println(FAILED + " " + problem);
            System.out.flush();
            System.exit(2);
        }
    }

    private static void run(Path project) throws Exception {
        BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        LocalJobs.beforeWrite = () -> {
            System.out.println(AT_WRITE);
            System.out.flush();
            try {
                if (stdin.readLine() == null) throw new IllegalStateException("宿主没有放行就断开了");
            } catch (IOException problem) { throw new IllegalStateException("读不到宿主的放行", problem); }
        };
        LocalJobs jobs = new LocalJobs(new Workspace(project.toString()),
                Paths.get(project.toString(), ".minion", "reliability", "s1"));
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "另一个进程登记的"; form.kind = "timer"; form.intervalMinutes = 5; form.prompt = "执行巡检正文";
        form.allowedTools = Collections.singletonList("Read");
        jobs.saveJob(null, form, "model-a");
        System.out.println(DONE);
        System.out.flush();
    }
}
