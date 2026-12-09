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

    /**
     * 覆盖项也可以经环境变量 MINION_CONFIG 交给进程（一行一条 key=value）：评测父进程这样把密钥交给子进程，
     * 不写进命令行（2026-12-09 审计 P1 #20）。两边都写了的，命令行的赢
     */
    @Test public void overridesCanBeHandedOverThroughTheEnvironmentInsteadOfTheCommandLine() {
        java.util.Map<String, String> env = new java.util.HashMap<String, String>();
        env.put(com.minion.core.config.ConfigOverrides.ENV_NAME,
                "model.key=secret-one\n\nmodel.url=http://127.0.0.1:1/x\r\nmodel.name=from-env");
        MinionCli.Args args = MinionCli.parse(new String[]{"-p", "hi", "--config", "model.name=from-cli"}, env);
        assertEquals(java.util.Arrays.asList("model.key=secret-one", "model.url=http://127.0.0.1:1/x",
                "model.name=from-env", "model.name=from-cli"), args.configOverrides);
        assertEquals("位置参数不受影响", "hi", args.prompt);
        assertTrue("没设这个变量时是空列表",
                MinionCli.parse(new String[]{"-p", "hi"}, new java.util.HashMap<String, String>()).configOverrides.isEmpty());
        assertTrue("设了但只有空白也等于没设", MinionCli.parse(new String[]{"-p"},
                java.util.Collections.singletonMap(com.minion.core.config.ConfigOverrides.ENV_NAME, "  \n \n"))
                .configOverrides.isEmpty());
        try {
            MinionCli.parse(new String[]{"-p"},
                    java.util.Collections.singletonMap(com.minion.core.config.ConfigOverrides.ENV_NAME, "model.key"));
            fail("环境变量里不是 key=value 的写法要报错，不能悄悄忽略");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("model.key"));
        }
        assertEquals("MINION_CONFIG 是登记在册的通道，不算拼错的 MINION_* 变量", java.util.Collections.emptyList(),
                com.minion.core.config.EnvMapping.unknownMinionEnv(
                        java.util.Collections.singletonMap(com.minion.core.config.ConfigOverrides.ENV_NAME, "a=1")));
    }
}
