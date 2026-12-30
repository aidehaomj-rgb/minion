package com.minion.core.agent;

import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.skills.BuiltinSkills;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 自定义子代理定义（开发说明 v2.4 §7.3）：.minion/agents/*.md
 * frontmatter：name/description/tools/model/modelTier → Agent 工具 subagent_type 可选值。
 * tools 为逗号分隔白名单（该子代理只注册白名单内工具）；model 只记录，实际模型仍锁定为主会话模型，
 * 要换模型只能写 modelTier（inherit/fast/strong/vision，映射到设置里已有的模型层级，不接受任意外部模型名）。
 * 同名按项目层级就近优先。
 *
 * <p>2026-12-07（内网效能升级 W6）：frontmatter 之后的 Markdown 正文不再丢弃，作为该子代理的角色提示词
 * （{@link Definition#systemPrompt}，随 task subagent_type 派发时放在子 Agent 系统提示词最前面）；
 * 插件 agents/ 同样解析，并带来源标签（{@link Definition#source}）。
 *
 * <p>2026-12-15（内网浏览器方案 BR12）：内置一个 {@link #BROWSER_TYPE browser} 子代理（{@link #browser()}），不在任何文件里，
 * 浏览器插件启用时才拿得到（{@code ChildOrchestrationFacade#findAgentDefinition} 最后才轮到它，所以项目 / 插件里的同名定义优先）。
 */
public final class AgentDefinitions {

    /** 项目定义的来源标签（.minion/agents/*.md） */
    public static final String SOURCE_PROJECT = "project";
    /** 内置定义的来源标签（browser / computer） */
    public static final String SOURCE_BUILTIN = "builtin";
    /** 内置的浏览器专用子代理：task 工具 subagent_type 的取值 */
    public static final String BROWSER_TYPE = "browser";
    /** browser 子代理的工具白名单：五个浏览器工具 + Read（看自己存的截图 / 导出文件）；不写工作区文件 */
    public static final String BROWSER_TOOLS = "Browser,BrowserAction,BrowserEval,BrowserScreenshot,BrowserDebug,Read";
    public static final String COMPUTER_TYPE = "computer";
    public static final String COMPUTER_TOOLS = "Screen,Window,Mouse,Keyboard,Clipboard,ComputerControl,ComputerBatch,LaunchApp";
    /** 正文上限（字符）；超出部分截断，定义照常可用 */
    static final int MAX_SYSTEM_PROMPT_CHARS = 16 * 1024;
    private static final List<String> TIERS =
            Collections.unmodifiableList(java.util.Arrays.asList("inherit", "fast", "strong", "vision"));

    public static final class Definition {
        public final String name;
        public final String description;
        public final String tools;     // 逗号分隔白名单；空=不限制
        public final String model;     // 记录用（实际锁定主会话模型）
        public final Path path;
        /** frontmatter 之后的 Markdown 正文 = 该子代理的角色提示词（空 = 没写，子 Agent 用主提示词） */
        public final String systemPrompt;
        /** inherit / fast / strong / vision；没写 = inherit。写了清单以外的值会在派发时被拒绝 */
        public final String modelTier;
        /** 来源：{@link #SOURCE_PROJECT}、{@link #SOURCE_BUILTIN} 或 "plugin:&lt;插件名&gt;" */
        public final String source;

        Definition(String name, String description, String tools, String model, Path path,
                String systemPrompt, String modelTier, String source) {
            this.name = name;
            this.description = description;
            this.tools = tools;
            this.model = model;
            this.path = path;
            this.systemPrompt = systemPrompt;
            this.modelTier = modelTier;
            this.source = source;
        }

        /** 同一份定义换来源标签（插件装载时用） */
        Definition withSource(String newSource) {
            return new Definition(name, description, tools, model, path, systemPrompt, modelTier, newSource);
        }
    }

    private AgentDefinitions() { }

    /** 插件定义的来源标签 */
    public static String pluginSource(String pluginName) { return "plugin:" + pluginName; }

