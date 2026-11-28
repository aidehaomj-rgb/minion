package com.minion.gui.session;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 新建对话时的项目名匹配与清单顺序（/new [项目名] 与侧栏项目清单共用），纯函数 */
public class ProjectPickerTest {
    private static final List<String> NAMES = Arrays.asList("default", "财务报表", "财务分析", "科室材料");

    @Test public void theDefaultWorkspaceReadsAsAProjectName() {
        assertEquals("默认项目", ProjectPicker.displayName("default"));
        assertEquals("科室材料", ProjectPicker.displayName("科室材料"));
        assertEquals("", ProjectPicker.displayName(null));
    }

    @Test public void theQueryMatchesExactlyThenByPrefixThenByContaining() {
        assertEquals(Arrays.asList("科室材料"), ProjectPicker.candidates(NAMES, "科室材料"));
        assertEquals("不分大小写", Arrays.asList("default"), ProjectPicker.candidates(NAMES, "DEFAULT"));
        assertEquals(Arrays.asList("财务报表", "财务分析"), ProjectPicker.candidates(NAMES, "财务"));
        assertEquals("没有前缀命中才看包含", Arrays.asList("科室材料"), ProjectPicker.candidates(NAMES, "材料"));
        assertTrue(ProjectPicker.candidates(NAMES, "不存在的").isEmpty());
        assertTrue("空参数不匹配任何项目", ProjectPicker.candidates(NAMES, "  ").isEmpty());
        assertTrue(ProjectPicker.candidates(null, "default").isEmpty());
    }

    @Test public void anAmbiguousPrefixIsReportedAsIsInsteadOfWidening() {
        List<String> names = Arrays.asList("甲财务", "财务报表", "财务分析");
        assertEquals("前缀已有命中就停在这一级，不再放宽到包含（否则多出一个「甲财务」）",
                Arrays.asList("财务报表", "财务分析"), ProjectPicker.candidates(names, "财务"));
        assertEquals("精确命中唯一时直接返回", Arrays.asList("甲财务"), ProjectPicker.candidates(names, "甲财务"));
    }

    @Test public void theMenuListsTheSelectedProjectFirst() {
        assertEquals(Arrays.asList("乙", "甲", "丙"), ProjectPicker.firstThenRest(Arrays.asList("甲", "乙", "丙"), "乙"));
        assertEquals("没传或不在列表里：原顺序", Arrays.asList("甲", "乙"), ProjectPicker.firstThenRest(Arrays.asList("甲", "乙"), null));
        assertEquals(Arrays.asList("甲", "乙"), ProjectPicker.firstThenRest(Arrays.asList("甲", "乙"), "丙"));
    }

    /** 用户在界面上看到的是显示名（「默认项目」），/new 也得认这个名字 */
    @Test public void theNameShownInTheSidebarIsAcceptedAsAnExactName() {
        List<String> names = Arrays.asList("default", "财务报表");
        assertEquals("default", ProjectPicker.exact(names, "默认项目"));
        assertEquals("default", ProjectPicker.exact(names, "default"));
        assertEquals("财务报表", ProjectPicker.exact(names, "财务报表"));
        assertNull("精确匹配不做前缀放宽", ProjectPicker.exact(names, "财务"));
        assertNull(ProjectPicker.exact(names, "默认"));
        assertNull(ProjectPicker.exact(names, null));
        assertEquals(Arrays.asList("默认项目", "财务报表"), ProjectPicker.displayNames(names));
    }
}
