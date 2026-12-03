package com.minion.core.checkpoint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.minion.core.tools.PathIdentity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/** 会话级文件检查点；元数据与内容分离，支持原文件不存在时恢复为删除。 */
public final class CheckpointStore {
    public static final long MAX_SNAPSHOT_BYTES = 50L * 1024L * 1024L;
    private final Path workspaceRoot;
    private final Path root;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    /** 最近一条检查点的创建时间：保证同一存储内创建时间严格递增 */
    private long lastCreated;
    private static final ThreadLocal<String> GROUP=new ThreadLocal<String>();
    private static final ThreadLocal<List<Runnable>> SEALS=new ThreadLocal<List<Runnable>>();
    public static void beginGroup(String id){GROUP.set(id);SEALS.set(new ArrayList<Runnable>());}
    public static void endGroup(boolean success){try{if(success&&SEALS.get()!=null)for(Runnable r:SEALS.get())r.run();}finally{GROUP.remove();SEALS.remove();}}

    public CheckpointStore(Path workspaceRoot, Path root) {
        try {
            this.workspaceRoot = PathIdentity.canonical(workspaceRoot);
            this.root = PathIdentity.canonical(root);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("检查点目录无法解析: " + invalid.getMessage(), invalid);
        }
    }

    public synchronized Entry create(Path target, String action) throws IOException {
        Path normalized = safeTarget(target);
        boolean existed = Files.exists(normalized);
        if (existed && Files.isDirectory(normalized)) throw new IOException("无法为目录创建检查点: " + normalized);
        if (existed && Files.size(normalized) > MAX_SNAPSHOT_BYTES) {
            throw new IOException("文件超过检查点上限 50 MB: " + normalized);
        }
        Files.createDirectories(root);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date());
        String id = stamp + "-" + UUID.randomUUID().toString().substring(0, 8);
        Entry e = new Entry();
        e.id = id;
        e.groupId=GROUP.get()==null?id:GROUP.get();
        e.target = normalized.toString();
        e.existed = existed;
        // 同一个存储内创建时间严格递增：同一毫秒内的连续写入也有确定先后（单文件回滚要按它排检查点链）
        e.createdAt = Math.max(System.currentTimeMillis(), lastCreated + 1);
        lastCreated = e.createdAt;
        e.action = action == null ? "modify" : action;
        e.dataFile = existed ? id + ".bin" : "";
        e.beforeHash=hash(normalized);
        if (existed) Files.copy(normalized, root.resolve(e.dataFile), StandardCopyOption.REPLACE_EXISTING);
        writeEntry(e);
        pruneOldest();
        if(SEALS.get()!=null)SEALS.get().add(()->{try{seal(e);}catch(IOException ex){throw new IllegalStateException("检查点写后版本登记失败",ex);}});
        return e;
    }
    private static String hash(Path p)throws IOException{try{return com.minion.core.agent.FileEvidence.digest(p);}catch(Exception e){throw new IOException("无法核验文件版本",e);}}
    public synchronized void seal(Entry e)throws IOException {e.afterHash=hash(safeTarget(Paths.get(e.target)));writeEntry(e);}

    /** Read-only review; hashes for binaries, bounded before/after text for small UTF-8 files. */
    public synchronized String diff(String id)throws IOException {
        Entry e=get(id);Path p=safeTarget(Paths.get(e.target));String current=hash(p);
        StringBuilder b=new StringBuilder("文件: ").append(p).append("\n分组: ").append(e.groupId).append("\n修改前: ").append(e.beforeHash).append("\n登记修改后: ").append(e.afterHash).append("\n当前: ").append(current);
        if(e.existed&&Files.size(root.resolve(e.dataFile))<100000&&Files.isRegularFile(p)&&Files.size(p)<100000){
            String before=new String(Files.readAllBytes(root.resolve(e.dataFile)),StandardCharsets.UTF_8),after=new String(Files.readAllBytes(p),StandardCharsets.UTF_8);
            if(before.indexOf('\0')<0&&after.indexOf('\0')<0)b.append("\n--- 修改前预览 ---\n").append(before.substring(0,Math.min(10000,before.length()))).append("\n+++ 当前预览 +++\n").append(after.substring(0,Math.min(10000,after.length())));
        }return b.toString();
    }
    public synchronized List<Entry> group(String id)throws IOException {
        Entry anchor=get(id);List<Entry> selected=new ArrayList<Entry>();String key=anchor.groupId==null?anchor.id:anchor.groupId;
        for(Entry e:list(Integer.MAX_VALUE))if(key.equals(e.groupId==null?e.id:e.groupId))selected.add(e);
        // For multiple edits of one file, retain the earliest before-image and latest after-version.
        java.util.Map<String,Entry> merged=new java.util.LinkedHashMap<String,Entry>();selected.sort(Comparator.comparingLong(e->e.createdAt));
        for(Entry e:selected){Entry first=merged.get(e.target);if(first==null)merged.put(e.target,e);else first.afterHash=e.afterHash;}return new ArrayList<Entry>(merged.values());
    }
    public synchronized String preflight(String id)throws IOException {
        StringBuilder b=new StringBuilder();for(Entry e:group(id)){
            String actual=hash(safeTarget(Paths.get(e.target)));
            b.append(e.target).append(" | ").append(e.afterHash==null?"unknown: 无修改后版本，需人工审阅":e.afterHash.equals(actual)?"ready":"conflict: 当前文件已改变").append('\n');
        }return b.toString();
    }
    /** User-only approval for legacy/uncertain checkpoints; not exposed to the agent. */
    public synchronized void approveCurrent(String id)throws IOException {for(Entry e:group(id)){
        if(e.beforeHash==null&&e.existed){Path data=root.resolve(e.dataFile).normalize();if(!data.startsWith(root)||!Files.isRegularFile(data))throw new IOException("旧检查点原始内容缺失");e.beforeHash=hash(data);}
        if(e.beforeHash==null)e.beforeHash="<missing>";
        e.afterHash=hash(safeTarget(Paths.get(e.target)));writeEntry(e);
    }}
    public String restoreGroup(String id)throws IOException {
        java.util.concurrent.locks.Lock workspaceLock=com.minion.core.agent.ToolExecutionGuard.exclusiveWorkspaceLock(workspaceRoot);
        try{workspaceLock.lockInterruptibly();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("恢复被中断",e);}
        try{synchronized(this){return restoreGroupLocked(id);}}finally{workspaceLock.unlock();}
    }
    private String restoreGroupLocked(String id)throws IOException {
        List<Entry> entries=group(id);List<java.util.concurrent.locks.ReentrantLock> locks=com.minion.core.tools.PathLocks.forPaths(entries.stream().map(e->Paths.get(e.target)).collect(java.util.stream.Collectors.toList()));
        for(java.util.concurrent.locks.ReentrantLock lock:locks)lock.lock();
        try {
            for(Entry e:entries){Path p=safeTarget(Paths.get(e.target));if(e.afterHash==null||!e.afterHash.equals(hash(p)))throw new IOException("恢复预检失败，当前版本未知或冲突: "+p);
                if(e.existed&&(e.beforeHash==null||!e.beforeHash.equals(hash(root.resolve(e.dataFile)))))throw new IOException("检查点内容损坏或旧版缺少哈希: "+e.id);}
            List<Entry> backups=new ArrayList<Entry>();for(Entry e:entries)backups.add(create(Paths.get(e.target),"restore-backup"));
            List<String> done=new ArrayList<String>();try{for(Entry e:entries){restore(e.id);done.add(e.target);}for(Entry e:backups)seal(e);}
            catch(IOException failure){throw new IOException("分组恢复部分失败；已恢复 "+done+"。当前备份保存在检查点中: "+backups.stream().map(e->e.id).collect(java.util.stream.Collectors.toList()),failure);}
            return "已恢复 "+done.size()+" 个文件；恢复前备份ID: "+backups.stream().map(e->e.id).collect(java.util.stream.Collectors.toList());
        }finally{for(int i=locks.size()-1;i>=0;i--)locks.get(i).unlock();}
    }

    /** 单文件回滚的预检说明（路线图 T08）：null = 可以还原；否则是不能还原的原因。只读，不改任何东西。
     *  以 id 为锚点：同一文件在锚点之后的检查点串成一条链（本轮里可能改过多次），
     *  当前版本必须等于链上最后一个登记的修改后版本，锚点的旧镜像必须完好。 */
    public synchronized String preflightSingle(String id) throws IOException {
        return singlePreflight(singleChain(id));
    }

    /** 单文件回滚（用户发起）：预检通过才继续——先为当前版本建备份，再恢复到锚点之前的版本；任一步不满足整体不动。
     *  锁与顺序同 restoreGroup，只是范围限定为一个文件；既有 restore / restoreGroup 的语义不变。 */
    public String restoreSingle(String id) throws IOException {
        java.util.concurrent.locks.Lock workspaceLock=com.minion.core.agent.ToolExecutionGuard.exclusiveWorkspaceLock(workspaceRoot);
        try{workspaceLock.lockInterruptibly();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("恢复被中断",e);}
        try{synchronized(this){return restoreSingleLocked(id);}}finally{workspaceLock.unlock();}
    }

    private String restoreSingleLocked(String id) throws IOException {
        List<Entry> chain=singleChain(id);Entry anchor=chain.get(0);
        String reason=singlePreflight(chain);
        if(reason!=null)throw new IOException("还原预检失败，未做任何改动："+reason);
        java.util.concurrent.locks.ReentrantLock lock=com.minion.core.tools.PathLocks.forPaths(Collections.singletonList(Paths.get(anchor.target))).get(0);
        lock.lock();
        try {
            reason=singlePreflight(singleChain(id));            // 拿到文件锁后再核一遍
            if(reason!=null)throw new IOException("还原预检失败，未做任何改动："+reason);
            Entry backup=create(Paths.get(anchor.target),"restore-backup");
            try{restore(anchor.id);seal(backup);}
            catch(IOException failure){throw new IOException("还原中途失败，未做任何后续改动；还原前的版本保存在检查点 "+backup.id,failure);}
            return "已把 "+anchor.target+" 还原到检查点 "+anchor.id+" 之前的版本；还原前的版本备份为 "+backup.id;
        }finally{lock.unlock();}
    }

    /** 锚点及其之后同一文件的全部检查点，按时间先后排列（第一项即锚点） */
    private List<Entry> singleChain(String id) throws IOException {
        Entry anchor=get(id);List<Entry> chain=new ArrayList<Entry>();
        for(Entry e:list(Integer.MAX_VALUE))
            if(anchor.target!=null&&anchor.target.equals(e.target)&&e.createdAt>=anchor.createdAt)chain.add(e);
        chain.sort(Comparator.comparingLong(e->e.createdAt));
        if(chain.isEmpty()||!chain.get(0).id.equals(anchor.id))chain.add(0,anchor);
        return chain;
    }

    private String singlePreflight(List<Entry> chain) throws IOException {
        Entry anchor=chain.get(0),latest=chain.get(chain.size()-1);
        if(latest.afterHash==null)return "检查点 "+latest.id+" 没有登记修改后版本，当前状态未知，需人工审阅";
        Path p=safeTarget(Paths.get(anchor.target));
        String current=Files.isRegularFile(p)?hash(p):"<missing>";
        if(!latest.afterHash.equals(current))return "当前文件在检查点 "+latest.id+" 之后又被改动或删除";
        if(!anchor.existed)return null;            // 检查点建立时文件不存在：还原 = 删除当前文件
        Path data=root.resolve(anchor.dataFile==null?"":anchor.dataFile).normalize();
        if(anchor.dataFile==null||anchor.dataFile.isEmpty()||!data.startsWith(root)||!Files.isRegularFile(data))return "检查点原始内容缺失: "+anchor.id;
        if(anchor.beforeHash!=null&&!anchor.beforeHash.equals(hash(data)))return "检查点内容损坏或旧版缺少哈希: "+anchor.id;
        return null;
    }

    public synchronized List<Entry> list(int limit) throws IOException {
        List<Entry> out = new ArrayList<Entry>();
        if (!Files.isDirectory(root)) return out;
        java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root, "*.json");
        try {
            for (Path p : stream) {
                try { out.add(gson.fromJson(new String(Files.readAllBytes(p), StandardCharsets.UTF_8), Entry.class)); }
                catch (Exception ignored) { }
            }
        } finally { stream.close(); }
        Collections.sort(out, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) { return Long.compare(b.createdAt, a.createdAt); }
        });
        if (out.size() > Math.max(1, limit)) return new ArrayList<Entry>(out.subList(0, Math.max(1, limit)));
        return out;
    }

    public synchronized Entry get(String id) throws IOException {
        if (id == null || !id.matches("[A-Za-z0-9-]+")) throw new IOException("检查点标识非法");
        Path meta = root.resolve(id + ".json").normalize();
        if (!meta.startsWith(root) || !Files.isRegularFile(meta)) throw new IOException("检查点不存在: " + id);
        return gson.fromJson(new String(Files.readAllBytes(meta), StandardCharsets.UTF_8), Entry.class);
    }

    public synchronized Path restore(String id) throws IOException {
        Entry e = get(id);
        Path target = safeTarget(Paths.get(e.target));
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        if (e.existed) {
            Path data = root.resolve(e.dataFile).normalize();
            if (!data.startsWith(root) || !Files.isRegularFile(data)) throw new IOException("检查点内容丢失: " + id);
            Files.copy(data, target, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.deleteIfExists(target);
        }
        return target;
    }

    public synchronized int clear() throws IOException {
        if (!Files.isDirectory(root)) return 0;
        int count = 0;
        java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root);
        try {
            for (Path p : stream) {
                if (Files.isRegularFile(p)) {
                    Files.deleteIfExists(p);
                    count++;
                }
            }
        } finally { stream.close(); }
        return count;
    }

    public Path root() { return root; }

    // ==================== 有界保留（2026-12-03）====================
    /** 每个存储目录最多保留的检查点条数（checkpoint.maxEntries，默认 300；0 = 不淘汰）。
     *  以前只增不减：每个文件检查点一个 .json + 一个 .bin（最大 50MB），只有 Checkpoint 工具的 clear 整目录清空才减 */
    private static volatile int retainEntries = 300;
    public static void retain(int entries) { retainEntries = Math.max(0, entries); }
    public static int retain() { return retainEntries; }

    /** 超出上限时按创建时间淘汰最旧的条目（连同它的 .bin）；同一次工具步的分组条目尽量一起淘汰。
     *  淘汰失败（文件被占用）只记日志，不影响本次创建。 */
    private void pruneOldest() {
        int limit = retainEntries;
        if (limit <= 0 || !Files.isDirectory(root)) return;
        try {
            java.util.List<Path> entries = new java.util.ArrayList<Path>();
            java.util.List<Path> files = new java.util.ArrayList<Path>();
            try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
                for (Path p : stream) if (Files.isRegularFile(p)) files.add(p);
            }
            for (Path p : files) if (p.getFileName().toString().endsWith(".json")) entries.add(p);
            if (entries.size() <= limit) return;
            java.util.Collections.sort(entries, new java.util.Comparator<Path>() {
                @Override public int compare(Path a, Path b) { return Long.compare(createdAtOf(a), createdAtOf(b)); }
            });
            int excess = entries.size() - limit;
            int removed = 0;
            for (Path json : entries) {
                if (removed >= excess) break;
                String id = json.getFileName().toString().substring(0, json.getFileName().toString().length() - 5);
                Path bin = root.resolve(id + ".bin");
                if (Files.deleteIfExists(json)) { Files.deleteIfExists(bin); removed++; }   // 先删条目再删快照：不留“有条目没快照”的半截
            }
            if (removed > 0) com.minion.core.diagnostics.DiagnosticLog.info("checkpoint", "检查点超出上限 " + limit + "，淘汰最旧 " + removed + " 条");
        } catch (Exception failure) {
            com.minion.core.diagnostics.DiagnosticLog.warn("checkpoint", "检查点淘汰失败（不影响本次创建）: " + failure.getMessage());
        }
    }

    /** 条目的创建时间（同一存储内严格递增）；读不出按文件修改时间 */
    private long createdAtOf(Path json) {
        try { Entry e = gson.fromJson(new String(Files.readAllBytes(json), StandardCharsets.UTF_8), Entry.class); if (e != null && e.createdAt > 0) return e.createdAt; }
        catch (Exception ignored) { /* 坏条目按修改时间排 */
        }
        try { return Files.getLastModifiedTime(json).toMillis(); } catch (IOException e) { return 0; }
    }
    /** 检查点允许落在哪里（工作区根） */
    public Path workspaceDir() { return workspaceRoot; }

    private Path safeTarget(Path target) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        Path canonical = PathIdentity.canonical(normalized);
        if (!canonical.startsWith(workspaceRoot)) {
            throw new IOException("检查点路径经链接越出工作区: " + normalized);
        }
        return normalized;
    }

    private void writeEntry(Entry e) throws IOException {
        Path meta = root.resolve(e.id + ".json");
        Path tmp = root.resolve(e.id + ".json.tmp");
        Files.write(tmp, gson.toJson(e).getBytes(StandardCharsets.UTF_8));
        try { Files.move(tmp, meta, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (IOException ex) { Files.move(tmp, meta, StandardCopyOption.REPLACE_EXISTING); }
    }

    public static final class Entry {
        public String id;
        public String target;
        public boolean existed;
        public long createdAt;
        public String action;
        public String dataFile;
        public String groupId,beforeHash,afterHash;
    }
}
