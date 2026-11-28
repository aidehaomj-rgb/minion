package com.minion.core.tools;

import org.junit.Test;

import static org.junit.Assert.*;

/** 网页转纯文本（2026-11-29 重做）：头部脚本几百 KB 的现代页面要能读到正文；链接保留；未闭合脚本不漏进正文。
 *  用户实测：旧实现只读前 40KB，搜索页/新闻页读出来是半截脚本，模型只能自己 curl 下来用 sed/grep 抠字。 */
public class HtmlTextTest {
    private static String text(String html) { return WebFetchTool.stripHtml(html, "https://example.com/news/list.html"); }

    @Test public void headScriptsDoNotHideTheBody() {
        StringBuilder sb = new StringBuilder("<html><head><meta charset=\"utf-8\"><title>黄埔山姆_资讯</title>");
        for (int i = 0; i < 4000; i++)
            sb.append("<script type=\"text/javascript\">var a").append(i).append("={\"k\":\"v\"};function f").append(i).append("(){return ").append(i).append(";}</script>\n");
        for (int i = 0; i < 2000; i++) sb.append("<style>.c").append(i).append("{color:#123456;display:none}</style>");
        sb.append("</head><body><ul><li><h3><a href=\"/a/1.html\">广州黄埔山姆会员店提前封顶</a></h3>")
          .append("<p class=\"summary\">项目 <b>提前2个月</b> 封顶，预计 2027 年开业。</p></li></ul></body></html>");
        String out = text(sb.toString());
        assertTrue(out, out.startsWith("标题: 黄埔山姆_资讯\n"));
        assertTrue(out, out.contains("[广州黄埔山姆会员店提前封顶](https://example.com/a/1.html)"));
        assertTrue(out, out.contains("项目 提前2个月 封顶，预计 2027 年开业。"));
        assertFalse(out, out.contains("function f"));
        assertFalse(out, out.contains("color:#"));
    }

    @Test public void unclosedScriptDoesNotLeakIntoText() {
        assertEquals("正文一", text("<html><body><p>正文一</p><script>var leaked=1;if(a<b){x()}"));
        assertEquals("正文二", text("<html><body><p>正文二</p><style>.x{color:red}"));
    }

    @Test public void linksBecomeMarkdownWithAbsoluteAddresses() {
        String out = text("<body>"
                + "<a href=\"/a/1\">绝对路径</a>"
                + "<a href=\"../up/x.html?m=1&amp;n=2\">相对路径</a>"
                + "<a href=\"//cdn.example.com/p\">协议相对</a>"
                + "<a href=\"#top\">页内锚点</a>"
                + "<a href=\"javascript:void(0)\">脚本链接</a>"
                + "<a data-href=\"/wrong\" href=\"/right\">真地址</a>"
                + "<a href=\"/img-only\"><img src=\"/x.png\"></a>"
                + "<a href=\"/pic\"><img alt=\"效果图\" src=\"/y.png\"></a>"
                + "<a href=\"/jump?m=abcdefghijklmnopqrstuvwxyz\"><img alt=\"search-icon\" src=\"/i.png\">真实标题</a>"
                + "<a href=\"/jump?m=abcdefghijklmnopqrstuvwxyz0123456789\" data-mdurl=\"https://real.example.com/a/b.html\">搜索结果的标题</a>"
                + "<a href=\"https://example.com/plain\">https://example.com/plain</a>"
                + "<a href=\"/with space(1)\">带括号空格</a>"
                + "<a>没有地址</a>"
                + "</body>");
        assertTrue(out, out.contains("[绝对路径](https://example.com/a/1) "));
        assertTrue(out, out.contains("[相对路径](https://example.com/up/x.html?m=1&n=2) "));
        assertTrue(out, out.contains("[协议相对](https://cdn.example.com/p) "));
        assertTrue(out, out.contains("页内锚点脚本链接"));
        assertFalse(out, out.contains("#top"));
        assertFalse(out, out.contains("javascript:"));
        assertTrue(out, out.contains("[真地址](https://example.com/right) "));
        assertFalse(out, out.contains("wrong"));
        assertFalse(out, out.contains("img-only"));                      // 没有说明文字的图片链接略过
        assertTrue(out, out.contains("[效果图](https://example.com/pic) "));
        assertTrue(out, out.contains("[真实标题](https://example.com/jump?m=abcdefghijklmnopqrstuvwxyz) "));   // 图标名不当链接文字
        assertTrue(out, out.contains("[搜索结果的标题](https://real.example.com/a/b.html) "));            // data-mdurl 优先于跳转链接
        assertFalse(out, out.contains("0123456789"));
        assertTrue(out, out.contains("https://example.com/plain "));
        assertTrue(out, out.contains("[带括号空格](<https://example.com/with space(1)>) "));
        assertTrue(out, out.endsWith("没有地址"));
    }

