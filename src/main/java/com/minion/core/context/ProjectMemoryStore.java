package com.minion.core.context;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Small, inspectable project memories. Chat history and source documents are not facts here. */
public final class ProjectMemoryStore {
    private final Path entries;
    private final String project;
    private final boolean global;
    private final Gson gson = new Gson();
    private final Path root;
    private final SourceFingerprintBatch.Hasher sourceHasher;
    /** 带来源凭证的规则账本；没有账本文件（只有存量旧记忆）时为空，召回与排序不变。 */
    private volatile DualDomainMemoryService.Ledger ledger;
    private String viewerWorkspaceId;
    private static final Object[] MUTATIONS = new Object[64];
    static { for (int i = 0; i < MUTATIONS.length; i++) MUTATIONS[i] = new Object(); }
    /** 条目目录对应的变更锁（静态条带）。包内可见：MemoryConsolidator 重建 MEMORY.md 时与条目写操作互斥 */
    Object mutationLock() {
        String key = entries.toAbsolutePath().normalize().toString();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) key = key.toLowerCase(Locale.ROOT);
        return MUTATIONS[(key.hashCode() & 0x7fffffff) % MUTATIONS.length];
    }
    // 构造不读盘；仅缓存派生词项，不缓存核验结果或文件来源状态。
    private static final Map<String, LocalMemoryIndex<Entry>> INDEXES =
            new LinkedHashMap<String, LocalMemoryIndex<Entry>>(16, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, LocalMemoryIndex<Entry>> e) { return size() > 16; }
            };

    public ProjectMemoryStore(Path projectRoot) {
        this(projectRoot, false);
    }

    private ProjectMemoryStore(Path root, boolean global) {
        this(root, global, SourceFingerprintBatch.SHA256);
    }

    // Test seam for disk-read accounting; snapshots themselves are never retained by the store.
    ProjectMemoryStore(Path root, SourceFingerprintBatch.Hasher sourceHasher) {
        this(root, false, sourceHasher);
    }

    private ProjectMemoryStore(Path root, boolean global, SourceFingerprintBatch.Hasher sourceHasher) {
        this.global = global;
        this.root = root.toAbsolutePath().normalize();
        this.sourceHasher = sourceHasher;
        project = global ? "global-user-preferences" : root.toAbsolutePath().normalize().toString();
        entries = root.resolve(".minion").resolve("memory")
                .resolve(global ? "global-entries" : "entries");
    }

    /** App-local user preferences only; never reads another project's private history. */
    public static ProjectMemoryStore global(Path appRoot) {
        return new ProjectMemoryStore(appRoot, true);
    }

    /** Reading and candidate generation are independent machine-local switches. */
    public boolean globalUseEnabled() throws IOException { return globalFlag("global-use.enabled", true); }
    public boolean globalGenerateEnabled() throws IOException { return globalFlag("global-generate.enabled", false); }
    public void setGlobalUseEnabled(boolean enabled) throws IOException { writeGlobalFlag("global-use.enabled", enabled); }
    public void setGlobalGenerateEnabled(boolean enabled) throws IOException { writeGlobalFlag("global-generate.enabled", enabled); }

    private boolean globalFlag(String name, boolean fallback) throws IOException {
        if (!global) throw new IllegalStateException("仅全局记忆支持该开关");
        Path file = entries.getParent().resolve(name);
        if (!Files.isRegularFile(file)) return fallback;
        return "on".equals(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim());
    }

    private void writeGlobalFlag(String name, boolean enabled) throws IOException {
        if (!global) throw new IllegalStateException("仅全局记忆支持该开关");
        Files.createDirectories(entries.getParent());
        Files.write(entries.getParent().resolve(name),
                (enabled ? "on" : "off").getBytes(StandardCharsets.UTF_8));
    }

    /** Opt-in, deliberately narrow user-profile candidates; never silently verified. */
    public Entry proposeGlobalFromUser(String userText, String sessionId) throws IOException {
        if (!globalGenerateEnabled() || userText == null) return null;
        String text = userText.trim();
        if (text.length() < 6 || text.length() > 240 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0
                || unsafeGlobalText(text)) return null;
        String type;
        if (text.matches("^(?:我是|我的身份是|我的职业是|我是一名)[^。！？!?]{2,80}[。！？!?]?$")) type = "identity";
        else if (text.matches("^(?:我偏好|我喜欢|我习惯|我希望|以后请|今后请|请记住我)[^。！？!?]{2,120}[。！？!?]?$")) type = "user";
        else return null;
        return remember(type, text, "用户会话 " + (sessionId == null ? "未知" : sessionId)
                + " 原文；全局自动候选，待人工核验");
    }

    private static boolean unsafeGlobalText(String text) {
        return MemorySafetyGuard.unsafeGlobalText(text);
    }

    /** Extraction is on for a project until it is explicitly turned off, and produces only unverified candidates. */
    public boolean autoExtractEnabled() throws IOException {
        if (global) return false;
        Path flag = entries.getParent().resolve("auto-extract.enabled");
        // 项目里没有开关文件时默认开启；文件里写了什么就以文件为准
        return !Files.isRegularFile(flag)
                || "on".equals(new String(Files.readAllBytes(flag), StandardCharsets.UTF_8).trim());
    }

    public void setAutoExtractEnabled(boolean enabled) throws IOException {
        if (global) throw new IllegalStateException("全局记忆不能自动提取");
        Files.createDirectories(entries.getParent());
        Files.write(entries.getParent().resolve("auto-extract.enabled"),
                (enabled ? "on" : "off").getBytes(StandardCharsets.UTF_8));
    }

    public Entry proposeFromUser(String userText, String sessionId) throws IOException {
        if (!autoExtractEnabled() || userText == null) return null;
        String text = userText.trim();
        if (text.length() < 6 || text.length() > 400 || text.indexOf('\n') >= 0
                || text.indexOf('\r') >= 0) return null;
        if(MemorySafetyGuard.problem(text)!=null)return null;
        if (!text.matches("(?s)^(?:请)?(?:你)?(?:帮我)?(?:记住|以后|今后|每次|始终|默认)[，,:：\\s]?.*")) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.matches("(?s).*(?:密码|口令|密钥|私钥|api[_ -]?key|secret|sk-[a-z0-9]{8,}).*")) return null;
        return remember("user", text, "用户会话 " + (sessionId == null ? "未知" : sessionId) + " 原文；自动候选，待核验");
    }

    /** Persist a turn-end deterministic candidate. Never verifies it automatically. */
    public Entry proposeCandidate(AutoMemoryExtractor.Candidate candidate, String sessionId) throws IOException {
        if (!autoExtractEnabled() || candidate == null) return null;
        String text = candidate.text == null ? "" : candidate.text.trim();
        if (text.length() < 6 || text.length() > 4000)
            throw new IllegalArgumentException("候选记忆内容须为 6–4000 字符");
        if (!(candidate.confidence >= 0.75)) return null;   // 写成 ! (… >= …)：NaN 过不去
        String source = "会话 " + (sessionId == null ? "未知" : sessionId)
                + "；触发=" + safeToken(candidate.trigger)
                + "；确定性自动候选，未调用模型，待人工核验";
        return proposeAsCandidate(candidate.type, text, source, null, safeToken(candidate.trigger),
                candidate.evidenceQuote, candidate.confidence);
    }

    /** W16：空闲整理从近期会话里提炼出的候选。只进待核验区（要不要自动核验由调用方按 memory.autoApproveVerified
     *  决定）；不看项目的 auto-extract 开关——空闲整理有自己的开关 memory.dream.enabled。details 用来带上与已有条目的替代/冲突关系。 */
    public Entry proposeDreamCandidate(String type, String text, String source, Details details,
                                       String evidenceQuote, double confidence) throws IOException {
        return proposeDreamCandidate(type, text, source, details, evidenceQuote, confidence, null, null, null);
    }

    /** WP5：同上，另记下证据来自谁（real_user / assistant）和影子评估的结论（按自动核验的规则够不够格、不够格的原因）。
     *  结论是落库那一刻按当时的规则算的，开关开没开都记，连同规则版本（{@link Entry#shadowRule}，取当前的
     *  {@link AutoDreamExtractor#AUTO_APPROVE_RULE}）——以后在真实候选上对照人工核验的结果，才知道这条规则准不准；
     *  规则改了以后，旧版本落的结论不能和新版本的混在一起算。合并进已有同文条目时不动原条目上的结论。 */
    public Entry proposeDreamCandidate(String type, String text, String source, Details details,
                                       String evidenceQuote, double confidence, final String evidenceOrigin,
                                       final Boolean shadowEligible, final String shadowReason) throws IOException {
        if (global) throw new IllegalStateException("空闲整理只写项目记忆");
        String content = text == null ? "" : text.trim();
        if (content.length() < 6 || content.length() > 4000)
            throw new IllegalArgumentException("候选记忆内容须为 6–4000 字符");
        if (!(confidence >= AutoDreamExtractor.MIN_CONFIDENCE)) return null;   // 写成 ! (… >= …)：NaN 过不去
        return proposeAsCandidate(type, content, source, details, "dream", evidenceQuote, confidence, fresh -> {
            fresh.evidenceOrigin = evidenceOrigin;
            fresh.shadowEligible = shadowEligible;
            fresh.shadowReason = shadowReason;
            fresh.shadowRule = shadowEligible == null ? null : AutoDreamExtractor.AUTO_APPROVE_RULE;
        });
    }

    /** 置信度夹到 0..1；不是有限数的按 0 算（NaN 进了 Math.max 会把整条候选的置信度变成 NaN） */
    private static double clamp(double value) { return value == value ? Math.max(0, Math.min(1, value)) : 0; }

    /** 候选落库（回合末的确定性候选和空闲整理的候选都走这里）：一次加锁、一次落盘——新建的条目直接以“待核验候选”的身份
     *  写下去。以前先写成普通条目、再加锁读出来改一遍：中间那一瞬它算一条普通记忆，还多留一份内容相同的修订副本
     *  （2026-12-10 审计 P1 #33）。同文的旧条目已经核验过、或者已经是候选的，原样返回。 */
    private Entry proposeAsCandidate(String type, String text, String source, Details details,
                                     String trigger, String evidenceQuote, double confidence) throws IOException {
        return proposeAsCandidate(type, text, source, details, trigger, evidenceQuote, confidence, null);
    }

    /** beforeFirstWrite：只对这次新建的条目、在第一次落盘之前再补几个字段（已有同文条目时不调用） */
    private Entry proposeAsCandidate(String type, String text, String source, Details details,
                                     String trigger, String evidenceQuote, double confidence,
                                     java.util.function.Consumer<Entry> beforeFirstWrite) throws IOException {
        synchronized (mutationLock()) {
            Entry stored = remember(type, text, source, details, fresh -> {
                markCandidate(fresh, trigger, evidenceQuote, confidence);
                if (beforeFirstWrite != null) beforeFirstWrite.accept(fresh);
            });
            if (stored.verified || stored.candidate) return rawRead(stored.id);
            markCandidate(stored, trigger, evidenceQuote, confidence);   // remember 找到了同文、还没核验的普通旧条目
            stored.updatedAt = System.currentTimeMillis();
            write(stored);
            return stored;
        }
    }

    private static void markCandidate(Entry entry, String trigger, String evidenceQuote, double confidence) {
        entry.candidate = true;
        entry.candidateTrigger = trigger;
        entry.evidenceQuote = evidenceQuote == null ? ""
                : evidenceQuote.length() > 1200 ? evidenceQuote.substring(0, 1200) : evidenceQuote;
        entry.confidence = clamp(confidence);
    }

    /** 另一个会话提炼出同一条待核验候选：置信度取高者，来源里补上那个会话，方便人工核对 */
    public Entry noteDreamCandidate(String id, String sessionId, double confidence) throws IOException {
        synchronized (mutationLock()) {
            Entry stored = rawRead(id);
            if (!stored.candidate || stored.verified) return stored;
            stored.confidence = Math.max(stored.confidence, clamp(confidence));
            String note = "另见会话 " + (sessionId == null ? "未知" : sessionId);
            if (!stored.source.contains(note)) {
                String merged = stored.source + "；" + note;
                stored.source = merged.length() > 1000 ? merged.substring(0, 1000) : merged;
            }
            stored.updatedAt = System.currentTimeMillis();
            write(stored);
            return stored;
        }
    }

    private static String safeToken(String value) {
        String token = value == null ? "" : value.replaceAll("[^A-Za-z0-9_.-]", "_");
        return token.length() > 80 ? token.substring(0, 80) : token;
    }

    /** 以哪个工作区的身份读这个库：个人域里限定工作区的规则只对该工作区返回；不设就只返回个人共享的。 */
    public ProjectMemoryStore viewing(Path workspaceRoot) {
        try { viewerWorkspaceId = workspaceRoot == null ? null : workspaceRoot.toRealPath().toString(); }
        catch (IOException | RuntimeException unavailable) {
            viewerWorkspaceId = workspaceRoot == null ? null : workspaceRoot.toAbsolutePath().normalize().toString();
        }
        return this;
    }

    /**
     * 登记一条带来源凭证的规则（生产写入入口）：域由库决定——项目库 = 项目域，全局库 = 个人域。
     * 项目域的来源文件须在该工作区内（双方取真实路径后比较）。登记即核验；源文件或规则正文变了就不再召回。
     */
    public Entry rememberRule(String type, String text, String sourceLabel, String ruleKey, Path sourceFile,
                              long sourceRevision, List<String> extraAliases) throws IOException {
        return rememberRule(type, text, sourceLabel, ruleKey, sourceFile, sourceRevision, null, extraAliases);
    }

    /** workspaceScope 非 null（仅个人域）：这条规则只对该工作区返回，别的工作区和不知道工作区的调用方都拿不到。 */
    public Entry rememberRule(String type, String text, String sourceLabel, String ruleKey, Path sourceFile,
                              long sourceRevision, Path workspaceScope, List<String> extraAliases) throws IOException {
        synchronized (mutationLock()) {
            return ledger(true).register(type, text, sourceLabel, ruleKey, sourceFile, sourceRevision, workspaceScope, extraAliases);
        }
    }

    private String ownWorkspaceId() {
        try { return root.toRealPath().toString(); } catch (IOException | RuntimeException unavailable) { return root.toString(); }
    }

    /** 账本只在有账本文件（或这次要写入）时才加载；读不出按损坏报错，不当成「没有凭证」。调用方持变更锁。 */
    private DualDomainMemoryService.Ledger ledger(boolean create) throws IOException {
        DualDomainMemoryService.Ledger found = ledger;
        if (found != null) return found;
        synchronized (mutationLock()) {
            if (ledger == null) {
                Path file = entries.getParent().resolve(DualDomainMemoryService.Ledger.fileName(global));
                if (create || Files.isRegularFile(file))
                    ledger = DualDomainMemoryService.Ledger.load(this, file,
                            global ? DualDomainMemoryService.DOMAIN_PERSONAL : DualDomainMemoryService.DOMAIN_PROJECT,
                            global ? "*" : ownWorkspaceId(), global ? null : root, create);
            }
            return ledger;
        }
    }

    /** Small verified index for a fresh conversation; details remain on disk. */
    public List<Entry> verifiedIndex(int limit) throws IOException {
        return verifiedIndex(limit, new Scope());
    }

    public List<Entry> verifiedIndex(int limit, Scope scope) throws IOException {
        List<Entry> out = new ArrayList<Entry>();
        Set<String> seen = new HashSet<String>();
        for (Entry entry : evaluated(scope)) {
            if (entry.verified && pathMatches(entry, scope)
                    && seen.add(LocalMemoryIndex.normalize(entry.text).trim())) out.add(entry);
            if (out.size() >= Math.max(1, Math.min(limit, 20))) break;
        }
        return out;
    }

    /**
     * WP6：和召回过同一套 Scope / 核验 / 冲突 / 退休 / 来源过滤之后，现在真正能注入的已核验条目，新的在前；
     * 跳过 exclude 里的编号和正文重复的条目，最多 limit 条（夹 1..200）。给语义精排补候选用：不按相关度排序，
     * 不请求模型，也不看任务关键词——相关与否交给调用方的模型去判断。
     */
    public List<Entry> verifiedPool(int limit, Scope scope, Set<String> exclude) throws IOException {
        List<Entry> out = new ArrayList<Entry>();
        Set<String> seen = new HashSet<String>();
        for (Entry entry : evaluated(scope)) {
            if (!entry.verified || !pathMatches(entry, scope)) continue;
            if (exclude != null && exclude.contains(entry.id)) continue;
            if (seen.add(LocalMemoryIndex.normalize(entry.text).trim())) out.add(entry);
            if (out.size() >= Math.max(1, Math.min(limit, 200))) break;
        }
        return out;
    }

    public Entry remember(String type, String text, String source) throws IOException {
        return remember(type, text, source, null);
    }

    public Entry remember(String type, String text, String source, Details details) throws IOException {
        return remember(type, text, source, details, null);
    }

    /** 真实用户明确要求直录：无文件证据基线，核验哈希仍沿用既有公式。 */
    public Entry rememberVerifiedByUser(String type, String text, String source, Details details) throws IOException {
        synchronized(mutationLock()){
            Entry stored=remember(type, text, source, details, fresh -> {
                fresh.verified = true;
                fresh.verificationHash = verificationHash(fresh);
            });
            if(!stored.disabled&&!stored.verified&&stored.conditions==null&&sourcePaths(stored).isEmpty()
                    &&(stored.fingerprints==null||stored.fingerprints.isEmpty())
                    &&(stored.supersedes==null||stored.supersedes.isEmpty())
                    &&(stored.conflicts==null||stored.conflicts.isEmpty()))
                verify(stored.id,true,null);
            return read(stored.id);
        }
    }

    /** 只对这次新建的条目、在第一次落盘之前调用（比如直接以“待核验候选”的身份落盘，不用写第二遍） */
    private interface FirstWrite { void apply(Entry fresh) throws IOException; }

    private Entry remember(String type, String text, String source, Details details, FirstWrite beforeFirstWrite)
            throws IOException {
        synchronized (mutationLock()) {
            String kind = type == null ? "" : type.toLowerCase(Locale.ROOT).trim();
            if (!("user".equals(kind) || "feedback".equals(kind) || "identity".equals(kind) || "project".equals(kind)
                    || "decision".equals(kind)
                    || "reference".equals(kind))) throw new IllegalArgumentException("记忆类型须为 identity/user/feedback/project/decision/reference");
            if (!global && "identity".equals(kind)) throw new IllegalArgumentException("身份仅可存入个人全局记忆");
            if (global && !("identity".equals(kind) || "user".equals(kind) || "feedback".equals(kind)))
                throw new IllegalArgumentException("跨项目仅允许身份、个人偏好和用户纠正");
            if (global && text != null && unsafeGlobalText(text))
                throw new IllegalArgumentException("跨项目记忆疑似包含隐私、项目资料或凭据，请仅记录通用身份/偏好");
            MemorySafetyGuard.requireSafe(text);
            MemorySafetyGuard.requireSafe(source);
            if (text == null || text.trim().isEmpty() || text.length() > 4000)
                throw new IllegalArgumentException("记忆内容须为 1–4000 字符");
            if (source == null || source.trim().isEmpty())
                throw new IllegalArgumentException("记忆需要来源（用户明确要求或可核验文件路径）");
            for (Entry previous : list()) {
                if (kind.equals(previous.type) && text.trim().equals(previous.text) && details == null) return previous;
            }
            Entry entry = new Entry();
            entry.id = UUID.randomUUID().toString();
            entry.type = kind;
            entry.text = text.trim();
            entry.source = source.trim();
            entry.project = project;
            entry.createdAt = System.currentTimeMillis();
            entry.updatedAt = entry.createdAt;
            entry.verified = false; // Tool approval authorizes writing; it does not prove a claim is true.
            applyDetails(entry, details);
            if (beforeFirstWrite != null) beforeFirstWrite.apply(entry);
            Files.createDirectories(entries);
            write(entry);
            return entry;
        }
    }

    public Entry forget(String id) throws IOException {
        synchronized (mutationLock()) {
            Entry entry = rawRead(id);
            Path trash = entries.getParent().resolve(global ? "global-trash" : "trash");
            Files.createDirectories(trash);
            for (String suffix : new String[]{".md", ".json"}) {
                Path file = entries.resolve(id + suffix);
                if (Files.isRegularFile(file))
                    Files.move(file, trash.resolve(id + "-" + System.currentTimeMillis() + suffix));
            }
            syncDerivedIndex();
            return entry;
        }
    }

    public Entry edit(String id, String text, String source) throws IOException {
        return edit(id, text, source, null);
    }

    public Entry edit(String id, String text, String source, Details details) throws IOException {
        synchronized (mutationLock()) {
            Entry entry = rawRead(id);
            if (text == null || text.trim().isEmpty() || text.length() > 4000)
                throw new IllegalArgumentException("记忆内容须为 1–4000 字符");
            if (global && unsafeGlobalText(text))
                throw new IllegalArgumentException("跨项目记忆疑似包含隐私、项目资料或凭据");
            MemorySafetyGuard.requireSafe(text);
            MemorySafetyGuard.requireSafe(source);
            if (source == null || source.trim().isEmpty()) throw new IllegalArgumentException("修改记忆需要来源");
            entry.text = text.trim();
            entry.source = source.trim();
            entry.updatedAt = System.currentTimeMillis();
            entry.verified = false; // Revised content needs fresh verification.
            stampRevoked(entry);
            if (details != null) applyDetails(entry, details);
            entry.fingerprints = null;
            write(entry);
            return entry;
        }
    }

    public Entry setVerified(String id, boolean verified) throws IOException {
        synchronized (mutationLock()) {
            return verify(id, verified, null);
        }
    }

    /** WP5：空闲整理的自动核验。只有待核验候选能走这里；这次核验的记录（自己的编号、时间、规则版本、置信度、证据来源、
     *  被它替代的旧条目）跟着条目一起落盘，和人工核验分得清。撤销就是把它降回待核验：{@link #setVerified(String, boolean) setVerified(id, false)}
     *  （记忆工具的 unverify、界面上的按钮走的是同一个入口），记录上会盖上撤销时间，不会悄悄再核验一次。 */
    public Entry autoVerify(String id, AutoVerification record) throws IOException {
        synchronized (mutationLock()) {
            if (record == null) throw new IllegalArgumentException("自动核验必须带记录");
            if (!rawRead(id).candidate) throw new IllegalArgumentException("只有待核验候选能自动核验");
            return verify(id, true, record);
        }
    }

    /** 核验 / 取消核验的共同实现。调用方持锁。record 非 null = 这次是自动核验（WP5）；把一条自动核验过的记忆降回待核验
     *  （人工撤销、改了内容、改了条件）时在记录上盖撤销时间。 */
    private Entry verify(String id, boolean verified, AutoVerification record) throws IOException {
        SourceFingerprintBatch sources = sourceBatch();
        Entry entry = rawRead(id);
        if (global && verified && unsafeGlobalText(entry.text))
            throw new IllegalArgumentException("跨项目记忆疑似包含隐私、项目资料或凭据");
        if (verified) {
            if (entry.disabled) throw new IllegalArgumentException("记忆已关闭，请先 enable 再人工核验");
            applyDetails(entry, detailsOf(entry));
            entry.fingerprints = captureSources(entry, sources);
            // 将已确认替代保存在被替代条目；删除/改坏新条目不会使旧结论复活。
            if (entry.supersedes != null) for (String oldId : entry.supersedes) {
                Entry old = rawRead(oldId);
                if (old.retiredBy == null) old.retiredBy = new ArrayList<Retirement>();
                Retirement r = new Retirement(); r.id = id; r.at = System.currentTimeMillis();
                r.conditions = entry.conditions == null ? null : gson.fromJson(gson.toJson(entry.conditions), Conditions.class);
                boolean exists = false;
                for (Retirement prior : old.retiredBy)
                    if (id.equals(prior.id) && gson.toJson(prior.conditions).equals(gson.toJson(r.conditions))) exists = true;
                if (!exists) { old.retiredBy.add(r); write(old); }
            }
            if (record != null) {
                record.replacedIds = entry.supersedes == null ? new ArrayList<String>() : new ArrayList<String>(entry.supersedes);
                entry.autoVerification = record;
            }
        } else {
            stampRevoked(entry);
        }
        entry.verified = verified;
        if (verified) entry.candidate = false;
        entry.verificationHash = verified ? verificationHash(entry) : null;
        entry.updatedAt = System.currentTimeMillis();
        // 同步重建 MEMORY.md 复用本次核验的来源批次：同一来源内容哈希在整次核验操作里只算一遍
        // （captureSources 与索引重建/回读共享，见 SourceFingerprintBatch 的操作内承诺）。
        write(entry, sources);
        return read(id, sources);
    }

    /** 自动核验的记录只在它还有效时是“未撤销”的；降回待核验的那一刻记下时间（只记一次） */
    private static void stampRevoked(Entry entry) {
        if (entry.autoVerification != null && entry.autoVerification.revokedAt == 0)
            entry.autoVerification.revokedAt = System.currentTimeMillis();
    }

    public Entry read(String id) throws IOException {
        return read(id, sourceBatch());
    }

    /** Read-only: never refreshes fingerprints or verification. */
    public String explain(String id, Scope scope) throws IOException {
        for (Entry e : evaluated(scope)) if (e.id.equals(id)) {
            String reason = "verified".equals(e.state) ? "具备召回资格，不保证命中或业务正确"
                : "pending".equals(e.state) ? "尚未核验，或修改后核验失效"
                : "disabled".equals(e.state) ? "人工关闭"
                : "changed".equals(e.state) ? "来源变更/缺失/不可读/越界"
                : "needs_reverify".equals(e.state) ? "缺少匹配的来源指纹"
                : "not_applicable".equals(e.state) ? "任务/修订/路径/时间范围不匹配"
                : "superseded".equals(e.state) ? "被已核验决定替代，删除替代者不恢复旧决定"
                : "conflict".equals(e.state) ? "有效记忆间存在冲突，禁止召回" : "未知，不能推断有效";
            return "项目: " + e.project + "\n来源: " + e.source + "\n原文: " + e.location + ":" + e.line
                + "\n状态: " + e.state + " / 来源=" + e.sourceState + "\n原因: " + reason
                + (e.candidate ? "\n自动候选: 触发=" + e.candidateTrigger + " / 置信度="
                    + String.format(Locale.ROOT, "%.2f", e.confidence)
                    + "\n候选证据: " + (e.evidenceQuote == null ? "" : e.evidenceQuote) : "")
                + (e.evidenceOrigin == null ? "" : "\n证据来源: " + e.evidenceOrigin)
                + (e.shadowEligible == null ? "" : "\n影子评估: " + (e.shadowEligible
                    ? "按落库时的规则够自动核验资格（没有核验，或后来人工核验）"
                    : "按落库时的规则需人工核验" + (e.shadowReason == null || e.shadowReason.isEmpty() ? "" : "（" + e.shadowReason + "）"))
                    + (e.shadowRule == null || e.shadowRule.isEmpty() ? "" : "；规则 " + e.shadowRule))
                + (e.autoVerification == null ? "" : "\n自动核验: " + e.autoVerification.id
                    + " / 规则=" + e.autoVerification.rule
                    + " / 被替代=" + gson.toJson(e.autoVerification.replacedIds)
                    + (e.autoVerification.revokedAt == 0 ? "" : " / 已撤销=" + e.autoVerification.revokedAt))
                + "\n适用条件: " + gson.toJson(e.conditions) + "\n本次范围: " + gson.toJson(scope)
                + "\n替代: " + gson.toJson(e.supersedes) + "\n冲突: " + gson.toJson(e.conflicts)
                + "\n失效登记: " + gson.toJson(e.retiredBy) + "\n来源指纹: " + gson.toJson(e.fingerprints)
                + "\n更新: " + e.updatedAt + "\n审计：编辑前版本在 memory/revisions，删除移至 memory/trash。\n\n" + e.text;
        }
        throw new IOException("记忆不存在或 ID 无效");
    }

    private Entry read(String id, SourceFingerprintBatch sources) throws IOException {
        for (Entry entry : evaluated(new Scope(), sources)) if (id != null && id.equals(entry.id)) return entry;
        throw new IOException("记忆不存在或 ID 无效");
    }

    private Entry rawRead(String id) throws IOException {
        if (id == null || !id.matches("[0-9a-fA-F-]{36}")) throw new IOException("无效记忆 ID");
        Path file = entries.resolve(id + ".md");
        if (!Files.isRegularFile(file)) file = entries.resolve(id + ".json");
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) throw new IOException("记忆不存在");
        try {
            Entry entry = parse(file);
            if (entry == null || !id.equals(entry.id)) throw new IOException("记忆文件损坏");
            if (entry.project != null && !project.equals(entry.project)) throw new IOException("记忆不属于当前项目");
            if (global && !("identity".equals(entry.type) || "user".equals(entry.type) || "feedback".equals(entry.type)))
                throw new IOException("跨项目记忆类型不允许");
            return entry;
        } catch (RuntimeException e) { throw new IOException("记忆文件损坏", e); }
    }

    public List<Entry> list() throws IOException {
        return evaluated(new Scope());
    }

    /** 供界面轮询判断是否值得重读条目；只读元数据，不计算来源文件内容哈希。 */
    public String storageSignature() throws IOException {
        if(!Files.isDirectory(entries))return "";
        List<String> parts=new ArrayList<String>();
        try(DirectoryStream<Path> files=Files.newDirectoryStream(entries)){
            for(Path file:files){
                String name=file.getFileName().toString();
                if((name.endsWith(".md")||name.endsWith(".json"))&&Files.isRegularFile(file))
                    parts.add(name+":"+Files.getLastModifiedTime(file).toMillis()+":"+Files.size(file));
            }
        }
        java.util.Collections.sort(parts);
        return String.join(";",parts);
    }

    private List<Entry> rawList() throws IOException {
        LinkedHashMap<String,Entry> found = new LinkedHashMap<String,Entry>();
        if (!Files.isDirectory(entries)) return new ArrayList<Entry>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(entries)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (Files.isSymbolicLink(file) || !name.endsWith(".md") && !name.endsWith(".json")) continue;
                try {
                    Entry entry = parse(file);
                    if (entry != null && entry.id != null && entry.id.matches("[0-9a-fA-F-]{36}")
                            && name.equals(entry.id + (name.endsWith(".md") ? ".md" : ".json"))
                            && (entry.project == null || project.equals(entry.project))
                            && (!global || "identity".equals(entry.type) || "user".equals(entry.type) || "feedback".equals(entry.type))
                            && (name.endsWith(".md") || !found.containsKey(entry.id))) found.put(entry.id, entry);
                } catch (IOException | RuntimeException ignored) { /* One damaged item must not hide the others. */ }
            }
        }
        List<Entry> out = new ArrayList<Entry>(found.values());
        out.sort(antiForgettingOrder());
        return out;
    }

    public List<Entry> search(String query, int limit) throws IOException {
        return search(query, limit, new Scope());
    }

    public List<Entry> search(String query, int limit, String taskId, String pathFilter) throws IOException {
        Scope scope = new Scope(); scope.taskId = taskId; scope.path = pathFilter; scope.pathFilterExplicit=true;
        return search(query, limit, scope);
    }

    public List<Entry> search(String query, int limit, Scope scope) throws IOException {
        return recall(MemoryRecallQuery.from(query), limit, scope);
    }

    public List<Entry> recall(MemoryRecallQuery query, int limit) throws IOException {
        return recall(query, limit, new Scope());
    }

    /**
     * Multi-query lexical recall using the existing BM25/index cache, then deterministic
     * fusion/deduplication. Scope, retirement, conflicts and live source validity are
     * evaluated once for the entire call, not once per segment. No model/network calls.
     * Callers must supply the current task/revision/path, not historical task state.
     */
    public List<Entry> recall(MemoryRecallQuery query, int limit, Scope scope) throws IOException {
        return recall(query,limit,scope,java.util.Collections.<String>emptySet());
    }

    public List<Entry> recall(MemoryRecallQuery query,int limit,Scope scope,Set<String> excludeIds) throws IOException {
        if (query == null || query.isEmpty()) return new ArrayList<Entry>();
        LocalMemoryIndex<Entry> index = index();
        synchronized (index) {
            Set<String> ids = new HashSet<String>();
            for (Entry entry : evaluated(scope)) {
                if (!entry.verified || !pathMatches(entry, scope)||excludeIds!=null&&excludeIds.contains(entry.id)) continue;
                ids.add(entry.id);
                index.put(entry.id, entry.type + " " + entry.text + " " + entry.source + " "
                        + (entry.aliases == null ? "" : String.join(" ", entry.aliases))+" "+(entry.topic==null?"":entry.topic), entry);
            }
            index.retain(ids);
            Map<String, Entry> candidates = new LinkedHashMap<String, Entry>();
            Map<String, Double> scores = new LinkedHashMap<String, Double>();
            for (MemoryRecallQuery.Segment segment : query.segments()) {
                List<LocalMemoryIndex.Match<Entry>> matches = index.search(segment.text);
                double top = matches.isEmpty() ? 1.0 : Math.max(0.000001, matches.get(0).score);
                for (LocalMemoryIndex.Match<Entry> match : matches) {
                    Entry entry = match.value;
                    // Max, not sum: repeated/overlapping goal windows cannot drown out a correction.
                    double score = segment.weight * match.score / top * recallBoost(entry);
                    scores.put(entry.id, Math.max(scores.getOrDefault(entry.id, 0.0), score));
                    candidates.put(entry.id, entry);
                }
            }
            List<Entry> ranked = new ArrayList<Entry>(candidates.values());
            ranked.sort(Comparator.comparingDouble((Entry e) -> scores.get(e.id)).reversed()
                    .thenComparing(Comparator.comparingLong((Entry e) -> e.createdAt).reversed())
                    .thenComparing(e -> e.id));
            List<Entry> out = new ArrayList<Entry>(); Set<String> seen = new HashSet<String>();
            for (Entry entry : ranked) {
                entry.score = (int) Math.round(scores.get(entry.id) * 100);
                if (seen.add(LocalMemoryIndex.normalize(entry.text).trim())) out.add(entry);
                if (out.size() >= Math.max(1, Math.min(20, limit))) break;
            }
            return out;
        }
    }

    public void rebuildIndex() throws IOException {
        synchronized(INDEXES){INDEXES.remove(entries.toAbsolutePath().normalize().toString());}
        synchronized(mutationLock()){syncDerivedIndex();}
    }

    private LocalMemoryIndex<Entry> index() {
        synchronized (INDEXES) {
            String key = entries.toAbsolutePath().normalize().toString();
            LocalMemoryIndex<Entry> index = INDEXES.get(key);
            if (index == null) { index = new LocalMemoryIndex<Entry>(false); INDEXES.put(key, index); }
            return index;
        }
    }

    /** 关闭不等于删除；重新启用只恢复候选，必须重新人工核验。 */
    public Entry setDisabled(String id, boolean disabled) throws IOException {
        synchronized (mutationLock()) {
            Entry entry = rawRead(id); entry.disabled = disabled; entry.verified = false;
            stampRevoked(entry);
            entry.updatedAt = System.currentTimeMillis(); write(entry); return read(id);
        }
    }

    public Entry setDetails(String id, Details details) throws IOException {
        synchronized (mutationLock()) {
            Entry entry = rawRead(id); applyDetails(entry, details);
            entry.verified = false; entry.fingerprints = null;
            stampRevoked(entry);
            entry.updatedAt = System.currentTimeMillis(); write(entry); return read(id);
        }
    }

    public Entry setPinned(String id,boolean pinned) throws IOException {
        synchronized(mutationLock()){
            Entry entry=rawRead(id);entry.pinned=pinned;entry.updatedAt=System.currentTimeMillis();write(entry);return read(id);
        }
    }

    public Entry setImportance(String id,String importance) throws IOException {
        String value=importance==null?"":importance.trim().toLowerCase(Locale.ROOT);
        if(!("high".equals(value)||"normal".equals(value)||"low".equals(value)))
            throw new IllegalArgumentException("importance 须为 high/normal/low");
        synchronized(mutationLock()){
            Entry entry=rawRead(id);entry.importance=value;entry.updatedAt=System.currentTimeMillis();write(entry);return read(id);
        }
    }

    public Entry setTopic(String id,String topic) throws IOException {
        String value=topic==null?null:topic.trim();
        if(value!=null&&(value.isEmpty()||value.length()>120||value.indexOf('\n')>=0||value.indexOf('\r')>=0))
            throw new IllegalArgumentException("topic 须为 1–120 字符的单行文本");
        MemorySafetyGuard.requireSafe(value);
        if(global&&value!=null&&unsafeGlobalText(value))throw new IllegalArgumentException("全局 topic 疑似包含隐私、项目资料或凭据");
        synchronized(mutationLock()){
            Entry entry=rawRead(id);entry.topic=value;entry.updatedAt=System.currentTimeMillis();write(entry);return read(id);
        }
    }

    static Comparator<Entry> antiForgettingOrder(){
        return Comparator.comparing((Entry e)->!e.pinned)
                .thenComparingInt(e->importanceRank(e))
                .thenComparing(Comparator.comparingLong((Entry e)->e.updatedAt).reversed())
                .thenComparing(e->e.id);
    }

    private static int importanceRank(Entry entry){
        String value=entry.importance;
        if(value==null||value.trim().isEmpty())value=("identity".equals(entry.type)||"feedback".equals(entry.type))?"high":"normal";
        return "high".equals(value)?0:"low".equals(value)?2:1;
    }

    static double recallBoost(Entry entry){
        int rank=importanceRank(entry);
        return (entry.pinned?1.25:1.0)*(rank==0?1.15:rank==2?0.85:1.0);
    }

    private void applyDetails(Entry entry, Details details) throws IOException {
        if (details == null) return;
        entry.supersedes = clean(details.supersedes, 30);
        entry.conflicts = clean(details.conflicts, 30);
        entry.aliases = clean(details.aliases, 30);
        entry.sourcePaths = clean(details.sourcePaths, 30);
        entry.conditions = details.conditions == null ? null
                : gson.fromJson(gson.toJson(details.conditions), Conditions.class);
        if (global && (!entry.sourcePaths.isEmpty() || (entry.conditions != null
                && (nonempty(entry.conditions.taskId) || revisionOf(entry.conditions) > 0 || nonempty(entry.conditions.pathPrefix)))))
            throw new IllegalArgumentException("全局偏好不得绑定项目路径/任务或读取私人文件");
        if (global) for (String alias : entry.aliases) if (unsafeGlobalText(alias))
            throw new IllegalArgumentException("全局别名疑似包含隐私、项目资料或凭据");
        for (String alias : entry.aliases) MemorySafetyGuard.requireSafe(alias);
        Conditions c = entry.conditions;
        if (c != null && (revisionOf(c) < 0 || c.validFrom < 0 || c.validUntil < 0
                || (c.validUntil > 0 && c.validFrom >= c.validUntil)))
            throw new IllegalArgumentException("适用时间范围无效");
        if (c != null && nonempty(c.pathPrefix)) {
            Path path = root.resolve(c.pathPrefix).normalize();
            if (!path.startsWith(root)) throw new IllegalArgumentException("适用路径不能跨项目");
            c.pathPrefix = root.relativize(path).toString();
        }
        for (String path : entry.sourcePaths) resolveSource(path, false);
        for (String id : entry.supersedes) {
            if (entry.id.equals(id) || entry.conflicts.contains(id)) throw new IllegalArgumentException("替代/冲突关系无效");
            rawRead(id);
            if (reaches(id, entry.id, new HashSet<String>())) throw new IllegalArgumentException("替代关系不能成环");
        }
        for (String id : entry.conflicts) {
            if (entry.id.equals(id)) throw new IllegalArgumentException("不能与自身冲突");
            rawRead(id);
        }
    }

    private boolean reaches(String from, String to, Set<String> visited) throws IOException {
        if (from.equals(to)) return true;
        if (!visited.add(from)) return false;
        if (visited.size() > 1024) throw new IOException("替代关系过深，请拆分记忆关系");
        Entry e = rawRead(from);
        if (e.supersedes != null) for (String id : e.supersedes) if (reaches(id, to, visited)) return true;
        return false;
    }

    private static List<String> clean(List<String> values, int limit) {
        List<String> out = new ArrayList<String>();
        if (values == null) return out;
        if (values.size() > limit) throw new IllegalArgumentException("记忆元数据条数过多");
        for (String value : values) {
            if (value == null || value.trim().isEmpty() || value.length() > 1024)
                throw new IllegalArgumentException("记忆元数据值无效");
            if (!out.contains(value.trim())) out.add(value.trim());
        }
        return out;
    }

    private static Details detailsOf(Entry entry) {
        Details d = new Details(); d.supersedes = entry.supersedes; d.conflicts = entry.conflicts;
        d.aliases = entry.aliases; d.sourcePaths = entry.sourcePaths; d.conditions = entry.conditions; return d;
    }

    private List<Entry> evaluated(Scope supplied) throws IOException {
        return evaluated(supplied, sourceBatch());
    }

    private SourceFingerprintBatch sourceBatch() { return new SourceFingerprintBatch(root, sourceHasher); }

    private List<Entry> evaluated(Scope supplied, SourceFingerprintBatch sources) throws IOException {
        Scope scope = supplied == null ? new Scope() : supplied;
        List<Entry> all = rawList();
        Map<String, Entry> byId = new LinkedHashMap<String, Entry>();
        for (Entry e : all) {
            e.sourceState = sourceState(e, sources);
            e.state = e.disabled ? "disabled" : !e.verified ? "pending"
                    : !"unchanged".equals(e.sourceState) ? e.sourceState
                    : !applies(e.conditions, scope) ? "not_applicable" : "verified";
            if ((scope.createdAfter > 0 && e.createdAt < scope.createdAfter)
                    || (scope.createdBefore > 0 && e.createdAt > scope.createdBefore)) e.state = "not_applicable";
            if (e.retiredBy != null) for (Retirement r : e.retiredBy)
                if (retirementApplies(r.conditions, scope)) { e.state = "superseded"; break; }
            byId.put(e.id, e);
        }
        // 兼容已有关系元数据；持久 retirement 负责防止被删除的替代者令旧结论复活。
        for (Entry e : all) if ("verified".equals(e.state) && e.supersedes != null)
            for (String id : e.supersedes) if (byId.containsKey(id)) byId.get(id).state = "superseded";
        Set<String> conflicts = new HashSet<String>();
        for (Entry e : all) if ("verified".equals(e.state) && e.conflicts != null)
            for (String id : e.conflicts) {
                Entry other = byId.get(id);
                if (other != null && "verified".equals(other.state)) { conflicts.add(e.id); conflicts.add(id); }
            }
        // 带来源凭证的规则在这里核对来源、权限与替代关系，没通过的不召回；没有凭证账本的记忆库不经过这里
        DualDomainMemoryService.Ledger provenance = ledger(false);
        if (provenance != null)
            provenance.apply(all, global ? (scope.workspaceId != null ? scope.workspaceId : viewerWorkspaceId) : null);
        for (Entry e : all) {
            if (conflicts.contains(e.id)) e.state = "conflict";
            e.verified = "verified".equals(e.state);
        }
        return all;
    }

    private boolean applies(Conditions c, Scope scope) {
        if (c == null) return true;
        long now = scope.at > 0 ? scope.at : System.currentTimeMillis();
        if (c.validFrom > now || (c.validUntil > 0 && now >= c.validUntil)) return false;
        if (nonempty(c.taskId) && !c.taskId.equals(scope.taskId)) return false;
        if (revisionOf(c) > 0 && revisionOf(c) != scope.revision) return false;
        return !nonempty(c.pathPrefix) || (nonempty(scope.path) && withinPath(scope.path, c.pathPrefix));
    }

    private boolean retirementApplies(Conditions c, Scope scope) {
        if (c == null) return true;
        Scope known = new Scope(); known.at = scope.at;
        // 无上下文不能证明旧决定仍适用：不回退注入被有条件推翻的旧决定。
        known.taskId = nonempty(scope.taskId) ? scope.taskId : c.taskId;
        known.revision = scope.revision > 0 ? scope.revision : revisionOf(c);
        known.path = nonempty(scope.path) ? scope.path : c.pathPrefix;
        return applies(c, known);
    }

    private boolean pathMatches(Entry e, Scope scope) {
        String filter=scope==null?null:scope.path;
        if (!nonempty(filter)) return true;
        if (e.conditions != null && nonempty(e.conditions.pathPrefix) && withinPath(filter, e.conditions.pathPrefix)) return true;
        // A current-file context must not hide generic project memories. Source/fingerprint
        // narrowing applies only to an explicit search(pathFilter) request.
        if (scope == null || !scope.pathFilterExplicit) return true;
        if (e.sourcePaths != null) for (String path : e.sourcePaths) if (withinPath(path, filter)) return true;
        if (e.fingerprints != null) for (SourceFingerprint stamp : e.fingerprints) if (withinPath(stamp.path, filter)) return true;
        return false;
    }

    private boolean withinPath(String raw, String prefix) {
        try {
            Path file = root.resolve(raw).normalize(), base = root.resolve(prefix).normalize();
            return file.startsWith(root) && base.startsWith(root) && file.startsWith(base);
        } catch (RuntimeException bad) { return false; }
    }

    private static boolean nonempty(String s) { return s != null && !s.trim().isEmpty(); }
    private static long revisionOf(Conditions c) { return c == null || c.revision == null ? 0 : c.revision; }

    private List<String> sourcePaths(Entry e) {
        List<String> paths = e.sourcePaths == null ? new ArrayList<String>() : new ArrayList<String>(e.sourcePaths);
        if (!global && paths.isEmpty() && nonempty(e.source)) {
            // 仅兼容精确路径来源；自然语言来源不猜测，不扫描正文寻找项目文件。
            try {
                Path possible = root.resolve(e.source).normalize();
                if (!possible.startsWith(root) || Files.isRegularFile(possible)
                        || e.source.matches("(?i).+\\.(?:java|py|json|yaml|yml|md|csv|xlsx|txt|xml|properties|sql|js|ts|html)$"))
                    paths.add(e.source);
            } catch (RuntimeException ignored) { /* 非路径的来源说明。 */ }
        }
        return paths;
    }

    private Path resolveSource(String raw, boolean mustExist) throws IOException {
        if (global) throw new IllegalArgumentException("全局偏好不读取项目文件");
        Path realRoot = com.minion.core.tools.PathIdentity.canonicalOrNormalized(root);
        Path file = com.minion.core.tools.PathIdentity.canonicalOrNormalized(root.resolve(raw));
        if (!file.startsWith(realRoot)) throw new IllegalArgumentException("来源文件不能跨项目");
        if (!mustExist && !Files.exists(file)) return file;
        Path real = file.toRealPath();
        realRoot = root.toRealPath();
        if (!real.startsWith(realRoot) || !Files.isRegularFile(real)) throw new IOException("来源文件不在当前项目或不是普通文件");
        if (Files.size(real) > 50L * 1024 * 1024) throw new IOException("来源文件超过50MiB，需使用明确的小型证据文件");
        return real;
    }

    private List<SourceFingerprint> captureSources(Entry e, SourceFingerprintBatch sources) throws IOException {
        List<SourceFingerprint> out = new ArrayList<SourceFingerprint>();
        for (String raw : sourcePaths(e)) {
            Path file = resolveSource(raw, true);
            SourceFingerprintBatch.Snapshot current = sources.read(file);
            SourceFingerprint stamp = new SourceFingerprint(); stamp.path = raw;
            stamp.realPath = current.realPath.toString(); stamp.sha256 = current.sha256;
            stamp.size = current.size; stamp.modifiedAt = current.modifiedAt;
            out.add(stamp);
        }
        return out;
    }

    private String sourceState(Entry e, SourceFingerprintBatch sources) {
        List<String> expected = sourcePaths(e);
        if (!expected.isEmpty() && (e.fingerprints == null || e.fingerprints.size() != expected.size())) return "needs_reverify";
        if (e.fingerprints != null) for (SourceFingerprint stamp : e.fingerprints) {
            try {
                if (!expected.contains(stamp.path)) return "needs_reverify";
                Path file = resolveSource(stamp.path, true);
                if (!com.minion.core.tools.PathIdentity.canonicalOrNormalized(file).equals(
                        com.minion.core.tools.PathIdentity.canonicalOrNormalized(java.nio.file.Paths.get(stamp.realPath)))
                        || Files.size(file) != stamp.size
                        || Files.getLastModifiedTime(file).toMillis() != stamp.modifiedAt
                        || !sources.read(file).sha256.equals(stamp.sha256)) return "changed";
            } catch (Exception failed) { return "changed"; }
        }
        return "unchanged";
    }

    private void write(Entry entry) throws IOException {
        write(entry, null);
    }

    /** batch 非 null 时（核验路径）派生索引重建复用调用方的操作内批次，不新开一批来源快照 */
    private void write(Entry entry, SourceFingerprintBatch batch) throws IOException {
        Files.createDirectories(entries);
        if (entry.project == null) entry.project = project; // Bind migrated legacy entries to this workspace.
        Path file = entries.resolve(entry.id + ".md");
        // 可修改长期记忆保留修订副本；这不是原始会话事件，更不改历史哈希。
        if (Files.isRegularFile(file)) {
            Path revisions = entries.getParent().resolve(global ? "global-revisions" : "revisions").resolve(entry.id);
            Files.createDirectories(revisions);
            Files.copy(file, revisions.resolve(System.currentTimeMillis() + "-" + UUID.randomUUID() + ".md"));
        }
        Entry metadata = gson.fromJson(gson.toJson(entry), Entry.class);
        metadata.text = null;
        metadata.textHash = hash(entry.text);
        String markdown = "# 项目记忆\n\n<!-- MINION-METADATA\n" + gson.toJson(metadata)
                + "\n-->\n\n## 内容\n\n" + entry.text + "\n";
        // 复用已有Windows共享句柄兼容写入；不能仅捕获AtomicMoveNotSupported而漏掉AccessDenied。
        com.minion.core.tools.AtomicFiles.writeText(file,markdown,StandardCharsets.UTF_8);
        syncDerivedIndex(batch);
    }

    private void syncDerivedIndex() throws IOException {
        syncDerivedIndex(null);
    }

    /** batch 非 null 时复用该批次评估条目状态；null = 新开一批（forget、rebuildIndex 等独立操作各自成批） */
    private void syncDerivedIndex(SourceFingerprintBatch batch) throws IOException {
        Path file=entries.getParent().resolve(global?"GLOBAL_MEMORY.md":"MEMORY.md");
        List<String> lines=new ArrayList<String>();
        for(Entry entry:evaluated(new Scope(), batch==null?sourceBatch():batch)){
            if(!entry.verified||entry.disabled||entry.candidate||entry.text==null||entry.text.trim().isEmpty())continue;
            String relative=".minion/memory/"+(global?"global-entries/":"entries/")+entry.id+".md";
            lines.add(MemoryIndex.line(entry.type,relative,firstDescription(entry.text)));
        }
        try{
            if(lines.isEmpty()){Files.deleteIfExists(file);return;}
            StringBuilder warning=new StringBuilder();
            String rendered=global?MemoryIndex.renderGlobal(lines,warning):MemoryIndex.render(lines,warning);
            Files.createDirectories(file.getParent());
            com.minion.core.tools.AtomicFiles.writeText(file,rendered,StandardCharsets.UTF_8);
            if(warning.length()>0)com.minion.core.diagnostics.DiagnosticLog.warn("memory-index",warning.toString().trim());
        }finally{MemoryIndex.invalidate(file);}
    }

    private static String firstDescription(String text){
        for(String line:text.split("\\r?\\n",8)){
            String clean=line.replaceFirst("^#+\\s*","").trim();
            if(!clean.isEmpty()&&!clean.startsWith("<!--"))return clean;
        }
        return "";
    }

    private Entry parse(Path file) throws IOException {
        String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        if (file.getFileName().toString().endsWith(".json")) {
            Entry legacy = gson.fromJson(content, Entry.class);
            if (legacy != null && legacy.project == null) legacy.verified = false;
            if (legacy != null) { legacy.location = file.toAbsolutePath().normalize().toString(); legacy.line = 1; }
            return legacy;
        }
        String begin = "<!-- MINION-METADATA\n", end = "\n-->\n\n## 内容\n\n";
        int start = content.indexOf(begin), stop = content.indexOf(end, start + begin.length());
        if (start < 0 || stop < 0) throw new IOException("记忆 Markdown 元数据损坏");
        Entry entry = gson.fromJson(content.substring(start + begin.length(), stop), Entry.class);
        if (entry == null) throw new IOException("记忆 Markdown 元数据损坏");
        entry.text = content.substring(stop + end.length()).trim();
        if (entry.text.isEmpty()) throw new IOException("记忆 Markdown 内容为空");
        if (entry.textHash == null || !entry.textHash.equals(hash(entry.text))) {
            entry.verified = false;
            entry.updatedAt = Files.getLastModifiedTime(file).toMillis();
        }
        if (global && unsafeGlobalText(entry.text)) entry.verified = false;
        if (entry.verified && entry.verificationHash != null && !entry.verificationHash.equals(verificationHash(entry)))
            entry.verified = false;
        entry.location = file.toAbsolutePath().normalize().toString();
        entry.line = content.substring(0, stop + end.length()).split("\n", -1).length;
        return entry;
    }

    private static String hash(String text) {
        try {
            byte[] bytes = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder();
            for (byte b : bytes) value.append(String.format("%02x", b & 255));
            return value.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private String verificationHash(Entry e) {
        Details details = detailsOf(e);
        return hash(gson.toJson(details) + "\n" + e.type + "\n" + e.text + "\n" + e.source
                + "\n" + e.project + "\n" + gson.toJson(e.fingerprints));
    }

    public static final class Entry {
        public String id, type, text, source, project, textHash, verificationHash;
        public long createdAt, updatedAt;
        public boolean verified;
        public boolean pinned;
        public String importance;
        public String topic;
        public transient int score;
        public List<String> supersedes, conflicts, aliases, sourcePaths;
        public Conditions conditions;
        public List<SourceFingerprint> fingerprints;
        public List<Retirement> retiredBy;
        public boolean disabled;
        /** True only for machine-generated, reviewable candidates; old records omit it. */
        public boolean candidate;
        public String candidateTrigger, evidenceQuote;
        public double confidence;
        /** WP5：证据摘录出自谁（real_user / assistant）；回合末的确定性候选和 WP5 之前落库的候选没有这一项 */
        public String evidenceOrigin;
        /** WP5 影子评估：落库那一刻按自动核验的规则够不够格、不够格的原因代码（开关开没开都记；旧记录没有） */
        public Boolean shadowEligible;
        public String shadowReason;
        /** 影子结论是按哪一版规则算的（AutoDreamExtractor.AUTO_APPROVE_RULE）。规则改了以后，旧版本的结论不能和新版本的混在一起统计 */
        public String shadowRule;
        /** WP5：这条是空闲整理自动核验的（不是人工核验的）；没有就是 null。不在 verificationHash 里，人工核验过的条目也可以带着它（已撤销） */
        public AutoVerification autoVerification;
        public transient String state, sourceState, location;
        public transient int line;
    }

    /** WP5：一次自动核验的记录。条目上的 verified 只说明“现在算不算核验过”，这里说明它是怎么来的 */
    public static final class AutoVerification {
        /** 这次自动核验自己的编号（和条目 ID 分开） */
        public String id;
        public long at;
        /** 判定用的规则版本（AutoDreamExtractor.AUTO_APPROVE_RULE） */
        public String rule;
        public double confidence;
        /** real_user / assistant */
        public String evidenceOrigin;
        /** 因为这次核验被替代、不再召回的旧条目（即条目的 supersedes） */
        public List<String> replacedIds;
        /** 撤销时间：0 = 没撤销 */
        public long revokedAt;
    }

    public static final class Conditions {
        public String taskId, pathPrefix;
        public long validFrom, validUntil;
        // Nullable so pre-revision verification hashes remain byte-for-byte compatible.
        public Long revision;
    }
    public static final class Details {
        public List<String> supersedes, conflicts, aliases, sourcePaths;
        public Conditions conditions;
    }
    public static final class Scope {
        /** 以哪个工作区的身份召回（真实路径）；个人域里限定工作区的规则只对该工作区返回，不知道时按不合格算。 */
        public String workspaceId;
        public String taskId, path;
        public long at, createdAfter, createdBefore, revision;
        public boolean pathFilterExplicit;
    }
    public static final class SourceFingerprint {
        public String path, realPath, sha256;
        public long size, modifiedAt;
    }
    public static final class Retirement {
        public String id;
        public Conditions conditions;
        public long at;
    }
}
