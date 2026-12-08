package com.minion.core.tools.dev;

import com.google.gson.*;
import com.minion.core.tools.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class CodeIndexToolTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Path write(String path,String source)throws Exception{
        Path p=tmp.getRoot().toPath().resolve(path);Files.createDirectories(p.getParent());
        Files.write(p,source.getBytes("UTF-8"));return p;
    }
    private CodeIndexTool tool(){return new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath()));}
    private JsonObject args(String action,String symbol){
        JsonObject o=new JsonObject();o.addProperty("action",action);if(symbol!=null)o.addProperty("symbol",symbol);return o;
    }
    private JsonObject run(CodeIndexTool tool,JsonObject args)throws Exception{
        ToolResult result=tool.execute(args);assertTrue(result.output,result.ok);return new JsonParser().parse(result.output).getAsJsonObject();
    }
    private JsonArray hits(JsonObject o){return o.getAsJsonArray("results");}
    private boolean contains(JsonArray hits,String name,String kind){
        for(JsonElement e:hits){JsonObject h=e.getAsJsonObject();if(name.equals(h.get("symbol").getAsString())&&kind.equals(h.get("kind").getAsString()))return true;}return false;
    }
    @Test public void multilingualDefinitionsAndChinesePaths()throws Exception{
        write("中文目录/类.java","class 服务 {\n public void 执行() {}\n}\n");
        write("中文目录/a.py","class Worker:\n    def work(self):\n        return work()\n");
        write("中文目录/a.js","export function launch() {}\nconst task = () => launch();\n");
        write("中文目录/a.ts","interface Shape {}\ntype Alias = Shape;\nlet factory = () => launch();\n");
        JsonArray h=hits(run(tool(),args("symbols",null)));
        for(String s:new String[]{"服务","执行","Worker","work","launch","task","Shape","Alias","factory"})assertTrue(s,contains(h,s,"definition"));
        for(JsonElement e:h){JsonObject x=e.getAsJsonObject();assertTrue(x.get("line").getAsInt()>0);assertEquals(64,x.get("sha256").getAsString().length());assertTrue(x.has("snippet"));}
    }
    @Test public void literalReferencesExcludeCommentsStringsAndDefinitions()throws Exception{
        write("a.js","function foo() {}\nfoo(); foobar();\n// foo()\nconst s = 'foo()'; /* foo */\n");
        JsonObject r=run(tool(),args("references","foo"));assertEquals(1,hits(r).size());
        assertEquals(2,hits(r).get(0).getAsJsonObject().get("line").getAsInt());
        assertEquals(2,hits(run(tool(),args("impact","foo"))).size());
        for(String bad:new String[]{".*","foo|bar","foo()","x/y",""})assertFalse(tool().execute(args("references",bad)).ok);
    }
    @Test public void noStaleCacheEvenSameSizeAndMtimeThenDelete()throws Exception{
        Path p=write("a.py","def old(): pass\nold()\n");FileTime stamp=Files.getLastModifiedTime(p);CodeIndexTool t=tool();
        JsonObject before=run(t,args("symbols","old"));assertEquals(1,hits(before).size());
        Files.write(p,"def new(): pass\nnew()\n".getBytes("UTF-8"));Files.setLastModifiedTime(p,stamp);
        assertEquals(0,hits(run(t,args("impact","old"))).size());
        JsonObject after=run(t,args("symbols","new"));assertEquals(1,hits(after).size());
        assertNotEquals(hits(before).get(0).getAsJsonObject().get("sha256"),hits(after).get(0).getAsJsonObject().get("sha256"));
        Files.delete(p);assertEquals(0,hits(run(t,args("symbols",null))).size());
    }
    @Test public void rejectsOutsideAndRechecksWorkspace()throws Exception{
        Path external=Files.createTempDirectory("code-index-outside");
        try{
            JsonObject a=args("symbols",null);a.addProperty("path",external.toString());assertFalse(tool().execute(a).ok);
            a.addProperty("path","../");assertFalse(tool().execute(a).ok);
            Workspace w=new Workspace(tmp.getRoot().getAbsolutePath());CodeIndexTool t=new CodeIndexTool(w);
            write("local.py","def local(): pass");assertEquals(1,hits(run(t,args("symbols",null))).size());
            w.setWorkDir(external.toString());assertEquals(0,hits(run(t,args("symbols",null))).size());
        }finally{Files.delete(external);}
    }
    @Test public void skippedDirectoriesCannotBeExplicitlySelected()throws Exception{
        for(String s:new String[]{".git",".minion","target","node_modules","venv",".venv"})write(s+"/a.py","def hidden(): pass");
        assertEquals(0,hits(run(tool(),args("symbols",null))).size());
        JsonObject a=args("symbols",null);a.addProperty("path","target/a.py");assertEquals(0,hits(run(tool(),a)).size());
    }
    @Test public void resultAndFileAndByteBudgetsReportTruncation()throws Exception{
        write("a.py","def foo(): pass\nfoo()\nfoo()\n");write("b.py","foo()\n");
        JsonObject a=args("impact","foo");a.addProperty("max_results",1);
        JsonObject r=run(tool(),a);assertTrue(r.get("truncated").getAsBoolean());assertEquals(1,hits(r).size());assertFalse(r.get("complete").getAsBoolean());
        a=args("symbols",null);a.addProperty("max_files",1);assertTrue(run(tool(),a).get("truncated").getAsBoolean());
        a=args("symbols",null);a.addProperty("max_bytes",2);r=run(tool(),a);assertTrue(r.get("truncated").getAsBoolean());assertTrue(r.get("bytes_read").getAsInt()<=2);
        a=args("symbols",null);a.addProperty("max_file_bytes",2);assertTrue(run(tool(),a).get("truncated").getAsBoolean());
        a=args("symbols",null);a.addProperty("max_entries",1);assertTrue(run(tool(),a).get("truncated").getAsBoolean());
    }
    @Test public void cancellationBeforeAndDuringScanAndInterruptPreserved()throws Exception{
        write("a.py","def foo(): pass\nfoo()\n");
        CodeIndexTool t=new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath()),()->true);
        JsonObject r=run(t,args("symbols",null));assertTrue(r.get("cancelled").getAsBoolean());assertEquals(0,hits(r).size());
        AtomicInteger polls=new AtomicInteger();t=new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath()),()->polls.incrementAndGet()>4);
        assertTrue(run(t,args("impact","foo")).get("cancelled").getAsBoolean());
        Thread.currentThread().interrupt();
        try{assertTrue(run(tool(),args("symbols",null)).get("cancelled").getAsBoolean());assertTrue(Thread.currentThread().isInterrupted());}
        finally{Thread.interrupted();}
    }
    @Test public void symlinkEscapeWhenSupported()throws Exception{
        Path external=Files.createTempDirectory("code-index-link");Path link=tmp.getRoot().toPath().resolve("linked");
        try{
            Files.write(external.resolve("secret.py"),"def secret(): pass".getBytes("UTF-8"));
            try{Files.createSymbolicLink(link,external);}catch(Exception e){Assume.assumeNoException(e);}
            assertEquals(0,hits(run(tool(),args("symbols",null))).size());
            JsonObject a=args("symbols",null);a.addProperty("path",link.resolve("secret.py").toString());assertFalse(tool().execute(a).ok);
        }finally{Files.deleteIfExists(link);Files.deleteIfExists(external.resolve("secret.py"));Files.deleteIfExists(external);}
    }
    @Test public void cwdRelativeAndSingleFileAndLargeSnippet()throws Exception{
        write("子目录/a.py","def foo(): pass\n"+new String(new char[2000]).replace('\0',' ') + "foo()\n");
        Workspace w=new Workspace(tmp.getRoot().getAbsolutePath());w.cd("子目录");CodeIndexTool t=new CodeIndexTool(w);
        JsonObject a=args("references","foo");a.addProperty("path","a.py");JsonObject r=run(t,a);
        assertEquals(1,hits(r).size());assertTrue(hits(r).get(0).getAsJsonObject().get("snippet").getAsString().length()<300);
        assertTrue(hits(r).get(0).getAsJsonObject().get("file").getAsString().contains("子目录/"));
    }

    // ==================== W15：编码探测、目录校验继承、单文件符号缓存 ====================

    private static int count(JsonArray hits,String name){
        int n=0;for(JsonElement e:hits)if(name.equals(e.getAsJsonObject().get("symbol").getAsString()))n++;return n;
    }
    private static JsonObject hitFor(JsonArray hits,String name){
        for(JsonElement e:hits)if(name.equals(e.getAsJsonObject().get("symbol").getAsString()))return e.getAsJsonObject();
        return null;
    }
    private static boolean holds(CodeIndexTool tool,String suffix){
        for(String path:tool.cachedPaths())if(path.replace('\\','/').endsWith(suffix))return true;return false;
    }

    /** 开发说明点名的 W15 验收项：内网 GBK 老代码里的中文标识符照样认得出 */
    @Test public void gbkEncodedJavaAndPythonFilesAreIndexed()throws Exception{
        Path javaFile=tmp.getRoot().toPath().resolve("老代码/服务.java");Files.createDirectories(javaFile.getParent());
        byte[] javaBytes="class 服务 {\n    public void 执行() {}\n}\n".getBytes("GBK");
        Files.write(javaFile,javaBytes);
        byte[] pyBytes="class 工人:\n    def 干活(self):\n        return 干活()\n".getBytes("GBK");
        Files.write(tmp.getRoot().toPath().resolve("老代码/工人.py"),pyBytes);
        assertEquals("测试前提：这些字节不是合法的 UTF-8，要走 GBK",TextFiles.GBK,TextFiles.decode(javaBytes).charset);
        CodeIndexTool tool=tool();
        JsonArray h=hits(run(tool,args("symbols",null)));
        for(String s:new String[]{"服务","执行","工人","干活"})assertTrue(s,contains(h,s,"definition"));
        assertEquals("摘要按文件的原始字节算，不是解码后的文字",CodeIndexTool.sha256(javaBytes),hitFor(h,"服务").get("sha256").getAsString());
        assertEquals(CodeIndexTool.sha256(pyBytes),hitFor(h,"工人").get("sha256").getAsString());
        JsonArray refs=hits(run(tool,args("references","干活")));
        assertEquals("引用照样认得出",1,refs.size());
        assertEquals("行号按解码后的文字算",3,refs.get(0).getAsJsonObject().get("line").getAsInt());
        assertEquals(16,refs.get(0).getAsJsonObject().get("column").getAsInt());
        assertTrue(refs.get(0).getAsJsonObject().get("snippet").getAsString().contains("return 干活()"));
        assertTrue(run(tool,args("symbols",null)).get("notice").getAsString(),run(tool,args("symbols",null)).get("notice").getAsString().contains("GBK"));
    }

    @Test public void utf16FilesWithABomAreIndexedInsteadOfBeingSkippedAsBinary()throws Exception{
        String body="class 服务 {\n    void 执行() {}\n}\n";
        Files.write(tmp.getRoot().toPath().resolve("Le.java"),("\uFEFF"+body).getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
        Files.write(tmp.getRoot().toPath().resolve("Be.java"),("\uFEFF"+body).getBytes(java.nio.charset.StandardCharsets.UTF_16BE));
        Files.write(tmp.getRoot().toPath().resolve("bin.py"),new byte[]{'x',0,'y','\n'});
        Files.write(tmp.getRoot().toPath().resolve("broken.java"),new byte[]{(byte)0xFF,(byte)0xFE,'a',(byte)0xD8});
        JsonArray h=hits(run(tool(),args("symbols",null)));
        assertEquals("小端、大端各认出一处；NUL 字节不算二进制",2,count(h,"服务"));
        assertEquals(2,count(h,"执行"));
        assertEquals("带 NUL 字节的照旧当二进制跳过；UTF-16 写坏了也不进",0,count(h,"x"));
        assertFalse(CodeIndexTool.binary(("\uFEFF"+body).getBytes(java.nio.charset.StandardCharsets.UTF_16LE)));
        assertTrue(CodeIndexTool.binary("x\0y".getBytes("UTF-8")));
        assertNull(CodeIndexTool.decode(new byte[]{(byte)0xFF,(byte)0xFE,'a',(byte)0xD8}));
        assertNull("UTF-32 的 BOM（与 UTF-16LE 同头）不当 UTF-16",CodeIndexTool.utf16Bom(new byte[]{(byte)0xFF,(byte)0xFE,0,0,'a'}));
        assertEquals("不带 BOM 的 UTF-16 里有 NUL 字节：按二进制跳过",null,CodeIndexTool.decode(body.getBytes(java.nio.charset.StandardCharsets.UTF_16LE)));
    }

    /** 两种编码都解不了的文件（Latin-1 存的源码之类）：按以前的办法硬解，不能让一个文件把整次扫描带崩 */
    @Test public void aFileThatIsNeitherUtf8NorGbkDoesNotAbortTheScan()throws Exception{
        write("ok.py","def fine(): pass\n");
        byte[] latin=new byte[]{'x',' ','=',' ','\'','c','a','f',(byte)0xE9,'\'','\n','y',' ','=',' ','1','\n'};
        Files.write(tmp.getRoot().toPath().resolve("latin.py"),latin);
        boolean neither=true;
        try{TextFiles.decode(latin);neither=false;}catch(IllegalStateException expected){ }
        assertTrue("测试前提：这些字节既不是合法的 UTF-8，也不是合法的 GBK",neither);
        JsonObject result=run(tool(),args("symbols",null));
        assertTrue(result.toString(),result.get("complete").getAsBoolean());
        assertTrue(contains(hits(result),"fine","definition"));
        assertTrue("硬解出来的标识符照样算",contains(hits(result),"x","definition")&&contains(hits(result),"y","definition"));
    }

    /** 开发说明：增量缓存单文件符号结果。内容没变的文件不再做掩码和正则，只重新读一遍字节核对摘要 */
    @Test public void unchangedFilesReuseTheirParsedSymbolsAndChangedOnesAreAnalysedAgain()throws Exception{
        write("a.py","def foo(): pass\nfoo()\n");write("b.py","def bar(): pass\n");
        CodeIndexTool tool=tool();
        int analysed=CodeIndexTool.ANALYSED.get(),reused=CodeIndexTool.REUSED.get();
        JsonArray symbols=hits(run(tool,args("symbols",null)));
        assertEquals(2,symbols.size());
        assertEquals("头一回见到这两个文件：各分析一次",analysed+2,CodeIndexTool.ANALYSED.get());
        assertEquals(reused,CodeIndexTool.REUSED.get());
        assertEquals("内容没变：再来一遍结果一字不差",symbols,run(tool,args("symbols",null)).get("results"));
        assertEquals(analysed+2,CodeIndexTool.ANALYSED.get());
        assertEquals("这两个文件都是从缓存里拿的",reused+2,CodeIndexTool.REUSED.get());
        assertEquals(1,hits(run(tool,args("references","foo"))).size());
        assertEquals(analysed+2,CodeIndexTool.ANALYSED.get());
        assertEquals(2,hits(run(tool,args("impact","foo"))).size());
        Files.write(tmp.getRoot().toPath().resolve("b.py"),"def baz(): pass\n".getBytes("UTF-8"));
        assertTrue(contains(hits(run(tool,args("symbols",null))),"baz","definition"));
        assertEquals("只重新分析改过的那一个",analysed+3,CodeIndexTool.ANALYSED.get());
        assertEquals(2,tool.cachedFiles());
        assertTrue(tool.cachedChars()>0);
    }

    @Test public void theSymbolCacheKeepsWithinItsFileAndCharacterLimits()throws Exception{
        for(int i=0;i<5;i++)write("d"+i+"/a.py","def f"+i+"(): pass\nf"+i+"()\n");
        Workspace w=new Workspace(tmp.getRoot().getAbsolutePath());
        CodeIndexTool few=new CodeIndexTool(w,()->false,2,1000);
        assertEquals("结果不受缓存上限影响",5,hits(run(few,args("symbols",null))).size());
        assertEquals("按文件数封顶",2,few.cachedFiles());
        assertFalse(holds(few,"/d2/a.py"));assertTrue("留下的是最近用过的",holds(few,"/d3/a.py")&&holds(few,"/d4/a.py"));
        int analysed=CodeIndexTool.ANALYSED.get(),reused=CodeIndexTool.REUSED.get();
        JsonObject one=args("symbols",null);one.addProperty("path","d4");run(few,one);
        assertEquals("还在缓存里的：不重新分析",analysed,CodeIndexTool.ANALYSED.get());
        assertEquals(reused+1,CodeIndexTool.REUSED.get());
        one=args("symbols",null);one.addProperty("path","d0");run(few,one);
        assertEquals("被挤出去过的：重新分析",analysed+1,CodeIndexTool.ANALYSED.get());
        assertEquals(2,few.cachedFiles());
        assertFalse("腾位置时挤掉的是最久没用的 d3",holds(few,"/d3/a.py"));
        assertTrue(holds(few,"/d4/a.py")&&holds(few,"/d0/a.py"));

        CodeIndexTool tiny=new CodeIndexTool(w,()->false,1000,40);
        run(tiny,args("symbols",null));
        assertEquals("每个文件 31 个字符（正文 20 + 标识符 11）：40 的上限只放得下最后一个",1,tiny.cachedFiles());
        assertEquals(31,tiny.cachedChars());
        assertTrue(holds(tiny,"/d4/a.py"));
        write("big/a.py","def "+new String(new char[80]).replace('\0','x')+"(): pass\n");
        one=args("symbols",null);one.addProperty("path","big");
        assertEquals(1,hits(run(tiny,one)).size());
        assertEquals("一个文件就超过上限：照样出结果，只是不留在缓存里",0,tiny.cachedFiles());
    }

    /** 淘汰的是最久没用的，不是最早放进去的 */
    @Test public void theLeastRecentlyUsedEntryIsDroppedNotTheOldestOne()throws Exception{
        write("a/a.py","def a(): pass\n");write("b/b.py","def b(): pass\n");
        CodeIndexTool tool=new CodeIndexTool(new Workspace(tmp.getRoot().getAbsolutePath()),()->false,2,1000);
        run(tool,args("symbols",null));
        JsonObject one=args("symbols",null);one.addProperty("path","a");run(tool,one);   // 最早放进去的那个刚被用过
        write("c/c.py","def c(): pass\n");
        one=args("symbols",null);one.addProperty("path","c");run(tool,one);
        assertEquals(2,tool.cachedFiles());
        assertTrue("刚用过的还在",holds(tool,"/a/a.py"));
        assertFalse("最久没用的那个出去",holds(tool,"/b/b.py"));
        assertTrue(holds(tool,"/c/c.py"));
    }

    @Test public void directoriesAreValidatedOncePerScanAndTheirFilesInheritTheVerdict()throws Exception{
        write("src/a.py","def a(): pass\n");write("src/b.py","def b(): pass\n");write("src/deep/c.py","def c(): pass\n");
        write("d.py","def d(): pass\n");write("target/x.py","def hidden(): pass\n");
        CodeIndexTool tool=tool();
        int checks=CodeIndexTool.PATH_CHECKS.get();
        assertEquals(4,hits(run(tool,args("symbols",null))).size());
        assertEquals("完整校验只按目录做：起点、src、src/deep、target 各一次；文件继承所在目录的结论",4,CodeIndexTool.PATH_CHECKS.get()-checks);
        checks=CodeIndexTool.PATH_CHECKS.get();
        assertEquals(4,hits(run(tool,args("symbols",null))).size());
        assertEquals("下一次调用照旧把每个目录校验一遍（目录结论不跨调用记）",4,CodeIndexTool.PATH_CHECKS.get()-checks);
        JsonObject one=args("symbols",null);one.addProperty("path","src/a.py");checks=CodeIndexTool.PATH_CHECKS.get();
        assertEquals(1,hits(run(tool,one)).size());
        assertEquals("单独选中的文件没有父目录可继承：自己做完整校验",checks+1,CodeIndexTool.PATH_CHECKS.get());
        one=args("symbols",null);one.addProperty("path","target");
        assertEquals("跳过名单里的目录单独选它也不进去",0,hits(run(tool,one)).size());
    }
}
