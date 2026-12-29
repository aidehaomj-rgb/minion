package com.minion.core.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.minion.core.tools.PathsGuard;

/**
 * 核对子任务成果清单：清单说的那个文件必须真实存在、在本次任务的输出范围内、哈希一致，行数与文件内容一致。
 * 清单不合规只表示「这份清单不被采纳」，不改变子任务本身的返回/失败结论。
 */
public final class ChildArtifactValidator {
    private static final long MAX_MANIFEST_BYTES=64L*1024;
    private static final java.util.regex.Pattern SENSITIVE=java.util.regex.Pattern.compile(
            "(?i)(password|passwd|pwd\\b|cookie|token|secret|authorization|api[_-]?key|session[_-]?id|\\u5bc6\\u7801|\\u53e3\\u4ee4|\\u8d26\\u53f7|\\u5e10\\u53f7|\\u5bc6\\u94a5)");
    private static final java.util.regex.Pattern SQL_TEXT=java.util.regex.Pattern.compile("(?is)\\bselect\\b[^;]{0,400}\\bfrom\\b");
    private static final java.util.regex.Pattern URL_QUERY=java.util.regex.Pattern.compile("(?i)https?://\\S*[?&]\\S*=|https?://[^/\\s]*@[^/\\s]+");

    public static final class Result {
        public final ChildArtifactManifest manifest;
        public final String problem;
        private Result(ChildArtifactManifest manifest,String problem){this.manifest=manifest;this.problem=problem;}
        public boolean accepted(){return problem==null&&manifest!=null;}
        static Result ok(ChildArtifactManifest m){return new Result(m,null);}
        static Result rejected(String problem){return new Result(null,problem);}
    }
    private ChildArtifactValidator(){}