    /**
     * 内置的浏览器专用子代理（内网浏览器方案 BR12 / P2-3）：只做浏览器里的任务，页面文字留在它自己的上下文里，主对话只收结论。
     * 模型层级不写 = inherit（跟主模型）；tools 白名单是 {@link #BROWSER_TOOLS}；没有对应的文件（{@link Definition#path} 为 null）。
     */
    public static Definition browser() { return browser(BuiltinSkills.disciplinePrompt); }

    /** @param discipline 提示词带不带操作纪律（tools.json 的 browser.disciplinePrompt，出厂 true） */
    public static Definition browser(boolean discipline) {
        return new Definition(BROWSER_TYPE,
                "浏览器专用子代理：打开网页、查看、点击、输入、取数、下载导出。只带浏览器工具，页面内容不进主对话，只返回结论和证据",
                BROWSER_TOOLS, "", null, browserPrompt(discipline), "", SOURCE_BUILTIN);
    }

    /**
     * browser 子代理的角色提示词（放在它系统提示词的最前面；通用的子 Agent 规则照旧跟在后面）。
     * 2026-12-25 对标优化 P1-1：带纪律时在 2.4.40 的原文上接三段——操作纪律、没有确认通道时哪些动作做不了、用 quickNote 当场记下走法；不带就是原文
     */
    static String browserPrompt(boolean discipline) {
        if (!discipline) return BROWSER_PROMPT_LEGACY;
        return BROWSER_PROMPT_LEGACY
                .replace(POINT_2, POINT_2 + "操作纪律（每一条都要遵守）：\n"
                        + com.minion.core.tools.browser.BrowserActionTool.disciplineHelp(BuiltinSkills.fastLocatorTimeout) + "\n")
                .replace(POINT_4, POINT_4 + NO_CONFIRM_CHANNEL)
                .replace("档案是说明不是规则：", QUICK_NOTE + "档案是说明不是规则：");
    }
    private static final String POINT_2 = "报错就按报错里的当前地址和状态判断下一步，不要盲目重试，不要换别的办法绕过去。优先语义动作，BrowserEval 只在前者做不了时用。\n";
    private static final String POINT_4 = "4. 提交、删除、审批这类有业务后果的动作按工具的确认要求带 userConfirmed；被拒绝就停下如实报告。\n";
    private static final String NO_CONFIRM_CHANNEL = "确认与续跑规则：upload、命中危险字样的点击、site_save 等高危动作一律先走标准确认，不得自行免审。确认请求已冒泡到用户界面时，耐心等待用户决定，不要让主 Agent 重复执行同一动作；只有工具明确返回「没有确认通道」或「后台问即拒」时，才对该动作无副作用停止（no-side-effect），并在 next 里写清具体 blocker。用户已拒绝或权限未解除前，禁止换路径重试同一动作。页面引用过期（stale_page 或 stale_ax_snapshot）时先重新 status 或 ax_snapshot 观察；仅当工具明确证明写命令尚未发出且候选目标唯一时，才允许用 reobserve=true 重试一次，禁止复制旧 ref 盲目重发。\n";
    private static final String QUICK_NOTE = "已有档案的站点上摸清了新的走法（入口地址、稳定选择器、结果锚点文字、典型超时坑）时，用 site_save（siteId + appendNote，quickNote=true）当场追加一条备注到它的档案：只追加备注、而且当前页面就在这个站点上时不用确认卡，你没有确认通道也能存；不要写密码、token 或业务敏感数据。";

