package com.minion.core.tools.search;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * 随包的 rg.exe 必须能在 Windows 7 上启动（内网目标是 Win7 SP1 x64）。这里不跑 rg，只读它的 PE 文件：
 * <ul>
 * <li>jar 里确实带着 /ripgrep/rg.exe，内容哈希与 RipgrepSidecar 期望的一致（自解压后校验才过得去）</li>
 * <li>x64</li>
 * <li>导入表只依赖 Win7 自带的 DLL，且不导入 Win8 / Win10 才有的函数——ripgrep 14.x 起要求 Windows 10，
 *     谁把二进制换掉，这里先拦住</li>
 * <li>不依赖 VC++ 运行时（VCRUNTIME140 / api-ms-win-crt-*）：内网机器多半没装，缺 DLL 时 CreateProcess
 *     会弹系统错误框</li>
 * </ul>
 */
public class RipgrepBinaryCompatibilityTest {
    private static final Set<String> WIN7_DLLS = new HashSet<String>(Arrays.asList(
            "kernel32.dll", "advapi32.dll", "ws2_32.dll", "userenv.dll", "shell32.dll", "ole32.dll", "ntdll.dll", "msvcrt.dll"));
    private static final Set<String> POST_WIN7 = new HashSet<String>(Arrays.asList(
            "GetSystemTimePreciseAsFileTime", "SetThreadInformation", "GetThreadInformation", "CreateFile2",
            "PrefetchVirtualMemory", "DiscardVirtualMemory", "OfferVirtualMemory", "ReclaimVirtualMemory",
            "SetThreadDescription", "GetThreadDescription", "GetOverlappedResultEx", "WaitOnAddress", "WakeByAddressAll",
            "WakeByAddressSingle", "CopyFile2", "AddDllDirectory", "SetDefaultDllDirectories", "RemoveDllDirectory",
            "CompareObjectHandles", "SetProcessMitigationPolicy", "GetProcessMitigationPolicy", "IsWow64Process2",
            "GetCurrentPackageId", "GetCurrentPackageFullName"));

    @Test public void bundledBinaryIsTheOneTheSidecarExpectsWithAValidHash() throws Exception {
        byte[] exe = bundled();
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(exe)) hex.append(String.format("%02x", b & 255));
        java.lang.reflect.Field expected = RipgrepSidecar.class.getDeclaredField("BUNDLED_SHA256");
        expected.setAccessible(true);
        assertEquals("jar 里的 rg.exe 与 RipgrepSidecar 期望的不是同一份：自解压之后校验会失败、静默退回 Java 实现",
                expected.get(null), hex.toString());
    }

    @Test public void bundledBinaryOnlyNeedsWhatWindows7Ships() throws Exception {
        ByteBuffer pe = ByteBuffer.wrap(bundled()).order(ByteOrder.LITTLE_ENDIAN);
        int header = pe.getInt(0x3C);
        byte[] sig = new byte[]{bundled()[header], bundled()[header + 1], bundled()[header + 2], bundled()[header + 3]};
        assertArrayEquals(new byte[]{'P', 'E', 0, 0}, sig);
        assertEquals("x64（0x8664）", 0x8664, Short.toUnsignedInt(pe.getShort(header + 4)));
        int optional = header + 24;
        assertEquals("PE32+", 0x20B, Short.toUnsignedInt(pe.getShort(optional)));
        int dataDirectories = optional + 112;
        long importRva = Integer.toUnsignedLong(pe.getInt(dataDirectories + 8));
        List<String> sections = new ArrayList<String>();
        int sectionTable = optional + Short.toUnsignedInt(pe.getShort(header + 20));
        int sectionCount = Short.toUnsignedInt(pe.getShort(header + 6));
        for (int i = 0; i < sectionCount; i++) {
            int at = sectionTable + 40 * i;
            sections.add(Long.toUnsignedString(Integer.toUnsignedLong(pe.getInt(at + 12))) + ":"
                    + Integer.toUnsignedLong(pe.getInt(at + 16)) + ":" + Integer.toUnsignedLong(pe.getInt(at + 20)));
        }
        Set<String> dlls = new HashSet<String>();
        List<String> postWin7 = new ArrayList<String>();
        int descriptor = rvaToOffset(importRva, sections);
        while (descriptor >= 0 && Integer.toUnsignedLong(pe.getInt(descriptor + 12)) != 0) {
            String dll = cString(pe, rvaToOffset(Integer.toUnsignedLong(pe.getInt(descriptor + 12)), sections));
            dlls.add(dll.toLowerCase(java.util.Locale.ROOT));
            int thunk = rvaToOffset(Integer.toUnsignedLong(pe.getInt(descriptor)), sections);
            for (long value; (value = pe.getLong(thunk)) != 0; thunk += 8) {
                if (value < 0) continue;                                  // 按序号导入
                String name = cString(pe, (int) rvaToOffset(value & 0x7FFFFFFFL, sections) + 2);
                if (POST_WIN7.contains(name)) postWin7.add(dll + "!" + name);
            }
            descriptor += 20;
        }
        for (String dll : dlls) assertTrue("rg.exe 依赖 Win7 没有的 DLL：" + dll, WIN7_DLLS.contains(dll));
        assertTrue("rg.exe 导入了 Win8 / Win10 才有的函数：" + postWin7, postWin7.isEmpty());
        assertFalse("依赖 VC++ 运行时（内网机器多半没装）：" + dlls,
                dlls.contains("vcruntime140.dll") || dlls.contains("vcruntime140_1.dll") || dlls.contains("ucrtbase.dll")
                        || dlls.contains("msvcp140.dll"));
    }

    private static int rvaToOffset(long rva, List<String> sections) {
        for (String section : sections) {
            String[] parts = section.split(":");
            long base = Long.parseLong(parts[0]), length = Long.parseLong(parts[1]), raw = Long.parseLong(parts[2]);
            if (rva >= base && rva < base + length) return (int) (rva - base + raw);
        }
        return -1;
    }

    private static String cString(ByteBuffer buffer, int at) {
        StringBuilder sb = new StringBuilder();
        while (buffer.get(at) != 0) sb.append((char) (buffer.get(at++) & 255));
        return sb.toString();
    }

    private static byte[] bundled() throws Exception {
        InputStream in = RipgrepSidecar.class.getResourceAsStream("/ripgrep/rg.exe");
        assertNotNull("jar 里没有 /ripgrep/rg.exe：pom.xml 的 resources 配置或 offline-package/ripgrep 被动了", in);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) >= 0; ) out.write(buffer, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }
}
