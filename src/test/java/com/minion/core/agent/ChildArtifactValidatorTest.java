package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 子任务成果清单的核对规则：真实文件、任务内范围、哈希、行数、部分/截断，以及查询正文不得进入清单。 */
public class ChildArtifactValidatorTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private Path root,evidence;
    private List<String> paths;
    private String artifactSha;

    private void table(String...rows)throws Exception{
        root=tmp.newFolder("task").toPath();
        StringBuilder csv=new StringBuilder("site,amount\n");
        for(String row:rows)csv.append(row).append('\n');
        evidence=root.resolve("out").resolve("east.csv");Files.createDirectories(evidence.getParent());
        Files.write(evidence,csv.toString().getBytes(StandardCharsets.UTF_8));
        artifactSha=FileEvidence.digest(evidence);
        paths=new ArrayList<String>(Arrays.asList(evidence.toString()));
    }
    private JsonObject manifest(){
        JsonObject m=new JsonObject();
        m.addProperty("schemaVersion",1);m.addProperty("taskId","task-1");m.addProperty("stepId","east");
        m.addProperty("childId","child-7");m.addProperty("kind","table");m.addProperty("attempt",1);
        m.addProperty("siteId","portal-east");m.addProperty("sourceType","site");m.addProperty("sourceLabel","华东订单导出");
        m.addProperty("queryDigest",ChildArtifactValidator.queryDigest("region=华东; month=2026-12"));
        m.addProperty("artifactPath",evidence.toString());m.addProperty("sha256",artifactSha);
        m.addProperty("status","complete");m.addProperty("rowCount",2);m.addProperty("createdAt",1769980800000L);
        m.addProperty("truncated",false);
        return m;
    }
    private String write(JsonObject m)throws Exception{
        Path file=root.resolve("out").resolve("east.manifest.json");
        Files.write(file,m.toString().getBytes(StandardCharsets.UTF_8));
        paths=new ArrayList<String>(Arrays.asList(evidence.toString(),file.toString()));
        return file.toString();
    }
    private ChildArtifactValidator.Result check(JsonObject m,String childId,int attempt)throws Exception{
        String file=write(m);return ChildArtifactValidator.validate(root,"task-1","east",childId,attempt,null,paths,file);
    }
    private ChildArtifactValidator.Result rejected(JsonObject m,String childId,int attempt)throws Exception{
        ChildArtifactValidator.Result r=check(m,childId,attempt);
        assertNull("应被拒绝，实际通过: "+ChildResultPresenter.line(r.manifest,r.problem),r.manifest);
        assertNotNull(r.problem);
        return r;
    }

    @Test public void tableWithRealFileHashAndRowCountIsAccepted()throws Exception{
        table("east,10","east,12");
        ChildArtifactValidator.Result r=check(manifest(),"child-7",1);
        assertTrue(r.problem,r.accepted());
        assertEquals("portal-east",r.manifest.siteId);
        assertEquals(ChildArtifactValidator.queryDigest("region=华东; month=2026-12"),r.manifest.queryDigest);
        assertEquals(1,r.manifest.schemaVersion);
        assertEquals("portal-east · table · 2 行 · complete · child-7/1",ChildResultPresenter.line(r.manifest,null));
    }
    @Test public void identityIsStampedWhenMissingAndMustMatchWhenPresent()throws Exception{
        table("east,10","east,12");
        JsonObject m=manifest();m.remove("childId");m.remove("attempt");m.remove("taskId");
        ChildArtifactValidator.Result r=check(m,"child-9",3);
        assertTrue(r.problem,r.accepted());
        assertEquals("child-9",r.manifest.childId);assertEquals(3,r.manifest.attempt);assertEquals("task-1",r.manifest.taskId);

        JsonObject wrongStep=manifest();wrongStep.addProperty("stepId","west");
        assertTrue(rejected(wrongStep,"child-7",1).problem.contains("stepId"));
        assertTrue(rejected(manifest(),"child-7",2).problem.contains("attempt"));
        assertTrue(rejected(manifest(),"other-child",1).problem.contains("childId"));
    }
    @Test public void schemaAndEnumValuesAreEnforced()throws Exception{
        table("east,10");
        JsonObject bad=manifest();bad.addProperty("schemaVersion",2);
        assertTrue(rejected(bad,"child-7",1).problem.contains("schemaVersion"));
        JsonObject kind=manifest();kind.addProperty("kind","screenshot");
        assertTrue(rejected(kind,"child-7",1).problem.contains("kind"));
        JsonObject source=manifest();source.addProperty("sourceType","database");
        assertTrue(rejected(source,"child-7",1).problem.contains("sourceType"));
        JsonObject status=manifest();status.addProperty("status","done");
        assertTrue(rejected(status,"child-7",1).problem.contains("status"));
        JsonObject typed=manifest();typed.addProperty("rowCount","2");
        assertTrue(rejected(typed,"child-7",1).problem.contains("rowCount"));
    }
    @Test public void sha256MustMatchTheRealFile()throws Exception{
        table("east,10","east,12");
        JsonObject m=manifest();m.addProperty("sha256",FileEvidence.hash("x".getBytes(StandardCharsets.UTF_8)));
        ChildArtifactValidator.Result r=rejected(m,"child-7",1);
        assertTrue(r.problem,r.problem.contains("sha256"));
    }
    @Test public void artifactMustStayInsideTheTaskAndAmongTheEvidence()throws Exception{
        table("east,10","east,12");
        JsonObject m=manifest();m.addProperty("artifactPath",evidence.getParent().resolve("east.csv").toString());
        paths=new ArrayList<String>(Arrays.asList(root.resolve("other.txt").toString()));
        ChildArtifactValidator.Result r=ChildArtifactValidator.validate(root,"task-1","east","child-7",1,null,paths,write(m));
        assertNull("不该被采纳: "+ChildResultPresenter.line(r.manifest,r.problem),r.manifest);assertTrue(r.problem,r.problem.contains("证据范围"));

        Path outside=tmp.newFolder("outside").toPath().resolve("secret.csv");
        Files.write(outside,"a,b\n1,2\n".getBytes(StandardCharsets.UTF_8));
        JsonObject escape=manifest();escape.addProperty("artifactPath",outside.toString());
        r=ChildArtifactValidator.validate(root,"task-1","east","child-7",1,null,Arrays.asList(outside.toString()),write(escape));
        assertNull(r.manifest);assertTrue(r.problem,r.problem.contains("越出任务目录"));

        JsonObject relative=manifest();relative.addProperty("artifactPath","out/east.csv");
        List<String> relativePaths=new ArrayList<String>(Arrays.asList("out/east.csv"));
        assertTrue(ChildArtifactValidator.validate(root,"task-1","east","child-7",1,null,relativePaths,write(relative)).accepted());
    }
    @Test public void isolatedOutputRangeIsEnforcedWhenGiven()throws Exception{
        table("east,10");
        JsonObject m=manifest();
        ChildArtifactValidator.Result r=ChildArtifactValidator.validate(root,"task-1","east","child-7",1,root.resolve("elsewhere").toString(),paths,write(m));
        assertNull(r.manifest);assertTrue(r.problem,r.problem.contains("输出范围"));
    }
    @Test public void rowCountMustEqualTheRecordsActuallyInTheFile()throws Exception{
        table("east,10","east,12","\"a,b\",3");
        JsonObject m=manifest();m.addProperty("rowCount",2);
        assertTrue(rejected(m,"child-7",1).problem.contains("不一致"));
        m.addProperty("rowCount",3);assertTrue(check(m,"child-7",1).accepted());

        JsonObject zero=manifest();zero.addProperty("rowCount",0);
        assertTrue(rejected(zero,"child-7",1).problem.contains("rowCount"));

        JsonObject quoted=manifest();quoted.addProperty("rowCount",2);
        Files.write(evidence,"h\n\"x\ny\",1\nz,2\n".getBytes(StandardCharsets.UTF_8));
        quoted.addProperty("sha256",FileEvidence.digest(evidence));
        assertTrue("引号里的换行不拆行",check(quoted,"child-7",1).accepted());
    }
    @Test public void jsonAndLineJsonRecordsAreCounted()throws Exception{
        root=tmp.newFolder("task").toPath();Files.createDirectories(root.resolve("out"));
        evidence=root.resolve("out").resolve("rows.json");
        Files.write(evidence,"{\"rows\":[{\"a\":1},{\"a\":2},{\"a\":3}]}".getBytes(StandardCharsets.UTF_8));
        JsonObject m=manifest();m.addProperty("rowCount",3);
        m.addProperty("sha256",FileEvidence.digest(evidence));
        ChildArtifactValidator.Result json=check(m,"child-7",1);assertTrue(json.problem,json.accepted());
        m.addProperty("rowCount",4);
        assertTrue(rejected(m,"child-7",1).problem.contains("不一致"));
    }
    @Test public void documentHasNoRowsAndTableNeedsAtLeastOne()throws Exception{
        table("east,10");
        JsonObject doc=manifest();doc.addProperty("kind","document");doc.addProperty("status","complete");doc.addProperty("rowCount",0);
        assertTrue("文档不按行数核对",check(doc,"child-7",1).accepted());
        assertEquals("—",ChildResultPresenter.line(check(doc,"child-7",1).manifest,null).split(" · ")[2]);
        doc.addProperty("rowCount",5);
        assertTrue(rejected(doc,"child-7",1).problem.contains("rowCount"));
        JsonObject emptyTable=manifest();emptyTable.addProperty("rowCount",0);
        assertTrue(rejected(emptyTable,"child-7",1).problem.contains("rowCount"));
    }
    @Test public void truncatedResultsCannotClaimToBeComplete()throws Exception{
        table("east,10","east,12");
        JsonObject m=manifest();m.addProperty("truncated",true);
        assertTrue(rejected(m,"child-7",1).problem.contains("complete"));
        m.addProperty("status","partial");
        ChildArtifactValidator.Result r=check(m,"child-7",1);
        assertTrue(r.problem,r.accepted());
        assertTrue(ChildResultPresenter.line(r.manifest,null).contains("partial（已截断）"));
    }
    @Test public void queryTextAccountsAndUrlSecretsAreRejected()throws Exception{
        table("east,10");
        JsonObject extra=manifest();extra.addProperty("query","select * from orders where account='zhangsan'");
        ChildArtifactValidator.Result r=rejected(extra,"child-7",1);
        assertTrue(r.problem,r.problem.contains("未约定字段"));
        assertFalse("拒绝原因里不复述原文",r.problem.contains("zhangsan"));

        JsonObject sql=manifest();sql.addProperty("sourceLabel","select id from orders where region='华东'");
        assertTrue(rejected(sql,"child-7",1).problem.contains("sourceLabel"));
        JsonObject account=manifest();account.addProperty("sourceLabel","账号 zhangsan 的导出");
        assertTrue(rejected(account,"child-7",1).problem.contains("sourceLabel"));
        JsonObject url=manifest();url.addProperty("sourceLabel","https://portal.example/export?apikey=ABCD1234");
        assertTrue(rejected(url,"child-7",1).problem.contains("sourceLabel"));
        JsonObject digest=manifest();digest.addProperty("queryDigest","region=华东 and password=123456");
        assertTrue(rejected(digest,"child-7",1).problem.contains("queryDigest"));
    }
    @Test public void queryDigestIsAHashAndNormalizationIgnoresSurroundingSpace()throws Exception{
        String a=ChildArtifactValidator.queryDigest("  region=华东; month=2026-12 \n");
        assertEquals(64,a.length());assertTrue(a.matches("[0-9a-f]{64}"));
        assertEquals(a,ChildArtifactValidator.queryDigest("region=华东; month=2026-12"));
        assertNotEquals(a,ChildArtifactValidator.queryDigest("region=华北; month=2026-12"));
        assertFalse(a.contains("华东"));
    }
    @Test public void missingOrBrokenManifestIsReportedNotThrown()throws Exception{
        table("east,10");
        ChildArtifactValidator.Result missing=ChildArtifactValidator.validate(root,"task-1","east","child-7",1,null,paths,root.resolve("none.manifest.json").toString());
        assertNull(missing.manifest);assertNotNull(missing.problem);
        Path broken=root.resolve("out").resolve("broken.manifest.json");
        Files.write(broken,"{not json".getBytes(StandardCharsets.UTF_8));
        ChildArtifactValidator.Result bad=ChildArtifactValidator.validate(root,"task-1","east","child-7",1,null,Arrays.asList(broken.toString()),broken.toString());
        assertNull(bad.manifest);assertTrue(bad.problem,bad.problem.contains("JSON"));
        JsonObject empty=JsonParser.parseString("{}").getAsJsonObject();
        assertTrue(rejected(empty,"child-7",1).problem.contains("schemaVersion"));
        assertEquals("成果清单未采纳：清单为空",ChildResultPresenter.line(null,"清单为空"));
        assertNull(ChildResultPresenter.line(null,null));
    }
}
