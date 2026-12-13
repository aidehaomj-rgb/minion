package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 任务清单（会话内状态）。
 *
 * <p>WP20 §9.2 起是版本化清单：稳定 ID、pending / in_progress / completed 三态、优先级、进行中说法、绑定的任务与修订、
 * 清单版本（listVersion）、对账状态。写入一律经 {@link #write}：先校验（不合法就整条拒绝，清单不动），再改内存，
 * 再记写前日志（失败就恢复到修改前），最后发事件。
 *
 * <p>兼容：{@link TodoItem#text} / {@link TodoItem#done} 是 content / status 的别名，照旧可读可写，旧版本也能读新会话文件；
 * 旧会话 JSON（没有 ID）首次使用时迁移，ID 按内容确定性生成——重启不变；{@link #replace}、{@link #markDone}、
 * {@link #clear} 和 {@code items} 字段照旧保留（原地修改，工具手里的引用一直有效）。
 *
 * <p>并发：监视器就是清单自己（既有代码 {@code synchronized (session.todos)}）。持锁时不调用宿主、不落盘——
 * 会话的锁序是 queuedTasks → taskState → todos，反过来会死锁。写入只发生在会话线程上。
 */
public class TodoList {

    public static final int SCHEMA_VERSION = 2;
    public static final String PENDING = "pending", IN_PROGRESS = "in_progress", COMPLETED = "completed";
    /** 对账状态：current = 清单就是当前修订的计划；pending_guidance = 用户刚补充、还没形成新修订；required = 新修订已形成、清单待重规划 */
    public static final String CURRENT = "current", PENDING_GUIDANCE = "pending_guidance", REQUIRED = "required";
    public static final int MAX_ITEMS = 200, MAX_CONTENT_CHARS = 2000, MAX_HISTORY = 400, MAX_ACTIVE_FORM_CHARS = 200;
    public static final Set<String> STATUSES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(PENDING, IN_PROGRESS, COMPLETED)));
    public static final Set<String> PRIORITIES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("high", "medium", "low")));

    public static class TodoItem {
        /** 旧字段：content 的别名（旧版本读新会话文件靠它） */
        public String text;
        /** 旧字段：status == completed 的别名 */
        public boolean done;
        public String id, content, status, priority, activeForm;
        /** 这一项登记时所属的任务与修订 */
        public String taskId;
        public long revision, createdAt, updatedAt, completedAt;
        /** 支撑这一项的实际成功回执（只能是当前任务 / 修订里真实存在的回执 ID） */
        public List<String> evidenceReceiptIds;
        public String note;
        /** 历史项：被新修订取代的未结项。只供查看，不计完成率，也不再是欠账 */
        public boolean superseded;

        public TodoItem() { }

        public TodoItem(String text, boolean done) {
            this.text = text; this.content = text; this.done = done;
            this.status = done ? COMPLETED : PENDING;
        }

        public String content() { return content != null ? content : text; }

        /** 是否已完成。以 status 为准；旧数据没有 status 时看 done。 */
        public boolean isCompleted() { return status != null ? COMPLETED.equals(status) : done; }

        TodoItem copy() {
            TodoItem c = new TodoItem();
            c.text = text; c.done = done; c.id = id; c.content = content; c.status = status; c.priority = priority;
            c.activeForm = activeForm; c.taskId = taskId; c.revision = revision; c.createdAt = createdAt; c.updatedAt = updatedAt;
            c.completedAt = completedAt; c.note = note; c.superseded = superseded;
            c.evidenceReceiptIds = evidenceReceiptIds == null ? null : new ArrayList<String>(evidenceReceiptIds);
            return c;
        }

        /** text 与 content、done 与 status 是同一事实的两个名字，任何一边缺了都按另一边补齐 */
        void syncAliases() {
            if (content == null) content = text;
            if (content == null) content = "";
            if (text == null || !text.equals(content)) text = content;
            if (status == null) status = done ? COMPLETED : PENDING;
            done = COMPLETED.equals(status);
        }

        /** 比较内容是否变了（顺序另算）：改了任何一项都会让清单版本递增 */
        String digest() {
            List<String> evidence = evidenceReceiptIds == null ? new ArrayList<String>() : new ArrayList<String>(evidenceReceiptIds);
            Collections.sort(evidence);
            return id + "|" + content() + "|" + status + "|" + priority + "|" + activeForm + "|" + evidence + "|" + note;
        }
    }

    /** 一次写入里的一项（TodoWriteTool 解析参数后交给清单，清单负责校验） */
    public static final class ItemSpec {
        public String id, content, status, priority, activeForm, note;
        public List<String> evidenceReceiptIds;
        /** 旧字段 done 是否出现、取值（没有 status 时由它决定三态） */
        public boolean doneGiven, done;
    }

    /** 一次写入 */
    public static final class Change {
        /** true = 全量替换（create / update）；false = 按 id 的增量更新 */
        public boolean full = true;
        public final List<ItemSpec> items = new ArrayList<ItemSpec>();
        public final List<ItemSpec> updates = new ArrayList<ItemSpec>();
        /** mark 的目标：id（优先）或下标（已弃用）；都没有 = 不是 mark */
        public int markIndex = -1;
        public String markId;
        /** mark 到哪个状态；缺省 completed */
        public String markStatus;
        public String updateReason;
        /** 修订与版本的 fence；都省略时只在模型回合的串行工具上下文里允许 */
        public String expectedTaskId;
        public Long expectedRevision, expectedListVersion;
        /** 装载保存下来的清单时用：内容不合规也原样落账（旧数据不替用户改判），也不做修订 fence */
        public boolean lenient, bypassFences;
    }

    /** 写入结果 */
    public static final class WriteResult {
        public final boolean ok;
        /** 清单内容真的变了。重复提交相同清单：ok 但 changed=false，版本不递增、不发事件 */
        public final boolean changed;
        public final String message;
        public final List<String> changeSet;
        public final long listVersion;

        private WriteResult(boolean ok, boolean changed, String message, List<String> changeSet, long listVersion) {
            this.ok = ok; this.changed = changed; this.message = message;
            this.changeSet = changeSet == null ? Collections.<String>emptyList() : Collections.unmodifiableList(changeSet);
            this.listVersion = listVersion;
        }
    }

    /** 提交前的内存状态：落盘失败时按它恢复 */
    private static final class State {
        final List<TodoItem> items, history;
        final long listVersion, revision, updatedAt, previousRevision, replanNoticeRevision;
        final String taskId, reconciliationState, updateReason, previousRevisionSummary;
        State(TodoList list) {
            items = copies(list.items); history = copies(list.history);
            listVersion = list.listVersion; revision = list.revision; updatedAt = list.updatedAt;
            previousRevision = list.previousRevision; replanNoticeRevision = list.replanNoticeRevision;
            taskId = list.taskId; reconciliationState = list.reconciliationState;
            updateReason = list.updateReason; previousRevisionSummary = list.previousRevisionSummary;
        }
        void restoreTo(TodoList list) {
            list.items.clear(); list.items.addAll(copies(items));
            list.history = copies(history);
            list.listVersion = listVersion; list.revision = revision; list.updatedAt = updatedAt;
            list.previousRevision = previousRevision; list.replanNoticeRevision = replanNoticeRevision;
            list.taskId = taskId; list.reconciliationState = reconciliationState;
            list.updateReason = updateReason; list.previousRevisionSummary = previousRevisionSummary;
        }
    }

    /** 当前清单（原地修改；工具手里的引用一直有效） */
    public final List<TodoItem> items = new ArrayList<TodoItem>();

    // ===== WP20 版本化字段。旧会话 JSON 里没有：schemaVersion 读到 0 就是旧格式，首次使用时迁移 =====
    public int schemaVersion;
    /** 清单绑定的任务；null / 空或 revision 为 0 = 还没绑过 */
    public String taskId;
    public long revision;
    /** 每次内容真的变了递增；只增不减 */
    public long listVersion;
    public String updateReason;
    public long updatedAt;
    public String reconciliationState;
    /** 新修订取代旧清单时留下的一句话（上一修订完成几项） */
    public String previousRevisionSummary;
    /** 最近一次被取代的那批项所属的修订 */
    public long previousRevision;
    /** 历史项：旧修订的已完成项（审计用）和被取代的未结项（superseded） */
    private List<TodoItem> history;
    /** 迁移时发现的旧数据问题；只给人看，不参与判断 */
    public List<String> migrationNotes;

    transient TodoListHost host;
    private transient boolean normalized;
    private transient boolean reconciliationUnpublished;
    private transient long replanNoticeRevision = Long.MIN_VALUE;

    /** 装配时挂上宿主（根会话由 AgentLoop 调用）；子 Agent 的本地清单不挂 */
    public void bind(TodoListHost host) { this.host = host; }

    public synchronized String reconciliationState() { normalize(); return reconciliationState; }
    public synchronized long listVersion() { normalize(); return listVersion; }
    public synchronized long revision() { normalize(); return revision; }

    // ==================== 迁移与对账 ====================

    /** 旧格式迁移 + 清掉 Gson 可能带进来的空值。幂等；第一次调用之后什么都不做。 */
    private void normalize() {
        if (normalized) return;
        List<TodoItem> live = new ArrayList<TodoItem>();
        if (items != null) for (TodoItem item : items) if (item != null) live.add(item);
        items.clear();
        items.addAll(live);
        if (history == null) history = new ArrayList<TodoItem>();
        List<TodoItem> kept = new ArrayList<TodoItem>();
        for (TodoItem item : history) if (item != null) kept.add(item);
        history.clear();
        history.addAll(kept);

        boolean legacy = schemaVersion != SCHEMA_VERSION;
        if (legacy) {
            List<String> notes = migrationNotes == null ? new ArrayList<String>() : migrationNotes;
            Set<String> taken = new HashSet<String>();
            for (TodoItem item : items) if (item.id != null && !item.id.trim().isEmpty()) taken.add(item.id);
            for (TodoItem item : history) if (item.id != null && !item.id.trim().isEmpty()) taken.add(item.id);
            int running = 0;
            for (TodoItem item : items) {
                item.syncAliases();
                if (!STATUSES.contains(item.status)) item.status = PENDING;
                if (item.content().trim().isEmpty()) notes.add("旧清单里有内容为空的项，已按原样保留");
                if (IN_PROGRESS.equals(item.status)) running++;
                if (item.id == null || item.id.trim().isEmpty()) {
                    int ordinal = 0;
                    String candidate;
                    do { candidate = legacyId(item.content(), ordinal++); } while (taken.contains(candidate));
                    item.id = candidate;
                    taken.add(candidate);
                }
            }
            if (running > 1) notes.add("旧清单里同时有 " + running + " 个进行中，已原样保留，没有替用户改判");
            for (TodoItem item : history) {
                item.syncAliases();
                if (!STATUSES.contains(item.status)) item.status = PENDING;
                if (item.id == null || item.id.trim().isEmpty()) item.id = legacyId(item.content(), 0);
            }
            migrationNotes = notes.isEmpty() ? null : notes;
            schemaVersion = SCHEMA_VERSION;
        }
        // 无论新旧：每一项都得有 ID 和合法状态，后面的代码才不用处处防空
        for (TodoItem item : items) {
            item.syncAliases();
            if (!STATUSES.contains(item.status)) item.status = PENDING;
            if (item.id == null || item.id.trim().isEmpty()) item.id = legacyId(item.content(), 0);
        }
        for (TodoItem item : history) {
            item.syncAliases();
            if (!STATUSES.contains(item.status)) item.status = PENDING;
            if (item.id == null || item.id.trim().isEmpty()) item.id = legacyId(item.content(), 0);
        }
        if (reconciliationState == null || !(CURRENT.equals(reconciliationState) || PENDING_GUIDANCE.equals(reconciliationState)
                || REQUIRED.equals(reconciliationState))) reconciliationState = CURRENT;
        normalized = true;
    }

    /** 旧项的稳定 ID：按内容确定性生成，重启、再次迁移都不会变 */
    static String legacyId(String content, int ordinal) {
        String seed = "minion-todo-v1|" + (content == null ? "" : content) + "|" + ordinal;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "").substring(0, 8);
    }

    /** 新项的 ID：8 位十六进制，和当前项、历史项、这次提交里已有的都不重样 */
    private String freshId(Set<String> taken) {
        while (true) {
            String candidate = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            boolean clash = taken.contains(candidate);
            for (TodoItem item : items) if (candidate.equals(item.id)) clash = true;
            for (TodoItem item : history) if (candidate.equals(item.id)) clash = true;
            if (!clash) return candidate;
        }
    }

    /**
     * 让清单跟上当前任务 / 修订，只响应实际变化。同一任务的修订变了（推进或回退）→ 当前项整体转为历史：
     * 未结项标 superseded、已完成项留作审计，对账状态变 required（待重规划）；任务更换 → 旧任务的项转历史，新任务从空清单开始。
     * 返回 true = 对账状态变了。这里不发事件：之后第一次经宿主的操作（写入、sync、读快照）会把事件补发出去。
     */
    public synchronized boolean observe(String currentTaskId, long currentRevision) {
        normalize();
        if (currentTaskId == null || currentTaskId.isEmpty()) return false;
        if (currentTaskId.equals(taskId) && currentRevision == revision) return false;
        if (taskId == null || taskId.isEmpty()) {          // 从没绑过（旧会话迁移出来）：直接认领，不算对账变化
            taskId = currentTaskId; revision = currentRevision;
            for (TodoItem item : items) { item.taskId = currentTaskId; if (item.revision <= 0) item.revision = currentRevision; }
            return false;
        }
        boolean taskChanged = !currentTaskId.equals(taskId);
        retireCurrent();
        taskId = currentTaskId; revision = currentRevision;
        if (taskChanged) { reconciliationState = CURRENT; previousRevisionSummary = null; previousRevision = 0; }
        else reconciliationState = previousRevisionSummary == null ? CURRENT : REQUIRED;
        reconciliationUnpublished = true;
        return true;
    }

    /**
     * 恢复会话之后用：从历史重建任务会换一个任务 ID，但那还是同一段历史的同一个任务。清单改认恢复出来的任务——
     * 修订没变就原样接着用（重启前后是同一份清单、同一个清单版本）；修订变了才转「待重规划」。这里不发事件。
     */
    public synchronized void rebind(String currentTaskId, long currentRevision) {
        normalize();
        if (currentTaskId == null || currentTaskId.isEmpty()) return;
        String previous = taskId;
        if (previous != null && !previous.isEmpty() && !previous.equals(currentTaskId)) {
            taskId = currentTaskId;
            for (TodoItem item : items) if (previous.equals(item.taskId)) item.taskId = currentTaskId;
            for (TodoItem item : history) if (previous.equals(item.taskId)) item.taskId = currentTaskId;
        }
        observe(currentTaskId, currentRevision);
    }

    /**
     * 模型请求渲染之前对齐修订：只动内存、不调宿主，所以拿着 taskState 锁时也可以调（锁序 taskState → todos）。
     * 没有宿主的清单（子 Agent 的本地清单）不参与对账。返回 true = 对账状态变了，事件留给之后第一次经宿主的操作补发。
     */
    public boolean align(String currentTaskId, long currentRevision) {
        if (host == null) return false;
        synchronized (this) { return observe(currentTaskId, currentRevision); }
    }

    /** 整份清单的独立副本（不带宿主）：回退这类「先改、落盘失败再恢复」的路径留底用 */
    public synchronized TodoList detachedCopy() {
        normalize();
        TodoList copy = new TodoList();
        copy.schemaVersion = SCHEMA_VERSION; copy.taskId = taskId; copy.revision = revision; copy.listVersion = listVersion;
        copy.updateReason = updateReason; copy.updatedAt = updatedAt; copy.reconciliationState = reconciliationState;
        copy.previousRevisionSummary = previousRevisionSummary; copy.previousRevision = previousRevision;
        copy.migrationNotes = migrationNotes == null ? null : new ArrayList<String>(migrationNotes);
        copy.items.addAll(copies(items)); copy.history = copies(history);
        copy.replanNoticeRevision = replanNoticeRevision;   // 不落盘，但回退失败原样恢复时要一起回来
        copy.normalized = true;
        return copy;
    }

    /** 把当前清单原样作为一次更新发出去（原地恢复、装载之后用，界面和 SDK 不能停在中间状态）。没绑宿主时什么都不做。 */
    public void publishCurrent() { publishCurrent("restore"); }

    /** 同上，changeSet 里写明原因（restore / clear） */
    public void publishCurrent(String change) {
        TodoListHost h = host;
        TaskBoardEvent event;
        synchronized (this) {
            normalize();
            if (h == null) return;
            reconciliationUnpublished = false;
            event = TaskBoardEvent.unstamped(taskId, revision, listVersion, TaskBoardEvent.TODO_UPDATED, reconciliationState,
                    updateReason, summaryText(), Collections.singletonList(change), items, snapshotLocked());
        }
        h.publish(event);
    }

    /** 见 {@link #sync(boolean)}：按「补充已全部排空」算 */
    public void sync() { sync(false); }

    /**
     * 会话线程用：跟上修订，变了就立即发对账事件（主循环在安全点排空用户补充之后调）。
     * 用户只说了「继续」这类不改变修订的话时，修订没变，之前标的「待确认」就地解除——不制造无谓重规划。
     *
     * @param guidanceStillQueued 排空之后队列里还有没处理的补充（比如排空中途执行代际变了、这次没排成）：
     *                           引导还挂着，「待确认」不能解；等它真被排空、而修订没变的那一次再解
     */
    public void sync(boolean guidanceStillQueued) {
        TodoListHost h = host;
        if (h == null) { synchronized (this) { normalize(); } return; }
        String task = h.taskId();
        long rev = h.revision();
        synchronized (this) {
            observe(task, rev);
            if (!guidanceStillQueued && PENDING_GUIDANCE.equals(reconciliationState)) { reconciliationState = CURRENT; reconciliationUnpublished = true; }
        }
        flushReconciliation();
    }

    /** 用户引导被接受、还没形成新修订：立即标成「待确认」并发事件，业务状态一个都不改 */
    public void guidancePending() {
        TodoListHost h = host;
        synchronized (this) {
            normalize();
            if (!CURRENT.equals(reconciliationState)) return;
            reconciliationState = PENDING_GUIDANCE;
            reconciliationUnpublished = true;
        }
        if (h != null) flushReconciliation();
    }

    /** 把还没发出去的对账事件发掉（锁外）。没有宿主（子 Agent 的本地清单）时只清标记。 */
    private void flushReconciliation() {
        TaskBoardEvent event;
        synchronized (this) {
            if (!reconciliationUnpublished) return;
            reconciliationUnpublished = false;
            event = reconciliationEvent();
        }
        TodoListHost h = host;
        if (h != null) h.publish(event);
    }

    private TaskBoardEvent reconciliationEvent() {
        List<String> changes = new ArrayList<String>();
        changes.add("reconciliation " + reconciliationState);
        for (TodoItem item : lastRetired()) {
            item.syncAliases();
            changes.add((item.isCompleted() ? "retire " : "supersede ") + item.id + " " + item.content());
        }
        return TaskBoardEvent.unstamped(taskId, revision, listVersion, TaskBoardEvent.RECONCILIATION, reconciliationState,
                null, summaryText(), changes, items, snapshotLocked());
    }

    /** 最近一次被取代的那批项，按原来的顺序。历史是后进先出的（最新一批在最前、批内倒序），所以从批尾往回数。 */
    private List<TodoItem> lastRetired() {
        List<TodoItem> out = new ArrayList<TodoItem>();
        if (previousRevision <= 0) return out;
        int end = 0;
        while (end < history.size() && belongsToLastRetired(history.get(end))) end++;
        for (int i = end - 1; i >= 0; i--) out.add(history.get(i));
        return out;
    }

    private boolean belongsToLastRetired(TodoItem item) {
        return item != null && item.revision == previousRevision && (item.taskId == null || taskId == null || item.taskId.equals(taskId));
    }

    private static boolean containsId(List<TodoItem> list, String id) {
        for (TodoItem item : list) if (item.id != null && item.id.equals(id)) return true;
        return false;
    }

    /** 当前项整体转为历史；没有项就不留摘要 */
    private void retireCurrent() {
        if (items.isEmpty()) { previousRevisionSummary = null; previousRevision = 0; return; }
        int done = 0;
        for (TodoItem item : items) {
            item.syncAliases();
            if (item.isCompleted()) done++;
            else item.superseded = true;
            history.add(0, item);
        }
        trimHistory();
        previousRevisionSummary = "修订 " + revision + " 的清单 " + done + "/" + items.size() + " 完成；修订已变化，待重规划";
        previousRevision = revision;
        items.clear();
    }

    private void trimHistory() {
        while (history.size() > MAX_HISTORY) history.remove(history.size() - 1);
    }

    /** 新修订还没重规划时，门禁要不要提醒一次「先更新清单」——每个修订只提醒一次，不无限重复旧项。 */
    public synchronized boolean takeReplanNotice() {
        normalize();
        if (!REQUIRED.equals(reconciliationState) || replanNoticeRevision == revision) return false;
        replanNoticeRevision = revision;
        return true;
    }

    // ==================== 写入 ====================

    /**
     * 提交一次写入。校验不过整条拒绝，清单不动；落盘失败恢复到修改前；两样都过了才发事件。
     * 宿主的任务 / 修订等在持锁之前读取，持锁期间不碰宿主、不落盘。
     */
    public WriteResult write(Change change) {
        TodoListHost h = host;
        String task = null; long rev = 0; boolean inTurn = false;
        Set<String> receipts = null;                       // null = 没有宿主（子 Agent 的本地清单），不核证据引用
        if (h != null) {
            task = h.taskId(); rev = h.revision(); inTurn = h.inModelTurn();
            receipts = h.successfulReceiptIds();
            if (receipts == null) receipts = Collections.emptySet();
        }
        State before;
        WriteResult result;
        TaskBoardEvent reconciliation = null, updated = null;
        synchronized (this) {
            normalize();
            if (h != null) observe(task, rev);
            before = new State(this);
            result = apply(change, task, rev, inTurn, receipts);
            if (h != null && reconciliationUnpublished) { reconciliationUnpublished = false; reconciliation = reconciliationEvent(); }
            // 事件在锁内按提交后的状态备好；落盘成功之后才发出去
            if (h != null && result.ok && result.changed) updated = boardEvent(result.changeSet);
        }
        if (!result.ok || !result.changed || h == null) {
            if (reconciliation != null) h.publish(reconciliation);
            return result;
        }
        try { h.persist(); }
        catch (IOException | RuntimeException failed) {
            synchronized (this) { before.restoreTo(this); }
            DiagnosticLog.warn("task-board", "todo-persist-failed rolled-back problem=" + failed.getMessage());
            if (reconciliation != null) h.publish(reconciliation);
            return new WriteResult(false, false, "清单没能写进会话日志，已恢复到修改前（版本 " + before.listVersion + "）："
                    + failed.getMessage(), null, before.listVersion);
        }
        if (reconciliation != null) h.publish(reconciliation);
        h.publish(updated);
        return result;
    }

    /** 调用方持锁：按提交后的状态备好更新事件（带权威快照） */
    private TaskBoardEvent boardEvent(List<String> changeSet) {
        return TaskBoardEvent.unstamped(taskId, revision, listVersion, TaskBoardEvent.TODO_UPDATED, reconciliationState,
                updateReason, summaryText(), changeSet, items, snapshotLocked());
    }

    /** 校验并改内存。调用方持锁；落盘失败时用调用方留的快照恢复 */
    private WriteResult apply(Change change, String task, long rev, boolean inTurn, Set<String> receipts) {
        List<String> problems = new ArrayList<String>();
        Map<String, TodoItem> known = new LinkedHashMap<String, TodoItem>();   // id → 当前项，或历史里最近的那一份
        for (int i = history.size() - 1; i >= 0; i--) { TodoItem item = history.get(i); if (item.id != null) known.put(item.id, item); }
        for (TodoItem item : items) if (item.id != null) known.put(item.id, item);

        // 版本 fence 不依赖宿主（子 Agent 的本地清单也有清单版本）：给了 expectedListVersion 就必须和当前一致
        if (!change.bypassFences && change.expectedListVersion != null && change.expectedListVersion.longValue() != listVersion)
            problems.add("写入被拒：清单已被别的写入改过，当前版本是 " + listVersion + "（提交时写的是 " + change.expectedListVersion
                    + "）。先用 TodoRead 读当前清单再提交");
        if (host != null && !change.bypassFences) {
            if (change.expectedTaskId != null && !change.expectedTaskId.equals(task))
                problems.add("写入被拒：任务已是 " + task + "（提交时写的是 " + change.expectedTaskId + "）");
            if (change.expectedRevision != null && change.expectedRevision.longValue() != rev)
                problems.add("写入被拒：任务修订已是 " + rev + "（提交时写的是 " + change.expectedRevision + "）。先用 TodoRead 读当前清单，再按最新修订提交");
            boolean explicit = change.expectedTaskId != null || change.expectedRevision != null || change.expectedListVersion != null;
            if (!explicit && !inTurn)
                problems.add("写入被拒：在模型回合之外直接调用 TodoWrite 必须带 expectedTaskId / expectedRevision / expectedListVersion（用 TodoRead 取当前值）");
            if (!change.full && REQUIRED.equals(reconciliationState))
                problems.add("用户补充后清单待重规划（当前修订 " + rev + "）：请提交新修订的全量清单，仍然适用的项带原 id");
        }

        long now = System.currentTimeMillis();
        List<TodoItem> next = new ArrayList<TodoItem>(copies(items));
        List<String> changes = new ArrayList<String>();
        Set<String> submitted = new HashSet<String>();

        if (change.markIndex >= 0 || change.markId != null) {
            // ---- 旧入口 mark：按下标（已弃用）或 id 把一项标成完成 ----
            TodoItem target = null;
            if (change.markId != null) {
                for (TodoItem item : next) if (item.id != null && item.id.equals(change.markId.trim())) target = item;
                if (target == null) problems.add("id 不在当前清单里：" + change.markId);
            } else if (change.markIndex < 0 || change.markIndex >= next.size()) problems.add("index 超出范围");
            else target = next.get(change.markIndex);
            if (change.markStatus != null) {
                change.markStatus = change.markStatus.trim().toLowerCase(Locale.ROOT);
                if (!STATUSES.contains(change.markStatus)) { problems.add("非法状态（只能是 pending / in_progress / completed）"); target = null; }
            }
            if (target != null) {
                TodoItem updated = target.copy();
                updated.status = change.markStatus == null ? COMPLETED : change.markStatus;
                touch(updated, task, rev, now);
                updated.syncAliases();
                describe(changes, target, updated);
                next.set(next.indexOf(target), updated);
            }
        } else if (!change.full) {
            // ---- 按 id 的增量更新 ----
            if (change.updates.isEmpty()) problems.add("updates 不能为空");
            for (ItemSpec spec : change.updates) {
                String id = spec.id == null ? "" : spec.id.trim();
                TodoItem target = null;
                for (TodoItem item : next) if (item.id != null && item.id.equals(id)) target = item;
                if (target == null) { problems.add("id 不在当前清单里：" + id); continue; }
                if (!submitted.add(id)) { problems.add("同一次写入里 id 重复：" + id); continue; }
                TodoItem updated = target.copy();
                String problem = fill(updated, spec, receipts, true, change.lenient);
                if (problem != null) { problems.add(problem); continue; }
                touch(updated, task, rev, now);
                updated.syncAliases();
                describe(changes, target, updated);
                next.set(next.indexOf(target), updated);
            }
        } else {
            // ---- 全量替换 ----
            if (change.items.size() > MAX_ITEMS) problems.add("清单太长：" + change.items.size() + " 项（最多 " + MAX_ITEMS + " 项）");
            List<TodoItem> fresh = new ArrayList<TodoItem>();
            Set<String> usedIds = new HashSet<String>();
            Set<String> claimed = new HashSet<String>();   // 本次提交已经认走的当前项：带 id 的，和没带 id 但内容一模一样、认作同一项的
            for (ItemSpec spec : change.items) {
                String id = spec.id == null || spec.id.trim().isEmpty() ? null : spec.id.trim();
                if (id == null && spec.content != null) id = sameContent(spec.content.trim(), claimed);
                if (id != null && !usedIds.add(id)) { problems.add("同一次写入里 id 重复：" + id); continue; }
                if (id != null) claimed.add(id);
                TodoItem prior = id == null ? null : known.get(id);
                if (id != null && prior == null) { problems.add("id 不在当前清单或历史里：" + id + "（新项请不要带 id）"); continue; }
                TodoItem item = prior == null ? new TodoItem() : prior.copy();
                if (prior == null) { item.id = freshId(usedIds); usedIds.add(item.id); item.createdAt = now; }
                String problem = fill(item, spec, receipts, false, change.lenient);
                if (problem != null) { problems.add(problem); continue; }
                item.superseded = false;
                touch(item, task, rev, now);
                item.syncAliases();
                fresh.add(item);
            }
            next = fresh;
            if (problems.isEmpty()) {
                for (TodoItem item : fresh) {
                    TodoItem prior = known.get(item.id);
                    if (prior == null) changes.add("add " + item.id + " " + item.content());
                    else {
                        boolean fromHistory = !containsId(items, item.id);
                        int before = changes.size();
                        describe(changes, prior, item);
                        if (changes.size() == before) changes.add((fromHistory ? "keep " : "unchanged ") + item.id + " " + item.content());
                    }
                }
                for (TodoItem old : items) if (!containsId(fresh, old.id)) changes.add("remove " + old.id + " " + old.content());
            }
        }

        // ---- 同一清单最多一个进行中（装载旧数据时不替用户改判） ----
        if (problems.isEmpty() && !change.lenient) {
            String running = null;
            for (TodoItem item : next)
                if (IN_PROGRESS.equals(item.status)) {
                    if (running != null) {
                        problems.add("同一清单最多一个进行中：" + running + " 和 " + item.id + "；先把前一个标成完成或待办");
                        break;
                    }
                    running = item.id;
                }
        }
        if (!problems.isEmpty()) return new WriteResult(false, false, String.join("；", problems), null, listVersion);

        String beforeDigest = digest(items), afterDigest = digest(next);
        if (beforeDigest.equals(afterDigest))
            return new WriteResult(true, false, "清单没有变化（版本 " + listVersion + "）", null, listVersion);

        // 落账：不再出现的当前项转历史（未结的标 superseded，已完成的留作审计）；从历史里重新采用的项拿回来
        for (TodoItem old : items) if (!containsId(next, old.id)) { if (!old.isCompleted()) old.superseded = true; history.add(0, old); }
        for (int i = history.size() - 1; i >= 0; i--) if (containsId(next, history.get(i).id)) history.remove(i);
        trimHistory();

        items.clear();
        items.addAll(next);
        listVersion++;
        if (task != null) taskId = task;
        if (rev > 0) revision = rev;
        reconciliationState = CURRENT;
        previousRevisionSummary = null;
        previousRevision = 0;   // 新清单已提交：没有「上一版待重规划」的批次了，旧历史只留作审计
        updateReason = change.updateReason == null || change.updateReason.trim().isEmpty() ? null : change.updateReason.trim();
        updatedAt = now;
        replanNoticeRevision = Long.MIN_VALUE;
        return new WriteResult(true, true, "已提交（清单版本 " + listVersion + "）", new ArrayList<String>(changes), listVersion);
    }

    /** 把一项的提交内容写进条目；不合法返回原因。lenient = 装载旧数据：空内容原样保留；receipts 为 null = 没有宿主，不核证据引用 */
    private String fill(TodoItem item, ItemSpec spec, Set<String> receipts, boolean partial, boolean lenient) {
        if (spec.content != null || !partial) {
            String content = spec.content == null ? "" : spec.content.trim();
            if (content.isEmpty() && !lenient) return "清单项内容不能为空";
            if (content.length() > MAX_CONTENT_CHARS) return "清单项内容太长（最多 " + MAX_CONTENT_CHARS + " 字）：" + content.substring(0, 40) + "…";
            item.content = content;
        }
        String status = spec.status;
        if (status == null && spec.doneGiven) status = spec.done ? COMPLETED : PENDING;
        if (status == null && !partial) status = PENDING;
        if (status != null) {
            status = status.trim().toLowerCase(Locale.ROOT);
            if (!STATUSES.contains(status)) return "非法状态：" + spec.status + "（只能是 pending / in_progress / completed）";
            item.status = status;
        }
        if (spec.priority != null) {
            String priority = spec.priority.trim().toLowerCase(Locale.ROOT);
            if (!PRIORITIES.contains(priority)) return "非法优先级：" + spec.priority + "（只能是 high / medium / low）";
            item.priority = priority;
        }
        if (spec.activeForm != null) {
            if (spec.activeForm.length() > MAX_ACTIVE_FORM_CHARS) return "activeForm 太长（最多 " + MAX_ACTIVE_FORM_CHARS + " 字）";
            item.activeForm = spec.activeForm.trim().isEmpty() ? null : spec.activeForm.trim();
        }
        if (spec.note != null) item.note = spec.note.trim().isEmpty() ? null : spec.note.trim();
        if (spec.evidenceReceiptIds != null) {
            List<String> evidence = new ArrayList<String>();
            for (String receipt : spec.evidenceReceiptIds) {
                if (receipt == null || receipt.trim().isEmpty()) continue;
                if (receipts != null && !receipts.contains(receipt)) return "证据回执不存在或不属于当前任务修订：" + receipt + "（清单项只能引用实际成功的工具回执，不能新造）";
                if (!evidence.contains(receipt)) evidence.add(receipt);
            }
            item.evidenceReceiptIds = evidence.isEmpty() ? null : evidence;
        }
        item.syncAliases();
        return null;
    }

    /**
     * 没带 id 的项：内容一模一样、本次提交还没认走的那一项认作同一项、沿用它的 id——先看当前清单，再看被新修订取代的
     * 上一版项（重规划时不带 id 也能把仍然适用的项留住）。
     * 旧客户端不认 id——重复提交相同清单不该换一批新 id、也不该被当成「删了又加」（那会让清单版本白涨一次）。
     */
    private String sameContent(String content, Set<String> claimed) {
        if (content.isEmpty()) return null;
        for (TodoItem item : items) {
            if (item.id == null || claimed.contains(item.id)) continue;
            if (content.equals(item.content())) return item.id;
        }
        for (TodoItem item : lastRetired()) {
            if (item.id == null || claimed.contains(item.id)) continue;
            if (content.equals(item.content())) return item.id;
        }
        return null;
    }

    private static void touch(TodoItem item, String task, long rev, long now) {
        if (task != null) item.taskId = task;
        if (rev > 0) item.revision = rev;
        item.updatedAt = now;
        if (COMPLETED.equals(item.status)) { if (item.completedAt <= 0) item.completedAt = now; }
        else item.completedAt = 0;
    }

    /** 记下一项前后不同的地方；完全相同就不记 */
    private static void describe(List<String> changes, TodoItem prior, TodoItem item) {
        if (!prior.content().equals(item.content())) changes.add("rename " + item.id + " " + prior.content() + " → " + item.content());
        if (!Objects.equals(prior.status, item.status)) changes.add("status " + item.id + " " + prior.status + " → " + item.status);
        if (!Objects.equals(prior.priority, item.priority)) changes.add("priority " + item.id + " → " + item.priority);
        if (!Objects.equals(prior.activeForm, item.activeForm)) changes.add("activeForm " + item.id + " → " + item.activeForm);
        if (!Objects.equals(prior.evidenceReceiptIds, item.evidenceReceiptIds)) changes.add("evidence " + item.id + " → " + item.evidenceReceiptIds);
        if (!Objects.equals(prior.note, item.note)) changes.add("note " + item.id + " → " + item.note);
    }

    private static String digest(List<TodoItem> list) {
        StringBuilder sb = new StringBuilder();
        for (TodoItem item : list) sb.append(item.digest()).append('\n');
        return sb.toString();
    }

    // ==================== 兼容入口 ====================

    /** 旧入口：整份替换（不校验内容；恢复子 Agent 的本地清单、旧测试在用）。有宿主时同样落盘、发事件。 */
    public void replace(List<TodoItem> newItems) {
        WriteResult result = write(legacyChange(newItems));
        if (!result.ok && !result.message.isEmpty()) DiagnosticLog.warn("task-board", "replace-rejected problem=" + result.message);
    }

    private static Change legacyChange(List<TodoItem> newItems) {
        Change change = new Change();
        List<TodoItem> source = newItems == null ? java.util.Collections.<TodoItem>emptyList() : newItems;
        for (TodoItem item : source) {
            if (item == null) continue;
            TodoItem clean = item.copy();
            clean.syncAliases();
            ItemSpec spec = new ItemSpec();
            spec.id = clean.id == null || clean.id.trim().isEmpty() ? null : clean.id;
            spec.content = clean.content();
            spec.status = STATUSES.contains(clean.status) ? clean.status : PENDING;
            spec.priority = clean.priority;
            spec.activeForm = clean.activeForm;
            spec.note = clean.note;
            spec.evidenceReceiptIds = clean.evidenceReceiptIds;
            change.items.add(spec);
        }
        // 装载不是一次模型写入：旧数据原样落账（空内容、多个进行中都不替用户改判），也不做修订 fence
        change.lenient = true;
        change.bypassFences = true;
        return change;
    }

    /** 旧入口（已弃用）：按下标把一项标成完成。新写入请用 id + status。 */
    public boolean markDone(int index) {
        Change change = new Change();
        change.full = false;
        change.markIndex = index;
        return write(change).ok;
    }

    /** 清空（新任务 / /new）。清单版本与板面版本不回退，迟到的旧事件仍然对不上号。 */
    public void clear() { clear(true); }

    /** 同上；publish=false 只改内存不发事件——调用方自己保证「先落盘、后发事件」（回退对话：失败要原样恢复） */
    public void clear(boolean publish) {
        TaskBoardEvent event = null;
        TodoListHost h = host;
        synchronized (this) {
            normalized = true;
            schemaVersion = SCHEMA_VERSION;
            boolean hadItems = !items.isEmpty() || history != null && !history.isEmpty();
            items.clear();
            history = new ArrayList<TodoItem>();
            taskId = null; revision = 0; updateReason = null; updatedAt = 0;
            reconciliationState = CURRENT; previousRevisionSummary = null; previousRevision = 0;
            reconciliationUnpublished = false;
            migrationNotes = null;
            replanNoticeRevision = Long.MIN_VALUE;
            if (hadItems) listVersion++;   // 内容真的变了（清空）版本就递增；发不发事件由调用方定，宿主不会把清空后的清单当成之前那一份
            if (publish && h != null && hadItems) {
                event = TaskBoardEvent.unstamped(null, 0, listVersion, TaskBoardEvent.RECONCILIATION, CURRENT, null,
                        "0/0 完成", Collections.singletonList("clear"), items, snapshotLocked());
            }
        }
        if (event != null) h.publish(event);
    }

    /** 恢复会话 / 回退 / 分叉时装载保存下来的清单：连同任务、修订、清单版本和历史一起认过来（宿主不变）。 */
    public synchronized void adopt(TodoList saved) {
        if (saved == null) return;
        List<TodoItem> savedItems = new ArrayList<TodoItem>();
        if (saved.items != null) for (TodoItem item : saved.items) if (item != null) savedItems.add(item.copy());
        List<TodoItem> savedHistory = new ArrayList<TodoItem>();
        if (saved.history != null) for (TodoItem item : saved.history) if (item != null) savedHistory.add(item.copy());
        items.clear();
        items.addAll(savedItems);
        history = savedHistory;
        schemaVersion = saved.schemaVersion; taskId = saved.taskId; revision = saved.revision; listVersion = saved.listVersion;
        updateReason = saved.updateReason; updatedAt = saved.updatedAt; reconciliationState = saved.reconciliationState;
        previousRevisionSummary = saved.previousRevisionSummary; previousRevision = saved.previousRevision;
        migrationNotes = saved.migrationNotes == null ? null : new ArrayList<String>(saved.migrationNotes);
        replanNoticeRevision = saved.replanNoticeRevision;   // 从内存副本恢复时一并回来；从文件装载时是初值
        normalized = false;
        reconciliationUnpublished = false;
        normalize();
    }

    // ==================== 读取 ====================

    /** 给模型看的文本：进行中 [~]、已完成 [x]、待办 [ ]，每项带 id。待重规划时先说明，再列上一修订的项（已作废，只供参考）。 */
    public synchronized String render() {
        normalize();
        StringBuilder sb = new StringBuilder();
        if (PENDING_GUIDANCE.equals(reconciliationState)) {
            sb.append("（用户刚补充了要求，清单还没按补充调整；下面是修订 ").append(revision).append(" 的清单）\n");
        } else if (REQUIRED.equals(reconciliationState)) {
            sb.append("（清单待重规划：用户补充把任务推进到修订 ").append(revision).append("，上一版清单已作废，只供参考，不再是欠账。")
                    .append("请用 TodoWrite 提交新修订的全量清单，仍然适用的项带原 id）\n");
            List<TodoItem> retired = lastRetired();
            if (retired.isEmpty()) sb.append("（上一修订没有清单项）\n");
            for (TodoItem item : retired) { item.syncAliases(); line(sb, item); }
            return sb.toString();
        }
        for (TodoItem item : items) { item.syncAliases(); line(sb, item); }
        return sb.toString();
    }

    private static void line(StringBuilder sb, TodoItem item) {
        String mark = item.isCompleted() ? "[x]" : IN_PROGRESS.equals(item.status) ? "[~]" : "[ ]";
        sb.append("- ").append(mark).append(' ').append(item.content());
        if (IN_PROGRESS.equals(item.status) && item.activeForm != null && !item.activeForm.isEmpty())
            sb.append("（进行中：").append(item.activeForm).append('）');
        if ("high".equals(item.priority)) sb.append("（高优先级）");
        if (item.superseded) sb.append("（已过期）");
        if (item.id != null) sb.append("（id ").append(item.id).append('）');
        sb.append('\n');
    }

    /** 一句话进度：a/n 完成，另有进行中、待办时带上 */
    public synchronized String summaryText() {
        normalize();
        int done = 0, running = 0, open = 0;
        for (TodoItem item : items) {
            if (item.isCompleted()) done++;
            else if (IN_PROGRESS.equals(item.status)) running++;
            else open++;
        }
        StringBuilder sb = new StringBuilder(done + "/" + items.size() + " 完成");
        if (running > 0) sb.append(" · ").append(running).append(" 进行中");
        if (open > 0) sb.append(" · ").append(open).append(" 待办");
        return sb.toString();
    }

    /** [已完成, 总数]——只数当前清单；历史里的、被取代的不算 */
    public synchronized int[] progress() {
        normalize();
        int done = 0;
        for (TodoItem item : items) if (item.isCompleted()) done++;
        return new int[]{done, items.size()};
    }

    /** 当前清单里还有没有没做完的项。待重规划时当前清单是空的：被取代的旧项不算欠账。 */
    public synchronized boolean hasOpenItems() {
        normalize();
        for (TodoItem item : items) if (!item.isCompleted()) return true;
        return false;
    }

    /** TodoRead / SDK 事件用的权威快照（JSON；与界面、/tasks、StopGate 读的是同一份） */
    public JsonObject snapshotJson() {
        flushReconciliation();
        synchronized (this) { return snapshotLocked(); }
    }

    /** 调用方持锁：和 {@link #snapshotJson()} 同一份内容，事件在锁内按当时的状态取 */
    private JsonObject snapshotLocked() {
        normalize();
        JsonObject o = new JsonObject();
        o.addProperty("schemaVersion", SCHEMA_VERSION);
        o.addProperty("taskId", taskId);
        o.addProperty("revision", revision);
        o.addProperty("listVersion", listVersion);
        o.addProperty("reconciliationState", reconciliationState);
        o.addProperty("updateReason", updateReason);
        o.addProperty("updatedAt", updatedAt);
        o.addProperty("previousRevisionSummary", previousRevisionSummary);
        JsonArray list = new JsonArray();
        for (TodoItem item : items) { item.syncAliases(); list.add(itemJson(item)); }
        o.add("items", list);
        JsonArray retired = new JsonArray();
        for (TodoItem item : lastRetired()) { item.syncAliases(); retired.add(itemJson(item)); }
        o.add("previousRevisionItems", retired);
        int[] p = progress();
        o.addProperty("completed", p[0]);
        o.addProperty("total", p[1]);
        o.addProperty("summary", summaryText());
        if (migrationNotes != null && !migrationNotes.isEmpty()) {
            JsonArray notes = new JsonArray();
            for (String note : migrationNotes) notes.add(note);
            o.add("migrationNotes", notes);
        }
        return o;
    }

    private static JsonObject itemJson(TodoItem item) {
        JsonObject o = new JsonObject();
        o.addProperty("id", item.id);
        o.addProperty("content", item.content());
        o.addProperty("status", item.status);
        o.addProperty("priority", item.priority);
        o.addProperty("activeForm", item.activeForm);
        o.addProperty("note", item.note);
        o.addProperty("superseded", item.superseded);
        o.addProperty("revision", item.revision);
        o.addProperty("createdAt", item.createdAt);
        o.addProperty("updatedAt", item.updatedAt);
        o.addProperty("completedAt", item.completedAt);
        JsonArray evidence = new JsonArray();
        if (item.evidenceReceiptIds != null) for (String receipt : item.evidenceReceiptIds) evidence.add(receipt);
        o.add("evidenceReceiptIds", evidence);
        return o;
    }

    /** 当前项的只读副本（给任务面板投影用） */
    public synchronized List<TodoItem> currentItems() {
        normalize();
        List<TodoItem> out = copies(items);
        for (TodoItem item : out) item.syncAliases();
        return out;
    }

    /** 最近一次被新修订取代的那批项（只读副本，按原来的顺序）；不在待重规划状态时为空 */
    public synchronized List<TodoItem> retiredItems() {
        normalize();
        if (!REQUIRED.equals(reconciliationState) && !PENDING_GUIDANCE.equals(reconciliationState)) return new ArrayList<TodoItem>();
        List<TodoItem> out = new ArrayList<TodoItem>();
        for (TodoItem item : lastRetired()) out.add(item.copy());
        return out;
    }

    private static List<TodoItem> copies(List<TodoItem> list) {
        List<TodoItem> out = new ArrayList<TodoItem>();
        if (list != null) for (TodoItem item : list) if (item != null) out.add(item.copy());
        return out;
    }
}
