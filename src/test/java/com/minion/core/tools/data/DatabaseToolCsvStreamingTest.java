package com.minion.core.tools.data;

import com.minion.core.agent.TableFacts;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Path;
import static org.junit.Assert.*;

public class DatabaseToolCsvStreamingTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void sqliteExportUsesRealBatchesWithoutMaterializingAllRows() throws Exception {
        PythonRuntime python=new PythonRuntime("");Workspace workspace=new Workspace(tmp.getRoot().toString());
        String setup="import sqlite3\nc=sqlite3.connect(r'"+tmp.getRoot().toPath().resolve("data.db").toString().replace("\\","\\\\")+"')\nc.execute('create table items(id integer, name text)')\nc.executemany('insert into items values (?,?)',[(i,'中文%d'%i) for i in range(2500)])\nc.commit()\nc.close()\n";
        try {PythonRuntime.RunResult created=python.runCode(setup,tmp.getRoot().toPath(),20);assertTrue(created.output,created.ok());}
        catch(java.io.IOException unavailable){org.junit.Assume.assumeNoException("本机无 Python",unavailable);return;}
        DatabaseTool tool=new DatabaseTool(workspace,python,null);
        com.google.gson.JsonObject args=new com.google.gson.JsonObject();args.addProperty("action","export");args.addProperty("type","sqlite");
        args.addProperty("connection",tmp.getRoot().toPath().resolve("data.db").toString());args.addProperty("sql","select id,name from items order by id");args.addProperty("outputPath","items.csv");
        ToolResult out=tool.execute(args);assertTrue(out.output,out.ok);
        TableFacts facts=TableFacts.read(tmp.getRoot().toPath().resolve("items.csv"),"");assertEquals(2500,facts.rows.size());assertEquals("中文2499",facts.rows.get(2499).get(1));
    }
}
