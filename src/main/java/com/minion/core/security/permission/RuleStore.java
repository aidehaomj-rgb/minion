package com.minion.core.security.permission;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/**
 * 权限规则存储：分层来源加载 + 并集合并 + 会话内存态追加（开发说明 v2.4 §4.1）。
 *
 * <p>来源（{@link #addSource} 按此顺序添加）：企业策略（只读，可设 managedOnly）→ 用户
 * {@code {jarDir}/.minion/settings.json} → 项目 {@code {cwd}/.minion/settings.json} →
 * 本地 {@code {cwd}/.minion/settings.local.json}。settings.json 的 permissions 段：
 * {@code {"permissions":{"allow":["..."],"deny":["..."],"ask":["..."],"managedOnly":false}}}。
 *
 * <p>合并语义：跨来源取并集；同 (tool,content) 冲突取更严行为（DENY &gt; ASK &gt; ALLOW），
 * deny 跨来源生效。V68 旧白名单（confirm.whitelist.tools / commands）在构造时迁移为
 * 用户级 allow 规则（运行时映射，不写回文件；写盘迁移随 §13.1 配置体系统一处理）。
 *
 * <p>线程安全：加载后规则表只读；会话追加走 COW。来源读不了的口径：每个来源整份读完才生效（读了一半坏掉的
 * 不生效一半）；用户 / 项目 / 本地 settings.json 损坏时按空来源处理并告警（少掉的放行规则只会让人多确认一次），
 * <b>企业策略文件在、却读不了时进入受限模式</b>（2026-12-17 审计；和 {@code LockedKeys} 同一个口径）：
 * 这一份整份不生效、非策略来源的规则一律不认，{@link PermissionEngine} 把要询问的一律拒绝、bypass / acceptEdits 不起作用，
 * 只放行工具自检认定为只读的那一类——受管控的机器上不能因为策略坏了就当成没有策略。managedOnly 由策略来源显式声明。
 *
 * <p>W14 会话视图：{@link #sessionView()} 返回一份只承载本会话临时规则（{@code Source.SESSION}）的视图，
 * 查询先看自己、再落到它的上级（项目规则库）。同一项目里各个对话的“本会话允许”、宿主下发的会话规则互不可见，
 * 落盘的规则仍然是全项目共享的。
 *
 * <p>P0-3 功能 B 会话短时审批窗口：每个视图（项目规则库、每个会话视图）自己持有一张只在内存里的窗口表
 * （{@link #addSessionApprovalWindow}），记「用户在本会话里批准过的同工具、同参数」。它不是规则：不落盘、不进
 * {@link #snapshot()}；{@link PermissionEngine} 只在普通规则都没放行、本来要落到默认询问时才认它，次数由确认门在真正放行时扣。
 */
public final class RuleStore {

    private final List<PermissionRule> rules = new CopyOnWriteArrayList<PermissionRule>();
    private volatile boolean managedOnly;
    private boolean policyLoaded;
    /** 企业策略文件在、却读不了：处于受限模式（2026-12-17 审计） */
    private volatile boolean restricted;
    /** 受限模式的原因（异常类 + 消息）；没有就是 null */
    private volatile String policyProblem;
    /** 会话视图的上级（项目规则库）；项目规则库自己是 null */
    private volatile RuleStore parent;

    public RuleStore() { }

    /** 这份规则库的会话视图：自己的表只放本会话的临时规则，其余查询都落到这里 */
    public RuleStore sessionView() {
        RuleStore view = new RuleStore();
        view.parent = this;
        return view;
    }

    /** 上级换了（规则落盘后规则库重建）时跟过去；自己的临时规则留着 */
    public void follow(RuleStore latest) { parent = latest; }

