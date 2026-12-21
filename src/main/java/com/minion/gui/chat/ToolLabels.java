package com.minion.gui.chat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Locale;

/**
 * 工具调用的“人话”摘要（路线图 T01，纯函数，可单测）：把工具名翻译成动作，必要时带上最有信息量的
 * 那个对象——读取的是哪个文件、搜的是什么、执行的是哪条命令。完整入参/出参仍在展开后才显示。
 * 认不出参数或 JSON 损坏时退回到只有动作，绝不抛异常。
 */
public final class ToolLabels {
    /** 对象名最多显示这么多字符 */
    static final int TARGET_MAX = 48;
    static final int COMMAND_MAX = 60;

    private ToolLabels() { }

    /** 动作：认不出的工具原样返回工具名 */
    /** 动作：认不出的工具原样返回工具名 */
    public static String verb(String name) {
        if (name == null) return "调用工具";
        switch (name.toLowerCase(Locale.ROOT)) {
            case "read": return "读取";
            case "viewimage": return "查看图片";
            case "write": return "写入";
            case "edit":
            case "notebookedit": return "编辑";
            case "multiedit": return "多处编辑";
            case "applypatch": return "应用补丁";
            case "bash":
            case "process": return "执行命令";
            case "grep": return "搜索";
            case "glob": return "查找文件";
            case "codeindex": return "查索引";
            case "webfetch": return "抓取网页";
            case "openurl": return "打开链接";
            case "browser": return "操作浏览器";
            case "browsereval": return "执行页面脚本";
            case "browserscreenshot": return "页面截图";
            case "task": return "派发子任务";
            case "excel": return "处理表格";
            case "document": return "处理文档";
            case "files": return "文件操作";
            case "git": return "Git 操作";
            case "database":
            case "sqlite": return "查询数据库";
            case "python": return "运行 Python";
            case "build": return "构建检查";
            case "textprocess": return "处理文本";
            case "artifactverification": return "核验产物";
            case "knowledge": return "检索知识库";
            case "sitesearch": return "检索内网站点";
            case "sessionrecall": return "检索历史会话";
            case "memory": return "访问记忆";
            case "taskoutput": return "查看后台任务";
            case "taskstop": return "停止后台任务";
            case "taskcreate": return "登记任务";
            case "taskupdate": return "更新任务";
            case "taskget": case "tasklist": return "查看任务";
            case "sleep": return "等待";
            case "enterplanmode": return "进入规划模式";
            case "exitplanmode": return "提交计划";
            case "enterworktree": return "进入独立工作树";
            case "exitworktree": return "退出独立工作树";
            case "sendmessage": return "发送团队消息";
            case "checkpoint": return "建立断点";
            case "artwork": return "绘图";
            case "chart": return "生成图表";
            case "structuredoutput": return "交付结构化结果";
            default: return name;
        }
    }

    /** 动作的对象：文件名、搜索词、命令首行等；没有合适对象时返回空串 */
    public static String detail(String name, String argsJson) {
        JsonObject args = parse(argsJson);
        if (args == null) return "";
        switch (lower(name)) {
            case "read":
                return file(text(args, "path")) + lineRange(args);
            case "write":
            case "edit":
            case "multiedit":
            case "notebookedit":
            case "viewimage":
                return file(text(args, "path"));
            case "applypatch":
                java.util.List<String> targets = com.minion.core.tools.ApplyPatchTool.targetPaths(text(args, "patch"));
                return targets.size() <= 1 ? (targets.isEmpty() ? "" : file(targets.get(0)))
                        : targets.size() + " 个文件";
            case "bash":
            case "process":
                return clip(firstLine(text(args, "command")), COMMAND_MAX);
            case "grep":
                return clip(firstText(args, "pattern", "query"), TARGET_MAX);
            case "glob":
                return clip(text(args, "pattern"), TARGET_MAX);
            case "codeindex":
                return clip(firstText(args, "symbol", "query"), TARGET_MAX);
            case "webfetch":
                return host(text(args, "url"));
            case "openurl":
            case "browser":
                return clip(text(args, "url"), COMMAND_MAX);
            case "task":
                return clip(firstLine(firstText(args, "description", "prompt")), TARGET_MAX);
            case "excel":
            case "document":
            case "database":
            case "sqlite":
            case "build":
            case "git":
            case "files":
            case "artifactverification":
                return join(text(args, "action"), file(firstText(args, "path", "outputPath")));
            case "memory":
                String action=text(args,"action").toLowerCase(Locale.ROOT);
                String label;
                if("remember".equals(action))label="保存项目记忆";
                else if("global_remember".equals(action)||"share".equals(action))label="保存全局记忆";
                else if("verify".equals(action)||"global_verify".equals(action))label="核验记忆";
                else if("unverify".equals(action)||"global_unverify".equals(action))label="取消核验记忆";
                else if("pin".equals(action)||"global_pin".equals(action))label="置顶记忆";
                else if("unpin".equals(action)||"global_unpin".equals(action))label="取消置顶记忆";
                else if("search".equals(action)||"global_search".equals(action)||"search_history".equals(action))label="检索记忆";
                else if("forget".equals(action)||"global_forget".equals(action))label="删除记忆";
                else if("edit".equals(action)||"global_edit".equals(action))label="编辑记忆";
                else if("update".equals(action)||"handoff".equals(action))label="更新记忆交接";
                else if("configure".equals(action)||"global_configure".equals(action))label="配置记忆";
                else if("disable".equals(action)||"global_disable".equals(action))label="关闭记忆";
                else if("enable".equals(action)||"global_enable".equals(action))label="启用记忆";
                else if("rebuild_index".equals(action))label="重建记忆索引";
                else label="读取记忆";
                return join(label,clip(firstText(args,"id","query"),TARGET_MAX));
            default:
                return "";
        }
    }

