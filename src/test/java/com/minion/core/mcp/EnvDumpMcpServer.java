package com.minion.core.mcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 测试用伪 MCP 服务器（能力补齐 WP16）：启动时把它拿到的环境变量写进一个文件，然后与 {@link FakeMcpServer} 一样应答。
 * 供「插件的用户配置是不是只把声明过的那几项交给了子进程」这类断言用。
 *
 * <pre>
 * 环境变量 ENV_DUMP：落盘文件的位置（经 env 给，不当启动参数：参数里的文件在第二次运行时已经存在，
 *                    会被当成引用脚本进信任指纹，批准就对不上了）
 * args: &lt;变量名&gt;...
 *   每个变量名一行 {@code 名=值}；最后加一行 {@code NAMES=,...}，是这个进程全部环境变量的名字（只有名字）
 * </pre>
 * 先写临时文件再替换，读的一方不会读到写了一半的内容。
 */
public class EnvDumpMcpServer {
    public static final String DUMP_ENV = "ENV_DUMP";

    public static void main(String[] args) throws Exception {
        StringBuilder out = new StringBuilder();
        for (String name : args) out.append(name).append('=').append(System.getenv(name)).append('\n');
        List<String> names = new ArrayList<String>(System.getenv().keySet());
        Collections.sort(names);
        out.append("NAMES=").append(String.join(",", names)).append('\n');
        Path target = Paths.get(System.getenv(DUMP_ENV));
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(temporary, out.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        FakeMcpServer.main(new String[0]);
    }

    private EnvDumpMcpServer() { }
}
