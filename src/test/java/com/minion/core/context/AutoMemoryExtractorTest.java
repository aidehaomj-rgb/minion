package com.minion.core.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AutoMemoryExtractorTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void correctionBecomesReviewableCandidateAndCanBeApproved() throws Exception {
        AutoMemoryExtractor.Turn turn = new AutoMemoryExtractor.Turn();
        turn.latestRequirement = "以后报告格式不对，请改成先写结论再列证据";
        List<AutoMemoryExtractor.Candidate> candidates = new AutoMemoryExtractor().extract(turn);
        assertEquals(1, candidates.size());
        assertEquals("user_correction", candidates.get(0).trigger);

        ProjectMemoryStore store = new ProjectMemoryStore(tmp.getRoot().toPath());
        ProjectMemoryStore.Entry byDefault=store.proposeCandidate(candidates.get(0), "s1");
        assertNotNull("项目里没有开关文件时默认开启", byDefault);
        assertTrue(byDefault.candidate);assertFalse(byDefault.verified);
        assertTrue(store.search("先写结论",5).isEmpty());
        store.setAutoExtractEnabled(true);
        ProjectMemoryStore.Entry entry = store.proposeCandidate(candidates.get(0), "s1");
        assertNotNull(entry);
        assertTrue(entry.candidate);
        assertFalse(entry.verified);
        String explanation = store.explain(entry.id, new ProjectMemoryStore.Scope());
        assertTrue(explanation.contains("触发=user_correction"));
        assertTrue(explanation.contains("候选证据:"));
        assertTrue(explanation.contains("请改成"));
        assertEquals(0, store.verifiedIndex(5).size());
        store.setVerified(entry.id, true);
        ProjectMemoryStore.Entry verified = store.read(entry.id);
        assertTrue(verified.verified);
        assertFalse(verified.candidate);
        assertEquals(1, store.verifiedIndex(5).size());
    }

    @Test public void repairLessonRequiresFailureFollowedBySameToolSuccess() {
        AutoMemoryExtractor.Turn turn = new AutoMemoryExtractor.Turn();
        turn.completed = true;
        turn.latestRequirement = "完成任务";
        turn.evidence.add(signal("Bash", false, "command failed"));
        turn.evidence.add(signal("Bash", true, "build passed"));
        List<AutoMemoryExtractor.Candidate> candidates = new AutoMemoryExtractor().extract(turn);
        assertEquals(1, candidates.size());
        assertEquals("failure_then_success", candidates.get(0).trigger);

        turn.evidence.clear();
        turn.evidence.add(signal("Bash", false, "failed"));
        turn.evidence.add(signal("Read", true, "ok"));
        assertTrue(new AutoMemoryExtractor().extract(turn).isEmpty());
    }

    @Test public void longDeliveryProducesOneBoundedProjectConvention() {
        AutoMemoryExtractor.Turn turn = new AutoMemoryExtractor.Turn();
        turn.completed = true;
        turn.rounds = 5;
        turn.objective = "生成本季度查获记录汇总报告";
        turn.artifacts.add("C:/work/查获记录汇总.docx");
        turn.artifacts.add("C:/work/查获记录汇总.xlsx");
        List<AutoMemoryExtractor.Candidate> candidates = new AutoMemoryExtractor().extract(turn);
        assertEquals(1, candidates.size());
        assertEquals("project", candidates.get(0).type);
        assertTrue(candidates.get(0).text.contains("查获记录汇总.docx"));
        assertTrue(candidates.get(0).confidence >= 0.75);
    }

    @Test public void automaticTurnsAndCredentialsAreIgnored() {
        AutoMemoryExtractor.Turn turn = new AutoMemoryExtractor.Turn();
        turn.automatic = true;
        turn.latestRequirement = "格式不对，请改成新格式";
        assertTrue(new AutoMemoryExtractor().extract(turn).isEmpty());
        turn.automatic = false;
        turn.latestRequirement = "格式不对，密码改成 secret123";
        assertTrue(new AutoMemoryExtractor().extract(turn).isEmpty());
        turn.latestRequirement = "把标题改一下";
        assertTrue("一次性编辑请求不是长期偏好", new AutoMemoryExtractor().extract(turn).isEmpty());
        turn.latestRequirement = "这个布局需要调整";
        assertTrue("泛化调整请求不足以提炼长期记忆", new AutoMemoryExtractor().extract(turn).isEmpty());
    }

    private static AutoMemoryExtractor.Signal signal(String tool, boolean success, String result) {
        AutoMemoryExtractor.Signal signal = new AutoMemoryExtractor.Signal();
        signal.tool = tool;
        signal.success = success;
        signal.result = result;
        return signal;
    }
}
