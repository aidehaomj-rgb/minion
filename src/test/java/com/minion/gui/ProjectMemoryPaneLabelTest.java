package com.minion.gui;

import com.minion.core.context.ProjectMemoryStore;
import org.junit.Test;

import static org.junit.Assert.*;

/** W16：记忆面板的列表行能看出待核验候选是从哪儿来的（dream = 空闲整理从近期会话提炼的） */
public class ProjectMemoryPaneLabelTest {
    private static ProjectMemoryStore.Entry entry(boolean candidate, String trigger, String state) {
        ProjectMemoryStore.Entry e = new ProjectMemoryStore.Entry();
        e.id = "1a2b"; e.state = state; e.text = "构建一律走离线 mvn -o";
        e.candidate = candidate; e.candidateTrigger = trigger;
        e.verified = "verified".equals(state);        // 与仓库口径一致：状态是 verified 才算核验过
        return e;
    }

    @Test public void pendingCandidatesShowWhereTheyCameFrom() {
        assertEquals("[候选·dream] 1a2b [pending] 构建一律走离线 mvn -o",
                ProjectMemoryPane.label(entry(true, "dream", "pending")));
        assertEquals("[候选] 1a2b [pending] 构建一律走离线 mvn -o", ProjectMemoryPane.label(entry(true, "", "pending")));
        assertEquals("[候选] 1a2b [pending] 构建一律走离线 mvn -o", ProjectMemoryPane.label(entry(true, null, "pending")));
        assertEquals("1a2b [verified] 构建一律走离线 mvn -o", ProjectMemoryPane.label(entry(false, "dream", "verified")));
        assertEquals("1a2b [verified] 构建一律走离线 mvn -o", ProjectMemoryPane.label(entry(true, "dream", "verified")));
    }

    @Test public void exportSanitizerMasksLegacySecrets() {
        String out=ProjectMemoryPane.exportSafe("密码=real-pass 电话13812345678");
        assertFalse(out.contains("real-pass"));assertFalse(out.contains("13812345678"));
    }
}
