package com.minion.core.mcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 测试用伪 MCP 服务器：启动时把子进程环境里 PYTHONDONTWRITEBYTECODE 的值写到第一个参数指定的文件里，
 * 然后与 {@link FakeMcpServer} 一样应答。供「MCP 子进程带不带某个环境变量」这类断言用。
 */
public class EnvFakeMcpServer {
    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            String value = System.getenv("PYTHONDONTWRITEBYTECODE");
            Files.write(Paths.get(args[0]), String.valueOf(value).getBytes(StandardCharsets.UTF_8));
        }
        FakeMcpServer.main(new String[0]);
    }
}