    @Test public void baseTagAndRedirectedPageAddressResolveRelativeLinks() {
        assertEquals("[下一页](https://cdn.example.com/doc/p2.html)",
                WebFetchTool.stripHtml("<head><base href=\"https://cdn.example.com/doc/\"></head><body><a href=\"p2.html\">下一页</a></body>",
                        "https://example.com/x.html"));
        assertEquals("[下一页](https://news.example.com/list/p2.html)",
                WebFetchTool.stripHtml("<body><a href=\"p2.html\">下一页</a></body>", "https://news.example.com/list/index.html"));
    }

    @Test public void entitiesAreDecodedExactlyOnce() {
        assertEquals("A & B <tag> \"q\" © 2026 x 中文 &lt; &unknown;",
                text("<p>A &amp; B &lt;tag&gt; &quot;q&quot; &copy; 2026 &nbsp;x&nbsp; &#20013;&#x6587; &amp;lt; &unknown;</p>"));
    }

    @Test public void lessThanFollowedBySpaceStaysText() {
        assertEquals("当 a < b 时", text("<p>当 a < b 时</p>"));
    }

    @Test public void titleCommentsAndTables() {
        String out = text("<title>页标题</title><table><tr><td>名称</td><td>状态</td></tr><tr><td>山姆</td><td>封顶</td></tr></table><!-- 隐藏的注释 -->");
        assertEquals("标题: 页标题\n\n名称 | 状态 |\n山姆 | 封顶 |", out);
    }

    /** 两 MB 以上、六千段脚本的页面：毫秒级扫完、不回溯，正文够量就停 */
    @Test public void hugePageIsProcessedQuicklyAndCapped() {
        StringBuilder sb = new StringBuilder("<html><head><title>大页面</title>");
        String padding = new String(new char[350]).replace('\0', 'x');
        for (int i = 0; i < 6000; i++) sb.append("<script>var s").append(i).append("=\"").append(padding).append("\";</script>");
        sb.append("</head><body>");
        for (int i = 0; i < 3000; i++)
            sb.append("<div class=\"row\"><a href=\"/item/").append(i).append("\">条目").append(i).append("</a><p>第").append(i).append("条的摘要文字，包含山姆会员店的进展。</p></div>");
        sb.append("</body></html>");
        String html = sb.toString();
        assertTrue(html.length() > 2_000_000);
        long start = System.nanoTime();
        String out = WebFetchTool.stripHtml(html, "https://example.com/list");
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue("2MB 页面应在 2 秒内处理完，实际 " + ms + " ms", ms < 2000);
        assertTrue(out, out.startsWith("标题: 大页面\n"));
        assertTrue(out, out.contains("[条目0](https://example.com/item/0)\n第0条的摘要文字"));
        assertTrue(String.valueOf(out.length()), out.length() <= 20000 * 2 + 20000);
        assertFalse(out, out.contains("var s"));
    }

    /** 链接太多时只留前 200 个的地址，其余保留文字 */
    @Test public void linkCountIsCapped() {
        StringBuilder sb = new StringBuilder("<body>");
        for (int i = 0; i < 260; i++) sb.append("<div><a href=\"/n/").append(i).append("\">项").append(i).append("</a></div>");
        sb.append("</body>");
        String out = text(sb.toString());
        assertEquals(200, count(out, "]("));
        assertTrue(out, out.contains("项259"));
    }

