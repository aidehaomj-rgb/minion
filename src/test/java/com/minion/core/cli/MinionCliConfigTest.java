package com.minion.core.cli;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/** --config key=value：只覆盖本次进程的配置项（冒烟 / 评测给单个用例换输出上限、上下文窗口）。 */
public class MinionCliConfigTest {
    @Test public void configFlagIsRepeatableAndAcceptsBothSpellings() {
        MinionCli.Args args = MinionCli.parse(new String[]{"-p", "读取 a.txt", "--config", "model.maxOutputTokens=400",
                "--config=model.maxContextTokens=8192", "--config", "note=a=b"});
        assertEquals(Arrays.asList("model.maxOutputTokens=400", "model.maxContextTokens=8192", "note=a=b"),
                args.configOverrides);
        assertEquals("值里的等号不拆", "note=a=b", args.configOverrides.get(2));
        assertEquals("位置参数不受影响", "读取 a.txt", args.prompt);
        assertTrue(MinionCli.isCliInvocation(new String[]{"--config", "a=1", "-p", "hi"}));
    }

    @Test public void missingValueIsAnErrorAndUnknownFlagsStayRejected() {
        try {
            MinionCli.parse(new String[]{"-p", "hi", "--config"});
            fail("--config 缺值要报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--config"));
        }
        try {
            MinionCli.parse(new String[]{"-p", "hi", "--configuration", "a=1"});
            fail("拼错的参数名不能被当成 --config");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--configuration"));
        }
        assertTrue("不给 --config 时是空列表", MinionCli.parse(new String[]{"-p", "hi"}).configOverrides.isEmpty());
    }
}