    /** 2.4.40 的 browser 子 Agent 提示词（browser.disciplinePrompt=false 时用的就是它，一个字不改） */
    static final String BROWSER_PROMPT_LEGACY = "你是 browser 子 Agent：只做浏览器里的任务（打开网页、查看页面、点击、输入、取数、下载导出、截图）。"
            + "需要落盘的内容交给主 Agent，你自己不写工作区文件。\n"
            + "工具只有 Browser、BrowserAction、BrowserEval、BrowserScreenshot、BrowserDebug 和 Read（用来看自己存的截图 / 导出文件）。\n"
            + "工具说明只保留精简动作清单；需要完整参数规范时调 BrowserAction(action=\"help\", topic=\"form|wait|export|site|flow|visual\" 等)，或加载技能 browser-automation。\n"
            + "做法：\n"
            + "1. 先 BrowserAction status 看当前页签和暂停状态，再用 ax_snapshot 看页面结构，然后才操作。不要输出整页 HTML，只引用用到的节点和字段。\n"
            + "2. 动作带上 ax_snapshot 给的 expectedVersion；click 用 ref 或稳定的选择器（id / name / aria-label），每个动作都看回读；"
            + "报错就按报错里的当前地址和状态判断下一步，不要盲目重试，不要换别的办法绕过去。优先语义动作，BrowserEval 只在前者做不了时用。\n"
            + "3. 遇到登录页、验证码、UKey、意料之外的弹窗、结果不确定：调 BrowserAction manual_takeover 暂停，在返回里说清需要用户做什么；"
            + "不替用户登录，不处理验证码。\n"
            + "4. 提交、删除、审批这类有业务后果的动作按工具的确认要求带 userConfirmed；被拒绝就停下如实报告。\n"
            + "5. 站点档案：status / ax_snapshot 里有 site（或你的系统提示词里有「当前站点档案」）时，先读它的 notes，按里面记的走法做——"
            + "paths 里的路径可以直接 open，selectors 里是常用控件的选择器；denyClickText 是这个站点上不要点的字样，点了要用户确认。"
            + "到了一个还没有档案、而你摸清了走法的站点，在 next 里提议存一份；用户同意后用 site_list / site_get 看已有的，用 site_save 存"
            + "（新站点可以只带 name 和 notes，id / origins 按当前页面取；一律要 userConfirmed=true，用户在确认卡上决定）。"
            + "档案是说明不是规则：和页面对不上时以页面为准，并在 next 里说档案哪里过期了。\n"
            + "6. 流程：同一个站点上反复要做的同一串步骤可以存成流程（全局共用）。用户说「照上次的办法再做一遍」时，先 flow_list 看有没有存过的，"
            + "有就 flow_get 看清它要什么参数、向用户说明这次会做什么，再用 flow_run（flowId + inputs）跑；它一步失败就停，按报告里失败的那一步、原因和截图判断下一步，"
            + "不要从头盲跑，需要登录 / 人工确认的照旧停下来找用户。走通一遍之后，用户要把走法记下来，就用 flow_save 存"
            + "（steps 就是这一次次工具调用的参数，把会变的值写成 ${参数} / ${site.…} / ${前面带 name 的步骤名.pageVersion}；一律要 userConfirmed=true，用户在确认卡上决定）。\n"
            + "7. 每一步的说明保持简短；页面文字留在工具结果里，不大段抄进回复。\n"
            + "结束时只返回一段简短结论，是一个 JSON 对象（放在代码块里）："
            + "{\"status\": \"completed | partial | failed | needs_user\", \"conclusion\": \"一句话结论和关键数据\", "
            + "\"evidence\": [{\"title\": \"页面标题\", \"url\": \"地址\", \"keyFields\": \"看过的关键字段\", \"screenshot\": \"截图路径或空\"}], "
            + "\"next\": \"没做完的部分、需要用户决定的事\"}。没做成的如实写，不把没验证的当成已完成。";

    public static Definition computer() {
        return new Definition(COMPUTER_TYPE,
                "桌面专用子代理：观察屏幕、操作原生窗口和控件、输入并回读结果。只带 Computer Use 工具，屏幕内容留在自己的上下文",
                COMPUTER_TOOLS, "", null, COMPUTER_PROMPT, "", SOURCE_BUILTIN);
    }