    private static int count(String s, String part) {
        int n = 0;
        for (int i = s.indexOf(part); i >= 0; i = s.indexOf(part, i + part.length())) n++;
        return n;
    }

    /** 搜索页/新闻站的顶部导航（短链接行夹着"登录""设置"）：后面有正文时去掉，正文顶到第一行。
     *  整页都是短链接的门户首页不动；不足 6 行的也不动（免得把正文开头的短行当导航） */
    @Test public void leadingNavigationIsRemovedButPortalPagesStay() {
        String nav = "<ul>"
                + "<li><a href=\"/\">首页</a></li><li><a href=\"/news\">新闻</a></li><li><a href=\"/img\">图片</a></li><li>登录</li>"
                + "<li><a href=\"/ai\">AI问答</a></li><li><a href=\"/video\">视频</a></li><li>国内版</li><li><a href=\"/more\">更多</a></li>"
                + "</ul>";
        String body = "<div>找到约 10,000 条结果</div><h3><a href=\"/r1\">广州黄埔首家山姆会员商店提前封顶</a></h3>"
                + "<p>11月6日消息，广州黄埔首家山姆会员商店项目日前实现主体结构封顶，较计划提前两个月。</p>";
        assertEquals("找到约 10,000 条结果\n[广州黄埔首家山姆会员商店提前封顶](https://example.com/r1)"
                        + "\n11月6日消息，广州黄埔首家山姆会员商店项目日前实现主体结构封顶，较计划提前两个月。",
                text("<body>" + nav + body + "</body>"));
        String portal = text("<body>" + nav + "</body>");
        assertTrue(portal, portal.contains("[首页](https://example.com/)"));
        assertTrue(portal, portal.contains("[更多](https://example.com/more)"));
        assertTrue(portal, portal.contains("国内版"));
        assertTrue(text("<body><a href=\"/a\">首页</a><br><a href=\"/b\">新闻</a><br>" + body + "</body>").startsWith("[首页](https://example.com/a)"));
        // 语义导航 <nav> 整块跳过
        assertEquals("正文段落，足够长的一行文字内容。", text("<body><nav><a href=\"/x\">栏目一</a><a href=\"/y\">栏目二</a>导航说明文字</nav><p>正文段落，足够长的一行文字内容。</p></body>"));
    }

    /** "相关搜索"式的链接堆：一整行只有一堆短链接，每条地址两三百字符——整行略过；正常的结果行不受影响 */
    @Test public void linkFarmLinesAreDropped() {
        String farm = "<table><tr><td><a href=\"/s?q=1\">黄埔山姆</a></td><td><a href=\"/s?q=2\">广州黄埔发布</a></td>"
                + "<td><a href=\"/s?q=3\">山姆封顶</a></td><td><a href=\"/s?q=4\">云埔</a></td><td><a href=\"/s?q=5\">封顶时间</a></td></tr></table>";
        String result = "<h3><a href=\"/r1\">黄埔首家山姆会员店预计2028年开业 - 广州市人民政府门户网站</a></h3>"
                + "<p>2026年2月12日 - 广州市人民政府门户网站是由广州市人民政府办公厅主办的网站。</p>";
        String out = text("<body>" + farm + "<div><a href=\"/a\">按焦点排序</a> <a href=\"/b\">按时间排序</a></div>" + result
                + "<div><a href=\"/t1\">安装</a> <a href=\"/t2\">配置</a> <a href=\"/t3\">黄埔首家山姆会员店预计2028年开业并对外营业的官方消息</a> <a href=\"/t4\">封顶</a></div></body>");
        assertFalse(out, out.contains("s?q="));
        assertTrue(out, out.contains("[按焦点排序](https://example.com/a) [按时间排序](https://example.com/b)"));
        assertTrue(out, out.contains("[黄埔首家山姆会员店预计2028年开业 - 广州市人民政府门户网站](https://example.com/r1)"));
        // 四个链接里有一个是长标题：不算链接堆，保留
        assertTrue(out, out.contains("[安装](https://example.com/t1) [配置](https://example.com/t2)"));
    }
}
