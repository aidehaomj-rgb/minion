package com.minion;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 崩溃现场（Win7 内网排障用）。javaw 没有控制台：未捕获异常、stdout / stderr 原本全部丢弃，用户只看到
 * 「窗口消失了」，事后什么都查不到。这里在 Main 之前装上三样东西：
 * <ul>
 * <li>默认未捕获异常处理器 → {@code logs/uncaught-<时间>.log}（线程名 + 异常链 + 堆栈，最多保留最近 20 份）；
 *     控制台那份照旧打印，行为不变</li>
 * <li>{@code System.out} / {@code System.err} → 控制台照旧，另 tee 一份到 {@code logs/minion-stdout.log} /
 *     {@code logs\minion-stderr.log}（UTF-8 带 BOM，Win7 记事本直接能看；单份 20MB，最多再留 2 份滚动；每次启动从新文件开始）</li>
 * <li>启动信息（JDK / 堆上限 / 工作目录 / JVM 选项）写在 stdout 日志开头</li>
 * </ul>
 * 日志目录写不进去（只读 / 磁盘满）时整体降级为「不重定向、继续启动」，绝不让启动失败。
 * 堆转储与 JVM 致命错误报告由 Boot 在自举重启时用 -XX 选项交给 JVM（见 JdkResolver.withJvmDefaults），不在这里。
 * 只装在界面启动路径上；CLI（-p / stream-json）的 stdout 是给程序读的，不动。
 */
public final class CrashDiagnostics {

    /** -Dminion.log.dir：崩溃现场目录（Boot 自举重启时传给子进程；不指定则 jar 同目录 logs\，不可写退到用户目录） */
    public static final String LOG_DIR_PROPERTY = "minion.log.dir";
    /** -Dminion.crashtest=oom|uncaught：装完兜底后自测并退出，不启动界面（验收用） */
    public static final String SELF_TEST_PROPERTY = "minion.crashtest";
    /** crashtest=oom 且 JVM 没开 -XX:+ExitOnOutOfMemoryError 时，自己触发到 OutOfMemoryError 后的退出码 */
    public static final int EXIT_OOM = 3;
    /** crashtest=uncaught 没有落盘时的退出码 */
    public static final int EXIT_UNCAUGHT_MISSING = 4;
    /** crashtest 取值不认识时的退出码 */
    public static final int EXIT_BAD_MODE = 5;

    static final long ROTATE_BYTES = 20L * 1024 * 1024;
    static final int ROTATED_KEEP = 2;
    static final int UNCAUGHT_KEEP = 20;
    static final String STDOUT_FILE = "minion-stdout.log";
    static final String STDERR_FILE = "minion-stderr.log";
    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private static volatile Path logDir;          // null = 没装上或已降级
    private static boolean installed;

    private CrashDiagnostics() { }

    /** 已装上时的日志目录；null = 未装上或目录不可用（不落盘） */
    public static Path logDir() { return logDir; }

    /** -Dminion.log.dir 指定的目录；没指定或为空返回 null */
    static Path preferredLogDir() {
        String v = System.getProperty(LOG_DIR_PROPERTY);
        if (v == null || v.trim().isEmpty()) return null;
        try { return Paths.get(v.trim()); } catch (RuntimeException invalid) { return null; }
    }