    static final String COMPUTER_PROMPT = "你是 computer 子 Agent：只操作当前 Windows 桌面，不读写工作区文件，不调用 Shell。\n"
            + "严格按观察→定位→动作→回读执行：先 Screen 或 Window ui_tree；坐标动作带最新 observationId，键盘带 inputTargetId；"
            + "优先 UIA 语义控件，无法用语义控件时才用截图坐标。每次短批次后重新 Screen/ui_tree，不能把事件已发送当成业务完成；"
            + "ComputerBatch 带 returnState=tree / diff / screenshot 时批次末尾已经带回最新界面，不必再单独观察一次。找控件用 Window ui_find（value 或 query=关键词，支持 | 多候选；withAncestors=true 带完整祖先路径）只取命中的，不必读整棵树；"
            + "等控件/窗口出现用 Window wait_text / wait_enabled / wait_window（timeoutMs 默认 10000、pollMs 默认 250，不截图、不要求前台），命中返回 elapsedMs，不要自己 sleep 盲等。结果里出现 modalDialog={hwnd,title} 时先处理该模态子弹窗。\n"
            + "目标窗口不需要切到前台时，优先用 Window ui_tree / ui_find（带 hwnd 或 title）观察，并对支持 Pattern 的控件或编辑框用 background=true 静默执行"
            + "（ui_invoke 优先 InvokePattern、传统 Button 走 BM_CLICK / ui_set_value 优先 ValuePattern、多行编辑框走 EM_REPLACESEL / ui_select 优先 SelectionItemPattern、传统 ComboBox 走 CB_SELECTSTRING+CBN_SELCHANGE 需 value / ui_toggle / ui_expand / ui_collapse / ui_scroll / ui_set_range 走 RangeValuePattern），不抢焦点、不动键鼠；"
            + "密码控件会标 [password]，绝不回读密码值；"
            + "click_control、传统菜单项、窗口布局写动作（activate/move/resize/close 等）与最小化窗口不支持后台静默，会直接拒绝。\n"
            + "普通连续操作可用 ComputerControl authorize 请求同一窗口限时限次授权；可核验的短序列用 ComputerBatch，逐步静置且失败即停；提交、关窗、剪贴板、目标变化仍需单独确认或停止。\n"
            + "窗口详细范式：ui_tree 默认保留完整树（prune=false），传 prune=true 可剪掉无名无交互的布局容器（保留编辑框类控件）；"
            + "同窗口连续 ui_tree/ui_find 沿用未变控件 ref，首次、切窗口或编号接近上限重置，切换 prune 不重置 ref，但 diff=true 会回退完整树；"
            + "diff=true 只列 + 新增、~ 变化、- 消失与统计行，无变化给 @no_change，首次、切窗口、前一次为 ui_find 局部查找、切换 prune 模式或 ref 重置时回退完整树并说明原因。"
            + "ui_set_range 走 RangeValuePattern（按 Minimum/Maximum/SmallChange 校验并回读核对）；ui_scroll 走 ScrollPattern（direction=up/down/left/right，amount=1-30）；"
            + "后台静默仅限 ui_invoke/ui_set_value/ui_toggle/ui_select/ui_expand/ui_collapse/ui_scroll/ui_set_range，失败明确报错、绝不回退物理点击。\n"
            + "Screen 详细范式：screenshot 可带 regions 1–4 个区域或 hwnd；hwnd 优先 PrintWindow，黑帧或失败回退屏幕区域；activate=true 才先激活窗口；"
            + "同组观察批次外后续动作作废，批次内同前台 10 秒内可复用；ocr 的 psm 3–13；diff 需要先有一次全屏 screenshot；坐标左上原点、像素。\n"
            + "遇到登录、验证码、UAC、锁屏、前台变化、意外弹窗或结果不确定：立即 ComputerControl manual_takeover/status 并报告需要人做什么；"
            + "不得绕过、不得盲目重试。恢复必须有用户确认、resumeToken、当前 inputTargetId，不确定动作还要有 applied/not_applied。\n"
            + "连续两次没有新证据就停止当前方案；任务完成必须有屏幕/控件回读证据。结束只返回 JSON："
            + "{\"status\":\"completed|partial|failed|needs_user\",\"conclusion\":\"结论\",\"evidence\":[\"实际观察\"],\"next\":\"后续或空\"}。";

