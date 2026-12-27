package com.minion.core.tools.data;

import com.minion.core.tools.ToolArguments;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.db.SqlGuard;
import com.minion.core.tools.python.PythonRuntime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

/** Python 标准库 sqlite3 驱动，无额外 JDBC/联网依赖。 */
public class SqliteTool implements Tool {
    /** 回执 JSON 不转义 HTML 字符、两格缩进，和 helper 输出的行数组同一风格 */
    private static final Gson RECEIPT_GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private final Workspace workspace; private final PythonRuntime python;
    public SqliteTool(Workspace workspace, PythonRuntime python) { this.workspace=workspace; this.python=python; }
    @Override public String name() { return "SQLite"; }
    @Override public String description() { return "工作区SQLite：schema 查看结构，query 单条只读 SQL，传withReceipt=true另返回returnedRows/truncated/schemaHash/sqlHash等真值回执；execute 执行建表/增删改（需确认）；PRAGMA 请勿用于 query"; }
    @Override public JsonObject schema() {
        return SchemaGenerator.objectSchema("SQLite 数据库工具",
                new String[]{"action","database","sql","limit"}, new String[]{"action","database"});
    }
    @Override public boolean isHighRisk(JsonObject args) { return "execute".equalsIgnoreCase(text(args,"action")); }
    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action=text(args,"action").toLowerCase(Locale.ROOT), raw=text(args,"database");
        if(!"schema".equals(action)&&!"query".equals(action)&&!"execute".equals(action))return ToolResult.error("action 仅支持 schema/query/execute");
        String sql=text(args,"sql");
        if("query".equals(action)){
            String reason=SqlGuard.check(sql);
            if(reason!=null)return ToolResult.error(reason);
        }
        Path db=PathsGuard.resolve(workspace.cwd().toString(),raw).toAbsolutePath().normalize();
        ToolResult guard=PathsGuard.errorIfOutside(workspace.workDir(),db); if(guard!=null)return guard;
        if (!"execute".equals(action) && !Files.isRegularFile(db)) return ToolResult.error("数据库不存在: "+db);
        int limit=Math.max(1,Math.min(integer(args,"limit",200),1000));
        boolean withReceipt="query".equals(action)&&ToolArguments.bool(args,"withReceipt",false);
        Path helper=writeHelper();
        Path sqlFile=writeSqlFile(sql);
        try {
            PythonRuntime.RunResult r=python.runFile(helper, Arrays.asList(action,db.toString(),sqlFile.toString(),String.valueOf(limit),withReceipt?"1":"0"),workspace.cwd(),120);
            String out=r.output==null?"":r.output.trim();
            if(!r.ok())return ToolResult.error("SQLite 执行失败\n"+out);
            return withReceipt?receipt(out,sql,raw,db,limit):ToolResult.success(out.isEmpty()?"完成":out);
        } finally { Files.deleteIfExists(sqlFile); Files.deleteIfExists(helper); }
    }
    /** withReceipt=true：行、列和 schemaHash 由 helper 算好送回，这里补上只有 Java 侧拿得到的 sqlHash、database、capturedAt。
     *  helper 的输出不是一份完整的回执 JSON（比如超过运行时的输出上限被截断）时不发回执。 */
    private ToolResult receipt(String out, String sql, String raw, Path db, int limit) {
        JsonObject inner = null;
        try {
            inner = JsonParser.parseString(out).getAsJsonObject();
        } catch (RuntimeException notJson) {
            inner = null;
        }
        boolean sound = false;
        if (inner != null) {
            try {
                sound = inner.get("rows").isJsonArray() && inner.get("columns").isJsonArray()
                        && inner.get("truncated").getAsJsonPrimitive().isBoolean()
                        && inner.get("schemaHash").getAsString().matches("[0-9a-f]{64}");
            } catch (RuntimeException missing) {
                sound = false;
            }
        }
        if (!sound) {
            return ToolResult.error("SQLite 回执不完整，本次结果不可信（helper 的输出不是一份完整的回执 JSON，多半是超过了输出上限；"
                    + "可调小 limit、少选几列或截短字段）。开头：\n" + (out.length() > 300 ? out.substring(0, 300) + "…" : out));
        }
        JsonObject receipt = new JsonObject();
        receipt.add("rows", inner.get("rows"));
        receipt.addProperty("returnedRows", inner.getAsJsonArray("rows").size());
        receipt.add("truncated", inner.get("truncated"));
        receipt.addProperty("limit", limit);
        receipt.add("columns", inner.get("columns"));
        receipt.addProperty("sqlHash", sha256(sql.trim()));
        receipt.add("schemaHash", inner.get("schemaHash"));
        receipt.addProperty("database", workspaceRelative(db, raw));
        receipt.addProperty("capturedAt", System.currentTimeMillis());
        return ToolResult.success(RECEIPT_GSON.toJson(receipt));
    }

    /** 回执里的 database：库在工作区里的相对路径（分隔符统一成 /）；词法上不在工作区根目录之下时按调用方给的原文 */
    private String workspaceRelative(Path db, String raw) {
        try {
            Path root = Paths.get(workspace.workDir()).toAbsolutePath().normalize();
            Path relative = root.relativize(db);
            if (!relative.startsWith("..") && !relative.toString().isEmpty()) return relative.toString().replace('\\', '/');
        } catch (IllegalArgumentException differentRoots) {
            // 盘符不同之类的，relativize 不了：按调用方给的原文记
        }
        return raw;
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
    private Path writeHelper() throws Exception {
        Path dir=workspace.cwd().resolve(".minion").resolve("tmp"); Files.createDirectories(dir);
        Path p=Files.createTempFile(dir,"sqlite-",".py"); Files.write(p,SCRIPT.getBytes(java.nio.charset.StandardCharsets.UTF_8)); return p;
    }
    private Path writeSqlFile(String sql) throws Exception {
        Path dir=workspace.cwd().resolve(".minion").resolve("tmp"); Files.createDirectories(dir);
        Path p=Files.createTempFile(dir,"sqlite-", ".sql");
        Files.write(p,(sql==null?"":sql).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return p;
    }
    /** 脚本里原有各条语句的行号和原文都不随回执挪动：SQL 出错时回溯里的行号和回显的源码行属于默认输出的一部分。
     *  带回执的查询在 finally 之后另起一段，自己以只读方式重连。 */
    private static final String SCRIPT=
            "import sys,sqlite3,json,pathlib,hashlib\naction,path,sql_file,limit=sys.argv[1],sys.argv[2],sys.argv[3],int(sys.argv[4])\n"
          + "with open(sql_file,encoding='utf-8') as sql_handle: sql=sql_handle.read()\n"
          + "read_only=action in ('schema','query');with_receipt=action=='query' and len(sys.argv)>5 and sys.argv[5]=='1'\n"
          + "con=sqlite3.connect(pathlib.Path(path).resolve().as_uri()+'?mode=ro' if read_only else path,uri=read_only)\ncon.row_factory=sqlite3.Row\n"
          + "try:\n"
          + " if action=='schema':\n"
          + "  rows=con.execute(\"select type,name,tbl_name,sql from sqlite_master where type in ('table','view','index') order by type,name\").fetchall()\n"
          + "  print('\\n\\n'.join('%s %s\\n%s'%(r['type'],r['name'],r['sql'] or '') for r in rows))\n"
          + " elif action=='query' and not with_receipt:\n"
          + "  con.execute('PRAGMA query_only=ON'); cur=con.execute(sql); rows=cur.fetchmany(limit); print(json.dumps([dict(r) for r in rows],ensure_ascii=False,indent=2,default=str))\n"
          + " elif action=='execute':\n"
          + "  before=con.total_changes; con.executescript(sql); con.commit(); print('执行成功，变更行数: %d'%(con.total_changes-before))\n"
          + " elif action!='query': raise ValueError('action 仅支持 schema/query/execute')\n"
          + "finally:\n con.close()\n"
          + "if with_receipt:\n"
          + " con=sqlite3.connect(pathlib.Path(path).resolve().as_uri()+'?mode=ro',uri=True)\n con.row_factory=sqlite3.Row\n"
          + " try:\n"
          + "  con.execute('PRAGMA query_only=ON'); cur=con.execute(sql); rows=cur.fetchmany(limit+1); truncated=len(rows)>limit; rows=rows[:limit]\n"
          + "  print(json.dumps({'rows':[dict(r) for r in rows],'returnedRows':len(rows),'truncated':truncated,'limit':limit,'columns':[d[0] for d in (cur.description or [])],'schemaHash':hashlib.sha256('\\n'.join((r[3] or '') for r in con.execute(\"select type,name,tbl_name,sql from sqlite_master where sql is not null order by type,name\").fetchall()).encode('utf-8')).hexdigest()},ensure_ascii=False,indent=2,default=str))\n"
          + " finally:\n  con.close()\n";
    private static String text(JsonObject o,String k){return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";}
    private static String arg(String value){return value==null||value.isEmpty()?"__MINION_EMPTY__":value;}
    private static int integer(JsonObject o,String k,int d){return ToolArguments.integer(o,k,d);}
}
