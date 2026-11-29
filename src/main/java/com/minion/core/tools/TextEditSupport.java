package com.minion.core.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Shared text-edit helpers for Edit, MultiEdit and ApplyPatch. */
final class TextEditSupport {

    private TextEditSupport() { }

    static int count(String text, String needle) {
        int count = 0;
        int at = 0;
        while ((at = text.indexOf(needle, at)) != -1) {
            count++;
            at += needle.length();
        }
        return count;
    }

    static String normalizeNewlines(String text) {
        return text == null ? "" : text.replace("\r\n", "\n");
    }

    static String restoreNewlines(String text, boolean crlf) {
        return crlf ? text.replace("\n", "\r\n") : text;
    }

    static ToolResult readGate(Path path, com.minion.core.security.ReadStateStore readState,
                               boolean ccSemantics) throws IOException {
        if (!ccSemantics || readState == null) return null;
        com.minion.core.security.ReadStateStore.Entry entry =
                readState.get(com.minion.core.security.ReadStateStore.keyOf(path));
        if (entry == null) {
            return ToolResult.error("本会话尚未 Read 该文件，拒绝盲改；请先 Read 再编辑: " + path);
        }
        if (entry.isPartialView) {
            return ToolResult.error("该文件此前只有自动注入的部分视图，未经显式 Read；请先 Read: " + path);
        }
        if (!com.minion.core.security.ReadStateStore.sha256(path).equals(entry.contentHash)) {
            return ToolResult.error("文件自上次 Read 后已被修改（SHA-256 不一致），未写入；请重新 Read: " + path);
        }
        return null;
    }

    static void updateReadState(Path path, com.minion.core.security.ReadStateStore readState)
            throws IOException {
        if (readState == null) return;
        long mtime;
        try {
            mtime = Files.getLastModifiedTime(path).toMillis();
        } catch (IOException absent) {
            mtime = 0L;
        }
        readState.updateAfterWrite(com.minion.core.security.ReadStateStore.keyOf(path),
                com.minion.core.security.ReadStateStore.sha256(path), mtime);
    }

    static ToolResult outside(Workspace workspace, String skillsDir, String tmpDir, Path path) {
        return PathsGuard.errorIfOutside(workspace, skillsDir, tmpDir, path);
    }
}
