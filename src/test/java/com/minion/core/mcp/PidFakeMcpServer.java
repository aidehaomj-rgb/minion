package com.minion.core.mcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 测试用伪 MCP 服务器：启动时把自己的进程号写到第一个参数指定的文件里，然后与 {@link FakeMcpServer} 一样应答。
 * 供“停用插件 / 注销托管服务器后子进程必须退出”这类断言用——测试拿到进程号后可以核对它确实结束了。
 */
public class PidFakeMcpServer {
    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            String pid = java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
            Files.write(Paths.get(args[0]), pid.getBytes(StandardCharsets.UTF_8));
        }
        FakeMcpServer.main(new String[0]);
    }
}
