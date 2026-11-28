package com.minion.core.config;

import org.junit.Test;
import static org.junit.Assert.*;

public class ContextSettingsTest {
    @Test public void percentagePreviewMatchesSavedRatioAndRuntime() {
        ContextSettings s=ContextSettings.parse("1000000","90","8192","50");
        assertEquals(1000000,s.window); assertEquals(0.9,s.ratio,0);
        assertEquals(150000,s.triggerTokens());
        assertEquals(150000,ContextSettings.parse("1000000","95","8192","0").triggerTokens());
        assertEquals(150000,ContextSettings.parse("1000000","100","65536","50").triggerTokens());
        assertEquals(150000,ContextSettings.parse("1000000","89.5","8192","50").triggerTokens());
    }
    @Test public void invalidValuesAreRejectedInsteadOfSilentlyReplaced() {
        for(String p:new String[]{"","0","-1","101","NaN","Infinity","abc"}) reject("1000000",p,"8192","50");
        reject("2147483648","90","8192","50"); reject("0","90","8192","50");
        reject("8192","90","8192","50"); reject("1000000","90","0","50");
        reject("1000000","90","65537","50"); reject("1000000","90","8192","-1");
    }
    @Test public void perModelStableWorksetCannotBypassWindowAndOutputReserve() {
        ContextSettings pro=ContextSettings.parse("1000000","90","8192","50","180000");
        assertEquals(180000,pro.triggerTokens());
        ContextSettings flash=ContextSettings.parse("1000000","90","8192","50","80000");
        assertEquals(80000,flash.triggerTokens());
        assertEquals(51808,ContextSettings.parse("60000","100","8192","10","55000").triggerTokens());
        for(String s:new String[]{"-1","8191","1000000","oops"}) {
            try { ContextSettings.parse("1000000","90","8192","50",s); fail(s); }
            catch(IllegalArgumentException expected) { assertNotNull(expected.getMessage()); }
        }
    }
    /** 2026-11-28：自动压缩点留空 = 默认（150K 与比例线取小）；填了 = 填多少就在约多少压缩，只受 窗口 − 输出余量 封顶 */
    @Test public void aBlankTriggerMeansDefaultAndAnExplicitOneIsHonored() {
        ContextSettings blank=ContextSettings.parse("131072","80","8192","50","");
        assertEquals(0,blank.stable); assertFalse(blank.explicit()); assertFalse(blank.capped());
        assertEquals(104857,blank.triggerTokens());
        assertEquals("留空时仍沿用模型存的比例", 78643, ContextSettings.parse("131072","60","8192","50","  ").triggerTokens());
        ContextSettings explicit=ContextSettings.parse("131072","60","8192","50"," 120000 ");
        assertTrue(explicit.explicit()); assertFalse(explicit.capped());
        assertEquals("不再被 60% 提前到 78643", 120000, explicit.triggerTokens());
        ContextSettings capped=ContextSettings.parse("131072","80","8192","50","128000");
        assertTrue("小于窗口、但超过 窗口 − 输出余量 = 122880：按 122880 生效", capped.capped());
        assertEquals(122880,capped.triggerTokens());
        // 显式的点在很小的窗口上也给输出留余量（输入 11000 + 输出 4096 > 窗口 12000 的请求发不出去）
        ContextSettings tiny=ContextSettings.parse("12000","80","4096","10","11000");
        assertTrue(tiny.explicit()); assertTrue(tiny.capped()); assertEquals(7904,tiny.triggerTokens());
        // 手改配置里低于下限的小值：表单把它拦下让用户改；列表与预览用的算法则按留空处理，和运行时一致
        try { ContextSettings.parse("1000000","90","8192","50","100"); fail("低于下限的值由表单拦下"); }
        catch (IllegalArgumentException expected) { assertNotNull(expected.getMessage()); }
        ModelConfig handEdited=ModelManager.createDeepseek(); handEdited.stableContextTokens=100;
        assertEquals(150000,ContextSettings.lineOf(handEdited));
    }
    @Test public void theModelListCanShowEachModelsLine() {
        ModelConfig flash=ModelManager.createDeepseek();   // 窗口 900K、留空
        assertEquals(150000, ContextSettings.lineOf(flash));
        ModelConfig qwen=ModelManager.createQwen();        // 窗口 131072、留空
        assertEquals(104857, ContextSettings.lineOf(qwen));
        qwen.stableContextTokens=120000;
        assertEquals(120000, ContextSettings.lineOf(qwen));
        assertEquals("手改条目没填窗口：按默认 150K 显示", 150000, ContextSettings.lineOf(new ModelConfig()));
        assertEquals(150000, ContextSettings.lineOf(null));
        assertEquals("150K", ContextSettings.shortTokens(150000));
        assertEquals("80K", ContextSettings.shortTokens(80000));
        assertEquals("约 105K", ContextSettings.shortTokens(104857));
        assertEquals("约 24.6K", ContextSettings.shortTokens(24576));
        assertEquals("约 51.8K", ContextSettings.shortTokens(51808));
        assertEquals("约 20K", ContextSettings.shortTokens(20040));
        assertEquals("四舍五入到一位小数", "约 20.1K", ContextSettings.shortTokens(20050));
        assertEquals("约 8.2K", ContextSettings.shortTokens(8192));
    }
    private static void reject(String w,String p,String o,String k) {
        try { ContextSettings.parse(w,p,o,k); fail("Invalid settings accepted"); }
        catch(IllegalArgumentException expected) { assertNotNull(expected.getMessage()); }
    }
}
