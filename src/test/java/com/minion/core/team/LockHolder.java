package com.minion.core.team;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 测试辅助进程：占住一个 .lock 文件指定毫秒数（模拟另一个 Minion 进程 / 崩溃残留实例）。
 * 拿到锁后向 stdout 打一行 locked，调用方读到再继续。
 */
public class LockHolder {
    public static void main(String[] args) throws Exception {
        try (FileChannel ch = FileChannel.open(Paths.get(args[0]),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            System.out.println("locked");
            System.out.flush();
            Thread.sleep(Long.parseLong(args[1]));
        }
    }

    /** 启动一个占锁进程并等它真的拿到锁；返回进程（调用方负责 destroyForcibly） */
    public static Process hold(String lockFile, long millis) throws Exception {
        Process p = new ProcessBuilder(System.getProperty("java.home") + "/bin/java",
                "-cp", System.getProperty("java.class.path"), LockHolder.class.getName(),
                lockFile, String.valueOf(millis)).redirectErrorStream(true).start();
        final CountDownLatch locked = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            try (BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = out.readLine()) != null) {
                    if (line.trim().equals("locked")) { locked.countDown(); return; }
                }
            } catch (Exception ignored) { }
        }, "lock-holder-reader");
        reader.setDaemon(true);
        reader.start();
        if (!locked.await(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("占锁进程 30 秒内没有拿到锁: " + lockFile);
        }
        return p;
    }
}
