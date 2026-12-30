package com.minion.gui.chat;

import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 对话界面样式判定复用 Config.chatMode() 之后的结果与原来的写法一致（只调静态判定，不初始化界面工具链）。 */
public class TranscriptViewFlowModeEquivalenceTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private int seq;

    private boolean flowWith(String modeInConfig) throws Exception {
        Path dir = temp.newFolder("cfg" + seq++).toPath();
        if (modeInConfig != null) {
            Files.write(dir.resolve("config.properties"), ("ui.chat.mode=" + modeInConfig + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return TranscriptView.isFlow(Config.load(dir));
    }

    @Test public void chatModeDefaultsToFlowAndOnlyClassicSwitches() throws Exception {
        assertTrue("缺省", flowWith(null));
        assertTrue(flowWith("flow"));
        assertFalse(flowWith("classic"));
        assertFalse(flowWith(" classic "));
        assertFalse(flowWith("CLASSIC"));
        assertFalse(flowWith("Classic"));
        assertTrue(flowWith("unknown-mode"));
        assertTrue("没有配置也是新对话界面", TranscriptView.isFlow(null));
    }
}
