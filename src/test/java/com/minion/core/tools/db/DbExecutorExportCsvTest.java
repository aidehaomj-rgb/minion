package com.minion.core.tools.db;

import com.minion.core.agent.TableFacts;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.DbConfig;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class DbExecutorExportCsvTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    static final class Fixture extends DbExecutor {
        final int rows;final AtomicInteger fetchSize=new AtomicInteger();volatile boolean readOnly,failQuery;
        Fixture(Path tmp,int rows){super(tmp);this.rows=rows;}
        @Override protected Connection connect(DataSourceConfig ds,DbType type) {
            return proxy(Connection.class,(method,args)->{
                if("setReadOnly".equals(method)){readOnly=(Boolean)args[0];return null;}
                if("createStatement".equals(method))return statement();return null;
            });
        }
        private Statement statement(){return proxy(Statement.class,(method,args)->{
            if("setFetchSize".equals(method)){fetchSize.set((Integer)args[0]);return null;}
            if("executeQuery".equals(method)){if(failQuery)throw new java.sql.SQLException("injected");return resultSet();}return null;});}
        private ResultSet resultSet(){AtomicInteger current=new AtomicInteger();return proxy(ResultSet.class,(method,args)->{
            if("next".equals(method))return current.incrementAndGet()<=rows;
            if("getObject".equals(method)){int row=current.get();return (Integer)args[0]==1?"中文,\"A\"":Integer.valueOf(row);}
            if("getMetaData".equals(method))return metadata();return null;});}
        private ResultSetMetaData metadata(){return proxy(ResultSetMetaData.class,(method,args)->{
            if("getColumnCount".equals(method))return 2;if("getColumnLabel".equals(method)||"getColumnName".equals(method))return (Integer)args[0]==1?"名称":"序号";return null;});}
    }
    interface Call {Object call(String method,Object[] args)throws Exception;}
    @SuppressWarnings("unchecked") private static <T> T proxy(Class<T> type,Call call){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(p,m,a)->{
        if(m.getName().equals("toString"))return type.getSimpleName();Object result=call.call(m.getName(),a==null?new Object[0]:a);if(result!=null)return result;
        if(m.getReturnType()==boolean.class)return false;if(m.getReturnType()==int.class)return 0;return null;});}
    private static DataSourceConfig ds(){return new DataSourceConfig("test","jdbc:mysql://local/db","u","p");}
    @Test public void exportsUtf8BomCsvWithStreamingFetchAndEscaping() throws Exception {
        Fixture jdbc=new Fixture(tmp.getRoot().toPath(),2);Path out=tmp.getRoot().toPath().resolve("out.csv");
        ToolResult result=jdbc.exportCsv(ds(),DbType.MYSQL,"SELECT * FROM t",out);
        assertTrue(result.output,result.ok);assertTrue(jdbc.readOnly);assertEquals(Integer.MIN_VALUE,jdbc.fetchSize.get());
        byte[] bytes=Files.readAllBytes(out);assertEquals((byte)0xef,bytes[0]);
        TableFacts facts=TableFacts.read(out,"");assertEquals("中文,\"A\"",facts.rows.get(0).get(0));assertEquals("2",facts.rows.get(1).get(1));
        assertTrue(result.output.contains("\"rows\":2"));
    }
    @Test public void rowLimitIsBoundedAndTmpIsRenamed() throws Exception {
        Fixture jdbc=new Fixture(tmp.getRoot().toPath(),4);Path out=tmp.getRoot().toPath().resolve("limited.csv");
        ToolResult result=jdbc.exportCsv(ds(),DbType.MYSQL,"SELECT * FROM t",out,2);
        assertTrue(result.output,result.ok);assertTrue(result.output.contains("truncated\":true"));
        assertEquals(2,TableFacts.read(out,"").rows.size());
        try(java.nio.file.DirectoryStream<Path> files=Files.newDirectoryStream(out.getParent(),"*.tmp")){assertFalse(files.iterator().hasNext());}
        ToolResult capped=new Fixture(tmp.getRoot().toPath(),1).exportCsv(ds(),DbType.MYSQL,"SELECT 1",tmp.getRoot().toPath().resolve("cap.csv"),500000);
        assertTrue(capped.output.contains("rowLimit\":200000"));
        assertFalse(jdbc.exportCsv(ds(),DbType.MYSQL,"DELETE FROM t",out,2).ok);
        Fixture failing=new Fixture(tmp.getRoot().toPath(),1);failing.failQuery=true;
        assertFalse(failing.exportCsv(ds(),DbType.MYSQL,"SELECT 1",tmp.getRoot().toPath().resolve("failed.csv"),2).ok);
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("failed.csv")));
        try(java.nio.file.DirectoryStream<Path> files=Files.newDirectoryStream(tmp.getRoot().toPath(),"*.tmp")){assertFalse(files.iterator().hasNext());}
    }
    @Test public void dbToolOnlyExistingTargetNeedsConfirmationAndMalformedInputFailsClosed() throws Exception {
        Workspace workspace=new Workspace(tmp.getRoot().toString());DbConfig config=new DbConfig();config.add(ds());config.current="test";
        DbTool tool=new DbTool(DbType.MYSQL,config,tmp.getRoot().toPath(),workspace,null);
        com.google.gson.JsonObject args=new com.google.gson.JsonObject();args.addProperty("action","export");args.addProperty("sql","SELECT 1");args.addProperty("outputPath","new.csv");
        assertFalse(tool.isHighRisk(args));Files.write(tmp.getRoot().toPath().resolve("new.csv"),new byte[0]);assertTrue(tool.isHighRisk(args));
        com.google.gson.JsonArray one=new com.google.gson.JsonArray();one.add("export");args.add("action",one);assertTrue(tool.isHighRisk(args));
        ToolResult invalid=tool.execute(args);assertFalse(invalid.ok);assertTrue(invalid.noSideEffect);
        tool.close();
    }
}