    /** 规范化查询条件只留 SHA-256；原文不进清单、不进日志。 */
    public static String queryDigest(String normalizedQuery){
        return FileEvidence.hash((normalizedQuery==null?"":normalizedQuery.trim()).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * @param executionRoot 本次执行允许写入的目录（隔离输出时为子任务目录）；为 null 或不在 root 内时只按 root 与证据范围核对
     * @param evidencePaths 子任务本次返回的真实证据路径；成果文件必须是其中之一
     */
    public static Result validate(Path root,String taskId,String stepId,String childId,int attempt,String executionRoot,
                                  List<String> evidencePaths,String manifestPath){
        if(manifestPath==null||manifestPath.trim().isEmpty())return Result.rejected("缺少成果清单路径");
        try{
            Path manifest=locate(root,manifestPath);
            if(!Files.isRegularFile(manifest))return Result.rejected("成果清单不存在: "+manifestPath);
            if(Files.size(manifest)>MAX_MANIFEST_BYTES)return Result.rejected("成果清单超过64KB");
            ChildArtifactManifest m;
            try{m=ChildArtifactManifest.parse(new String(Files.readAllBytes(manifest),StandardCharsets.UTF_8));}
            catch(IllegalArgumentException bad){return Result.rejected(bad.getMessage());}

            if(m.schemaVersion!=ChildArtifactManifest.SCHEMA_VERSION)return Result.rejected("schemaVersion 须为 "+ChildArtifactManifest.SCHEMA_VERSION+"，收到 "+m.schemaVersion);
            if(m.taskId!=null&&!m.taskId.equals(taskId))return Result.rejected("taskId 与当前任务不一致");
            if(m.stepId!=null&&!m.stepId.equals(stepId))return Result.rejected("stepId 与当前分工不一致");
            if(childId!=null&&m.childId!=null&&!m.childId.equals(childId))return Result.rejected("childId 与当前子任务不一致");
            if(m.attempt!=0&&m.attempt!=attempt)return Result.rejected("attempt 与当前记录不一致");
            m.taskId=taskId;m.stepId=stepId;if(childId!=null)m.childId=childId;m.attempt=attempt;

            if(!ChildArtifactManifest.KINDS.contains(m.kind))return Result.rejected("kind 只能是 "+ChildArtifactManifest.KINDS+"，收到 "+m.kind);
            if(!ChildArtifactManifest.SOURCE_TYPES.contains(m.sourceType))return Result.rejected("sourceType 只能是 "+ChildArtifactManifest.SOURCE_TYPES+"，收到 "+m.sourceType);
            if(!ChildArtifactManifest.STATUSES.contains(m.status))return Result.rejected("status 只能是 "+ChildArtifactManifest.STATUSES+"，收到 "+m.status);
            if(m.truncated&&"complete".equals(m.status))return Result.rejected("已截断的成果不能标为 complete");
            if(m.rowCount<0||m.createdAt<0)return Result.rejected("rowCount / createdAt 不能为负数");
            if(m.queryDigest==null||!m.queryDigest.matches("[0-9a-f]{64}"))return Result.rejected("queryDigest 须为规范化查询条件的 SHA-256（64 位小写十六进制）");
            if(m.sha256==null||!m.sha256.matches("[0-9a-f]{64}"))return Result.rejected("sha256 须为成果文件的 SHA-256（64 位小写十六进制）");
            if(m.artifactPath==null||m.artifactPath.trim().isEmpty())return Result.rejected("缺少 artifactPath");
            Path artifact=locate(root,m.artifactPath);
            if(artifact.equals(manifest))return Result.rejected("artifactPath 指向清单自身");
            String sensitive=sensitiveField(m);
            if(sensitive!=null)return Result.rejected(sensitive);
            if(executionRoot!=null){
                Path allowed=locate(root,executionRoot);
                if(PathsGuard.inside(root.toString(),allowed)&&!PathsGuard.inside(allowed.toString(),artifact))
                    return Result.rejected("成果文件不在本次执行的输出范围内: "+m.artifactPath);
            }
            Set<Path> evidence=new HashSet<Path>();
            for(String p:evidencePaths==null?new ArrayList<String>():evidencePaths)if(p!=null)evidence.add(PathsGuard.resolve(root.toString(),p).toAbsolutePath().normalize());
            if(!evidence.contains(artifact))return Result.rejected("成果文件不在本次子任务的证据范围内: "+m.artifactPath);
            if(!Files.isRegularFile(artifact))return Result.rejected("成果文件不存在: "+m.artifactPath);

            boolean table="table".equals(m.kind);
            if(table&&m.rowCount<1)return Result.rejected("table 成果必须给出不小于 1 的 rowCount");
            if(!table&&m.rowCount!=0)return Result.rejected("非 table 成果的 rowCount 应为 0，收到 "+m.rowCount);
            String actual=actualRows(artifact);
            if(actual.startsWith("!"))return Result.rejected(actual.substring(1));
            if(table&&Long.parseLong(actual)!=m.rowCount)return Result.rejected("rowCount 与文件实际记录数不一致：清单 "+m.rowCount+"，实际 "+actual);
            if(!m.sha256.equals(FileEvidence.digest(artifact)))return Result.rejected("sha256 与成果文件实际内容不一致");
            return Result.ok(m);
        }catch(Exception failed){return Result.rejected("成果清单无法核对: "+failed.getClass().getSimpleName()+": "+failed.getMessage());}
    }

    private static Path locate(Path root,String path)throws Exception{
        Path p=PathsGuard.resolve(root.toString(),path).toAbsolutePath().normalize();
        if(!PathsGuard.inside(root.toString(),p))throw new IllegalArgumentException(path+" 越出任务目录");
        return p;
    }
    private static String sensitiveField(ChildArtifactManifest m){
        String[][] fields={{"sourceLabel",m.sourceLabel},{"siteId",m.siteId},{"artifactPath",m.artifactPath},{"childId",m.childId},{"stepId",m.stepId}};
        for(String[] f:fields)if(f[1]!=null&&(SENSITIVE.matcher(f[1]).find()||SQL_TEXT.matcher(f[1]).find()||URL_QUERY.matcher(f[1]).find()))
            return f[0]+" 含敏感内容或查询正文，清单不采纳";
        return null;
    }

    /** 返回实际记录数的十进制文本；无法核对时返回以 "!" 开头的原因。 */
    static String actualRows(Path artifact)throws Exception{
        String name=artifact.getFileName()==null?"":artifact.getFileName().toString().toLowerCase(Locale.ROOT);
        List<String> lines=new ArrayList<String>();
        for(String line:Files.readAllLines(artifact,StandardCharsets.UTF_8))if(!line.trim().isEmpty())lines.add(line);
        if(name.endsWith(".csv")||name.endsWith(".tsv")){
            if(name.endsWith(".csv")){int rows=csvRecords(lines);return rows<=1?"0":String.valueOf(rows-1);}
            return lines.size()<=1?"0":String.valueOf(lines.size()-1);
        }
        if(name.endsWith(".jsonl")||name.endsWith(".ndjson"))return String.valueOf(lines.size());
        if(name.endsWith(".json")){
            JsonElement element=new JsonParser().parse(String.join("\n",lines));
            if(element!=null&&element.isJsonArray())return String.valueOf(element.getAsJsonArray().size());
            if(element!=null&&element.isJsonObject()){
                String[] keys={"rows","data","items","records","list","results"};
                for(String key:keys){JsonElement v=element.getAsJsonObject().get(key);if(v!=null&&v.isJsonArray())return String.valueOf(v.getAsJsonArray().size());}
            }
            return "!无法核对行数：JSON 顶层不是数组，也不含 rows/data 数组";
        }
        return "!无法核对行数：仅支持 csv/json/jsonl/tsv 文件";
    }
    private static int csvRecords(List<String> lines){
        int records=0;boolean inQuotes=false,field=false;
        for(String line:lines){
            boolean recordStart=!inQuotes&&!field;
            if(recordStart)records++;
            field=false;
            for(int i=0;i<line.length();i++){
                char c=line.charAt(i);
                if(c=='"'){if(inQuotes&&i+1<line.length()&&line.charAt(i+1)=='"'){i++;continue;}inQuotes=!inQuotes;}
                else if(c==','&&!inQuotes)field=false;
                else field=true;
            }
            field=inQuotes;
        }
        return records;
    }
}
