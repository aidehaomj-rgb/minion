package com.minion.core.mcp;

import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.TrustGate;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 整次连接按同一份启动命令（2026-12-14，实施记录第二十二节）。
 *
 * <p>MCP 握手对三个协议版本逐个重试，每次重试各建一条新传输。以前每建一条都现读服务器对象上的命令和参数，
 * 而持续信任复核只在整次连接的最前面做一次——复核之后设置窗口改了这个服务器（设置窗口原地改的就是管理器手里那个对象），
 * 后面的重试就按改过的命令启动子进程，没有再复核。信任记录本身没有破（改过的命令仍被判为不可信），
 * 破的是「复核过的命令」和「真正启动的命令」是同一份。
 */
public class McpManagerLaunchSnapshotTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static boolean onWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 写下标记、再活两秒左右、不回答任何请求的命令：第一次握手要等它退出才失败，测试有充足的空当在这中间改参数 */
    private static String hangingCommand(Path marker) {
        return "echo hi > \"" + marker + "\" & ping -n 3 127.0.0.1 >nul";
    }

    private static McpStore storeWithCommand(Path dir, String command) throws Exception {
        McpStore store = McpStore.load(dir);
        McpServer s = new McpServer();
        s.name = "marker";
        s.transport = "stdio";
        s.command = "cmd.exe";
        s.args = new ArrayList<String>();
        s.args.add("/c");
        s.args.add(command);
        s.enabled = true;
        store.list().add(s);
        return store;
    }

    /** 等到条件成立（返回真）或超时（返回条件此刻的值）；不靠睡固定时长 */
    private static boolean await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }

    /** 握手换版本重试时启动的仍是复核过的那条命令：第一次握手进行中改了参数，后面的重试不会按新参数起进程 */
    @Test public void aRetryWithAnotherProtocolVersionLaunchesTheCommandThatWasChecked() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd marker 用例跳过"); return; }
        Path dir = tmp.newFolder().toPath();
        Path checked = dir.resolve("checked.txt"), changed = dir.resolve("changed.txt");
        McpStore store = storeWithCommand(dir, hangingCommand(checked));
        ProjectTrustStore trust = ProjectTrustStore.load(dir);
        McpManager m = new McpManager(store);
        m.setTrustGate(new TrustGate(trust, true, (spec, reason, preview) -> true));   // 第一次启动复核通过并落盘
        McpServer s = store.list().get(0);
        try {
            m.ensureConnectedAsync("marker");
            assertTrue("第一次握手按复核过的命令起了子进程", await(() -> Files.exists(checked), 15000));
            // 第一次握手还在等（子进程要两秒之后才退）：这时设置窗口保存了对这个服务器的修改——原地改的就是同一个对象
            s.args.set(1, hangingCommand(changed));
            assertTrue("三个版本都试过之后才是 FAILED", await(() -> s.state == McpServer.State.FAILED, 60000));
            assertFalse("换版本重试启动的是复核之后被改过的命令", Files.exists(changed));
        } finally {
            m.shutdown();
        }
    }

    /** 快照是副本：之后往原对象的参数表里加、换掉它的命令 / env / 地址 / 请求头，都到不了这份启动配置；运行时状态不带 */
    @Test public void theSnapshotIsACopySoLaterEditsDoNotReachIt() {
        McpServer live = new McpServer();
        live.name = "s";
        live.transport = McpServer.STREAMABLE;
        live.command = "node";
        live.args = new ArrayList<String>(Arrays.asList("a", "b"));
        live.env = new HashMap<String, String>();
        live.env.put("K", "1");
        live.url = "http://one";
        live.headers = new HashMap<String, String>();
        live.headers.put("H", "2");
        live.enabled = true;
        live.state = McpServer.State.CONNECTED;
        McpServer frozen = McpServer.launchSnapshot(live);

        assertEquals("s", frozen.name);
        assertEquals(McpServer.STREAMABLE, frozen.transport);
        assertEquals("node", frozen.command);
        assertEquals(Arrays.asList("a", "b"), frozen.args);
        assertEquals("1", frozen.env.get("K"));
        assertEquals("http://one", frozen.url);
        assertEquals("2", frozen.headers.get("H"));
        assertTrue(frozen.enabled);
        assertEquals("运行时状态不带", McpServer.State.DISCONNECTED, frozen.state);

        live.args.add("c");
        live.args.set(0, "x");
        live.env.put("K", "9");
        live.headers.put("H", "3");
        live.command = "other";
        live.url = "http://two";
        live.name = "renamed";
        assertEquals(Arrays.asList("a", "b"), frozen.args);
        assertEquals("1", frozen.env.get("K"));
        assertEquals(1, frozen.env.size());
        assertEquals("2", frozen.headers.get("H"));
        assertEquals(1, frozen.headers.size());
        assertEquals("node", frozen.command);
        assertEquals("http://one", frozen.url);
        assertEquals("s", frozen.name);
    }

    /** gson 读进来的对象，集合可能是 null：快照给的是空集合，不是 null（后面建传输不会再判一次） */
    @Test public void aSnapshotOfCollectionsThatAreNullHoldsEmptyOnes() {
        McpServer live = new McpServer();
        live.args = null;
        live.env = null;
        live.headers = null;
        McpServer frozen = McpServer.launchSnapshot(live);
        assertTrue(frozen.args.isEmpty());
        assertTrue(frozen.env.isEmpty());
        assertTrue(frozen.headers.isEmpty());
        assertTrue("没有服务器也给一个空壳", McpServer.launchSnapshot(null).args.isEmpty());
    }
}
