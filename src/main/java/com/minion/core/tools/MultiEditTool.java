package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.tools.confirm.ConfirmGate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Multiple exact replacements in one file, committed only when every edit succeeds. */
public class MultiEditTool implements Tool {

    private final Workspace workspace;
    private final String skillsDir;
    private final String tmpDir;
    private final CheckpointStore checkpoints;
    private final ConfirmGate confirm;
    private final com.minion.core.security.ReadStateStore readState;
    private final boolean ccSemantics;

    public MultiEditTool(Workspace workspace) {
        this(workspace, null, null, null, null, null, false);
    }

    public MultiEditTool(Workspace workspace, String skillsDir, String tmpDir,
                         CheckpointStore checkpoints, ConfirmGate confirm,
                         com.minion.core.security.ReadStateStore readState, boolean ccSemantics) {
        this.workspace = workspace;
        this.skillsDir = skillsDir;
        this.tmpDir = tmpDir;
        this.checkpoints = checkpoints;
        this.confirm = confirm;
        this.readState = readState;
        this.ccSemantics = ccSemantics;
    }

    @Override public String name() { return "MultiEdit"; }

    @Override public String description() {
        return "在单个文件中原子执行多处精确替换；任一 oldString 不匹配或有多处歧义时不写盘";
    }

    @Override public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema(
                "单文件多处原子替换；edits 为数组，每项含 oldString/newString/replaceAll",
                new String[]{"path", "edits"}, new String[]{"path", "edits"});
        JsonObject props = schema.getAsJsonObject("properties");
        JsonObject edits = new JsonObject();
        edits.addProperty("type", "array");
        edits.addProperty("description", "按数组顺序应用；任一项失败则整个调用零改动");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject itemProps = new JsonObject();
        for (String key : new String[]{"oldString", "newString"}) {
            JsonObject value = new JsonObject();
            value.addProperty("type", "string");
            itemProps.add(key, value);
        }
        JsonObject replaceAll = new JsonObject();
        replaceAll.addProperty("type", "boolean");
        itemProps.add("replaceAll", replaceAll);
        item.add("properties", itemProps);
        JsonArray required = new JsonArray();
        required.add("oldString");
        required.add("newString");
        item.add("required", required);
        edits.add("items", item);
        props.add("edits", edits);
        return schema;
    }

    @Override public boolean isHighRisk(JsonObject args) { return true; }

    @Override public ToolResult execute(JsonObject args) throws IOException {
        if (!args.has("path") || !args.has("edits") || !args.get("edits").isJsonArray()) {
            return ToolResult.errorWithoutSideEffects("缺少 path/edits 参数");
        }
        JsonArray edits = args.getAsJsonArray("edits");
        if (edits.size() == 0 || edits.size() > 200) {
            return ToolResult.errorWithoutSideEffects("edits 须为 1..200 项");
        }
        Path path = PathsGuard.resolve(workspace.cwd().toString(), args.get("path").getAsString());
        if (!Files.exists(path)) return ToolResult.errorWithoutSideEffects("文件不存在: " + path);
        if (Files.isDirectory(path)) return ToolResult.errorWithoutSideEffects("是目录: " + path);
        ToolResult outside = TextEditSupport.outside(workspace, skillsDir, tmpDir, path);
        if (outside != null && (confirm == null || !confirm.checkEscapeWrite(this, args, path.toString()))) {
            return outside;
        }
        ToolResult gate = TextEditSupport.readGate(path, readState, ccSemantics);
        if (gate != null) return gate;

        ReentrantLock lock = PathLocks.forPath(path);
        try {
            if (!lock.tryLock(PathLocks.WAIT_SECONDS, TimeUnit.SECONDS)) {
                return ToolResult.error("文件正被其他操作占用，稍后重试: " + path);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("多段编辑被取消（等待文件锁时线程中断）: " + path);
        }
        try {
            TextFiles.Decoded decoded;
            try {
                decoded = TextFiles.decode(Files.readAllBytes(path));
            } catch (RuntimeException badEncoding) {
                return ToolResult.error("文件编码已损坏（UTF-8 与 GBK 均无法解码）: " + path);
            }
            boolean crlf = decoded.text.contains("\r\n");
            String updated = TextEditSupport.normalizeNewlines(decoded.text);
            int changed = 0;
            for (int i = 0; i < edits.size(); i++) {
                JsonElement raw = edits.get(i);
                if (!raw.isJsonObject()) {
                    return ToolResult.errorWithoutSideEffects("edits[" + i + "] 必须是对象");
                }
                JsonObject edit = raw.getAsJsonObject();
                if (!edit.has("oldString") || !edit.has("newString")) {
                    return ToolResult.errorWithoutSideEffects("edits[" + i + "] 缺少 oldString/newString");
                }
                String oldText = TextEditSupport.normalizeNewlines(edit.get("oldString").getAsString());
                String newText = TextEditSupport.normalizeNewlines(edit.get("newString").getAsString());
                if (oldText.isEmpty()) {
                    return ToolResult.errorWithoutSideEffects("edits[" + i + "].oldString 不能为空");
                }
                if (oldText.equals(newText)) {
                    return ToolResult.errorWithoutSideEffects("edits[" + i + "] oldString 与 newString 相同");
                }
                int count = TextEditSupport.count(updated, oldText);
                if (count == 0) {
                    return ToolResult.errorWithoutSideEffects("第 " + (i + 1)
                            + " 项未找到待替换内容，整个调用未写入。"
                            + EditTool.nearestMatchHint(updated, oldText));
                }
                boolean replaceAll = edit.has("replaceAll") && edit.get("replaceAll").getAsBoolean();
                if (count > 1 && !replaceAll) {
                    return ToolResult.errorWithoutSideEffects("第 " + (i + 1) + " 项匹配 "
                            + count + " 处；需 replaceAll=true 或提供更精确的 oldString");
                }
                updated = replaceAll ? updated.replace(oldText, newText)
                        : updated.replaceFirst(java.util.regex.Pattern.quote(oldText),
                        java.util.regex.Matcher.quoteReplacement(newText));
                changed += replaceAll ? count : 1;
            }
            CheckpointStore.Entry checkpoint = null;
            if (checkpoints != null) {
                try {
                    checkpoint = checkpoints.create(path, "MultiEdit");
                } catch (IOException e) {
                    return ToolResult.error("创建编辑前检查点失败，未修改文件: " + e.getMessage());
                }
            }
            ToolResult secondGate = TextEditSupport.readGate(path, readState, ccSemantics);
            if (secondGate != null) return secondGate;
            AtomicFiles.writeText(path, TextEditSupport.restoreNewlines(updated, crlf), decoded.charset);
            if (checkpoint != null) checkpoints.seal(checkpoint);
            TextEditSupport.updateReadState(path, readState);
            return ToolResult.success("已原子替换 " + changed + " 处，共 " + edits.size() + " 项: " + path);
        } finally {
            lock.unlock();
        }
    }
}
