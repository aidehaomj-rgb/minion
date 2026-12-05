package com.minion.core.cli;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * -c / --continue / -r / --resume 在无界面模式下的处理（2026-12-06）。
 *
 * <p>原先这两个参数被解析后没有任何代码使用：命令行照常新建会话跑一遍，调用方以为接着上次的会话，
 * 拿到的却是不带上下的新回答。</p>
 */
public class MinionCliResumeTest {

    private static void assertRejected(String[] argv) {
        try {
            MinionCli.parse(argv);
            fail("无界面模式带续跑参数应当报错: " + String.join(" ", argv));
        } catch (IllegalArgumentException rejected) {
            assertTrue(rejected.getMessage(), rejected.getMessage().contains("不支持续跑"));
            assertTrue("要说清是哪几个参数: " + rejected.getMessage(),
                    rejected.getMessage().contains("-c") && rejected.getMessage().contains("--resume"));
        }
    }

    @Test public void headlessModeRejectsContinueAndResumeInsteadOfStartingANewSession() {
        assertRejected(new String[]{"-p", "-c", "继续"});
        assertRejected(new String[]{"-p", "--continue", "继续"});
        assertRejected(new String[]{"-p", "-r", "abc123", "继续"});
        assertRejected(new String[]{"-p", "--resume", "abc123", "继续"});
        assertRejected(new String[]{"--resume=abc123", "-p", "继续"});
        assertRejected(new String[]{"--output-format", "stream-json", "-c", "继续"});
        assertRejected(new String[]{"--input-format", "stream-json", "--resume", "abc123"});
        assertRejected(new String[]{"-pc", "继续"});   // 短参数组合里的 c 也算
    }

    @Test public void withoutResumeFlagsHeadlessParsingIsUnchanged() {
        MinionCli.Args args = MinionCli.parse(new String[]{"-p", "继续"});
        assertFalse(args.resume);
        assertTrue(args.isCliMode());
    }

    /** 界面模式不读这两个参数（原样保留），解析阶段不能因为它们报错 */
    @Test public void guiModeStillParsesTheFlags() {
        MinionCli.Args c = MinionCli.parse(new String[]{"-c", "--bare", "继续"});
        assertTrue(c.resume);
        assertFalse(c.isCliMode());
        MinionCli.Args r = MinionCli.parse(new String[]{"-r", "abc123"});
        assertTrue(r.resume);
        assertEquals("abc123", r.resumeId);
    }
}
