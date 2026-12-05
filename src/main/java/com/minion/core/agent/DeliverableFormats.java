package com.minion.core.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * “什么算面向用户的交付文件”的唯一定义。此前三处各写一份扩展名表、内容互不相同：
 * {@code AgentLoop.userFacingDelivery}（23 种）、{@link GeneratedArtifactCollector} 的措辞回执与 stdout 兜底扫描
 * （两处各一份）、工作区扫描（现为 {@link DeliverableScanner}，当时在界面类 WorkspaceFilesPane 里，14 种）。后果是 OFD / 书生 GD 这类
 * 电子发票、报关单据的常见格式只靠措辞回执这一条路：脚本没打印“已生成”就登记不上，用户手动扫也扫不到
 * （Win7 内网适配开发文档 T9）。
 *
 * <p>以 userFacingDelivery 的 22 种为基准，补上预览支持的 html / htm，共 24 种。</p>
 */
public final class DeliverableFormats {
    private static final char BACKSLASH = (char) 92;

    /** 紧凑写法（正则片段，x? = 可选）：回执正则直接拼它，expand 展开成完整的扩展名集合 */
    static final String[] TOKENS = {"md", "markdown", "txt", "html?", "docx?", "pdf", "ofd", "gd", "pptx?", "xlsx?",
            "csv", "png", "jpe?g", "gif", "bmp", "rtf", "odt", "ods", "odp"};
    /** 只有 .txt 不走裸路径兜底：代码目录里到处是 requirements.txt / LICENSE.txt，一条 ls 就能把成果列表刷满；
     *  “已保存 x.txt”这类措辞回执照常认。 */
    private static final Set<String> NOT_BY_BARE_PATH =
            Collections.unmodifiableSet(new HashSet<String>(Arrays.asList("txt")));

    /** 回执正则里的扩展名片段 */
    public static final String RECEIPT_ALTERNATION = String.join("|", TOKENS);

    private static final Set<String> ALL;

    static {
        Set<String> all = new HashSet<String>();
        for (String token : TOKENS) all.addAll(expand(token));
        ALL = Collections.unmodifiableSet(all);
    }

    private DeliverableFormats() { }

    /** html? → htm, html；jpe?g → jpg, jpeg */
    static List<String> expand(String token) {
        int optional = token.indexOf('?');
        if (optional < 0) return Collections.singletonList(token);
        String head = token.substring(0, optional - 1), tail = token.substring(optional + 1);
        return Arrays.asList(head + token.charAt(optional - 1) + tail, head + tail);
    }

    /** 全部扩展名（小写） */
    public static Set<String> all() { return ALL; }

    /** 路径（或文件名）的扩展名：最后一个分隔符之后的最后一个点之后；没有返回 null */
    private static String extension(String path) {
        if (path == null) return null;
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf(BACKSLASH)), dot = path.lastIndexOf('.');
        if (dot <= slash || dot + 1 >= path.length()) return null;
        return path.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isDeliverable(String path) {
        String extension = extension(path);
        return extension != null && ALL.contains(extension);
    }

    /** stdout 兜底扫描用：全集减去到处都是的 .txt */
    public static boolean isFallbackDeliverable(String path) {
        String extension = extension(path);
        return extension != null && ALL.contains(extension) && !NOT_BY_BARE_PATH.contains(extension);
    }
}