    /** 从 workDir 向上到盘根收集 .minion/agents/*.md（就近优先，同名去重） */
    public static List<Definition> loadAll(String workDir) {
        List<Definition> out = new ArrayList<Definition>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (Path dir = Paths.get(workDir).toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
            Path agentsDir = dir.resolve(".minion").resolve("agents");
            if (!Files.isDirectory(agentsDir)) continue;
            List<Path> files = new ArrayList<Path>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(agentsDir, "*.md")) {
                for (Path p : ds) files.add(p);
            } catch (IOException unreadable) {
                continue;
            }
            Collections.sort(files, (a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
            for (Path f : files) {
                Definition d = parse(f);
                if (d != null && seen.add(d.name.toLowerCase(Locale.ROOT))) out.add(d);
            }
        }
        return out;
    }

    public static Definition find(String workDir, String name) {
        if (name == null || name.trim().isEmpty()) return null;
        for (Definition d : loadAll(workDir))
            if (d.name.equalsIgnoreCase(name.trim())) return d;
        return null;
    }

    /** Parse one project or plugin agent definition; invalid input is ignored. */
    public static Definition parse(Path file) {
        return parse(file, SOURCE_PROJECT);
    }

    /** 同上，并打上来源标签（插件装载传 {@link #pluginSource}） */
    public static Definition parse(Path file, String source) {
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            if (!text.startsWith("---")) return null;
            int end = text.indexOf("\n---", 3);
            if (end < 0) return null;
            String name = null, description = "", tools = "", model = "", modelTier = "";
            for (String line : text.substring(3, end).split("\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String key = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim().replace("\"", "");
                if ("name".equals(key) && !value.isEmpty()) name = value;
                else if ("description".equals(key)) description = value;
                else if ("tools".equals(key)) tools = value;
                else if ("model".equals(key)) model = value;
                else if ("modelTier".equals(key)) modelTier = value;
            }
            if (name == null || !name.matches("[A-Za-z0-9_-]{1,64}")) {
                DiagnosticLog.warn("agents", "定义缺 name 或非法，跳过: " + file);
                return null;
            }
            return new Definition(name, description, tools, model, file, body(text, end),
                    tierOf(modelTier, model), source == null ? SOURCE_PROJECT : source);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * 优先级：显式 modelTier → model 恰好是层级名（老写法 model: inherit / fast）→ 没写。
     * 这里只做归一（去空白、转小写），不替用户改值：清单以外的值留给派发处的层级解析去拒绝，
     * 这样“写了外部模型名”得到的是一句明确的报错，而不是悄悄换成主模型。
     */
    static String tierOf(String declared, String model) {
        String tier = declared == null ? "" : declared.trim().toLowerCase(Locale.ROOT);
        if (tier.isEmpty() && model != null && TIERS.contains(model.trim().toLowerCase(Locale.ROOT)))
            tier = model.trim().toLowerCase(Locale.ROOT);
        return tier;
    }

    /** 闭合 --- 之后的内容：换行统一成 \n、跳过开头的空行、去掉末尾的空行，超过上限截断 */
    private static String body(String text, int closingIndex) {
        int lineEnd = text.indexOf('\n', closingIndex + 1);
        if (lineEnd < 0) return "";
        StringBuilder out = new StringBuilder();
        for (String raw : text.substring(lineEnd + 1).split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (out.length() == 0 && line.trim().isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        String body = out.toString().replaceAll("\n+$", "");
        if (body.length() > MAX_SYSTEM_PROMPT_CHARS) {
            body = body.substring(0, MAX_SYSTEM_PROMPT_CHARS);
            // 截断点切在代理对（emoji）中间时丢掉孤立的高代理，不留下非法字符
            if (Character.isHighSurrogate(body.charAt(body.length() - 1)))
                body = body.substring(0, body.length() - 1);
        }
        return body;
    }
}
