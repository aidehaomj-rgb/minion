package com.minion.core.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;

import static org.junit.Assert.*;

public class LocalMemoryIndexChineseRecallTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void oneCoreBigramCanRecallFromALongNaturalQuestion() {
        LocalMemoryIndex<String> index=new LocalMemoryIndex<String>(false);
        index.put("weekly","周报应先给结论，再列数据依据","weekly");
        List<LocalMemoryIndex.Match<String>> hits=index.search("请帮我回忆一下之前的周报写法");
        assertEquals(1,hits.size());assertEquals("weekly",hits.get(0).value);
        assertTrue(index.search("请帮我回忆一下之前的情况").isEmpty());
        assertTrue(index.search("凭空编造周和报两个分散单字").isEmpty());
    }

    @Test public void conservativeOfficeAndDevelopmentSynonymsParticipateInRecall() {
        LocalMemoryIndex<String> index=new LocalMemoryIndex<String>(false);
        index.put("report","周报需要周五提交","report");
        index.put("build","构建前必须检查依赖","build");
        index.put("review","代码审查需要两人复核","review");
        assertEquals("report",index.search("每周报告何时交").get(0).value);
        assertEquals("build",index.search("编译前检查什么").get(0).value);
        assertEquals("review",index.search("code review 要几个人").get(0).value);
    }

    @Test public void numericStrictnessIsExplicitAndHistoryDefaultIsUnchanged() {
        LocalMemoryIndex<String> strict=new LocalMemoryIndex<String>();
        LocalMemoryIndex<String> relaxed=new LocalMemoryIndex<String>(false);
        strict.put("deploy","部署前必须备份","deploy");relaxed.put("deploy","部署前必须备份","deploy");
        assertTrue(strict.search("2026年部署要注意什么").isEmpty());
        assertEquals("deploy",relaxed.search("2026年部署要注意什么").get(0).value);
    }

    @Test public void pinnedAndImportanceBoostRecallWithoutTimeDecay() throws Exception {
        ProjectMemoryStore store=new ProjectMemoryStore(tmp.newFolder("boost").toPath());
        ProjectMemoryStore.Entry normal=verified(store,"project","周报采用甲格式");
        ProjectMemoryStore.Entry pinned=verified(store,"project","周报采用乙格式");
        store.setPinned(pinned.id,true);
        List<ProjectMemoryStore.Entry> hits=store.search("周报格式",5);
        assertEquals(pinned.id,hits.get(0).id);assertTrue(hits.get(0).score>hits.get(1).score);
        store.setPinned(pinned.id,false);store.setImportance(pinned.id,"low");store.setImportance(normal.id,"high");
        hits=store.search("周报格式",5);assertEquals(normal.id,hits.get(0).id);
    }

    @Test public void longChineseMixedLatinAndSupplementaryCodePointsRemainSearchable() {
        LocalMemoryIndex<String> index=new LocalMemoryIndex<String>(false);
        index.put("weekly","周报应先给结论并附数据依据","weekly");
        StringBuilder query=new StringBuilder("请帮我回忆一下");
        while(query.length()<45)query.append("之前的");
        query.append("周报写法");
        List<LocalMemoryIndex.Match<String>> longHits=index.search(query.toString());
        assertFalse("超过 32 字的无标点中文问句必须能召回",longHits.isEmpty());
        assertEquals("weekly",longHits.get(0).value);
        index.put("mysql","MySQL 部署前先备份","mysql");
        assertEquals("mysql",index.search("查一下MySQL部署注意事项").get(0).value);
        index.put("emoji","部署😀规范需要先备份","emoji");
        assertEquals("emoji",index.search("部署😀规范怎么写").get(0).value);
        assertTrue(index.search("我想知道").isEmpty());
    }

    private static ProjectMemoryStore.Entry verified(ProjectMemoryStore store,String type,String text) throws Exception {
        ProjectMemoryStore.Entry entry=store.remember(type,text,"用户明确要求");store.setVerified(entry.id,true);return entry;
    }
}
