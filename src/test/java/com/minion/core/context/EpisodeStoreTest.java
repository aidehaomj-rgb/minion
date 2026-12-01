package com.minion.core.context;

import com.minion.core.agent.Session;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class EpisodeStoreTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void completedTasksBecomeSearchableCrossSessionEpisodes()throws Exception{
        Path root=tmp.newFolder("project").toPath();
        Path report=Files.write(root.resolve("供应商分析报告.md"),"ok".getBytes("UTF-8"));
        Session first=Session.create(root.toString(),"test");first.taskState.begin("分析越南供应商并生成报告",true);
        first.taskState.recordEvidence("root","Write",true,"created",com.minion.core.agent.FileEvidence.capture(report),true);
        EpisodeStore store=new EpisodeStore(root);
        store.record(first,"完成供应商报告并核验");
        assertTrue(Files.size(root.resolve(".minion/episodes.jsonl"))>0);

        List<EpisodeStore.Episode> hits=store.search("越南供应商报告","another-session",2);
        assertEquals(1,hits.size());
        assertTrue(hits.get(0).summary.contains("供应商"));
        assertTrue(store.search("越南供应商报告",first.id,2).isEmpty());
    }

    @Test public void objectiveCredentialsAreRedactedBeforeJsonlPersistence()throws Exception{
        Path root=tmp.newFolder("redacted").toPath();
        Session session=Session.create(root.toString(),"test");
        session.taskState.begin("分析 token=super-secret 并生成报告",true);
        new EpisodeStore(root).record(session,"完成");
        String jsonl=new String(Files.readAllBytes(root.resolve(".minion/episodes.jsonl")),"UTF-8");
        assertFalse(jsonl,jsonl.contains("super-secret"));
        assertTrue(jsonl.contains("redacted"));
    }
}
