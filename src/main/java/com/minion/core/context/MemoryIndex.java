package com.minion.core.context;

import java.util.List;

/**
 * 记忆索引 MEMORY.md（开发说明 v2.4 §6.2）：由已验证记忆渲染索引行。
 *
 * <p>双上限：≤200 行且 ≤25000 字节——<b>先按行截断再在限内最后换行处截字节</b>
 * （防超长单行绕过行数上限后仍以字节截断保证上限）。超限返回警告由调用方展示。
 * 召回经 {@link MemoryRecall}（SideQuery 小模型选择）或关键词回退。
 */
public final class MemoryIndex {

    public static final int MAX_LINES = 200;
    public static final int MAX_BYTES = 25000;
    public static final int GLOBAL_MAX_LINES = 60;
    public static final int GLOBAL_MAX_BYTES = 8000;
    private static final java.util.Map<String,Cached> CACHE=
            new java.util.concurrent.ConcurrentHashMap<String,Cached>();
    private static final class Cached{
        final long modified,size;final String text;
        Cached(long modified,long size,String text){this.modified=modified;this.size=size;this.text=text;}
    }

    /** §6.2 使用前验证文案（写入系统提示词，自撰） */
    public static final String USAGE_GUIDANCE =
            "项目记忆是『某时刻为真』的快照：依据记忆回答或行动前，必须先读取当前文件核实；"
                    + "与现状冲突时以现状为准，并更新或删除过期记忆；用户将依你的建议行动时，必先完成该验证。";

    private MemoryIndex() { }

    public static java.util.Set<String> ids(String text){
        java.util.Set<String> out=new java.util.LinkedHashSet<String>();
        if(text==null)return out;
        java.util.regex.Matcher matcher=java.util.regex.Pattern.compile("(?:entries|global-entries)/([0-9a-fA-F-]{36})\\.md").matcher(text);
        while(matcher.find())out.add(matcher.group(1));
        return out;
    }

    public static void invalidate(java.nio.file.Path file){
        if(file!=null)CACHE.remove(file.toAbsolutePath().normalize().toString());
    }

    /** Stable-prefix projection; mtime/size cached so request assembly does not rescan the file. */
    public static String loadBounded(java.nio.file.Path projectRoot){
        if(projectRoot==null)return "";
        return loadFile(projectRoot.resolve(".minion").resolve("memory").resolve("MEMORY.md"),MAX_BYTES);
    }

    public static String loadGlobalBounded(java.nio.file.Path appRoot){
        if(appRoot==null)return "";
        return loadFile(appRoot.resolve(".minion").resolve("memory").resolve("GLOBAL_MEMORY.md"),GLOBAL_MAX_BYTES);
    }

    private static String loadFile(java.nio.file.Path file,int maxBytes){
        try{
            if(!java.nio.file.Files.isRegularFile(file))return "";
            long modified=java.nio.file.Files.getLastModifiedTime(file).toMillis();
            long size=java.nio.file.Files.size(file);
            String key=file.toAbsolutePath().normalize().toString();
            Cached hit=CACHE.get(key);
            if(hit!=null&&hit.modified==modified&&hit.size==size)return hit.text;
            byte[] bytes=java.nio.file.Files.readAllBytes(file);
            if(bytes.length>maxBytes)bytes=trimToCharacterBoundary(java.util.Arrays.copyOf(bytes,maxBytes));
            String text=com.minion.core.tools.TextFiles.decode(bytes).text.trim();
            CACHE.put(key,new Cached(modified,size,text));
            return text;
        }catch(Exception unavailable){return "";}
    }

    /** 截断处可能切在多字节字符中间：去掉末尾不完整的 UTF-8 序列（至多 3 个字节） */
    static byte[] trimToCharacterBoundary(byte[] bytes){
        if(bytes.length==0)return bytes;
        int last=bytes.length-1;
        if((bytes[last]&0xC0)==0x80){                 // 末尾是续字节：往前找到前导
            int lead=last;
            while(lead>=0&&(bytes[lead]&0xC0)==0x80)lead--;
            if(lead<0)return new byte[0];
            return last-lead<continuations(bytes[lead])?java.util.Arrays.copyOf(bytes,lead):bytes;
        }
        // 末尾是 ASCII（完整）或前导字节（后面一个续字节都没有 → 去掉）
        return continuations(bytes[last])>0?java.util.Arrays.copyOf(bytes,bytes.length-1):bytes;
    }
    private static int continuations(byte lead){
        int value=lead&0xFF;
        return value>=0xF0?3:value>=0xE0?2:value>=0xC0?1:0;
    }

    /** 单条索引行（清单口径：类型/路径/描述） */
    public static String line(String type, String path, String description) {
        String desc = description == null ? "" : description.replace("\n", " ").trim();
        if (desc.length() > 120) desc = desc.substring(0, 120) + "…";
        return "- " + (type == null ? "" : type) + " | " + (path == null ? "" : path)
                + (desc.isEmpty() ? "" : " | " + desc);
    }

    /**
     * 渲染 MEMORY.md 全文；超限（行或字节）按序截断并在警告缓冲追加提示。
     */
    public static String render(List<String> lines, StringBuilder warning) {
        return render(lines,warning,MAX_LINES,MAX_BYTES,"# 项目记忆索引\n\n");
    }

    public static String renderGlobal(List<String> lines,StringBuilder warning){
        return render(lines,warning,GLOBAL_MAX_LINES,GLOBAL_MAX_BYTES,"# 全局个人记忆索引\n\n");
    }

    private static String render(List<String> lines,StringBuilder warning,int maxLines,int maxBytes,String header){
        StringBuilder sb = new StringBuilder(header);
        int linesUsed = 0;
        for (String line : lines) {
            if (linesUsed >= maxLines) {
                warn(warning, "记忆索引超过 " + maxLines + " 行，已截断（请整理合并旧记忆）");
                break;
            }
            String withLine = sb.toString() + line + "\n";
            byte[] candidate = withLine.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (candidate.length > maxBytes) {
                String fitted = fitBytes(withLine, maxBytes);
                if (fitted != null) sb = new StringBuilder(fitted);
                warn(warning, "记忆索引超过 " + maxBytes + " 字节，已截断（请整理合并旧记忆）");
                break;
            }
            sb.append(line).append('\n');
            linesUsed++;
        }
        return sb.toString();
    }

    private static void warn(StringBuilder warning, String text) {
        if (warning != null) warning.append(text).append('\n');
    }

    /** 限内最后换行处截字节（防长行绕过与多字节撕裂）；装不下头部返回 null */
    private static String fitBytes(String text, int maxBytes) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return text;
        // 退到不超限的换行处（按字节倒查 0x0A）
        for (int i = maxBytes - 1; i > 0; i--) {
            if (bytes[i] == '\n') {
                // 校验该切片可完整解码（落在多字节中间则继续退）
                String part = new String(bytes, 0, i, java.nio.charset.StandardCharsets.UTF_8);
                if (!part.isEmpty() && !part.endsWith("\uFFFD")) return part;
            }
        }
        return null;
    }
}
