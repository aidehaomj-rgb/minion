package com.minion.core.tools.browser;

import com.minion.core.config.Config;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 可复用流程的存放处（内网浏览器方案 BR16，2026-12-16）：{@code <程序目录>/.minion/browser/flows/<id>.json}，一个流程一个文件，全局、跨项目。
 * 目录的看管、坏文件跳过并说明、只读不建目录、原子写都在 {@link BrowserJsonStore}；这里只有流程自己的三件事：
 * id、校验（{@link BrowserFlow#problems}，加上「关联的站点档案存不存在」）、规范化。
 *
 * <p>{@link #shared()} 是整个 minion 共用的那一份，它按共用的站点档案（{@link BrowserSiteStore#shared()}）核对 {@code site}。</p>
 */
public final class BrowserFlowStore extends BrowserJsonStore<BrowserFlow> {
    /** 一个流程文件的上限：流程是步骤说明，不是数据 dump */
    static final long MAX_FILE_BYTES = 128 * 1024;

    private static final class Shared {
        static final BrowserFlowStore ONE = new BrowserFlowStore(
                Config.jarDir().resolve(".minion").resolve("browser").resolve("flows"), BrowserSiteStore.shared());
    }

    /** 整个 minion 共用的那一份（<程序目录>/.minion/browser/flows） */
    public static BrowserFlowStore shared() { return Shared.ONE; }

    private final BrowserSiteStore sites;

    /** 不核对关联的站点档案（测试用） */
    public BrowserFlowStore(Path dir) { this(dir, null); }

    /** @param sites 用来核对流程的 site 是不是一份存在的站点档案；null = 不核对 */
    public BrowserFlowStore(Path dir, BrowserSiteStore sites) {
        super(dir, MAX_FILE_BYTES, "流程");
        this.sites = sites;
    }

    /** 现在按哪一份站点档案核对 site；null = 不核对 */
    BrowserSiteStore sites() { return sites; }

    @Override protected String idOf(BrowserFlow flow) { return flow == null || flow.id == null ? "" : flow.id; }

    @Override protected List<String> validate(BrowserFlow flow) {
        List<String> out = new ArrayList<String>(BrowserFlow.problems(flow));
        if (flow != null && flow.site != null && !flow.site.trim().isEmpty() && sites != null && sites.get(flow.site.trim()) == null)
            out.add("site「" + flow.site.trim() + "」没有对应的站点档案（/sites list 看有哪些；或者把 site 去掉）");
        return out;
    }

    /** 读文件时不核对关联的站点档案还在不在：站点档案删了，流程照样列得出（跑的时候取不到 ${site.…} 会说清），不至于悄悄不见 */
    @Override protected List<String> loadProblems(BrowserFlow flow) { return BrowserFlow.problems(flow); }

    @Override protected BrowserFlow normalize(BrowserFlow flow) { return BrowserFlow.normalized(flow); }

    @Override protected BrowserFlow parse(String text) { return PRETTY.fromJson(text, BrowserFlow.class); }

    @Override protected void touch(BrowserFlow clean) { clean.updatedAt = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")); }
}
