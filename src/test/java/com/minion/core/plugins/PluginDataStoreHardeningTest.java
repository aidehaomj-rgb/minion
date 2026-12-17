package com.minion.core.plugins;

import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

import static org.junit.Assert.*;

/**
 * 2026-12-17 审计的加固点：{@link PluginDataStore#redirects} 以前在属性读不出来时返回 false（安全检测失败之后放行）；
 * 核对（check）和真正动手（写标记 / 清除）之间，目录可能被换成指向别处的链接。这里用钩子把「刚核对完就被换掉」确定地排出来，不靠计时。
 */
public class PluginDataStoreHardeningTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @After public void resetHook() { PluginDataStore.betweenCheckAndAction = null; }

    /** 建一个指到别处的目录链接：能建符号链接就建，不行时建 junction；两种都建不了返回 false（调用方跳过） */
    private static boolean redirect(Path link, Path target) throws Exception {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException noPrivilege) {
            if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return false;
        }
        Process maker = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start();
        try (java.io.InputStream in = maker.getInputStream()) {
            while (in.read() >= 0) { }
        }
        return maker.waitFor() == 0 && Files.exists(link, LinkOption.NOFOLLOW_LINKS);
    }

    /** 这台机器能不能建指到别处的目录链接（能：后面的两个用例才跑） */
    private boolean canRedirect() throws Exception {
        Path probeRoot = tmp.newFolder("probe").toPath();
        Path target = tmp.newFolder("probe-target").toPath();
        Path link = probeRoot.resolve("link");
        if (!redirect(link, target)) return false;
        Files.delete(link);
        return true;
    }

    private static void removeTree(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                if (e != null) throw e;
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** 属性读不出来 = 当作会把写到别处去；路径不存在 = 没有东西可以重定向 */
    @Test public void unreadableAttributesCountAsARedirect() throws Exception {
        Path dir = Files.createDirectories(tmp.newFolder("dir").toPath());
        BasicFileAttributes real = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        assertFalse("普通目录", PluginDataStore.redirects(dir, () -> real));
        assertFalse("路径不存在", PluginDataStore.redirects(dir, () -> {
            throw new java.io.UncheckedIOException(new NoSuchFileException(dir.toString()));
        }));
        assertTrue("读不了属性：当作重定向（以前返回 false）", PluginDataStore.redirects(dir, () -> {
            throw new java.io.UncheckedIOException(new AccessDeniedException(dir.toString()));
        }));
        assertTrue("别的读不了（运行时异常）同样当作重定向", PluginDataStore.redirects(dir, () -> {
            throw new IllegalStateException("attributes unavailable");
        }));
    }

    /** 核对通过之后、写标记之前，数据目录被换成指向别处的链接：不往里写 */
    @Test public void aDataDirectorySwappedForALinkAfterTheCheckIsNotWrittenTo() throws Exception {
        Assume.assumeTrue("这台机器上既建不了符号链接也建不了 junction", canRedirect());
        Path root = tmp.newFolder("data").toPath();
        Path real = tmp.newFolder("elsewhere").toPath();
        PluginDataStore store = new PluginDataStore(root);
        Path dir = store.dir("demo");
        PluginDataStore.betweenCheckAndAction = () -> {
            try {
                Files.createDirectories(dir);
                removeTree(dir);
                assertTrue(redirect(dir, real));
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        try {
            store.provision("demo", "1.0.0");
            fail("刚核对完就被换成链接的目录：不往里写");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("不往里写"));
        }
        assertEquals("链接背后的目录里什么都没写", 0, real.toFile().list().length);
    }

    /** 核对通过之后、开始删除之前，数据目录被换成指向别处的链接：不清除，更不顺着链接删到别处 */
    @Test public void aDataDirectorySwappedForALinkAfterTheCheckIsNotPurgedThrough() throws Exception {
        Assume.assumeTrue("这台机器上既建不了符号链接也建不了 junction", canRedirect());
        Path root = tmp.newFolder("data").toPath();
        PluginDataStore store = new PluginDataStore(root);
        Path dir = store.provision("demo", "1.0.0");
        Path real = tmp.newFolder("elsewhere").toPath();
        Path victim = Files.write(real.resolve("precious.txt"), "must survive".getBytes(StandardCharsets.UTF_8));
        PluginDataStore.betweenCheckAndAction = () -> {
            try {
                removeTree(dir);
                assertTrue(redirect(dir, real));
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        try {
            store.purge("demo");
            fail("刚核对完就被换成链接的目录：不清除");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("不清除"));
        }
        assertTrue("没有顺着链接删到别处", Files.exists(victim));
        assertEquals("must survive", new String(Files.readAllBytes(victim), StandardCharsets.UTF_8));
    }
}
