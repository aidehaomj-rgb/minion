package com.minion.core.security;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * 项目可执行配置的唯一持久信任源（v2.4 §10.9）：按根目录存 {@code .minion/trust.json}，
 * 记录每项可执行配置的 SHA-256 指纹（{@link TrustedExecutable#fingerprint()}）。
 * 项目 Hook 用 workspace realpath 为根；jar 级用户配置（mcp.json、config.properties 命令）
 * 用 jarDir 为根（用户作用域配置的信任随配置本身而非随项目）。
 *
 * <p><b>失效规则</b>：git pull/外部编辑/插件升级导致指纹变化 → 条目立即失效，重新批准前不执行；
 * 其余未变化条目不受影响。符号链接指向替换或脚本内容变化都改变指纹。
 *
 * <p><b>fail-closed</b>：trust.json 损坏/无法解析/自身为符号链接 → {@link #corrupted()}=true，
 * 一律不信任；下次 {@link #approve} 整体重写即修复（旧记录作废，逐项重新批准——宁可多问一次）。
 * 内置组件不进本库，不因自身更新自动获得项目配置权限。
 *
 * <p><b>旧记录里的明文（2026-12-17 审计）</b>：2026-12-13 WP3 之前批准的 MCP 服务器把启动参数原样记在 preview 里，
 * 写在参数里的密钥就一直留在 trust.json 里（mcp.json 里的早收进密钥库了）。读入时从第一个带凭据的词起截掉，
 * 文件跟着重写（{@link #cutLegacyPreview}）；指纹和批准时间不动
 */
public final class ProjectTrustStore {

    public static final String FILE_NAME = "trust.json";
    /** 单文件上限：畸形巨型文件直接判损坏 */
    private static final long MAX_FILE_BYTES = 1024 * 1024;

    /** 单条信任记录（trust.json 落盘结构） */
    public static final class TrustRecord {
        public String fingerprint;
        public String approvedAt;
        public String preview;
    }

    /** 复核结果：UI 展示来源/原因/新旧指纹（trusted=false 时 recorded/approvedPreview 描述旧值） */
    public static final class CheckResult {
        public final boolean trusted;
        public final String reason;
        public final String recorded;         // 已批准指纹（无记录 null）
        public final String actual;           // 当前指纹
        public final String approvedPreview;  // 批准时的命令摘要
        public final String approvedAt;

        CheckResult(boolean trusted, String reason, String recorded, String actual,
                String approvedPreview, String approvedAt) {
            this.trusted = trusted;
            this.reason = reason;
            this.recorded = recorded;
            this.actual = actual;
            this.approvedPreview = approvedPreview;
            this.approvedAt = approvedAt;
        }
    }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /**
     * 进程内按信任库文件共享的实例（2026-12-07）。每个实例把整份条目读进内存、批准时整份写回：
     * 同一个 trust.json 被装配方各自 load 成几个实例时，后批准的实例会把它加载之后别的实例批准的条目覆盖掉
     * （jar 目录那一份就是这样：MCP 闸门、插件、IDE 桥接各持一个）。要长期持有、会写库的调用方一律取 shared。
     */
    private static final java.util.concurrent.ConcurrentMap<String, ProjectTrustStore> SHARED =
            new java.util.concurrent.ConcurrentHashMap<String, ProjectTrustStore>();
    /** 共享实例表上限（每个实例很小；正常进程只有 jar 目录与若干工作区） */
    private static final int MAX_SHARED = 256;

    private final Path root;
    private final Path file;
    private final Map<String, Map<String, TrustRecord>> entries =
            new TreeMap<String, Map<String, TrustRecord>>();
    private volatile boolean corrupted;

    private ProjectTrustStore(Path root) {
        this.root = root;
        this.file = root.resolve(".minion").resolve(FILE_NAME);
    }

    /** 读取（缺失=空库；损坏=corrupted 空库）。root 取 realpath（符号链接进入同一项目共享信任）。 */
    public static ProjectTrustStore load(Path rootDir) {
        Path real;
        try { real = rootDir.toRealPath(); }
        catch (IOException e) { real = rootDir.toAbsolutePath().normalize(); }
        ProjectTrustStore s = new ProjectTrustStore(real);
        s.read();
        return s;
    }

    /**
     * 同一信任库文件在进程内只对应一个实例（装配方反复取也拿到同一个，批准互相可见、不会互相覆盖）。
     * 只读一次、不写库的场合仍可直接用 {@link #load}。两个根目录的 {@code .minion/trust.json} 路径相同即视为同一个库。
     */
    public static ProjectTrustStore shared(Path rootDir) {
        Path resolved;
        try { resolved = rootDir.toRealPath(); }
        catch (IOException e) { resolved = rootDir.toAbsolutePath().normalize(); }
        final Path real = resolved;
        final String key = real.resolve(".minion").resolve(FILE_NAME).toAbsolutePath().normalize().toString();
        ProjectTrustStore existing = SHARED.get(key);
        if (existing != null) return existing;
        ProjectTrustStore fresh = load(real);
        if (SHARED.size() >= MAX_SHARED) return fresh;   // 打开过的根很多的长驻进程：不再缓存，避免只增不减
        ProjectTrustStore raced = SHARED.putIfAbsent(key, fresh);
        return raced == null ? fresh : raced;
    }

    /** 测试辅助：清共享实例表 */
    static void clearShared() { SHARED.clear(); }

    public Path root() { return root; }
    public Path file() { return file; }
    public boolean corrupted() { return corrupted; }

    public synchronized boolean isTrusted(TrustedExecutable spec) {
        if (corrupted) return false;
        TrustRecord r = recordOf(spec);
        return r != null && r.fingerprint != null && r.fingerprint.equals(spec.fingerprint());
    }

    /** 详细复核（信任对话框/doctor 用） */
    public synchronized CheckResult check(TrustedExecutable spec) {
        String actual = spec.fingerprint();
        if (corrupted) return new CheckResult(false, "信任存储损坏（fail-closed），需逐项重新批准",
                null, actual, null, null);
        TrustRecord r = recordOf(spec);
        if (r == null) return new CheckResult(false, "首次使用，未批准过", null, actual, null, null);
        if (r.fingerprint == null || !r.fingerprint.equals(actual))
            return new CheckResult(false, "内容已变化（git pull/外部编辑/升级），原批准失效",
                    r.fingerprint, actual, r.preview, r.approvedAt);
        return new CheckResult(true, "指纹匹配", r.fingerprint, actual, r.preview, r.approvedAt);
    }

    /** 批准并持久化（原子写）；损坏库上批准=整体重建修复 */
    public synchronized void approve(TrustedExecutable spec) {
        ensureWritable();
        put(spec, spec.fingerprint());
        persist();
    }

    /**
     * 按用户核对过的那一份指纹批准（2026-12-09 审计 P1 #12）：listed 是列清单 / 弹确认时的指纹。
     * 现在的内容与它对不上（列出来之后被改过）就不批准，返回 false——落盘的永远只是用户看过的那一份内容，
     * 改过之后要重新列清单、重新核对。spec 为 null（核对不了）同样不批准
     */
    public synchronized boolean approveIfUnchanged(TrustedExecutable spec, String listed) {
        if (spec == null || listed == null || !listed.equals(spec.fingerprint())) return false;
        ensureWritable();
        put(spec, listed);
        persist();
        return true;
    }

    /** 整体替换某类型全部条目（单次原子写）：Hook 配置重批准时清除已删除条目的旧信任 */
    public synchronized void replaceType(String type, Iterable<TrustedExecutable> specs) {
        ensureWritable();
        entries.remove(type);
        for (TrustedExecutable spec : specs) put(spec, spec.fingerprint());
        persist();
    }

    /** 撤销单条（UI「取消信任」） */
    public synchronized boolean remove(String type, String id) {
        Map<String, TrustRecord> m = entries.get(type);
        boolean removed = m != null && m.remove(id) != null;
        if (removed && m.isEmpty()) entries.remove(type);
        if (removed) persist();
        return removed;
    }

    /** 只读视图（UI/doctor 展示） */
    public synchronized Map<String, Map<String, TrustRecord>> entries() {
        Map<String, Map<String, TrustRecord>> copy =
                new LinkedHashMap<String, Map<String, TrustRecord>>();
        for (Map.Entry<String, Map<String, TrustRecord>> e : entries.entrySet())
            copy.put(e.getKey(), new LinkedHashMap<String, TrustRecord>(e.getValue()));
        return copy;
    }

    // ==================== 内部 ====================

    private TrustRecord recordOf(TrustedExecutable spec) {
        Map<String, TrustRecord> m = entries.get(spec.type);
        return m == null ? null : m.get(spec.id);
    }

    private void put(TrustedExecutable spec, String fingerprint) {
        Map<String, TrustRecord> m = entries.get(spec.type);
        if (m == null) { m = new LinkedHashMap<String, TrustRecord>(); entries.put(spec.type, m); }
        TrustRecord r = new TrustRecord();
        r.fingerprint = fingerprint;
        r.approvedAt = ZonedDateTime.now().toString();
        r.preview = spec.preview();
        m.put(spec.id, r);
    }

    /** 损坏后首次写入：清空重建（旧记录不可信，全部作废重新批准） */
    private void ensureWritable() {
        if (corrupted) { corrupted = false; entries.clear(); }
    }

    private void read() {
        entries.clear();
        corrupted = false;
        if (!Files.isRegularFile(file)) return;                 // 无文件=空库（正常首启）
        boolean cut = false;
        try {
            if (Files.isSymbolicLink(file) || Files.size(file) > MAX_FILE_BYTES) {
                corrupted = true;                               // 信任库自身被链接替换 → 拒绝
                return;
            }
            Map<String, Map<String, TrustRecord>> loaded = GSON.fromJson(
                    new String(Files.readAllBytes(file), StandardCharsets.UTF_8),
                    new TypeToken<Map<String, Map<String, TrustRecord>>>() { }.getType());
            if (loaded == null) { corrupted = true; return; }
            for (Map.Entry<String, Map<String, TrustRecord>> e : loaded.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                Map<String, TrustRecord> clean = new LinkedHashMap<String, TrustRecord>();
                for (Map.Entry<String, TrustRecord> r : e.getValue().entrySet()) {
                    if (r.getKey() == null || r.getValue() == null) continue;
                    if (r.getValue().fingerprint == null
                            || !r.getValue().fingerprint.matches("[0-9a-f]{64}")) continue;   // 畸形记录丢弃
                    String recorded = r.getValue().preview;
                    r.getValue().preview = cutLegacyPreview(e.getKey(), recorded);
                    if (!java.util.Objects.equals(recorded, r.getValue().preview)) cut = true;
                    clean.put(r.getKey(), r.getValue());
                }
                entries.put(e.getKey(), clean);
            }
        } catch (Exception malformed) {
            corrupted = true;                                   // 解析失败 fail-closed
        }
        if (cut && !corrupted) persist();   // 旧记录摘要里的明文只在内存里截掉不够：文件里也得换掉（只在这种情况下写）
    }

    /**
     * 旧记录的展示摘要里从第一个带凭据的词起截掉（认法在 {@link ArgSecrets#carriesSecret}），后面的词一并不留——
     * 摘要里的参数是按空格拼起来的，带空格的参数已经分不开，留一半等于没截。只管 MCP（{@link TrustedExecutable#TYPE_MCP}）：
     * 别的类型的摘要就是命令本身，不在凭据迁移的范围里。没有凭据时原样返回
     */
    static String cutLegacyPreview(String type, String preview) {
        if (preview == null || !TrustedExecutable.TYPE_MCP.equals(type)) return preview;
        String[] words = preview.split(" ");
        for (int i = 0; i < words.length; i++) {
            if (!ArgSecrets.carriesSecret(words[i])) continue;
            StringBuilder out = new StringBuilder();
            for (int k = 0; k < i; k++) {
                if (out.length() > 0) out.append(' ');
                out.append(words[k]);
            }
            return out.append("…（后面的参数含凭据，已略去）").toString();
        }
        return preview;
    }

    /** 原子写：tmp + ATOMIC_MOVE（失败退回普通 REPLACE_EXISTING）；写失败仅告警（下次批准重试） */
    private void persist() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(FILE_NAME + ".tmp");
            Files.write(tmp, GSON.toJson(entries).getBytes(StandardCharsets.UTF_8));
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException noAtomic) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[minion] 写入信任记录失败: " + e.getMessage());
        }
    }

    // ==================== 脚本内容哈希（带 mtime/size 缓存） ====================

    private static final class ScriptHash {
        final long mtime, size;
        final String hash;
        ScriptHash(long mtime, long size, String hash) { this.mtime = mtime; this.size = size; this.hash = hash; }
    }

    /** path → 内容哈希缓存（指纹高频复核避免每次全量读文件；容量有界） */
    private static final Map<Path, ScriptHash> SCRIPT_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<Path, ScriptHash>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Path, ScriptHash> eldest) {
                    return size() > 256;
                }
            });

    /** 脚本内容 SHA-256（hex）；缺失=MISSING；超限/读失败=BIG/ERR（指纹仍随内容稳定区分） */
    static String scriptHash(Path p) {
        try {
            if (!Files.isRegularFile(p)) return "MISSING";
            long size = Files.size(p), mtime = Files.getLastModifiedTime(p).toMillis();
            ScriptHash cached = SCRIPT_CACHE.get(p);
            if (cached != null && cached.size == size && cached.mtime == mtime) return cached.hash;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            InputStream in = Files.newInputStream(p);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            } finally {
                in.close();
            }
            String hex = TrustedExecutable.sha256Hex(md.digest());
            SCRIPT_CACHE.put(p, new ScriptHash(mtime, size, hex));
            return hex;
        } catch (Exception e) {
            return "ERR";
        }
    }

    /** 测试辅助：清脚本哈希缓存 */
    static void clearScriptCache() { SCRIPT_CACHE.clear(); }
}
