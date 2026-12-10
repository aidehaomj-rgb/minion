package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.*;

/** 2026-12-10 审计 P2：搜索中途抛出来的时候，Grep 落盘文件要关掉、删掉——以前不管，文件句柄要等 GC 才放（Windows 上会话删不掉它） */
public class GrepToolFailureCleanupTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 遍历到一个目标不存在的目录联接点：Java 遍历报 IOException（联接点用 mklink /J 建，不需要管理员权限）。
     *  正则里带非 ASCII 字符，搜索一定走 Java 遍历这一条路（rg 只接 ASCII 正则），本机有没有 rg 都一样 */
    @Test public void aSearchThatFailsHalfwayClosesAndRemovesItsDumpFile() throws Exception {
        Assume.assumeTrue("目录联接点是 Windows 的东西", System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win"));
        Path root = tmp.newFolder("project").toPath();
        Files.write(root.resolve("a.txt"), "hit one\n".getBytes(StandardCharsets.UTF_8));
        Path dangling = root.resolve("dangling");
        Process mklink = new ProcessBuilder("cmd", "/c", "mklink", "/J", dangling.toString(),
                root.resolve("nowhere").toString()).redirectErrorStream(true).start();
        mklink.waitFor();   // 建没建成看下面（这台机器不让建的话这条用例跳过）
        // 目标不存在，跟着链接去查会说不存在：只看联接点本身
        Assume.assumeTrue("这台机器上建不了目录联接点",
                Files.exists(dangling, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        Path dumpDir = tmp.newFolder("dump").toPath();
        try {
            JsonObject args = new JsonParser().parse("{\"pattern\":\"命中\",\"output_mode\":\"content\"}").getAsJsonObject();
            new GrepTool(new Workspace(root.toString()), null, dumpDir.toString(), null).execute(args);
            fail("遍历到坏掉的联接点应当报错");
        } catch (java.io.IOException expected) {
            // 照旧往上抛：这里只关心它留下的东西
        } finally {
            Files.deleteIfExists(dangling);   // 只删联接点本身
        }
        List<String> left = new ArrayList<String>();
        if (Files.exists(dumpDir))
            try (java.util.stream.Stream<Path> files = Files.list(dumpDir)) { files.forEach(f -> left.add(f.getFileName().toString())); }
        assertTrue("中途出错：落盘文件要关掉并删掉，实际还留着 " + left, left.isEmpty());
    }
}
