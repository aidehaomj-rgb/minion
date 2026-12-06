package com.minion.core.cli;

import org.junit.Test;

import static org.junit.Assert.*;

/** -c / --continue / -r / --resume parsing; actual durable selection is covered by HeadlessSessionsTest. */
public class MinionCliResumeTest {

    private static void assertAccepted(String[] argv, String id) {
        MinionCli.Args args = MinionCli.parse(argv);
        assertTrue(args.resume);
        assertEquals(id, args.resumeId);
        assertTrue(args.isCliMode());
    }

    @Test public void headlessModeAcceptsContinueAndExactResume() {
        assertAccepted(new String[]{"-p", "-c", "继续"}, null);
        assertAccepted(new String[]{"-p", "--continue", "继续"}, null);
        assertAccepted(new String[]{"-p", "-r", "abc123", "继续"}, "abc123");
        assertAccepted(new String[]{"-p", "--resume", "abc123", "继续"}, "abc123");
        assertAccepted(new String[]{"--resume=abc123", "-p", "继续"}, "abc123");
        assertAccepted(new String[]{"--output-format", "stream-json", "-c", "继续"}, null);
        assertAccepted(new String[]{"--input-format", "stream-json", "--resume", "abc123"}, "abc123");
        assertAccepted(new String[]{"-pc", "继续"}, null);
    }

    @Test public void withoutResumeFlagsHeadlessParsingIsUnchanged() {
        MinionCli.Args args = MinionCli.parse(new String[]{"-p", "继续"});
        assertFalse(args.resume);
        assertTrue(args.isCliMode());
    }

    @Test public void guiModeStillParsesTheFlags() {
        MinionCli.Args c = MinionCli.parse(new String[]{"-c", "--bare", "继续"});
        assertTrue(c.resume);
        assertFalse(c.isCliMode());
        MinionCli.Args r = MinionCli.parse(new String[]{"-r", "abc123"});
        assertTrue(r.resume);
        assertEquals("abc123", r.resumeId);
    }
}