    /**
     * 装上兜底，幂等。返回日志目录；null = 目录不可用，已降级为不重定向（启动照常）。
     *
     * @param jarDir jar（或 classes）所在目录，默认日志目录 logs\ 的基准
     */
    public static synchronized Path install(Path jarDir) {
        if (installed) return logDir;
        installed = true;
        PrintStream originalErr = System.err;
        try {
            logDir = JdkResolver.resolveLogDir(preferredLogDir(), jarDir,
                    Paths.get(System.getProperty("user.home", ".")));
            if (logDir == null) {
                originalErr.println("[minion] 找不到可写的日志目录（jar 同目录 logs\\ 与用户目录 .minion\\logs 都不可写），"
                        + "stdout/stderr 与未捕获异常不落盘");
                return null;
            }
            redirect(true, streamCharset("sun.stdout.encoding"));
            redirect(false, streamCharset("sun.stderr.encoding"));
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override public void uncaughtException(Thread t, Throwable e) { recordUncaught(t, e); }
            });
            return logDir;
        } catch (Throwable t) {
            logDir = null;
            try { originalErr.println("[minion] 崩溃现场初始化失败，已降级为不落盘: " + t); } catch (Throwable ignored) { }
            return null;
        }
    }

    /** System.out / System.err 用的编码：JDK 在流接了终端时按 sun.stdout.encoding / sun.stderr.encoding，否则按平台默认编码 */
    static Charset streamCharset(String property) {
        String name = System.getProperty(property);
        if (name != null && !name.trim().isEmpty()) {
            try { return Charset.forName(name.trim()); } catch (RuntimeException ignored) { }
        }
        return Charset.defaultCharset();
    }

    private static String pid() {
        String name = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();   // "<pid>@<host>"
        int at = name.indexOf('@');
        return at > 0 ? name.substring(0, at) : name;
    }

    /**
     * tee 一个标准流。控制台那份字节原样（编码不变，排障启动的窗口不会因此乱码）；落盘那份经
     * {@link TranscodeOutputStream} 转成 UTF-8，所以同一个 PrintStream 两种编码各得其所。
     */
    private static void redirect(boolean stdout, Charset consoleCharset) throws IOException {
        PrintStream original = stdout ? System.out : System.err;
        Path file = logDir.resolve(stdout ? STDOUT_FILE : STDERR_FILE);
        if (!rotateAtStartup(file)) {
            // 默认文件名被别的进程占着（多半是另一个 Minion 实例在跑）：改用带进程号的名字，互不覆盖
            file = logDir.resolve(file.getFileName().toString().replaceFirst("\\.log$", "") + "-" + pid() + ".log");
        }
        RollingOutputStream fileOut = new RollingOutputStream(file, BOM, rotateBytes());
        PrintStream replaced = new PrintStream(new TeeOutputStream(original, new TranscodeOutputStream(fileOut, consoleCharset)),
                true, consoleCharset.name());
        if (stdout) System.setOut(replaced); else System.setErr(replaced);
        if (stdout) replaced.print(header());   // 启动信息：排查「哪台机器、哪个 JDK、给了多少堆、带了什么参数」时第一眼要看的
    }

    static long rotateBytes() {
        String v = System.getProperty("minion.log.rotateBytes");   // 测试调小
        if (v != null) {
            try { return Math.max(1024L, Long.parseLong(v.trim())); } catch (NumberFormatException ignored) { }
        }
        return ROTATE_BYTES;
    }

    static String header() {
        StringBuilder sb = new StringBuilder();
        sb.append("minion 启动 ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date()))
                .append("  pid=").append(pid()).append('\n');
        sb.append("java.version=").append(System.getProperty("java.version")).append('\n');
        sb.append("java.home=").append(System.getProperty("java.home")).append('\n');
        sb.append("os=").append(System.getProperty("os.name")).append(' ').append(System.getProperty("os.version"))
                .append(' ').append(System.getProperty("os.arch")).append('\n');
        sb.append("maxHeapMB=").append(Runtime.getRuntime().maxMemory() / (1024 * 1024)).append('\n');
        sb.append("file.encoding=").append(System.getProperty("file.encoding")).append('\n');
        sb.append("user.dir=").append(System.getProperty("user.dir")).append('\n');
        sb.append("logDir=").append(logDir).append('\n');
        sb.append("jvmOptions=").append(JdkResolver.currentJvmInputArguments()).append('\n');
        return sb.toString();
    }

    /** 每次启动从新文件开始：base → base.1 → base.2。失败（文件被别的进程占着）返回 false，由调用方换名字 */
    private static boolean rotateAtStartup(Path file) {
        try {
            shift(file);
            return true;
        } catch (IOException busy) {
            return false;
        }
    }

    static Path numbered(Path base, int n) {
        String name = base.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        return base.resolveSibling(stem + "." + n + ext);
    }

    static void shift(Path base) throws IOException {
        for (int i = ROTATED_KEEP - 1; i >= 1; i--) {
            Path from = numbered(base, i);
            if (Files.exists(from)) Files.move(from, numbered(base, i + 1), StandardCopyOption.REPLACE_EXISTING);
        }
        if (Files.exists(base)) Files.move(base, numbered(base, 1), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void recordUncaught(Thread thread, Throwable error) {
        try {
            // 与 JDK 默认处理器同一格式，排障启动的窗口里看到的和以前一样
            System.err.print("Exception in thread \"" + thread.getName() + "\" ");
            error.printStackTrace(System.err);
        } catch (Throwable ignored) { }
        Path dir = logDir;
        if (dir == null) return;
        try {
            Path file = dir.resolve("uncaught-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".log");
            boolean fresh = !Files.exists(file);
            PrintWriter w = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND));
            try {
                if (fresh) w.write((char) 0xFEFF);   // BOM：Win7 记事本靠它认出 UTF-8
                w.println("minion 未捕获异常");
                w.println("时间: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date()));
                w.println("线程: " + thread.getName());
                w.println();
                error.printStackTrace(w);
            } finally {
                w.close();
            }
            pruneUncaught(dir);
        } catch (Throwable writeFailed) {
            try { System.err.println("[minion] 未捕获异常写日志失败: " + writeFailed); } catch (Throwable ignored) { }
        }
    }

    /** uncaught-<yyyyMMdd-HHmmss>.log：文件名即时间，按名字排序即按时间；同一秒的并进同一个文件，所以顺序仍严格 */
    private static void pruneUncaught(Path dir) throws IOException {
        List<Path> files = new ArrayList<Path>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "uncaught-*.log")) {
            for (Path p : ds) files.add(p);
        }
        Collections.sort(files);
        for (int i = 0; i < files.size() - UNCAUGHT_KEEP; i++) Files.deleteIfExists(files.get(i));
    }

    private static Path newestUncaught(Path dir) throws IOException {
        Path newest = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "uncaught-*.log")) {
            for (Path p : ds) {
                if (newest == null || p.getFileName().toString().compareTo(newest.getFileName().toString()) > 0) newest = p;
            }
        }
        return newest;
    }

    /** 崩溃现场清单，只读；目录不存在时不调用启动期的目录解析，也不创建任何文件。 */
    public static String describe(Path jarDir) {
        Path dir=logDir;
        if(dir==null&&jarDir!=null&&Files.isDirectory(jarDir.resolve("logs")))dir=jarDir.resolve("logs");
        if(dir==null)return "未落盘（崩溃现场没有装上，或 jar 同目录没有 logs 目录）";
        try{
            StringBuilder sb=new StringBuilder("目录 ").append(dir);
            group(sb,dir,"minion-stdout*.log","stdout");
            group(sb,dir,"minion-stderr*.log","stderr");
            List<Path> uncaught=list(dir,"uncaught-*.log");
            Collections.sort(uncaught);
            sb.append("；未捕获异常 ").append(uncaught.size()).append(" 份");
            if(!uncaught.isEmpty()){
                Path newest=uncaught.get(uncaught.size()-1);
                sb.append("，最近 ").append(newest.getFileName()).append(headOfUncaught(newest));
            }
            each(sb,dir,"heapdump*.hprof","堆转储");
            each(sb,dir,"hs_err_pid*.log","JVM 致命错误报告");
            return sb.toString();
        }catch(IOException|RuntimeException unreadable){
            return "目录 "+dir+"（读取失败: "+unreadable+"）";
        }
    }

    private static List<Path> list(Path dir,String pattern)throws IOException{
        List<Path> files=new ArrayList<Path>();
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir,pattern)){
            for(Path file:stream)if(Files.isRegularFile(file))files.add(file);
        }
        return files;
    }
    private static void group(StringBuilder sb,Path dir,String pattern,String label)throws IOException{
        List<Path> files=list(dir,pattern);
        if(files.isEmpty()){sb.append("；").append(label).append(" 0 份");return;}
        long total=0,newestTime=-1;Path newest=null;
        for(Path file:files){
            total+=Files.size(file);
            long modified=Files.getLastModifiedTime(file).toMillis();
            if(newest==null||modified>newestTime
                    ||modified==newestTime&&file.getFileName().toString().compareTo(newest.getFileName().toString())>0){
                newest=file;newestTime=modified;
            }
        }
        sb.append('；').append(label).append(' ');
        if(files.size()>1)sb.append(files.size()).append(" 份共 ");
        sb.append(readableSize(total));
        if(files.size()==1)sb.append(' ').append(newest.getFileName());
        else sb.append("，最近 ").append(newest.getFileName());
        sb.append("（最近写入 ").append(readableTime(newestTime)).append('）');
    }
    private static void each(StringBuilder sb,Path dir,String pattern,String label)throws IOException{
        List<Path> files=list(dir,pattern);Collections.sort(files);
        int shown=0;
        for(int i=files.size()-1;i>=0&&shown<3;i--,shown++){
            Path file=files.get(i);
            sb.append('；').append(label).append(' ').append(file.getFileName()).append(' ')
                    .append(readableSize(Files.size(file))).append("（最近写入 ")
                    .append(readableTime(Files.getLastModifiedTime(file).toMillis())).append('）');
        }
        if(files.size()>shown)sb.append('；').append(label).append("另有 ").append(files.size()-shown).append(" 份未展开");
    }
    private static String headOfUncaught(Path file)throws IOException{
        byte[] buffer=new byte[4096];int used=0;
        try(java.io.InputStream in=Files.newInputStream(file)){
            while(used<buffer.length){
                int count=in.read(buffer,used,buffer.length-used);
                if(count<0)break;
                used+=count;
            }
        }
        String[] lines=new String(buffer,0,used,StandardCharsets.UTF_8).split("\\r?\\n");
        String exception="",frame="";
        for(int i=4;i<lines.length;i++){
            String line=lines[i].trim();
            if(exception.isEmpty()){
                if(!line.isEmpty())exception=line;
                continue;
            }
            if(line.startsWith("at com.minion")){frame=line.substring(3);break;}
        }
        if(exception.isEmpty())return "";
        return "："+clip(exception,200)+(frame.isEmpty()?"":" ← "+clip(frame,200));
    }
    private static String clip(String text,int max){return text.length()<=max?text:text.substring(0,max);}
    private static String readableSize(long bytes){
        if(bytes<1024)return bytes+" B";
        if(bytes<1024L*1024)return String.format(Locale.ROOT,"%.1f KB",bytes/1024.0);
        if(bytes<1024L*1024*1024)return String.format(Locale.ROOT,"%.1f MB",bytes/(1024.0*1024));
        return String.format(Locale.ROOT,"%.1f GB",bytes/(1024.0*1024*1024));
    }
    private static String readableTime(long millis){
        return new SimpleDateFormat("MM-dd HH:mm",Locale.ROOT).format(new Date(Math.max(0,millis)));
    }

    /**
     * -Dminion.crashtest=oom|uncaught：装完兜底后自测并退出，不启动界面。
     * 返回 true = 已处理（调用方不要再往下启动）；没设开关返回 false。
     *
     * <p>oom 必须是<b>真实</b>的分配失败：手写 {@code throw new OutOfMemoryError()} 只是一个普通异常对象，
     * JVM 的 HeapDumpOnOutOfMemoryError / ExitOnOutOfMemoryError 都不会理它。</p>
     */
    public static boolean selfTest() {
        String mode = System.getProperty(SELF_TEST_PROPERTY, "").trim();
        if (mode.isEmpty()) return false;
        if ("oom".equals(mode)) {
            System.out.println("[minion] crashtest=oom: allocates until a real OutOfMemoryError");
            System.out.flush();
            List<byte[]> hold = new ArrayList<byte[]>();
            try {
                while (true) hold.add(new byte[16 << 20]);   // 新数组由 JVM 清零，内存是真的占上了
            } catch (OutOfMemoryError oom) {
                // 开了 -XX:+ExitOnOutOfMemoryError 的 JVM 在转储之后自己退出，走不到这里；没开的在这里退
                System.err.println("[minion] crashtest=oom: OutOfMemoryError reached, exit " + EXIT_OOM);
                System.exit(EXIT_OOM);
            }
            return true;
        }
        if ("uncaught".equals(mode)) {
            Thread trouble = new Thread(new Runnable() {
                @Override public void run() { throw new IllegalStateException("minion crashtest uncaught"); }
            }, "minion-crashtest");
            trouble.start();
            try { trouble.join(TimeUnit.SECONDS.toMillis(15)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            Path dir = logDir;
            boolean recorded = false;
            String written = null;
            if (dir != null) {
                try {
                    Path newest = newestUncaught(dir);
                    recorded = newest != null && contains(newest, "minion-crashtest", "IllegalStateException");
                    written = newest == null ? null : newest.toString();
                } catch (IOException e) {
                    recorded = false;
                }
            }
            // 没有可写目录时只要求处理器本身跑过（控制台 / stderr 文件里能看到）
            boolean ok = recorded || dir == null;
            System.out.println("[minion] crashtest=uncaught: " + (ok ? "recorded to " + written : "uncaught log missing")
                    + ", exit " + (ok ? 0 : EXIT_UNCAUGHT_MISSING));
            System.out.flush();
            System.exit(ok ? 0 : EXIT_UNCAUGHT_MISSING);
        }
        System.err.println("[minion] unknown " + SELF_TEST_PROPERTY + "=" + mode + " (oom | uncaught), exit " + EXIT_BAD_MODE);
        System.exit(EXIT_BAD_MODE);
        return true;
    }

    private static boolean contains(Path file, String... needles) throws IOException {
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        for (String n : needles) if (!text.contains(n)) return false;
        return true;
    }

    /** 两路输出：先落盘再给控制台。任何一路失败都只丢那一路，绝不把 IOException 抛给打印的调用方 */
    static final class TeeOutputStream extends OutputStream {
        private final OutputStream console;
        private OutputStream file;

        TeeOutputStream(OutputStream console, OutputStream file) {
            this.console = console;
            this.file = file;
        }

        @Override public synchronized void write(int b) {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override public synchronized void write(byte[] b, int off, int len) {
            if (file != null) {
                try { file.write(b, off, len); } catch (IOException diskFullOrClosed) { file = null; }
            }
            try { console.write(b, off, len); } catch (IOException ignored) { }
        }

        @Override public synchronized void flush() {
            if (file != null) {
                try { file.flush(); } catch (IOException diskFullOrClosed) { file = null; }
            }
            try { console.flush(); } catch (IOException ignored) { }
        }

        @Override public synchronized void close() { flush(); }   // System.out 被关也不能真关控制台
    }

    /**
     * 把「控制台编码」的字节流转成 UTF-8 写给下游：PrintStream 只能按一种编码输出，这里让控制台那份保持原样、
     * 落盘那份是 UTF-8。多字节字符被拆在两次 write 之间也不会坏：一批结尾解不完的字节留在 pending 里，下一批接上再解
     * （解码器自己不存这些字节，UNDERFLOW 时它们还留在输入缓冲里，得由调用方带走）。
     */
    static final class TranscodeOutputStream extends OutputStream {
        private final OutputStream out;
        private final CharsetDecoder decoder;
        private final CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        private final CharBuffer chars = CharBuffer.allocate(8192);
        private final ByteBuffer bytes = ByteBuffer.allocate(32768);
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream(8);

        TranscodeOutputStream(OutputStream out, Charset from) {
            this.out = out;
            this.decoder = from.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        }

        @Override public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override public void write(byte[] src, int off, int len) throws IOException {
            ByteBuffer in;
            if (pending.size() == 0) {
                in = ByteBuffer.wrap(src, off, len);
            } else {
                in = ByteBuffer.allocate(pending.size() + len);
                in.put(pending.toByteArray());
                in.put(src, off, len);
                in.flip();
            }
            while (true) {
                chars.clear();
                // endOfInput=false：结尾不完整的序列不算错，留给下一批
                CoderResult decoded = decoder.decode(in, chars, false);
                if (decoded.isError()) throw new IOException(decoded.toString());
                chars.flip();
                while (chars.hasRemaining()) {
                    bytes.clear();
                    CoderResult encoded = encoder.encode(chars, bytes, true);
                    bytes.flip();
                    if (bytes.hasRemaining()) out.write(bytes.array(), bytes.arrayOffset(), bytes.remaining());
                    if (encoded.isError()) throw new IOException(encoded.toString());
                    if (!encoded.isOverflow()) break;
                }
                if (!decoded.isOverflow()) break;   // UNDERFLOW：这批字节解到头了
            }
            pending.reset();
            while (in.hasRemaining()) pending.write(in.get());
        }

        @Override public void flush() throws IOException { out.flush(); }
        @Override public void close() throws IOException { out.close(); }
    }

    /** 单份写满 rotateBytes 就滚动：base → base.1 → base.2，最老的删除；每份开头写 prefix（BOM） */
    static final class RollingOutputStream extends OutputStream {
        private final Path base;
        private final byte[] prefix;
        private final long rotateBytes;
        private OutputStream out;
        private long written;

        RollingOutputStream(Path base, byte[] prefix, long rotateBytes) throws IOException {
            this.base = base;
            this.prefix = prefix;
            this.rotateBytes = rotateBytes;
            reopen();
        }

        private void reopen() throws IOException {
            out = new FileOutputStream(base.toFile());   // 不追加：滚动之后是新文件
            written = 0;
            if (prefix != null && prefix.length > 0) {
                out.write(prefix);
                written += prefix.length;
            }
        }

        @Override public synchronized void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            written += len;
            if (written >= rotateBytes) {
                out.close();                               // Windows：自己开着就 move 不动，先关
                try {
                    shift(base);
                } catch (IOException lockedByViewer) {
                    // 被别的程序占着挪不动：退化为清空重写，占用仍然有界
                }
                reopen();
            }
        }

        @Override public synchronized void flush() throws IOException { out.flush(); }
        @Override public synchronized void close() throws IOException { out.close(); }
    }
}
