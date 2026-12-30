package com.minion;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 2.4.45 免自举直启的纯函数判定；不启动进程、不起界面。 */
public class JdkResolverDirectStartTest {

    @Test public void explicitHeapAndMetaspaceBothPresent() {
        assertTrue(JdkResolver.hasExplicitHeapAndMetaspace(Arrays.asList("-Xms512m", "-Xmx1536m", "-XX:MaxMetaspaceSize=256m")));
        assertTrue("只看有没有，顺序与其它参数无关", JdkResolver.hasExplicitHeapAndMetaspace(
                Arrays.asList("-Dfile.encoding=UTF-8", "-XX:MaxMetaspaceSize=256m", "-Xmx2g")));
    }

    @Test public void missingOrEmptyValuesDoNotCount() {
        assertFalse("只有 -Xms", JdkResolver.hasExplicitHeapAndMetaspace(Arrays.asList("-Xms512m")));
        assertFalse("-Xmx 没有取值", JdkResolver.hasExplicitHeapAndMetaspace(Arrays.asList("-Xmx")));
        assertFalse("没有 MaxMetaspaceSize", JdkResolver.hasExplicitHeapAndMetaspace(Arrays.asList("-Xmx1536m")));
        assertFalse("MaxMetaspaceSize 取值为空", JdkResolver.hasExplicitHeapAndMetaspace(Arrays.asList("-XX:MaxMetaspaceSize=")));
        assertFalse("只有 -Xmx 和空的 Metaspace", JdkResolver.hasExplicitHeapAndMetaspace(Arrays.asList("-Xmx1g", "-XX:MaxMetaspaceSize=")));
        assertFalse(JdkResolver.hasExplicitHeapAndMetaspace(null));
        assertFalse(JdkResolver.hasExplicitHeapAndMetaspace(Collections.<String>emptyList()));
        assertFalse("null 元素不算", JdkResolver.hasExplicitHeapAndMetaspace(Arrays.asList("-Xmx1g", null, null)));
    }

    /** decide 的契约没变：JDK8+JFX、无控制台 → 仍是 RELAUNCH（免重启的判断在 Boot 里，不在这里） */
    @Test public void decideContractIsUnchanged() {
        assertEquals(JdkResolver.Decision.Plan.RELAUNCH,
                JdkResolver.decide(true, true, true, "java.exe", null, false).plan);
        assertEquals(JdkResolver.Decision.Plan.RUN_DIRECT,
                JdkResolver.decide(true, true, true, "java.exe", null, true).plan);
    }

    @Test public void nativeFileEncodingRequiresBothSidesAndEquality() {
        assertTrue(JdkResolver.isNativeFileEncoding("GBK", "GBK"));
        assertTrue("大小写不敏感", JdkResolver.isNativeFileEncoding("utf-8", "UTF-8"));
        assertFalse("启动脚本强改成 UTF-8、系统原生是 GBK", JdkResolver.isNativeFileEncoding("UTF-8", "GBK"));
        assertFalse(JdkResolver.isNativeFileEncoding(null, "GBK"));
        assertFalse(JdkResolver.isNativeFileEncoding("GBK", null));
        assertFalse(JdkResolver.isNativeFileEncoding("", "GBK"));
        assertFalse(JdkResolver.isNativeFileEncoding("GBK", ""));
    }

    /** 本机 JDK 8 默认启动时 file.encoding 与 sun.jnu.encoding 相同（给上面判定的事实依据） */
    @Test public void thisJvmHasBothEncodingProperties() {
        assertNotNull(System.getProperty("file.encoding"));
        assertNotNull(System.getProperty("sun.jnu.encoding"));
    }

    @Test public void currentJvmInputArgumentsNeverNull() {
        List<String> args = JdkResolver.currentJvmInputArguments();
        assertNotNull(args);
    }
}
