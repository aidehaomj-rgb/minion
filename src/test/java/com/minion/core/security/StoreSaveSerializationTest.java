package com.minion.core.security;

import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.tools.db.DataSourceConfig;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 审计 P0-7：tools.json / mcp.json 的保存是一个整体（换引用 → 写文件 → 回收没人引用的密钥条目），
 * 同一个存储上的保存要排队；保存期间别的线程增删条目也不能把保存搞出异常。
 */
public class StoreSaveSerializationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 简单可逆 mock：XOR 定长密钥（仅测试 DPAPI 通道，非加密强度） */
    private static final class MockDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
            return out;
        }
        public byte[] unprotect(byte[] blob) { return protect(blob); }
    }

    private interface Round { void run(int i) throws Exception; }

    /** 测试线程拿着存储对象上的锁时，另一个线程的 save() 进不去；放开后做完 */
    @Test public void savesOnTheSameStoreWaitForEachOther() throws Exception {
        for (Object store : new Object[]{ToolStore.load(tmp.newFolder("tools").toPath()),
                McpStore.load(tmp.newFolder("mcp").toPath())}) {
            final Object locked = store;
            final CountDownLatch finished = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            Thread saver = new Thread(() -> {
                try { locked.getClass().getMethod("save").invoke(locked); }
                catch (Throwable t) { failure.set(t); }
                finally { finished.countDown(); }
            });
            synchronized (store) {
                saver.start();
                assertFalse(store.getClass().getSimpleName() + "：锁没放开时保存不该做完",
                        finished.await(500, TimeUnit.MILLISECONDS));
            }
            assertTrue("放开后保存要做完", finished.await(30, TimeUnit.SECONDS));
            saver.join();
            if (failure.get() != null) throw new AssertionError(failure.get());
            assertTrue(Files.isRegularFile(tmp.getRoot().toPath().resolve(
                    store instanceof ToolStore ? "tools/tools.json" : "mcp/mcp.json")));
        }
    }

    /** 几个线程同时改密码、同时保存、同时增删条目：谁也不抛异常；跑完再存一次，文件里每一格引用在密钥库里都有 */
    @Test public void concurrentSavesKeepTheFileAndTheVaultConsistent() throws Exception {
        Path jar = tmp.newFolder("stress").toPath();
        SecretStore secrets = new SecretStore(jar, true, new MockDpapi());
        ToolStore tools = ToolStore.load(jar, secrets, true);
        McpStore mcp = McpStore.load(jar, secrets, true);
        DataSourceConfig prod = new DataSourceConfig("prod", "jdbc:mysql://h/db", "root", "");
        tools.dbConfig("mysql").dataSources.add(prod);
        McpServer wiki = new McpServer();
        wiki.name = "wiki";
        wiki.transport = McpServer.STREAMABLE;
        wiki.url = "https://mcp.example/mcp";
        wiki.enabled = true;
        mcp.list().add(wiki);
        tools.save();
        mcp.save();

        final int rounds = 60;
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread[] workers = {
                loop(failure, rounds, i -> { prod.password = "pw-" + i; tools.save(); }),
                loop(failure, rounds, i -> { wiki.headers.put("Authorization", "Bearer " + i); tools.save(); mcp.save(); }),
                loop(failure, rounds, i -> {
                    DataSourceConfig extra = new DataSourceConfig("extra", "jdbc:mysql://h/extra", "ro", "x-" + i);
                    McpServer extraServer = new McpServer();
                    extraServer.name = "extra-" + i;
                    extraServer.transport = McpServer.STDIO;
                    extraServer.env.put("API_TOKEN", "t-" + i);
                    tools.dbConfig("mysql").dataSources.add(extra);
                    mcp.list().add(extraServer);
                    tools.save();
                    mcp.save();
                    tools.dbConfig("mysql").dataSources.remove(extra);
                    mcp.list().remove(extraServer);
                }),
        };
        for (Thread worker : workers) worker.join();

        tools.save();
        mcp.save();
        if (failure.get() != null) throw new AssertionError(failure.get());
        ToolStore reloaded = ToolStore.load(jar, secrets, true);
        McpStore reloadedMcp = McpStore.load(jar, secrets, true);
        assertNull(reloaded.credentialWarning());
        assertNull(reloadedMcp.credentialWarning());
        assertEquals(1, reloaded.dbConfig("mysql").dataSources.size());
        assertEquals("pw-" + (rounds - 1), reloaded.dbConfig("mysql").dataSources.get(0).password);
        assertEquals(1, reloadedMcp.list().size());
        assertEquals("Bearer " + (rounds - 1), reloadedMcp.list().get(0).headers.get("Authorization"));
        assertEquals("密钥库里只剩还在用的两条，增删过的那些都回收了", sorted(secrets.list()), sorted(java.util.Arrays.asList(
                SecretRef.name(SecretRef.MANAGED_PREFIX + "tools", "mysql", SecretRef.slug("prod"), "password"),
                SecretRef.name(SecretRef.MANAGED_PREFIX + "mcp", SecretRef.slug("wiki"), "h", SecretRef.slug("Authorization")))));
    }

    private static List<String> sorted(List<String> names) {
        List<String> copy = new java.util.ArrayList<String>(names);
        java.util.Collections.sort(copy);
        return copy;
    }

    private static Thread loop(AtomicReference<Throwable> failure, int rounds, Round body) {
        Thread worker = new Thread(() -> {
            try { for (int i = 0; i < rounds; i++) body.run(i); }
            catch (Throwable t) { failure.compareAndSet(null, t); }
        }, "store-saver");
        worker.start();
        return worker;
    }
}
