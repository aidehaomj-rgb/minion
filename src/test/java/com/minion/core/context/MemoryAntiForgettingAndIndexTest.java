package com.minion.core.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class MemoryAntiForgettingAndIndexTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void everyMutationSynchronizesProjectAndGlobalResidentIndexes() throws Exception {
        Path project=tmp.newFolder("project").toPath(),app=tmp.newFolder("app").toPath();
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry entry=store.remember("project","周报先给结论","用户明确要求");
        Path index=project.resolve(".minion/memory/MEMORY.md");
        assertFalse(Files.exists(index));
        store.setVerified(entry.id,true);
        assertTrue("核验后应立即生成项目常驻索引",Files.isRegularFile(index));
        assertTrue(new String(Files.readAllBytes(index),StandardCharsets.UTF_8).contains("周报先给结论"));
        store.edit(entry.id,"周报必须先给结论","用户明确更正");
        assertFalse(Files.exists(index));
        store.setVerified(entry.id,true);
        store.forget(entry.id);
        assertFalse(Files.exists(index));

        ProjectMemoryStore global=ProjectMemoryStore.global(app);
        ProjectMemoryStore.Entry profile=global.remember("user","我偏好简洁回答","用户明确要求直录");
        global.setVerified(profile.id,true);
        Path globalIndex=app.resolve(".minion/memory/GLOBAL_MEMORY.md");
        assertTrue(Files.isRegularFile(globalIndex));
        assertTrue(MemoryIndex.loadGlobalBounded(app).contains("简洁回答"));
        global.setVerified(profile.id,false);
        assertFalse(Files.exists(globalIndex));
    }

    @Test public void pinAndImportanceOrderIndexWithoutChangingLegacyVerificationHash() throws Exception {
        Path project=tmp.newFolder("ordered").toPath();ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry normal=verified(store,"project","普通项目约定");
        ProjectMemoryStore.Entry high=verified(store,"project","高权项目约定");
        ProjectMemoryStore.Entry pinned=verified(store,"feedback","置顶用户纠正");
        store.setImportance(high.id,"high");store.setPinned(pinned.id,true);
        String hash=store.read(pinned.id).verificationHash;
        store.setTopic(pinned.id,"回答风格");store.setImportance(pinned.id,"normal");
        assertTrue(store.read(pinned.id).verified);assertEquals(hash,store.read(pinned.id).verificationHash);
        String index=new String(Files.readAllBytes(project.resolve(".minion/memory/MEMORY.md")),StandardCharsets.UTF_8);
        assertTrue(index.indexOf("置顶用户纠正")<index.indexOf("高权项目约定"));
        assertTrue(index.indexOf("高权项目约定")<index.indexOf("普通项目约定"));
    }

    @Test public void globalRendererHasIndependentLineAndUtf8ByteBounds() {
        List<String> lines=new ArrayList<String>();for(int i=0;i<100;i++)lines.add(MemoryIndex.line("user","p","偏好"+i));
        StringBuilder warning=new StringBuilder();String text=MemoryIndex.renderGlobal(lines,warning);
        assertTrue(text.getBytes(StandardCharsets.UTF_8).length<=MemoryIndex.GLOBAL_MAX_BYTES);
        assertTrue(text.split("\n",-1).length<=MemoryIndex.GLOBAL_MAX_LINES+3);
        assertTrue(warning.length()>0);
    }

    @Test public void relaxedNumericMatchKeepsGenericMemoryEligibleForDatedQuestions() throws Exception {
        ProjectMemoryStore store=new ProjectMemoryStore(tmp.newFolder("dated").toPath());
        verified(store,"project","周报固定先给结论再列依据");
        assertEquals(1,store.search("2026年12月的周报应该怎么写",5).size());
    }

    @Test public void dreamThresholdsAndRememberWordingAreReduced() throws Exception {
        assertEquals(3,MemoryConsolidator.MIN_SESSIONS);assertEquals(2,AutoDreamExtractor.MIN_USER_MESSAGES);
        ProjectMemoryStore store=new ProjectMemoryStore(tmp.newFolder("candidate").toPath());store.setAutoExtractEnabled(true);
        ProjectMemoryStore.Entry candidate=store.proposeFromUser("你记住以后都先给结论","s1");
        assertNotNull(candidate);assertFalse(candidate.verified);
    }

    @Test public void indexCacheIsInvalidatedForSameMtimeAndSizeRewrite() throws Exception {
        Path project=tmp.newFolder("cache").toPath();ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry entry=verified(store,"project","约定甲");
        Path index=project.resolve(".minion/memory/MEMORY.md");
        assertTrue(MemoryIndex.loadBounded(project).contains("约定甲"));
        long modified=Files.getLastModifiedTime(index).toMillis(),size=Files.size(index);
        store.edit(entry.id,"约定乙","用户明确更正");store.setVerified(entry.id,true);
        assertEquals(size,Files.size(index));
        Files.setLastModifiedTime(index,java.nio.file.attribute.FileTime.fromMillis(modified));
        assertTrue("同 mtime+size 也不得返回旧缓存",MemoryIndex.loadBounded(project).contains("约定乙"));
        store.setVerified(entry.id,false);assertEquals("",MemoryIndex.loadBounded(project));
    }

    @Test public void residentIdsComeOnlyFromActuallyRenderedLines() {
        List<String> lines=new ArrayList<String>();String last="";
        for(int i=0;i<70;i++){
            last=String.format("%08x-0000-0000-0000-000000000000",i);
            lines.add(MemoryIndex.line("user",".minion/memory/global-entries/"+last+".md","偏好"+i));
        }
        String rendered=MemoryIndex.renderGlobal(lines,new StringBuilder());
        assertEquals(60,MemoryIndex.ids(rendered).size());
        assertFalse(MemoryIndex.ids(rendered).contains(last));
    }

    @Test public void topicParticipatesInRecallAndPassesSafetyGuard() throws Exception {
        ProjectMemoryStore store=new ProjectMemoryStore(tmp.newFolder("topic").toPath());
        ProjectMemoryStore.Entry entry=verified(store,"project","部署前需要备份");store.setTopic(entry.id,"审计主题");
        assertEquals(entry.id,store.search("审计主题",5).get(0).id);
        try{store.setTopic(entry.id,"token=real-token");fail("topic 必须过安全门");}
        catch(IllegalArgumentException expected){assertFalse(expected.getMessage().contains("real-token"));}
    }

    private static ProjectMemoryStore.Entry verified(ProjectMemoryStore store,String type,String text) throws Exception {
        ProjectMemoryStore.Entry entry=store.remember(type,text,"用户明确要求");store.setVerified(entry.id,true);return entry;
    }
}
