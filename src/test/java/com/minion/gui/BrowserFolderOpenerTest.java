package com.minion.gui;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** M4-A：「打开所在目录」命令安全引用、仅用户点击触发、启动失败只回提示不崩 */
public class BrowserFolderOpenerTest {
    @Test public void buildsExplorerSelectCommandWithSafeQuoting() throws Exception {
        List<String> plain = BrowserFolderOpener.commandFor("C:\\work\\downloads\\a.xlsx");
        assertEquals("explorer.exe", plain.get(0));
        assertEquals("/select,C:\\work\\downloads\\a.xlsx", plain.get(1));
        List<String> spaced = BrowserFolderOpener.commandFor("C:\\work\\my downloads\\a b.xlsx");
        assertEquals("explorer.exe", spaced.get(0));
        assertEquals("/select,\"C:\\work\\my downloads\\a b.xlsx\"", spaced.get(1));
        List<String> comma = BrowserFolderOpener.commandFor("C:\\work\\a,b.xlsx");
        assertEquals("/select,\"C:\\work\\a,b.xlsx\"", comma.get(1));
    }

    @Test public void rejectsEmptyControlOrQuotePaths() {
        for (String bad : new String[]{null, "", "  ", "C:\\a\nb", "C:\\a\u0000b", "C:\\a\"b"}) {
            try { BrowserFolderOpener.commandFor(bad); fail("应该拒绝非法路径: " + bad); }
            catch (IOException expected) { }
        }
    }

    @Test public void launchesOnlyWhenCalledAndReportsFailureWithoutThrowing() {
        final List<List<String>> launched = new ArrayList<List<String>>();
        BrowserFolderOpener.Launcher record = new BrowserFolderOpener.Launcher() {
            @Override public void launch(List<String> command) { launched.add(command); }
        };
        assertEquals("没人点按钮时不启动", 0, launched.size());
        assertNull(BrowserFolderOpener.open("C:\\work\\f.txt", record));
        assertEquals(1, launched.size());
        assertEquals("/select,C:\\work\\f.txt", launched.get(0).get(1));

        BrowserFolderOpener.Launcher broken = new BrowserFolderOpener.Launcher() {
            @Override public void launch(List<String> command) throws IOException { throw new IOException("explorer 不可用"); }
        };
        String problem = BrowserFolderOpener.open("C:\\work\\f.txt", broken);
        assertEquals("explorer 不可用", problem);
        assertNotNull("空路径失败也给提示", BrowserFolderOpener.open(" ", record));
    }
}
