package com.minion.core.diff;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 变更块的反向套用（W14，纯函数、不依赖 Git 也不依赖界面）：把 {@link LineDiff.Hunk} 指的那一段换回原来的行。
 *
 * <p>在字节上做，不经过解码再编码：块以外的字节一个不动（GBK 之类的文件重编码可能悄悄改字节）。
 * 按行切开的口径与 {@link LineDiff#lines} 一致（都在 {@code \n} 处切），所以对照给出的行号可以直接用在这里。
 * 换回的行跟着现在的文件走：现在的文件用 {@code \r\n}，换回的行也改成 {@code \r\n}（反过来同理）。
 */
public final class HunkRevert {

    private HunkRevert() { }

    /** 按行切开，每行带着自己的换行符；最后一行可能没有换行符。字节原样保留 */
    public static List<byte[]> units(byte[] data) {
        List<byte[]> out = new ArrayList<byte[]>();
        if (data == null) return out;
        int start = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] != '\n') continue;
            out.add(Arrays.copyOfRange(data, start, i + 1));
            start = i + 1;
        }
        if (start < data.length) out.add(Arrays.copyOfRange(data, start, data.length));
        return out;
    }

    /** 这份内容主要的换行符是不是 {@code \r\n}（一个换行都没有时按 {@code \n} 算） */
    public static boolean usesCrLf(byte[] data) {
        int crlf = 0, bare = 0;
        for (int i = 0; data != null && i < data.length; i++) {
            if (data[i] != '\n') continue;
            if (i > 0 && data[i - 1] == '\r') crlf++;
            else bare++;
        }
        return crlf > bare;
    }

    /**
     * 把一个变更块反过来套用：现在的内容里 [newStart, newStart + newCount) 换回原来的内容里的
     * [oldStart, oldStart + oldCount)，其余字节原样拼回。块的位置与两边的内容对不上时抛 {@link IllegalArgumentException}。
     */
    public static byte[] revert(byte[] current, byte[] original, LineDiff.Hunk hunk) {
        List<byte[]> now = units(current), before = units(original);
        if (hunk == null || hunk.newStart < 0 || hunk.newCount < 0 || (long) hunk.newStart + hunk.newCount > now.size()
                || hunk.oldStart < 0 || hunk.oldCount < 0 || (long) hunk.oldStart + hunk.oldCount > before.size())
            throw new IllegalArgumentException("变更块的位置与文件对不上（文件在对照之后变过？请刷新后重试）");
        boolean crlf = usesCrLf(current);
        ByteArrayOutputStream out = new ByteArrayOutputStream(current.length);
        for (int i = 0; i < hunk.newStart; i++) out.write(now.get(i), 0, now.get(i).length);
        for (int i = 0; i < hunk.oldCount; i++) {
            byte[] line = withLineEnding(before.get(hunk.oldStart + i), crlf);
            out.write(line, 0, line.length);
        }
        for (int i = hunk.newStart + hunk.newCount; i < now.size(); i++) out.write(now.get(i), 0, now.get(i).length);
        return out.toByteArray();
    }

    /** 把一行的换行符换成指定的那种（没有换行符的最后一行原样返回） */
    static byte[] withLineEnding(byte[] line, boolean crlf) {
        if (line.length == 0 || line[line.length - 1] != '\n') return line;
        boolean has = line.length > 1 && line[line.length - 2] == '\r';
        if (has == crlf) return line;
        byte[] out = new byte[line.length + (crlf ? 1 : -1)];
        System.arraycopy(line, 0, out, 0, out.length - 1);
        if (crlf) out[out.length - 2] = '\r';
        out[out.length - 1] = '\n';
        return out;
    }
}
