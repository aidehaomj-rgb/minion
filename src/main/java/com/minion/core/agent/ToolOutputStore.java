package com.minion.core.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Keep full tool output on disk; send a bounded preview and a real Read-able pointer. */
public final class ToolOutputStore {
    private final Path dir;
    public ToolOutputStore(String workDir, String scope) {
        dir=Paths.get(workDir).toAbsolutePath().normalize().resolve(".minion/tool-results")
                .resolve(scope.replaceAll("[^a-zA-Z0-9_-]","_"));
    }
    public String forContext(String output) {
        if(output==null||output.length()<=8000) return output;
        try {
            Files.createDirectories(dir);
            Path file=dir.resolve(UUID.randomUUID().toString()+".txt");
            Files.write(file,output.getBytes(StandardCharsets.UTF_8));
            return output.substring(0,4200)+"\n\n[工具输出共 "+output.length()+" 字符；中间省略，完整内容已保存: "
                    +file+"。需要时用 Read 分段读取，不要据省略部分推断数据。]\n\n"
                    +output.substring(output.length()-1800);
        } catch(Exception e) { return output; } // Never silently discard evidence if disk is unavailable.
    }
    /** 显式 Read full 请求才放宽预算，其他工具继续节省上下文。 */
    public String forContext(String output, com.minion.core.llm.ToolCall call) {
        try {
            if (call != null && "Read".equals(call.name)
                    && com.minion.core.tools.ReadTool.fullOf(com.minion.core.tools.ToolArguments.parseObject(call.arguments))
                    && output != null && output.length() <= com.minion.core.tools.ReadTool.FULL_MAX_OUTPUT_CHARS)
                return output;
        } catch (RuntimeException ignored) { }
        return forContext(output);
    }

    public static final long DEFAULT_RETENTION_MS=TimeUnit.DAYS.toMillis(3);
    public static int cleanup(Path workDir) { return cleanup(workDir,DEFAULT_RETENTION_MS); }
    /** 不跟随符号链接或 junction；subagent 输出也按保留期清理，只移除已空目录。 */
    public static int cleanup(Path workDir,long retentionMs) {
        if(workDir==null)return 0;
        Path root=workDir.toAbsolutePath().normalize().resolve(".minion/tool-results");
        long cutoff=System.currentTimeMillis()-Math.max(0L,retentionMs);
        try {
            if(unsafe(root)||!Files.isDirectory(root,java.nio.file.LinkOption.NOFOLLOW_LINKS))return 0;
            return cleanDirectory(root,cutoff,true,false); }
        catch(java.io.IOException|RuntimeException ignored) { return 0; }
    }
    private static int cleanDirectory(Path directory,long cutoff,boolean root,boolean disposable) throws java.io.IOException {
        int deleted=0;
        try(java.nio.file.DirectoryStream<Path> entries=Files.newDirectoryStream(directory)) {
            for(Path entry:entries) {
                if(unsafe(entry))continue;
                String name=entry.getFileName().toString();
                if(Files.isDirectory(entry,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    deleted+=cleanDirectory(entry,cutoff,false,disposable||name.startsWith("subagent-"));
                } else {
                    boolean txt=name.toLowerCase(java.util.Locale.ROOT).endsWith(".txt");
                    if((disposable||txt)&&Files.getLastModifiedTime(entry).toMillis()<cutoff) {
                        try{if(Files.deleteIfExists(entry))deleted++;}catch(java.io.IOException ignored){}
                    }
                }
            }
        }
        if(!root)try{if(Files.deleteIfExists(directory))deleted++;}catch(java.io.IOException ignored){}
        return deleted;
    }
    private static boolean unsafe(Path path) throws java.io.IOException {
        return Files.isSymbolicLink(path)||Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS).isOther();
    }
    public static void cleanupAsync(final Path workDir) {
        Thread cleaner=new Thread(new Runnable() {
            @Override public void run() { cleanup(workDir); }
        },"minion-tool-output-cleanup");
        cleaner.setDaemon(true);
        cleaner.start();
    }
}
