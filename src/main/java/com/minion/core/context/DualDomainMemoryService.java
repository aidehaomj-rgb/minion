package com.minion.core.context;

import com.google.gson.Gson;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P1-C 双域中文记忆召回与来源约束：项目域（按工作区隔离）+ 个人全局域（复用 {@link ProjectMemoryStore} 的双域定义）。
 *
 * <p>约束与机制：
 * <ul>
 *   <li>每条召回结果 {@link Hit} 携带域标识（project/personal）、工作区归属、权限/可见范围（permissionScope/visibility）、
 *       来源标签 sourceLabel、来源文件路径 sourcePath、来源修订版本 sourceRevision、来源哈希 sourceHash 与条目文本哈希。</li>
 *   <li>跨工作区隔离：查询工作区 A 只访问 A 的项目 store 与个人 store，绝不读取工作区 B 的 store；
 *       且逐项核对 {@code Entry.project} 绑定值与清单中的 permissionScope/workspaceId，双重防串域。</li>
 *   <li>来源失效实时拦截 + 主动重建派生索引：每次召回前及逐候选核对源文件当前 SHA-256（或文本哈希）与登记的 sourceHash/entryHash。
 *       不一致、文件被删、条目被改或取消核验时立即排除，标记清单失效、降核验并调用 {@link ProjectMemoryStore#rebuildIndex()}
 *       重建 MEMORY.md / GLOBAL_MEMORY.md 派生索引，确保旧结论不残留、不复活。</li>
 *   <li>同名规则（相同 ruleKey）冲突裁决：先按来源域优先级（默认项目域 > 个人域，可配置反转），再按 sourceRevision 高者优先，
 *       再按 updatedAt 新者、entryId 字典序。同一 ruleKey 最多返回一个胜出版本，不双返回、不串域。</li>
 *   <li>写入与派生索引更新幂等：同 (domain, workspaceId, ruleKey, sourceLabel, sourceRevision, sourceHash) 重复写入复用原条目，
 *       不新增条目、不重复行；rebuildDerivedIndex 可重复调用结果一致。清单用 AtomicFiles 原子替换落盘。</li>
 * </ul>
 */
public final class DualDomainMemoryService {

    public static final String DOMAIN_PROJECT = "project";
    public static final String DOMAIN_PERSONAL = "personal";

    private final Map<String, ProjectMemoryStore> projectStores = new LinkedHashMap<String, ProjectMemoryStore>();
    private final Map<String, String> projectBoundNames = new LinkedHashMap<String, String>();
    private final Map<String, Path> workspaceRoots = new LinkedHashMap<String, Path>();
    private final ProjectMemoryStore personalStore;
    private final Path personalRoot;
    private final Path manifestPath;
    private final Gson gson = new Gson();
    private final Map<String, Record> records = new LinkedHashMap<String, Record>();
    private volatile boolean preferProjectDomain = true;

    /** 持久化来源与权限清单项（Gson 字段名稳定，向后兼容忽略未知字段）。 */
    public static final class Record {
        public String entryId, domain, workspaceId, ruleKey, type, sourceLabel, sourceFile;
        public String permissionScope, visibility, sourceHash, entryHash;
        public long sourceRevision;
        public boolean valid = true, superseded = false;
    }

    /** 规则写入参数。 */
    public static final class RuleSpec {
        public String domain, workspaceId, ruleKey, type, text, sourceLabel, permissionScope, visibility;
        public Path sourceFile;
        public long sourceRevision = 1L;
        public List<String> extraAliases = new ArrayList<String>();
    }

    /** 带来源与权限凭证的召回结果。 */
    public static final class Hit {
        public String entryId, domain, domainLabel, workspaceId, ruleKey, text;
        public String sourceLabel, sourcePath, permissionScope, visibility;
        public String sourceHash, entryHash;
        public long sourceRevision;
        public double score;

        /** 可打印的来源凭证摘要（供注入上下文时显式标明出处）。 */
        public String provenance() {
            return "域=" + domainLabel + "(" + domain + ") 工作区=" + workspaceId
                    + " 规则=" + ruleKey + " 来源=" + sourceLabel
                    + (sourcePath == null ? "" : "(" + sourcePath + ")")
                    + " 修订=" + sourceRevision + " 哈希=" + (sourceHash == null ? "" : sourceHash.substring(0, Math.min(12, sourceHash.length())))
                    + " 权限=" + permissionScope + " 可见=" + visibility;
        }
    }

    public DualDomainMemoryService(Map<String, Path> workspaceRootsById, Path personalRootDir,
                                   Path manifestFile) throws IOException {
        if (workspaceRootsById == null || workspaceRootsById.isEmpty()) throw new IllegalArgumentException("至少一个项目工作区");
        for (Map.Entry<String, Path> e : workspaceRootsById.entrySet()) {
            Path root = e.getValue().toAbsolutePath().normalize();
            workspaceRoots.put(e.getKey(), root);
            projectStores.put(e.getKey(), new ProjectMemoryStore(root));
            projectBoundNames.put(e.getKey(), root.toString());
        }
        this.personalRoot = personalRootDir.toAbsolutePath().normalize();
        this.personalStore = ProjectMemoryStore.global(this.personalRoot);
        this.manifestPath = manifestFile.toAbsolutePath().normalize();
        if (manifestPath.getParent() != null) Files.createDirectories(manifestPath.getParent());
        loadManifest();
    }

    public void setPreferProjectDomain(boolean preferProject) { this.preferProjectDomain = preferProject; }
    public ProjectMemoryStore projectStore(String workspaceId) { return projectStores.get(workspaceId); }
    public ProjectMemoryStore personalStore() { return personalStore; }

    private static String recordKey(String domain, String workspaceId, String entryId) {
        return domain + "|" + workspaceId + "|" + entryId;
    }

    /** 幂等写入一条中文规则并核验。项目源文件须在项目根目录内；个人源文件只作哈希追踪不落进全局 sourcePaths。 */
    public synchronized ProjectMemoryStore.Entry putRule(RuleSpec spec) throws IOException {
        if (spec == null) throw new IllegalArgumentException("ruleSpec 为空");
        String domain = DOMAIN_PERSONAL.equals(spec.domain) ? DOMAIN_PERSONAL : DOMAIN_PROJECT.equals(spec.domain) ? DOMAIN_PROJECT : null;
        if (domain == null) throw new IllegalArgumentException("domain 只支持 project / personal");
        if (spec.ruleKey == null || spec.ruleKey.trim().isEmpty()) throw new IllegalArgumentException("ruleKey 不能为空");
        if (spec.sourceLabel == null || spec.sourceLabel.trim().isEmpty()) throw new IllegalArgumentException("sourceLabel 不能为空");
        ProjectMemoryStore store;
        String wsId = spec.workspaceId == null ? "*" : spec.workspaceId;
        if (DOMAIN_PROJECT.equals(domain)) {
            if (spec.workspaceId == null || !projectStores.containsKey(spec.workspaceId))
                throw new IllegalArgumentException("项目域规则必须绑定已注册工作区");
            store = projectStores.get(spec.workspaceId);
        } else {
            store = personalStore;
        }

        String sourceHash = computeSourceHash(spec.sourceFile, spec.text);
        String permission = spec.permissionScope != null && !spec.permissionScope.trim().isEmpty()
                ? spec.permissionScope.trim()
                : DOMAIN_PROJECT.equals(domain) ? "workspace:" + spec.workspaceId
                : (spec.workspaceId != null && !"*".equals(spec.workspaceId) ? "personal:workspace:" + spec.workspaceId : "personal:shared");
        String visibility = spec.visibility != null && !spec.visibility.trim().isEmpty() ? spec.visibility.trim()
                : DOMAIN_PROJECT.equals(domain) ? "workspace-only"
                : (permission.startsWith("personal:workspace:") ? "personal-workspace" : "personal-global");

        String relSourcePath = null;
        if (spec.sourceFile != null && DOMAIN_PROJECT.equals(domain)) {
            Path root = workspaceRoots.get(spec.workspaceId);
            Path file = spec.sourceFile.toAbsolutePath().normalize();
            if (!file.startsWith(root)) throw new IllegalArgumentException("项目来源文件必须位于该项目工作区内");
            relSourcePath = root.relativize(file).toString().replace('\\', '/');
        }

        // 幂等复用：同来源同修订同哈希且已有条目文本一致时直接返回原条目
        String lookupText = spec.text.trim();
        for (Record prior : records.values()) {
            if (prior.domain.equals(domain) && prior.workspaceId.equals(wsId) && prior.ruleKey.equals(spec.ruleKey)
                    && prior.sourceLabel.equals(spec.sourceLabel.trim())
                    && prior.sourceRevision == spec.sourceRevision && prior.sourceHash.equals(sourceHash) && !prior.superseded) {
                try {
                    ProjectMemoryStore.Entry existing = store.read(prior.entryId);
                    if (lookupText.equals(existing.text)) return existing;
                } catch (IOException missing) { /* 条目已被删则重建 */ }
            }
        }

        ProjectMemoryStore.Details details = new ProjectMemoryStore.Details();
        details.aliases = new ArrayList<String>();
        details.aliases.add(spec.ruleKey.trim());
        details.aliases.addAll(spec.extraAliases);
        if (relSourcePath != null) details.sourcePaths = new ArrayList<String>(Collections.singletonList(relSourcePath));

        ProjectMemoryStore.Entry created = store.remember(spec.type, lookupText, spec.sourceLabel.trim(), details);
        store.setTopic(created.id, spec.ruleKey.trim());
        created = store.setVerified(created.id, true);

        // 同域同工作区同 ruleKey 的旧修订标记为已替代，不再参与召回
        for (Record old : records.values()) {
            if (old.domain.equals(domain) && old.workspaceId.equals(wsId) && old.ruleKey.equals(spec.ruleKey)
                    && old.sourceRevision < spec.sourceRevision) old.superseded = true;
        }

        Record r = new Record();
        r.entryId = created.id; r.domain = domain; r.workspaceId = wsId; r.ruleKey = spec.ruleKey.trim();
        r.type = spec.type; r.sourceLabel = spec.sourceLabel.trim();
        r.sourceFile = spec.sourceFile == null ? null : spec.sourceFile.toAbsolutePath().normalize().toString();
        r.sourceHash = sourceHash; r.entryHash = hashText(lookupText);
        r.sourceRevision = spec.sourceRevision; r.permissionScope = permission; r.visibility = visibility;
        r.valid = true; r.superseded = false;
        records.put(recordKey(domain, wsId, created.id), r);
        saveManifest();
        store.rebuildIndex();
        return created;
    }

    /** 实时核对全部登记来源；发现失效时标记清单失效、降核验并主动重建派生索引。返回本次新失效条数。 */
    public synchronized int syncSources() throws IOException {
        int newlyInvalid = 0;
        List<String> touchedDomains = new ArrayList<String>();
        List<String> touchedWs = new ArrayList<String>();
        boolean manifestChanged = false;
        for (Record r : records.values()) {
            if (!r.valid) continue;
            ProjectMemoryStore store = storeOf(r);
            if (store == null) { r.valid = false; newlyInvalid++; manifestChanged = true; continue; }
            boolean ok = isRecordLive(r, store);
            if (!ok) {
                r.valid = false;
                newlyInvalid++;
                manifestChanged = true;
                try { store.setVerified(r.entryId, false); } catch (Exception ignored) { }
                if (!touchedDomains.contains(r.domain)) { touchedDomains.add(r.domain); touchedWs.add(r.workspaceId); }
            }
        }
        if (manifestChanged) saveManifest();
        if (newlyInvalid > 0 || manifestChanged) rebuildDerivedIndex();
        return newlyInvalid;
    }

    /** 主动重建全部双域派生索引（MEMORY.md / GLOBAL_MEMORY.md）与来源状态，幂等。 */
    public synchronized void rebuildDerivedIndex() throws IOException {
        for (ProjectMemoryStore s : projectStores.values()) s.rebuildIndex();
        personalStore.rebuildIndex();
    }

    public synchronized List<Record> manifestRecords() {
        List<Record> out = new ArrayList<Record>();
        for (Record r : records.values()) {
            Record c = new Record();
            c.entryId = r.entryId; c.domain = r.domain; c.workspaceId = r.workspaceId; c.ruleKey = r.ruleKey;
            c.type = r.type; c.sourceLabel = r.sourceLabel; c.sourceFile = r.sourceFile;
            c.permissionScope = r.permissionScope; c.visibility = r.visibility; c.sourceHash = r.sourceHash;
            c.entryHash = r.entryHash; c.sourceRevision = r.sourceRevision; c.valid = r.valid; c.superseded = r.superseded;
            out.add(c);
        }
        return out;
    }

    public List<Hit> recall(String query, String workspaceId, int limit) throws IOException {
        return recall(query, workspaceId, limit, true);
    }

    /** 召回（带实时来源核验 + 冲突裁决 + 权限过滤）。personalDomainEnabled=false 时完全禁用个人域。 */
    public List<Hit> recall(String query, String workspaceId, int limit, boolean personalDomainEnabled) throws IOException {
        if (query == null || query.trim().isEmpty() || limit <= 0) return new ArrayList<Hit>();
        if (!projectStores.containsKey(workspaceId)) throw new IllegalArgumentException("未注册的工作区: " + workspaceId);
        syncSources();

        // 1) 收集通过权限与实时来源核验的候选，按 ruleKey 分组做冲突裁决
        Map<String, Candidate> byRule = new LinkedHashMap<String, Candidate>();
        ProjectMemoryStore ps = projectStores.get(workspaceId);
        for (ProjectMemoryStore.Entry e : ps.search(query, 50)) {
            Record r = recordFor(DOMAIN_PROJECT, workspaceId, e.id);
            if (!eligible(r, e, workspaceId)) continue;
            considerCandidate(byRule, new Candidate(r, e));
        }

        boolean allowPersonal = personalDomainEnabled && personalStore.globalUseEnabled();
        if (allowPersonal) {
            for (ProjectMemoryStore.Entry e : personalStore.search(query, 50)) {
                Record r = findPersonalRecord(e.id);
                if (!eligible(r, e, workspaceId)) continue;
                considerCandidate(byRule, new Candidate(r, e));
            }
        }

        // 2) 在裁决后的胜出版本上统一用中文词项索引排序，跨域分数可比
        LocalMemoryIndex<Candidate> index = new LocalMemoryIndex<Candidate>(false);
        List<Candidate> winners = new ArrayList<Candidate>(byRule.values());
        for (Candidate c : winners) {
            StringBuilder indexed = new StringBuilder(c.ruleKey).append(' ').append(c.entry.text);
            if (c.entry.aliases != null) indexed.append(' ').append(String.join(" ", c.entry.aliases));
            if (c.entry.topic != null) indexed.append(' ').append(c.entry.topic);
            index.put(c.entry.id, indexed.toString(), c);
        }
        List<LocalMemoryIndex.Match<Candidate>> matches = index.search(query);
        List<Hit> out = new ArrayList<Hit>();
        for (LocalMemoryIndex.Match<Candidate> m : matches) {
            Candidate c = m.value;
            // 二次防串域防线：结果生成前再核对一次归属与来源哈希
            if (!isRecordLive(c.record, storeOf(c.record))) continue;
            Hit h = toHit(c.record, c.entry);
            h.score = m.score;
            out.add(h);
            if (out.size() >= Math.max(1, Math.min(20, limit))) break;
        }
        return out;
    }

    private Record findPersonalRecord(String entryId) {
        for (Record r : records.values()) if (DOMAIN_PERSONAL.equals(r.domain) && entryId.equals(r.entryId)) return r;
        return null;
    }

    private Record recordFor(String domain, String workspaceId, String entryId) {
        return records.get(recordKey(domain, workspaceId, entryId));
    }

    private void considerCandidate(Map<String, Candidate> byRule, Candidate candidate) {
        String key = candidate.ruleKey;
        Candidate prior = byRule.get(key);
        if (prior == null || beats(candidate, prior)) byRule.put(key, candidate);
    }

    /** 冲突裁决：来源域优先级（默认项目域优先）→ sourceRevision 高者 → updatedAt 新者 → entryId 字典序。 */
    private boolean beats(Candidate a, Candidate b) {
        int da = domainRank(a.record.domain), db = domainRank(b.record.domain);
        if (da != db) return da > db;
        if (a.record.sourceRevision != b.record.sourceRevision) return a.record.sourceRevision > b.record.sourceRevision;
        if (a.entry.updatedAt != b.entry.updatedAt) return a.entry.updatedAt > b.entry.updatedAt;
        return a.entry.id.compareTo(b.entry.id) < 0;
    }

    private int domainRank(String domain) {
        if (DOMAIN_PROJECT.equals(domain)) return preferProjectDomain ? 2 : 1;
        return preferProjectDomain ? 1 : 2;
    }

    private boolean eligible(Record r, ProjectMemoryStore.Entry e, String activeWorkspaceId) {
        if (r == null || !r.valid || r.superseded || !e.verified) return false;
        if (DOMAIN_PROJECT.equals(r.domain)) {
            if (!r.workspaceId.equals(activeWorkspaceId)) return false;
            if (!projectBoundNames.get(activeWorkspaceId).equals(e.project)) return false;
            if (!permissionAllowed(r, activeWorkspaceId)) return false;
        } else {
            if (!"global-user-preferences".equals(e.project)) return false;
            if (!permissionAllowed(r, activeWorkspaceId)) return false;
        }
        return isRecordLive(r, storeOf(r));
    }

    private static boolean permissionAllowed(Record r, String activeWorkspaceId) {
        String scope = r.permissionScope == null ? "" : r.permissionScope;
        if (DOMAIN_PROJECT.equals(r.domain)) return scope.equals("workspace:" + activeWorkspaceId);
        if ("personal:shared".equals(scope)) return true;
        if (scope.startsWith("personal:workspace:")) return scope.substring("personal:workspace:".length()).equals(activeWorkspaceId);
        if (scope.startsWith("workspace:")) return scope.substring("workspace:".length()).equals(activeWorkspaceId);
        return false;
    }

    private boolean isRecordLive(Record r, ProjectMemoryStore store) {
        if (store == null || !r.valid) return false;
        try {
            ProjectMemoryStore.Entry e = store.read(r.entryId);
            if (e == null || !e.verified) return false;
            if (r.entryHash != null && !r.entryHash.equals(hashText(e.text))) return false;
            if (r.sourceFile != null) {
                Path file = Paths.get(r.sourceFile);
                if (!Files.isRegularFile(file)) return false;
                String nowHash = sha256(Files.readAllBytes(file));
                return r.sourceHash.equals(nowHash);
            }
            return true;
        } catch (Exception failed) {
            return false;
        }
    }

    private ProjectMemoryStore storeOf(Record r) {
        if (DOMAIN_PROJECT.equals(r.domain)) return projectStores.get(r.workspaceId);
        return personalStore;
    }

    private static Hit toHit(Record r, ProjectMemoryStore.Entry e) {
        Hit h = new Hit();
        h.entryId = e.id; h.domain = r.domain;
        h.domainLabel = DOMAIN_PROJECT.equals(r.domain) ? "项目域" : "个人域";
        h.workspaceId = DOMAIN_PROJECT.equals(r.domain) ? r.workspaceId : (r.workspaceId == null ? "*" : r.workspaceId);
        h.ruleKey = r.ruleKey; h.text = e.text;
        h.sourceLabel = e.source; h.sourcePath = r.sourceFile;
        h.permissionScope = r.permissionScope; h.visibility = r.visibility;
        h.sourceHash = r.sourceHash; h.entryHash = r.entryHash; h.sourceRevision = r.sourceRevision;
        return h;
    }

    private static String computeSourceHash(Path sourceFile, String text) throws IOException {
        try {
            if (sourceFile != null) return sha256(Files.readAllBytes(sourceFile));
            return hashText(text == null ? "" : text.trim());
        } catch (Exception e) { throw new IOException("计算来源哈希失败: " + e.getMessage(), e); }
    }

    private static String hashText(String text) {
        try { return sha256(text.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b & 255));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private void loadManifest() throws IOException {
        if (!Files.isRegularFile(manifestPath)) return;
        try {
            Record[] loaded = gson.fromJson(new String(Files.readAllBytes(manifestPath), StandardCharsets.UTF_8), Record[].class);
            if (loaded != null) for (Record r : loaded)
                if (r != null && r.entryId != null && r.domain != null && r.workspaceId != null)
                    records.put(recordKey(r.domain, r.workspaceId, r.entryId), r);
        } catch (RuntimeException broken) {
            throw new IOException("双域记忆来源清单损坏: " + manifestPath, broken);
        }
    }

    private void saveManifest() throws IOException {
        List<Record> list = new ArrayList<Record>(records.values());
        AtomicFiles.writeText(manifestPath, gson.toJson(list), StandardCharsets.UTF_8);
    }

    private static final class Candidate {
        final Record record;
        final ProjectMemoryStore.Entry entry;
        final String ruleKey;
        Candidate(Record record, ProjectMemoryStore.Entry entry) {
            this.record = record; this.entry = entry; this.ruleKey = record.ruleKey;
        }
    }
}