    /** 一行摘要：运行中“正在读取 a.py (L1-40)”，已返回“读取 a.py (L1-40)”，失败再加“失败” */
    static String summary(String name, String argsJson, boolean returned, boolean ok) {
        String action = verb(name);
        String target = detail(name, argsJson);
        String body = target.isEmpty() ? action : action + " " + target;
        if (!returned) return "正在" + body + "…";
        return ok ? body : body + " 失败";
    }

    private static String lower(String name) { return name == null ? "" : name.toLowerCase(Locale.ROOT); }

    private static JsonObject parse(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JsonElement element = JsonParser.parseString(json);
            return element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static String text(JsonObject args, String key) {
        try {
            JsonElement value = args.get(key);
            return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? "" : value.getAsString().trim();
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static String firstText(JsonObject args, String... keys) {
        for (String key : keys) {
            String value = text(args, key);
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    /** 只取文件名（Windows 与 POSIX 分隔符都认），去掉可能裹着的工作区前缀 */
    static String file(String path) {
        if (path == null) return "";
        String trimmed = path.trim().replace('\\', '/');
        int slash = trimmed.lastIndexOf('/');
        return clip(slash < 0 ? trimmed : trimmed.substring(slash + 1), TARGET_MAX);
    }

    /** Read 的行范围：offset/limit 都按 1 起始的行号显示 */
    static String lineRange(JsonObject args) {
        int offset = integer(args, "offset", 1), limit = integer(args, "limit", 0);
        if (limit <= 0) return "";
        int from = Math.max(1, offset), to = from + limit - 1;
        return " (L" + from + "-" + to + ")";
    }

    private static int integer(JsonObject args, String key, int fallback) {
        try {
            JsonElement value = args.get(key);
            return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? fallback : value.getAsInt();
        } catch (RuntimeException notNumber) {
            return fallback;
        }
    }

    static String host(String url) {
        if (url == null || url.trim().isEmpty()) return "";
        try {
            return new java.net.URI(url.trim()).getHost();
        } catch (java.net.URISyntaxException invalid) {
            return clip(firstLine(url), TARGET_MAX);
        }
    }

    private static String join(String action, String target) {
        if (action.isEmpty()) return target;
        return target.isEmpty() ? action : action + " " + target;
    }

    static String firstLine(String text) {
        if (text == null) return "";
        int line = text.indexOf('\n');
        String head = line < 0 ? text : text.substring(0, line);
        return head.replace('\r', ' ').trim();
    }

    /** 截断并压成一行；超长时中间省略，保留头尾（文件名与命令的尾部往往更有辨识度） */
    static String clip(String text, int max) {
        if (text == null) return "";
        String oneLine = firstLine(text);
        if (oneLine.length() <= max) return oneLine;
        int head = max * 2 / 3, tail = max - head - 1;
        return oneLine.substring(0, head) + "…" + oneLine.substring(oneLine.length() - tail);
    }
}
