package com.minion;

import com.minion.core.cli.MinionCli;
import org.junit.Test;

import static org.junit.Assert.*;

/** Packaged entry-point routing: duplex SDK input is not a version-only invocation. */
public class BootCliRoutingTest {
    @Test public void duplexWithoutPositionalPromptEntersHeadlessRunner() {
        MinionCli.Args args = MinionCli.parse(new String[]{"--input-format", "stream-json",
                "--output-format", "stream-json", "--bare", "-c"});
        assertEquals("stream-json", args.inputFormat);
        assertNull(args.prompt);
        assertFalse(Boot.versionOnly(args));
    }

    @Test public void versionAndMissingSinglePromptKeepTheirExistingMeaning() {
        assertTrue(Boot.versionOnly(MinionCli.parse(new String[]{"--version"})));
        assertTrue(Boot.versionOnly(MinionCli.parse(new String[]{"-p"})));
        assertFalse(Boot.versionOnly(MinionCli.parse(new String[]{"-p", "普通问答"})));
    }
}