    /** 注册一个分层来源并加载（文件缺失 = 空来源；损坏 = 整份不生效 + 告警；企业策略损坏 = 受限模式） */
    public synchronized RuleStore addSource(Path settingsFile, PermissionRule.Source source) {
        if (settingsFile == null || !Files.isRegularFile(settingsFile)) return this;
        // 先读进临时表、全部读完才并进去：读到一半坏掉的（尤其企业策略）不能只生效一半
        List<PermissionRule> loaded = new ArrayList<PermissionRule>();
        try {
            String raw = new String(Files.readAllBytes(settingsFile), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            boolean policy = source == PermissionRule.Source.POLICY;
            if (!root.has("permissions")) return this;
            // 企业策略的格式从严：字段类型不对就是坏了（以前悄悄跳过——写成字符串的 deny、写成 "yes" 的 managedOnly 就这样没了）；
            // 用户 / 项目 / 本地文件照旧宽容：permissions 段不是对象就当没有规则
            if (!root.get("permissions").isJsonObject()) {
                if (policy) throw new IllegalStateException("permissions 不是对象");
                return this;
            }
            JsonObject permissions = root.getAsJsonObject("permissions");
            boolean policyManaged = false;
            if (policy && permissions.has("managedOnly")) {
                JsonElement managed = permissions.get("managedOnly");
                if (managed.isJsonNull()) throw new IllegalStateException("permissions.managedOnly 是 null");
                if (!managed.isJsonPrimitive() || !managed.getAsJsonPrimitive().isBoolean())
                    throw new IllegalStateException("permissions.managedOnly 不是布尔值: " + managed);
                policyManaged = managed.getAsBoolean();
            }
            loadBehavior(permissions, "allow", PermissionRule.Behavior.ALLOW, source, loaded);
            loadBehavior(permissions, "deny", PermissionRule.Behavior.DENY, source, loaded);
            loadBehavior(permissions, "ask", PermissionRule.Behavior.ASK, source, loaded);
            if (policy) {
                policyLoaded = true;
                if (policyManaged) this.managedOnly = true;
            }
            for (PermissionRule rule : loaded) addRule(rule);
        } catch (IOException | RuntimeException broken) {
            if (source == PermissionRule.Source.POLICY) {
                // 2026-12-17 审计：以前这里也按空来源处理——企业写下的 deny / managedOnly 就这样没了，界面上还写着 fail-closed。
                // 现在和 LockedKeys 同一个口径：受管控的机器上策略坏了不等于没有策略，进入受限模式
                restricted = true;
                policyProblem = broken.getClass().getSimpleName() + ": " + broken.getMessage();
                DiagnosticLog.warn("permission", "企业策略 settings.json 读不了，进入受限模式（只放行只读工具，其余一律拒绝；修好策略文件后恢复）: "
                        + settingsFile + " " + policyProblem);
            } else {
                DiagnosticLog.warn("permission", "settings.json 读取失败（按空来源处理）: "
                        + settingsFile + " " + broken.getMessage());
            }
        }
        return this;
    }

    /** 是否处于受限模式（企业策略文件在、却读不了）；会话视图沿用上级的 */
    public boolean restricted() {
        if (restricted) return true;
        RuleStore up = parent;
        return up != null && up.restricted();
    }

    /** 受限模式的原因；没有就是 null */
    public String policyProblem() {
        if (restricted) return policyProblem;
        RuleStore up = parent;
        return up != null ? up.policyProblem() : null;
    }

    private void loadBehavior(JsonObject permissions, String key, PermissionRule.Behavior behavior,
                              PermissionRule.Source source, List<PermissionRule> into) {
        if (!permissions.has(key)) return;
        JsonElement value = permissions.get(key);
        if (!value.isJsonArray()) {
            if (source == PermissionRule.Source.POLICY) throw new IllegalStateException("permissions." + key + " 不是数组");
            return;   // 用户 / 项目 / 本地文件：类型不对当没有这一段（少掉的放行规则只会让人多确认一次）
        }
        for (JsonElement e : value.getAsJsonArray()) {
            if (!e.isJsonPrimitive()
                    || source == PermissionRule.Source.POLICY && !e.getAsJsonPrimitive().isString()) {
                if (source == PermissionRule.Source.POLICY)
                    throw new IllegalStateException("permissions." + key + " 里有不是字符串的元素");
                continue;
            }
            PermissionRule rule = PermissionRule.parse(e.getAsString(), behavior, source);
            if (!rule.toolName.isEmpty()) into.add(rule);
        }
    }

    /** V68 旧白名单迁移：tools → 用户级整工具 allow；commands → Bash(前缀:*) allow（前缀语义） */
    public synchronized RuleStore migrateLegacyWhitelist(Config config) {
        if (config == null) return this;
        for (String tool : config.whitelistTools()) {
            String t = tool.trim();
            if (!t.isEmpty()) addRule(new PermissionRule(PermissionRule.Behavior.ALLOW, t, null, PermissionRule.Source.USER));
        }
        for (String prefix : config.whitelistCommands()) {
            String p = prefix.trim();
            if (!p.isEmpty()) addRule(new PermissionRule(PermissionRule.Behavior.ALLOW, "Bash", p.endsWith(":*") ? p : p + ":*",
                    PermissionRule.Source.USER));
        }
        return this;
    }

    /** 并集追加；同 (tool,content) 取更严行为（deny > ask > allow） */
    public synchronized void addRule(PermissionRule rule) {
        if (rule == null || rule.toolName.isEmpty()) return;
        for (int i = 0; i < rules.size(); i++) {
            PermissionRule existing = rules.get(i);
            if (existing.behavior == rule.behavior
                    && existing.toolName.equalsIgnoreCase(rule.toolName)
                    && java.util.Objects.equals(existing.content, rule.content)) return;   // 完全相同：去重
        }
        rules.add(rule);
    }

    /** 会话内存态：只允许追加 allow（会话只能放行本次询问过的工具，不能引入 deny/ask 影响其他会话） */
    public void sessionAllow(String toolName, String content) {
        addRule(new PermissionRule(PermissionRule.Behavior.ALLOW, toolName, content, PermissionRule.Source.SESSION));
    }

    /**
     * §12.2 SDK 宿主 permissionUpdates 的会话级 deny/ask 规则：仅作用于本会话内存态
     * （不落盘、会话结束失效、managedOnly 策略下非策略来源失效与 allow 同口径）。
     */
    public void sessionDeny(String toolName, String content) {
        addRule(new PermissionRule(PermissionRule.Behavior.DENY, toolName, content, PermissionRule.Source.SESSION));
    }

    public void sessionAsk(String toolName, String content) {
        addRule(new PermissionRule(PermissionRule.Behavior.ASK, toolName, content, PermissionRule.Source.SESSION));
    }

    /** managedOnly（策略声明）时非策略来源全部失效；会话视图沿用上级的声明——临时规则同样失效 */
    public boolean managedOnly() {
        if (managedOnly && policyLoaded) return true;
        RuleStore up = parent;
        return up != null && up.managedOnly();
    }

    /** 是否存在命中规则：content 为 null 查整工具规则；路径类规则由 contentRule 检查 */
    public boolean has(String toolLower, String content, PermissionRule.Behavior behavior) {
        for (PermissionRule r : effective()) {
            if (r.behavior != behavior) continue;
            if (!r.toolName.equalsIgnoreCase(toolLower)) continue;
            if (r.content == null && content == null) return true;
            if (content != null && r.content == null) return true;    // 整工具规则覆盖任何内容
        }
        RuleStore up = parent;
        return up != null && up.has(toolLower, content, behavior);
    }

    /**
     * 查找命中的内容级规则（文本内容或文件路径匹配）。
     * 路径形态规则优先按目标路径匹配（原路径与真实路径）；无路径上下文（如 Bash 命令，
     * 命令参数里的 {@code /} 会被误判为路径形态）时回退文本匹配。
     * 返回第一条命中规则（同行为内来源顺序即添加顺序，deny 前置由引擎步骤保证）。
     */
    public PermissionRule contentRule(String toolLower, String content, PermissionContext ctx, PermissionRule.Behavior behavior) {
        for (PermissionRule r : effective()) {
            if (r.behavior != behavior || r.content == null) continue;
            if (!r.toolName.equalsIgnoreCase(toolLower)) continue;
            if (RuleMatcher.looksLikePathRule(r.content)) {
                if (ctx != null && ctx.targetPath != null
                        && RuleMatcher.pathMatches(ctx.targetPath, ctx.realTargetPath, r.content)) return r;
                if (content != null && RuleMatcher.matches(content, r.content)) return r;
            } else if (content != null && RuleMatcher.matches(content, r.content)) {
                return r;
            }
        }
        RuleStore up = parent;
        return up != null ? up.contentRule(toolLower, content, ctx, behavior) : null;
    }

    /** managedOnly（策略声明）或受限模式时只保留策略来源；否则全部生效 */
    private Iterable<PermissionRule> effective() {
        if (!managedOnly() && !restricted()) return rules;
        List<PermissionRule> only = new ArrayList<PermissionRule>();
        for (PermissionRule r : rules) if (r.source == PermissionRule.Source.POLICY) only.add(r);
        return only;
    }

    // ==================== P0-3 功能 B：会话短时审批窗口（只在内存里） ====================

    /** 每个视图最多保留的活跃窗口数，超出淘汰最早插入的 */
    static final int MAX_APPROVAL_WINDOWS = 32;

    /** 一条窗口：expiresAtMs 之前，同工具同 windowKey 最多放行 maxUses 次 */
    private static final class ApprovalWindow {
        final String toolLower, windowKey;
        final long expiresAtMs;
        final int maxUses;
        int usedCount;
        ApprovalWindow(String toolLower, String windowKey, long expiresAtMs, int maxUses) {
            this.toolLower = toolLower; this.windowKey = windowKey;
            this.expiresAtMs = expiresAtMs; this.maxUses = maxUses;
        }
    }

    /** 本视图自己的窗口表：sessionView() 每次新建对象，和别的会话、和项目规则库都不共享 */
    private final List<ApprovalWindow> approvalWindows = new ArrayList<ApprovalWindow>();
    /** 时间源：默认取系统时钟；测试换成可控的时钟（包内可见） */
    private LongSupplier approvalClock = System::currentTimeMillis;

    void approvalWindowClock(LongSupplier clock) { approvalClock = java.util.Objects.requireNonNull(clock, "clock"); }

    /**
     * 窗口键 = 整份参数的规范形式：所有层级的对象按键名排序，紧凑输出，字符串值原样保留（不折叠空白）。
     * 参数为 null 或空对象时返回 null：空参数的调用（人工确认卡都是）不开窗，也不被窗口放行。
     */
    public static String windowKey(JsonObject args) {
        if (args == null || args.entrySet().isEmpty()) return null;
        return canonical(args).toString();
    }

    private static JsonElement canonical(JsonElement element) {
        if (element == null || element.isJsonNull()) return JsonNull.INSTANCE;
        if (element.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement item : element.getAsJsonArray()) out.add(canonical(item));
            return out;
        }
        if (element.isJsonObject()) {
            JsonObject out = new JsonObject();
            Map<String, JsonElement> sorted = new TreeMap<String, JsonElement>();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet())
                sorted.put(entry.getKey(), entry.getValue());
            for (Map.Entry<String, JsonElement> entry : sorted.entrySet())
                out.add(entry.getKey(), canonical(entry.getValue()));
            return out;
        }
        return element;
    }

    /** 记一条窗口：先清掉过期和已用完的，再写入；活跃窗口到了上限就淘汰最早插入的。空工具名或空键不写 */
    public synchronized void addSessionApprovalWindow(String toolName, String windowKey, long ttlMs, int maxUses) {
        long now = approvalClock.getAsLong();
        purgeSpentWindows(now);
        if (toolName == null || toolName.trim().isEmpty() || windowKey == null || windowKey.isEmpty()) return;
        if (approvalWindows.size() >= MAX_APPROVAL_WINDOWS) approvalWindows.remove(0);
        approvalWindows.add(new ApprovalWindow(toolName.trim().toLowerCase(Locale.ROOT), windowKey, now + ttlMs, maxUses));
    }

    /** 纯查询，不扣次数：受限模式或仅托管（managedOnly，会话层的临时放行同样失效）下恒为 false；
     *  要有未过期、工具相等、键精确相等且次数没用完的窗口 */
    public synchronized boolean windowAllows(String toolLower, String windowKey) {
        if (restricted() || managedOnly() || toolLower == null || windowKey == null || windowKey.isEmpty()) return false;
        return firstUsable(toolLower, windowKey, approvalClock.getAsLong()) >= 0;
    }

    /** 确认门真正放行时扣一次：先清掉过期和已用完的；命中且次数没用完才 usedCount++ 并返回 true */
    public synchronized boolean consumeWindow(String toolLower, String windowKey) {
        long now = approvalClock.getAsLong();
        purgeSpentWindows(now);
        int at = firstUsable(toolLower, windowKey, now);
        if (at < 0) return false;
        approvalWindows.get(at).usedCount++;
        return true;
    }

    /** 清空本视图的窗口（会话结束时调）；别的会话的不受影响 */
    public synchronized void clearSessionApprovalWindows() { approvalWindows.clear(); }

    /** 测试与诊断：本视图窗口表的原始快照，每条「工具|键|到期时刻|已用/上限」；过期、用完而尚未清理的也在 */
    synchronized List<String> sessionApprovalWindowsDebug() {
        List<String> out = new ArrayList<String>();
        for (ApprovalWindow w : approvalWindows)
            out.add(w.toolLower + "|" + w.windowKey + "|" + w.expiresAtMs + "|" + w.usedCount + "/" + w.maxUses);
        return out;
    }

    private int firstUsable(String toolLower, String windowKey, long now) {
        for (int i = 0; i < approvalWindows.size(); i++) {
            ApprovalWindow w = approvalWindows.get(i);
            if (w.expiresAtMs > now && w.toolLower.equals(toolLower) && w.windowKey.equals(windowKey)
                    && w.usedCount < w.maxUses) return i;
        }
        return -1;
    }

    private void purgeSpentWindows(long now) {
        Iterator<ApprovalWindow> it = approvalWindows.iterator();
        while (it.hasNext()) {
            ApprovalWindow w = it.next();
            if (w.expiresAtMs <= now || w.usedCount >= w.maxUses) it.remove();
        }
    }

    /** 规则总数（诊断/测试用；会话视图含上级的） */
    public int size() { return rules.size() + (parent == null ? 0 : parent.size()); }

    /** 有效规则快照（测试与审计用；会话视图里本会话的临时规则在前、项目规则在后） */
    public List<PermissionRule> snapshot() {
        List<PermissionRule> out = new ArrayList<PermissionRule>();
        for (PermissionRule r : effective()) out.add(r);
        RuleStore up = parent;
        if (up != null) out.addAll(up.snapshot());
        return out;
    }
}
