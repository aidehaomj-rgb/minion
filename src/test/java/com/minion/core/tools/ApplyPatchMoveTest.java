package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.agent.Session;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.checkpoint.MessageRewindService;
import com.minion.core.config.Config;
import com.minion.core.llm.Message;
import com.minion.core.security.ReadStateStore;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** ApplyPatch *** Move to：改名/移动的原子事务、回滚、冲突预检与开关 */
public class ApplyPatchMoveTest {

    private static final byte[] UTF8_BOM = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    // ---- 1. 纯改名（0 个 hunk）：原始字节逐字节搬运 ----

    @Test public void renameOnlyCarriesTheOriginalBytesUntouched() throws Exception {
        Path root = root();
        byte[] bomCrlf = join(UTF8_BOM, utf8("第一行\r\nsecond line\r\n"));
        byte[] gbk = "中文内容\r\n第二行\r\n".getBytes(Charset.forName("GBK"));
        file("bom.txt", bomCrlf);
        file("gbk.txt", gbk);
        String patch = "*** Begin Patch\n*** Update File: bom.txt\n*** Move to: nested/dir/renamed.txt\n"
                + "*** Update File: gbk.txt\n*** Move to: gbk-renamed.txt\n*** End Patch";

        assertEquals(Arrays.asList("bom.txt", "nested/dir/renamed.txt", "gbk.txt", "gbk-renamed.txt"),
                ApplyPatchTool.targetPaths(patch));

        ToolResult result = tool().execute(args(patch));

        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("2 个文件（其中 2 个已移动/重命名）"));
        assertFalse(Files.exists(root.resolve("bom.txt")));
        assertFalse(Files.exists(root.resolve("gbk.txt")));
        assertArrayEquals(bomCrlf, Files.readAllBytes(root.resolve("nested/dir/renamed.txt")));
        assertArrayEquals(gbk, Files.readAllBytes(root.resolve("gbk-renamed.txt")));
    }

    @Test public void emptyFileCanBeRenamed() throws Exception {
        Path root = root();
        file("empty.txt", new byte[0]);

        ToolResult result = tool().execute(args(
                "*** Begin Patch\n*** Update File: empty.txt\n*** Move to: empty-renamed.txt\n*** End Patch"));

        assertTrue(result.output, result.ok);
        assertFalse(Files.exists(root.resolve("empty.txt")));
        assertEquals(0, Files.size(root.resolve("empty-renamed.txt")));
    }

    // ---- 2. 移动 + 内容 hunk ----

    @Test public void moveWithHunksUpdatesContentAndKeepsBomAndLineEndings() throws Exception {
        Path root = root();
        file("a.txt", join(UTF8_BOM, utf8("a\r\nb\r\n")));

        ToolResult result = tool().execute(args("*** Begin Patch\n*** Update File: a.txt\n*** Move to: renamed.txt\n"
                + "@@\n-a\n+A\n*** End Patch"));

        assertTrue(result.output, result.ok);
        assertFalse(Files.exists(root.resolve("a.txt")));
        assertArrayEquals(join(UTF8_BOM, utf8("A\r\nb\r\n")), Files.readAllBytes(root.resolve("renamed.txt")));
    }

    @Test public void moveWithHunksRefusesCharactersTheOriginalEncodingCannotHold() throws Exception {
        Path root = root();
        file("gbk.txt", "中文\n".getBytes(Charset.forName("GBK")));

        ToolResult result = tool().execute(args("*** Begin Patch\n*** Update File: gbk.txt\n*** Move to: moved.txt\n"
                + "@@\n-中文\n+中文 😀\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("ENCODING_UNSUPPORTED"));
        assertEquals("中文\n", new String(Files.readAllBytes(root.resolve("gbk.txt")), Charset.forName("GBK")));
        assertFalse(Files.exists(root.resolve("moved.txt")));
    }

    // ---- 3. 多文件混合原子事务 ----

    @Test public void addUpdateMoveAndDeleteSucceedAsOnePatch() throws Exception {
        Path root = root();
        file("u.txt", utf8("u1\n"));
        file("m.txt", utf8("m\n"));
        file("d.txt", utf8("d\n"));

        ToolResult result = tool().execute(args("*** Begin Patch\n*** Add File: added.txt\n+new\n"
                + "*** Update File: u.txt\n@@\n-u1\n+u2\n"
                + "*** Update File: m.txt\n*** Move to: moved/m.txt\n"
                + "*** Delete File: d.txt\n*** End Patch"));

        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("4 个文件（其中 1 个已移动/重命名）"));
        assertEquals("new\n", text(root.resolve("added.txt")));
        assertEquals("u2\n", text(root.resolve("u.txt")));
        assertEquals("m\n", text(root.resolve("moved/m.txt")));
        assertFalse(Files.exists(root.resolve("m.txt")));
        assertFalse(Files.exists(root.resolve("d.txt")));
    }

    @Test public void anExistingMoveTargetRejectsTheWholePatchBeforeAnyWrite() throws Exception {
        Path root = root();
        file("u.txt", utf8("u1\n"));
        file("m.txt", utf8("m\n"));
        file("b.txt", utf8("taken\n"));
        CheckpointStore store = new CheckpointStore(root, root.resolve(".minion/checkpoints"));
        ApplyPatchTool tool = new ApplyPatchTool(new Workspace(root.toString()), null, null, store, null, null, false);

        ToolResult result = tool.execute(args("*** Begin Patch\n*** Update File: u.txt\n@@\n-u1\n+u2\n"
                + "*** Update File: m.txt\n*** Move to: b.txt\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("TARGET_ALREADY_EXISTS"));
        assertTrue(result.output, result.output.contains("移动目标已存在"));
        assertEquals("u1\n", text(root.resolve("u.txt")));
        assertEquals("m\n", text(root.resolve("m.txt")));
        assertEquals("taken\n", text(root.resolve("b.txt")));
        assertTrue("预检拒绝：不创建任何检查点", store.list(Integer.MAX_VALUE).isEmpty());
    }

    @Test public void aDirectoryAtTheMoveTargetIsRejected() throws Exception {
        Path root = root();
        file("a.txt", utf8("x\n"));
        Files.createDirectories(root.resolve("dir"));

        ToolResult result = tool().execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: dir\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("移动目标是已存在的目录"));
        assertEquals("x\n", text(root.resolve("a.txt")));
    }

    // ---- 4. 冲突矩阵：一律在写盘前拒绝，零副作用 ----

    private static final String REJECTED_AS_A_PATH_CONFLICT =
            "已存在|路径冲突|同一路径在补丁中出现多次|文件不存在";

    @Test public void chainedRenamesAreRejectedWhateverIsOnDisk() throws Exception {
        Path root = root();
        file("a.txt", utf8("a\n"));
        String patch = "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n"
                + "*** Update File: b.txt\n*** Move to: c.txt\n*** End Patch";

        // b.txt 不存在：第二段没有源文件
        ToolResult absent = tool().execute(args(patch));
        assertFalse(absent.output, absent.ok);
        assertTrue(absent.output, absent.output.contains("文件不存在")
                || absent.output.contains("同一路径在补丁中出现多次"));

        // b.txt 已存在：第一段的目标已被占用
        file("b.txt", utf8("b\n"));
        ToolResult present = tool().execute(args(patch));
        assertFalse(present.output, present.ok);
        assertTrue(present.output, present.output.contains("移动目标已存在"));

        assertEquals("a\n", text(root.resolve("a.txt")));
        assertEquals("b\n", text(root.resolve("b.txt")));
        assertFalse(Files.exists(root.resolve("c.txt")));
    }

    @Test public void aMoveTargetCannotBeTouchedByAnyOtherOperationInThePatch() throws Exception {
        Path root = root();
        String move = "*** Update File: a.txt\n*** Move to: b.txt\n";
        String[] others = {
            "*** Update File: b.txt\n@@\n-b\n+B\n",
            "*** Add File: b.txt\n+new\n",
            "*** Delete File: b.txt\n",
            "*** Update File: c.txt\n*** Move to: b.txt\n",
            "*** Update File: b.txt\n*** Move to: d.txt\n",
        };
        for (String other : others) {
            // b.txt 在盘上已存在，或者还不存在（Add File 那一段）：两种情况、两种先后顺序都不能漏
            for (boolean bExists : new boolean[]{true, false}) {
                Path work = freshWorkspace();
                file(work, "a.txt", utf8("a\n"));
                file(work, "c.txt", utf8("c\n"));
                if (bExists) file(work, "b.txt", utf8("b\n"));
                for (String patch : new String[]{
                        "*** Begin Patch\n" + move + other + "*** End Patch",
                        "*** Begin Patch\n" + other + move + "*** End Patch"}) {
                    ToolResult result = tool(work).execute(args(patch));
                    assertFalse(patch, result.ok);
                    assertTrue(patch, result.output.matches("(?s).*(" + REJECTED_AS_A_PATH_CONFLICT + ").*"));
                }
                assertEquals("a\n", text(work.resolve("a.txt")));
                assertEquals("c\n", text(work.resolve("c.txt")));
                assertEquals("b.txt 只能保持补丁前的状态", bExists ? "b\n" : null,
                        Files.exists(work.resolve("b.txt")) ? text(work.resolve("b.txt")) : null);
                assertFalse(Files.exists(work.resolve("d.txt")));
            }
        }
    }

    @Test public void twoMovesCannotShareOneTarget() throws Exception {
        Path root = root();
        file("a.txt", utf8("a\n"));
        file("c.txt", utf8("c\n"));

        ToolResult result = tool().execute(args("*** Begin Patch\n*** Update File: a.txt\n*** Move to: same.txt\n"
                + "*** Update File: c.txt\n*** Move to: same.txt\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("路径冲突"));
        assertEquals("a\n", text(root.resolve("a.txt")));
        assertEquals("c\n", text(root.resolve("c.txt")));
        assertFalse(Files.exists(root.resolve("same.txt")));
    }

    @Test public void theSameSourcePathAndTheSamePathAreRejected() throws Exception {
        Path root = root();
        file("a.txt", utf8("a\n"));

        ToolResult same = tool().execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: ./a.txt\n*** End Patch"));
        assertFalse(same.output, same.ok);
        assertTrue(same.output, same.output.contains("源路径与目标路径相同"));

        ToolResult twice = tool().execute(args("*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n"
                + "*** Update File: a.txt\n*** Move to: c.txt\n*** End Patch"));
        assertFalse(twice.output, twice.ok);
        assertTrue(twice.output, twice.output.contains("同一路径在补丁中出现多次"));

        assertEquals("a\n", text(root.resolve("a.txt")));
        assertFalse(Files.exists(root.resolve("b.txt")));
        assertFalse(Files.exists(root.resolve("c.txt")));
    }

    @Test public void aMoveTargetOutsideTheWorkspaceIsRejectedEvenWhenTheSourceIsInside() throws Exception {
        Path root = root();
        file("a.txt", utf8("a\n"));
        Path outside = root.getParent().resolve("moved-outside-" + System.nanoTime() + ".txt");
        String patch = "*** Begin Patch\n*** Update File: a.txt\n*** Move to: " + outside.toString() + "\n*** End Patch";

        ToolResult result = tool().execute(args(patch));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("PATH_OUTSIDE_WORKSPACE"));
        assertEquals("a\n", text(root.resolve("a.txt")));
        assertFalse(Files.exists(outside));
    }

    @Test public void aMoveTargetInAnExtraDirNeedsThatDirToBeGrantedJustLikeAWriteThere() throws Exception {
        Path root = root();
        file("a.txt", utf8("a\n"));
        // 这两个目录必须真的在工作区之外（TemporaryFolder 的子目录都在工作区里面）
        Path skills = Files.createTempDirectory("apm-skills");
        Path sessionTmp = Files.createTempDirectory("apm-session-tmp");
        String[] targets = {skills.resolve("moved.txt").toString(), sessionTmp.resolve("moved.txt").toString(),
                "../skills/moved.txt"};

        // 没有把这两个目录授予这个工具：目标在工作区之外，又没有越界审批，一律拒绝
        for (String target : targets) {
            ToolResult result = tool().execute(args(
                    "*** Begin Patch\n*** Update File: a.txt\n*** Move to: " + target + "\n*** End Patch"));
            assertFalse(target, result.ok);
            assertTrue(target, result.output.contains("工作路径之外"));
        }
        assertEquals("a\n", text(root.resolve("a.txt")));
        assertFalse(Files.exists(skills.resolve("moved.txt")));
        assertFalse(Files.exists(sessionTmp.resolve("moved.txt")));

        // 目录已授予（与把工作区外的文件当作补丁源是同一条规则）：可以移动进去
        ApplyPatchTool granted = new ApplyPatchTool(new Workspace(root.toString()),
                skills.toString(), sessionTmp.toString(), null, null, null, false);
        ToolResult allowed = granted.execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: "
                + skills.resolve("moved.txt").toString().replace('\\', '/') + "\n*** End Patch"));
        assertTrue(allowed.output, allowed.ok);
        assertFalse(Files.exists(root.resolve("a.txt")));
        assertEquals("a\n", text(skills.resolve("moved.txt")));
    }

    @Test public void aCrossDriveMoveIsRejected() throws Exception {
        Assume.assumeTrue(isWindows());
        Path root = root();
        file("a.txt", utf8("a\n"));
        String otherDrive = root.getRoot().toString().toLowerCase(java.util.Locale.ROOT).startsWith("z:") ? "y:" : "z:";

        ToolResult result = tool().execute(args("*** Begin Patch\n*** Update File: a.txt\n*** Move to: "
                + otherDrive + "\\moved.txt\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("不支持跨盘移动"));
        assertEquals("a\n", text(root.resolve("a.txt")));
    }

    @Test public void misplacedRepeatedOrEmptyMoveToLinesAreFormatErrors() throws Exception {
        Path root = root();
        file("a.txt", utf8("x\n"));
        String[] bad = {
            "*** Begin Patch\n*** Add File: x.txt\n+hi\n*** Move to: y.txt\n*** End Patch",
            "*** Begin Patch\n*** Delete File: a.txt\n*** Move to: y.txt\n*** End Patch",
            "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n*** Move to: c.txt\n*** End Patch",
            "*** Begin Patch\n*** Update File: a.txt\n@@\n-x\n+y\n*** Move to: b.txt\n*** End Patch",
            "*** Begin Patch\n*** Move to: b.txt\n*** End Patch",
            "*** Begin Patch\n*** Update File: a.txt\n*** Move to:   \n*** End Patch",
        };

        for (String patch : bad) {
            ToolResult result = tool().execute(args(patch));
            assertFalse(patch, result.ok);
            assertTrue(patch, result.output.contains("补丁格式错误"));
        }
        assertEquals("x\n", text(root.resolve("a.txt")));
        assertEquals(Arrays.asList("a.txt"), names(root));
    }

    @Test public void aMoveWithAContextOnlyHunkKeepsTheOriginalBytes() throws Exception {
        Path root = root();
        byte[] original = join(UTF8_BOM, utf8("x\r\n"));
        file("a.txt", original);

        ToolResult result = tool().execute(args("*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n"
                + "@@\n x\n*** End Patch"));

        assertTrue(result.output, result.ok);
        assertArrayEquals(original, Files.readAllBytes(root.resolve("b.txt")));
    }

    // ---- 5. 并发/外部改写保护 ----

    @Test public void aTargetCreatedByAnExternalWriterDuringThePatchRejectsEverything() throws Exception {
        Path root = root();
        file("a.txt", utf8("a\n"));
        file("u.txt", utf8("u\n"));
        Path target = root.resolve("b.txt");
        ApplyPatchTool tool = tool();
        tool.beforeWriteHook = () -> {
            try { Files.write(target, utf8("external\n")); }
            catch (IOException e) { throw new IllegalStateException(e); }
        };

        ToolResult result = tool.execute(args("*** Begin Patch\n*** Update File: u.txt\n@@\n-u\n+U\n"
                + "*** Update File: a.txt\n*** Move to: b.txt\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("移动目标在补丁计算期间已被外部创建"));
        assertEquals("a\n", text(root.resolve("a.txt")));
        assertEquals("u\n", text(root.resolve("u.txt")));
        assertEquals("external\n", text(target));
    }

    @Test public void aSourceChangedByAnExternalWriterDuringThePatchRejectsEverything() throws Exception {
        Path root = root();
        file("a.txt", utf8("a\n"));
        ApplyPatchTool tool = tool();
        tool.beforeWriteHook = () -> {
            try { Files.write(root.resolve("a.txt"), utf8("changed externally\n")); }
            catch (IOException e) { throw new IllegalStateException(e); }
        };

        ToolResult result = tool.execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n*** End Patch"));

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("已被外部修改"));
        assertEquals("changed externally\n", text(root.resolve("a.txt")));
        assertFalse(Files.exists(root.resolve("b.txt")));
    }

    // ---- 6. 回滚：排在移动之后的写盘失败，已移动的项完整退回 ----

    @Test public void aFailedWriteAfterTheMoveRollsTheMoveBack() throws Exception {
        String[] moves = {
            "*** Move to: b.txt\n",
            "*** Move to: b.txt\n@@\n-x\n+y\n",
            "*** Move to: A.txt\n",
            "*** Move to: A.txt\n@@\n-x\n+y\n",
        };
        for (String move : moves) {
            Path root = freshWorkspace();
            file(root, "a.txt", utf8("x\n"));
            // “sub”是普通文件：Add File sub/new.txt 建父目录时必然失败
            file(root, "sub", utf8("not a directory\n"));

            ToolResult result = tool(root).execute(args("*** Begin Patch\n*** Update File: a.txt\n" + move
                    + "*** Add File: sub/new.txt\n+n\n*** End Patch"));

            assertFalse(move, result.ok);
            assertTrue(move, result.output.contains("原子补丁写盘失败"));
            assertTrue(move, result.output.contains("已回滚 1 个已写文件"));
            assertEquals(move, "x\n", text(root.resolve("a.txt")));
            assertEquals(move, Arrays.asList("a.txt", "sub"), names(root));
        }
    }

    @Test public void aMoveWhoseSourceCannotBeDeletedLeavesNoTargetBehind() throws Exception {
        Assume.assumeTrue(isWindows());
        Path root = root();
        Path source = file("a.txt", utf8("a\n"));

        ToolResult result;
        // 另一个句柄持有源文件（不允许共享删除）：目标写出后删除源会失败
        try (FileInputStream held = new FileInputStream(source.toFile())) {
            assertTrue(held.read() >= 0);
            result = tool().execute(args(
                    "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n*** End Patch"));
        }

        assertFalse(result.output, result.ok);
        assertTrue(result.output, result.output.contains("删除源文件失败"));
        assertTrue(result.output, result.output.contains("已回滚 1 个已写文件"));
        assertEquals("a\n", text(source));
        assertFalse(Files.exists(root.resolve("b.txt")));
    }

    // ---- 7. 默认开启，开关关闭时拒绝 ----

    @Test public void moveIsOnWithoutAnyConfigAndOffWhenTheSwitchSaysSo() throws Exception {
        Path root = root();
        file("a.txt", utf8("x\n"));
        ApplyPatchTool bare = tool();

        ToolResult on = bare.execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n*** End Patch"));
        assertTrue(on.output, on.ok);
        assertFalse(Files.exists(root.resolve("a.txt")));
        assertEquals("x\n", text(root.resolve("b.txt")));

        Path other = freshWorkspace();
        file(other, "a.txt", utf8("x\n"));
        ApplyPatchTool switchedOff = tool(other);
        Path cfgOff = tmp.newFolder("cfg-off").toPath();
        Files.write(cfgOff.resolve("config.properties"), utf8("applyPatch.move.enabled=false\n"));
        switchedOff.setConfig(Config.load(cfgOff));
        ToolResult off = switchedOff.execute(args("*** Begin Patch\n*** Update File: a.txt\n*** Move to: c.txt\n"
                + "@@\n-x\n+y\n*** End Patch"));
        assertFalse(off.output, off.ok);
        assertTrue(off.output, off.output.contains("applyPatch.move.enabled 当前关闭"));
        assertTrue(off.output, off.output.contains("git mv"));
        assertEquals("x\n", text(other.resolve("a.txt")));
        assertFalse(Files.exists(other.resolve("c.txt")));

        ApplyPatchTool shipped = tool(other);
        // 目录里没有外部配置：Config.load 按出厂模板生成一份
        shipped.setConfig(Config.load(tmp.newFolder("cfg-shipped").toPath()));
        ToolResult byDefault = shipped.execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: d.txt\n*** End Patch"));
        assertTrue("出厂模板 applyPatch.move.enabled=true: " + byDefault.output, byDefault.ok);
        assertEquals("x\n", text(other.resolve("d.txt")));
    }

    // ---- 8. 路径锁：移动目标在改名落盘前后都被锁住 ----

    @Test public void theMoveTargetStaysLockedWhileTheMoveIsBeingWritten() throws Exception {
        Path root = root();
        file("a.txt", utf8("moved\n"));
        ApplyPatchTool mover = tool();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        mover.beforeWriteHook = blockingHook(entered, release);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        long originalWait = PathLocks.WAIT_SECONDS;
        try {
            Future<ToolResult> moving = pool.submit(() -> mover.execute(args(
                    "*** Begin Patch\n*** Update File: a.txt\n*** Move to: c.txt\n*** End Patch")));
            assertTrue(entered.await(30, TimeUnit.SECONDS));

            PathLocks.WAIT_SECONDS = 0;
            ToolResult add = tool().execute(args("*** Begin Patch\n*** Add File: c.txt\n+added\n*** End Patch"));
            PathLocks.WAIT_SECONDS = originalWait;

            assertFalse(add.output, add.ok);
            assertTrue(add.output, add.output.contains("正被其他操作占用"));
            assertFalse(Files.exists(root.resolve("c.txt")));

            release.countDown();
            ToolResult done = moving.get(30, TimeUnit.SECONDS);
            assertTrue(done.output, done.ok);
        } finally {
            PathLocks.WAIT_SECONDS = originalWait;
            release.countDown();
            pool.shutdownNow();
        }
        assertEquals("moved\n", text(root.resolve("c.txt")));
        assertFalse(Files.exists(root.resolve("a.txt")));
    }

    @Test public void aWriterHoldingTheTargetLockBlocksAMoveOntoThatTarget() throws Exception {
        Path root = root();
        file("a.txt", utf8("keep\n"));
        ApplyPatchTool adder = tool();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        adder.beforeWriteHook = blockingHook(entered, release);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        long originalWait = PathLocks.WAIT_SECONDS;
        try {
            Future<ToolResult> adding = pool.submit(() -> adder.execute(args(
                    "*** Begin Patch\n*** Add File: c.txt\n+added\n*** End Patch")));
            assertTrue(entered.await(30, TimeUnit.SECONDS));

            PathLocks.WAIT_SECONDS = 0;
            ToolResult move = tool().execute(args(
                    "*** Begin Patch\n*** Update File: a.txt\n*** Move to: c.txt\n*** End Patch"));
            PathLocks.WAIT_SECONDS = originalWait;

            assertFalse(move.output, move.ok);
            assertTrue(move.output, move.output.contains("正被其他操作占用"));
            assertEquals("keep\n", text(root.resolve("a.txt")));

            release.countDown();
            ToolResult done = adding.get(30, TimeUnit.SECONDS);
            assertTrue(done.output, done.ok);
        } finally {
            PathLocks.WAIT_SECONDS = originalWait;
            release.countDown();
            pool.shutdownNow();
        }
        assertEquals("added\n", text(root.resolve("c.txt")));
        assertEquals("keep\n", text(root.resolve("a.txt")));
    }

    // ---- 9. 检查点与 /rewind ----

    @Test public void rewindPutsTheMovedFileBackAtItsOriginalPath() throws Exception {
        Path work = tmp.newFolder("ws").toPath();
        CheckpointStore store = new CheckpointStore(work, work.resolve(".minion/checkpoints/s1"));
        MessageRewindService service = new MessageRewindService(store);
        Session session = Session.create(work.toString(), "model");
        session.id = "s1";
        Message request = Message.realUser("把 a.txt 改名");
        session.messages.add(request);
        service.capture(request);

        Path source = work.resolve("a.txt");
        Files.write(source, utf8("v1\n"));
        ApplyPatchTool tool = new ApplyPatchTool(new Workspace(work.toString()), null, null, store, null, null, false);
        ToolResult result = tool.execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n*** End Patch"));
        assertTrue(result.output, result.ok);

        List<CheckpointStore.Entry> entries = store.list(Integer.MAX_VALUE);
        assertEquals(1, entries.size());
        assertEquals(source.toAbsolutePath().normalize().toString(), entries.get(0).target);
        assertTrue(entries.get(0).existed);
        assertEquals("ApplyPatch", entries.get(0).action);
        assertEquals("<missing>", entries.get(0).afterHash);

        MessageRewindService.Result rewound = service.rewind(session, request.eventId, "code", null);

        assertTrue(rewound.notes.toString(), rewound.ok);
        assertEquals(1, rewound.filesRestored);
        assertEquals("v1\n", text(source));
        // 现有检查点只给源文件建了条目：回退把源文件放回原处，移动后的 b.txt 不会被清理
        // （与 Add File 的新文件回退后保留是同一类边界）
        assertEquals("v1\n", text(work.resolve("b.txt")));
    }

    // ---- Windows 仅大小写改名 ----

    @Test public void aCaseOnlyRenameChangesExactlyTheSpellingOfTheName() throws Exception {
        Assume.assumeTrue(isWindows());
        Path root = root();
        file("a.txt", utf8("x\n"));

        ToolResult renamed = tool().execute(args(
                "*** Begin Patch\n*** Update File: a.txt\n*** Move to: A.txt\n*** End Patch"));

        assertTrue(renamed.output, renamed.ok);
        assertEquals(Arrays.asList("A.txt"), names(root));
        assertEquals("x\n", text(root.resolve("A.txt")));

        ToolResult edited = tool().execute(args("*** Begin Patch\n*** Update File: A.txt\n*** Move to: a.TXT\n"
                + "@@\n-x\n+y\n*** End Patch"));

        assertTrue(edited.output, edited.ok);
        assertEquals(Arrays.asList("a.TXT"), names(root));
        assertEquals("y\n", text(root.resolve("a.TXT")));
    }

    // ---- 先读后改（CC 语义）----

    @Test public void underCcSemanticsAMoveNeedsTheSourceReadFirst() throws Exception {
        Path root = root();
        Path source = file("a.txt", utf8("x\n"));
        ReadStateStore readState = new ReadStateStore();
        ApplyPatchTool tool = new ApplyPatchTool(new Workspace(root.toString()), null, null, null, null, readState, true);
        String patch = "*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n*** End Patch";

        ToolResult refused = tool.execute(args(patch));
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("尚未 Read"));

        readState.record(ReadStateStore.keyOf(source), "x\n", ReadStateStore.sha256(source), "", 0L, 0, 0, false, false);
        ToolResult allowed = tool.execute(args(patch));
        assertTrue(allowed.output, allowed.ok);
        assertNull("源路径不再算作已读", readState.get(ReadStateStore.keyOf(source)));
        assertNull("目标路径是另一个文件，改它之前必须重新 Read", readState.get(ReadStateStore.keyOf(root.resolve("b.txt"))));
    }

    // ---- helpers ----

    private static Runnable blockingHook(CountDownLatch entered, CountDownLatch release) {
        return () -> {
            entered.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("等待放行超时");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };
    }

    private Path root() throws IOException {
        return tmp.getRoot().toPath().toAbsolutePath().normalize();
    }

    private Path freshWorkspace() throws IOException {
        return tmp.newFolder("ws-" + System.nanoTime()).toPath().toAbsolutePath().normalize();
    }

    private ApplyPatchTool tool() throws IOException {
        return tool(root());
    }

    private static ApplyPatchTool tool(Path workspace) {
        return new ApplyPatchTool(new Workspace(workspace.toString()));
    }

    private Path file(String name, byte[] bytes) throws IOException {
        return file(root(), name, bytes);
    }

    private static Path file(Path workspace, String name, byte[] bytes) throws IOException {
        Path path = workspace.resolve(name);
        Files.createDirectories(path.getParent());
        Files.write(path, bytes);
        return path;
    }

    private static List<String> names(Path dir) throws IOException {
        List<String> out = new ArrayList<String>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path path : stream) out.add(path.getFileName().toString());
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static JsonObject args(String patch) {
        JsonObject args = new JsonObject();
        args.addProperty("patch", patch);
        return args;
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] join(byte[] head, byte[] tail) {
        byte[] out = new byte[head.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(tail, 0, out, head.length, tail.length);
        return out;
    }

    private static String text(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }
}
