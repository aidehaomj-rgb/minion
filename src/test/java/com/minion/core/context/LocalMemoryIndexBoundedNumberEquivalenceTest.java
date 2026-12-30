package com.minion.core.context;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** 数字边界匹配的字符串实现与原正则 (?&lt;![0-9])number(?![0-9]) 等价。 */
public class LocalMemoryIndexBoundedNumberEquivalenceTest {

    private static Method bounded() throws Exception {
        Method m = LocalMemoryIndex.class.getDeclaredMethod("containsBoundedNumber", String.class, String.class);
        m.setAccessible(true);
        return m;
    }

    private static boolean old(String body, String number) {
        return Pattern.compile("(?<![0-9])" + number + "(?![0-9])").matcher(body).find();
    }

    @Test public void fixedBoundarySamples() throws Exception {
        Method m = bounded();
        assertTrue((Boolean) m.invoke(null, "808", "808"));
        assertFalse("右侧多一位", (Boolean) m.invoke(null, "端口8080", "808"));
        assertFalse("左侧多一位", (Boolean) m.invoke(null, "1808", "808"));
        assertTrue((Boolean) m.invoke(null, "(808)", "808"));
        assertTrue("中文句号不是数字", (Boolean) m.invoke(null, "端口808。", "808"));
        assertFalse("全角数字不是 ASCII 0-9，原正则也不认", (Boolean) m.invoke(null, "８０８", "808"));

        assertFalse((Boolean) m.invoke(null, "111", "11"));
        assertTrue("中间那一段两侧都是字母", (Boolean) m.invoke(null, "11a11", "11"));
        assertFalse((Boolean) m.invoke(null, "a111", "11"));

        assertFalse((Boolean) m.invoke(null, null, "11"));
        assertFalse((Boolean) m.invoke(null, "11", null));
        assertFalse((Boolean) m.invoke(null, "11", ""));
        assertFalse((Boolean) m.invoke(null, "", "11"));
        assertTrue((Boolean) m.invoke(null, "7", "7"));
    }

    /** 固定种子的随机样本：与原正则逐个比对 */
    @Test public void randomBodiesAgreeWithRegexOracle() throws Exception {
        Method m = bounded();
        String alphabet = "0123456789abc中文 .-_/:";      // 索引 0-9 是数字，其余不是
        Random rnd = new Random(42L);
        for (int i = 0; i < 5000; i++) {
            StringBuilder body = new StringBuilder(rnd.nextInt(24));
            for (int k = 0; k < 12 + rnd.nextInt(12); k++) body.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            StringBuilder number = new StringBuilder();
            for (int k = 0; k < 1 + rnd.nextInt(3); k++) number.append((char) ('0' + rnd.nextInt(10)));
            String b = body.toString(), n = number.toString();
            assertEquals("body=\"" + b + "\" number=\"" + n + "\"", old(b, n), (Boolean) m.invoke(null, b, n));
        }
    }

    /** 检索打分对同一批文档、同一查询的结果与原正则一致（打分走同一个辅助方法） */
    @Test public void numericBoostUnchangedOnMixedDocuments() throws Exception {
        String[] docs = {"端口 808 启动", "端口 8080 启动", "端口 1808 启动", "端口 809 启动", "没有端口的文档"};
        String[] expected = {"0.8", "-0.15", "-0.15", "-0.15", "-0.15"};
        java.lang.reflect.Method boost = LocalMemoryIndex.class.getDeclaredMethod("numericBoost", String.class, String.class);
        boost.setAccessible(true);
        for (int i = 0; i < docs.length; i++) {
            assertEquals(expected[i], String.valueOf(boost.invoke(null, "端口 808", docs[i])));
        }
    }
}
