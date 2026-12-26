package com.minion.core.tools.browser;

import com.minion.core.config.Config;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 站点档案的存放处（内网浏览器方案 BR15，2026-12-16）：{@code <程序目录>/.minion/browser/sites/<id>.json}，一个站点一个文件，
 * 全局、跨项目。目录的看管（目录变了才重读、读不出来的文件跳过并说明、只读不建目录、原子写）在 {@link BrowserJsonStore}——
 * 那一段是 BR16 从这里挪过去的，和流程共用；这里只剩站点档案自己的几件事：id、校验、规范化、按源找档案。
 *
 * <p>线程安全：都拿这一份的锁。</p>
 */
public final class BrowserSiteStore extends BrowserJsonStore<BrowserSite> {
    /** 一个档案文件的上限：档案是说明文字，不是数据 dump */
    static final long MAX_FILE_BYTES = 64 * 1024;

    private static final class Shared { static final BrowserSiteStore ONE = new BrowserSiteStore(
            Config.jarDir().resolve(".minion").resolve("browser").resolve("sites")); }

    /** 整个 minion 共用的那一份（<程序目录>/.minion/browser/sites） */
    public static BrowserSiteStore shared() { return Shared.ONE; }

    public BrowserSiteStore(Path dir) { super(dir, MAX_FILE_BYTES, "站点档案"); }

    /** 一份档案的 JSON（和存进文件的同一个写法：字段原样、带缩进、中文不转义）；/sites show 和 site_get 用 */
    public static String jsonOf(BrowserSite site) { return PRETTY.toJson(site); }

    /** 这个地址属于哪个站点（按源比，档案之间有重叠时按 id 排序取第一个）；不属于任何站点为 null */
    public BrowserSite match(String url) {
        String origin = BrowserPolicy.originOf(url);
        if (origin.isEmpty()) return null;
        for (BrowserSite site : list()) if (site.origins.contains(origin)) return site;
        return null;
    }

    @Override protected String idOf(BrowserSite site) { return site.id; }

    @Override protected List<String> validate(BrowserSite site) { return BrowserSite.problems(site); }

    @Override protected BrowserSite normalize(BrowserSite site) { return BrowserSite.normalized(site); }

    @Override protected BrowserSite parse(String text) { return PRETTY.fromJson(text, BrowserSite.class); }

    @Override protected void touch(BrowserSite clean) { clean.updatedAt = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")); }
}
