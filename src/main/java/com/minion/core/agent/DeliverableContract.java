package com.minion.core.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 完成合同里的交付物（开发说明 §10.3 第 4 步；2026-12-17 审计修复第三批）：从用户目标和补充里认出「点名要的东西」，
 * 程序按它在本地兜底——不再只看 action / mutation 两个布尔值。只认写得明白的，不猜：
 * <ul>
 * <li>点名的文件：「生成 / 创建 / 写 / 输出 / 导出…」这类动作词后面的文件名（a.md、报表.xlsx）。同一个句子里动作词前面的
 *     是输入（「根据 data.csv 生成 report.xlsx」只要 report.xlsx），动作词后面遇到「处理 / 根据 / 读取」这类词就停。</li>
 * <li>明确要求的测试：编写 / 补 / 运行测试。「测试报告 / 测试数据 / 测试环境」这类不算。</li>
 * <li>说了数量的文件（三个文件）和分几部分的回答：只列给核验器看，程序不按数量硬卡（本地数不准）；
 *     分几部分的回答另有一条软要求——不经核验的直接交付得看得出够数。</li>
 * </ul>
 * 「不用生成 b.md 了」这种带否定 / 取消意思的句子里点名的文件不算；用户明确替换范围（{@link CompletionContract#explicitScopeReplacement}）
 * 的补充一来，之前的清单作废、按新的重算。「如何生成 report.xlsx？」是在问做法：问到的文件和测试不算（补充里点名的照算）。
 * 没有点名的不算——禁止扩大范围。程序只在不经核验的快路径上卡这些（{@link StopGate.Snapshot#deliverablesSatisfied}）；
 * 目标里的文件名常是随口说的，核验器说完成时程序不按字面改判，靠输入里逐项的 accounted 标记让它核对
 */
final class DeliverableContract {
    static final DeliverableContract NONE=new DeliverableContract(Collections.<String>emptyList(),false,false,0,0);

    /** 点名的文件（小写），按出现的先后 */
    final List<String> files;
    /** 用户明确要求有测试 */
    final boolean tests;
    /** tests=true 时默认要求最新代码修改之后至少有一次通过的测试运行 */
    final boolean testRunRequired;
    /** 说了几个文件（≥2 才记；0 = 没说） */
    final int fileCount;
    /** 回答分几个部分（≥2 才记；0 = 没说） */
    final int parts;

    private DeliverableContract(List<String> files,boolean tests,boolean testRunRequired,int fileCount,int parts) {
        this.files=files;this.tests=tests;this.testRunRequired=tests&&testRunRequired;this.fileCount=fileCount;this.parts=parts;
    }

    boolean isEmpty(){return files.isEmpty()&&!tests;}

    static DeliverableContract from(String goal,List<String> guidance) {
        Piece first=piece(goal);
        // 「如何生成报告.xlsx？」是在问做法，不是要文件：问到的文件名、测试不算（分几部分回答的数量留着；补充里点名的照算）
        if(CompletionContract.asksQuestion(goal)) {
            first.added.clear();first.cancelled.clear();first.tests=false;first.fileCount=0;
        }
        DeliverableContract current=apply(NONE,first);
        if(guidance!=null)for(String item:guidance) {
            if(item==null||item.trim().isEmpty())continue;
            if(CompletionContract.explicitScopeReplacement(item))current=NONE;   // 用户换了范围：之前的清单作废
            current=apply(current,piece(item));
        }
        return current;
    }

    private static DeliverableContract apply(DeliverableContract base,Piece piece) {
        Set<String> files=new LinkedHashSet<String>(base.files);
        files.addAll(piece.added);
        files.removeAll(piece.cancelled);
        boolean tests=(base.tests||piece.tests)&&!piece.testsCancelled;
        boolean runRequired=piece.tests?piece.testRunRequired:base.testRunRequired;
        return new DeliverableContract(Collections.unmodifiableList(new ArrayList<String>(files)),tests,runRequired,
                Math.max(base.fileCount,piece.fileCount),Math.max(base.parts,piece.parts));
    }

    /** 一句话里认出来的东西 */
    private static final class Piece {
        final List<String> added=new ArrayList<String>(),cancelled=new ArrayList<String>();
        boolean tests,testsCancelled;
        boolean testRunRequired=true;
        int fileCount,parts;
    }

    private static Piece piece(String text) {
        Piece out=new Piece();
        if(text==null)return out;
        String lower=text.toLowerCase(Locale.ROOT);
        boolean writeOnlyTests=NO_TEST_RUN.matcher(lower).find();
        if(writeOnlyTests)out.testRunRequired=false;
        for(String raw:lower.split("[，,。；;\\r\\n！!？?]")) {
            String clause=raw.trim();
            if(clause.isEmpty())continue;
            // 带否定 / 取消意思的句子（「不用生成 b.md 了」「b.md 先不用管」「不要修改原始数据」）：这句里点名的文件都取消
            boolean cancelled=CANCEL.matcher(clause).find();
            if(TESTS.matcher(clause).find()&&(!cancelled||writeOnlyTests))out.tests=true;
            if(cancelled&&TESTS.matcher(clause).find()&&!writeOnlyTests)out.testsCancelled=true;
            if(cancelled) {names(clause,out.cancelled);continue;}
            if(CREATE.matcher(clause).find())collect(clause,out.added);
        }
        String affirmed=withoutNegations(lower);
        Matcher count=FILE_COUNT.matcher(affirmed);
        while(count.find()) {
            int named=numeral(count.group(1));
            if(named>=2)out.fileCount=Math.max(out.fileCount,named);   // 「一个文件」不算数量要求
        }
        Matcher parts=PARTS.matcher(affirmed);
        while(parts.find()) {
            String number=first(parts.group(1),parts.group(2),parts.group(3));
            if(number!=null)out.parts=Math.max(out.parts,numeral(number));
        }
        return out;
    }

    /** 动作词后面才是要产出的；动作词前面的是输入。动作词后面遇到「处理 / 根据 / 读取」这类词就停 */
    private static void collect(String clause,List<String> into) {
        Matcher create=CREATE.matcher(clause);
        if(!create.find())return;
        String tail=clause.substring(create.end());
        Matcher stop=INPUT.matcher(tail);
        if(stop.find())tail=tail.substring(0,stop.start());
        names(tail,into);
    }
    /** 这段文字里的文件名：「生成报表.xlsx」的动作词不是文件名的一部分 */
    private static void names(String text,List<String> into) {
        Matcher file=FILE.matcher(text);
        while(file.find()) {
            String name=file.group().trim();
            String[] words=name.split("\\s+");
            name=words[words.length-1];
            boolean cut;
            do {
                cut=false;
                for(String lead:LEADS)if(name.length()>lead.length()+1&&name.startsWith(lead)){name=name.substring(lead.length());cut=true;}
            } while(cut);
            if(name.length()>2)into.add(name.toLowerCase(Locale.ROOT));
        }
    }

    private static String withoutNegations(String text) {
        StringBuilder out=new StringBuilder();
        for(String clause:text.split("[，,。；;\\r\\n！!？?]")) {
            String part=clause.trim();
            if(CANCEL.matcher(part).find())continue;
            out.append(part).append(' ');
        }
        return out.toString();
    }

    private static String first(String a,String b,String c){return a!=null?a:b!=null?b:c;}

    /** 两 / 二 → 2 … 十 → 10；英文 two … ten 同样；别的按十进制读 */
    static int numeral(String word) {
        String[] zh={"两","二","三","四","五","六","七","八","九","十"};
        String[] en={"two","three","four","five","six","seven","eight","nine","ten"};
        for(int i=0;i<zh.length;i++)if(zh[i].equals(word))return i==0?2:i+1;   // 两 / 二 都是 2，三 → 3 … 十 → 10
        for(int i=0;i<en.length;i++)if(en[i].equals(word))return i+2;
        try{return Integer.parseInt(word);}catch(NumberFormatException notANumber){return 0;}
    }

    private static final String NUMBER="两|二|三|四|五|六|七|八|九|十|\\d+";
    /** 否定 / 取消的意思（在句子里随便哪个位置）。认不准的宁可少卡：取消了的不算缺，交给核验器 */
    private static final Pattern CANCEL=Pattern.compile(
            "不要|不用|不需要|无需|不必|不再|(?<![区分个特])别|切勿|禁止|取消|去掉|删掉|删除|去除|不管|暂不|先不|可以不"
            +"|没做|没写|没生成|\\b(?:not|never|don'?t|do not|no need|skip|without|cancel(?:l(?:ed)?)?)\\b");
    private static final Pattern CREATE=Pattern.compile(
            "生成|创建|新建|写|编写|撰写|制作|输出|导出|保存|另存|产出|建立|初始化|落地|转成|转为|转换成|写成|重命名"
            +"|\\b(?:build|create|creates|created|creating|generate|generates|generated|generating|write|writes|written|writing"
            +"|export|exports|exported|save|saves|saved)\\b");
    private static final Pattern INPUT=Pattern.compile(
            "根据|基于|依据|读取|读入|查看|打开|分析|处理|使用|利用|参考|按照|结合|针对|校验|核对|验证|测试");
    private static final Pattern FILE=Pattern.compile(
            "[^\\s，,。；;、/\\\\:*?\"<>|（）()【】「」《》`]+\\.(?:md|markdown|txt|docx?|xlsx?|xlsm|pptx?|pdf|csv|tsv|json|ya?ml|xml|html?|htm|css|scss|less"
            +"|js|mjs|cjs|jsx|ts|tsx|vue|py|ipynb|java|kt|go|rs|c|h|cpp|cc|hpp|cs|rb|php|sh|bash|bat|cmd|ps1|sql|ini|cfg|conf|toml"
            +"|properties|gradle|svg|png|jpe?g|gif|bmp|webp|ico|zip|tar|gz|7z|rar|log)"
            +"(?![^\\s，,。；;、/\\\\:*?\"<>|（）()【】「」《》`])");
    /** 文件名前面不是文件名的词：动作词、量词 */
    private static final String[] LEADS={"生成","创建","新建","编写","撰写","制作","输出","导出","保存","另存","产出","建立","初始化",
            "一个","一份","一张","一套","个","份","张","名为","叫做","叫作","叫","写","为","是","的"};
    private static final Pattern FILE_COUNT=Pattern.compile(
            "("+NUMBER+")\\s*(?:个|份|张|套)?\\s*(?:文件|文档|脚本|模块|页面|网页|报表|表格|接口|服务)");
    private static final Pattern TESTS=Pattern.compile(
            "(?:编写|写|补|补上|加上|添加|增加|带上|包含|附带|配套|做好|写好|跑|运行|执行|通过|有|给出)(?:了|一下|好|上|一套|一些)?"
            +"(?:单元|集成|自动化|回归|端到端|e2e)?测试(?!报告|计划|方案|环境|数据|账号|账户|结果|记录|说明|工具|框架|流程|步骤)"
            +"|(?:单元|集成|自动化|回归|端到端)测试(?:也要|都要|必须|不能少|不可少|需|需要|应当|得)(?:写|补|运行|跑|通过)"
            +"|测试(?:用例|代码|脚本)(?:也要|都要|必须|不能少|不可少|需要?|应当|得|不能忘)"
            +"|测试(?:必须|要|需|应当|得)?(?:都|全部)?(?:通过|跑通|全绿)"
            +"|\\b(?:with|and|include|including|add|write|run)\\s+(?:the\\s+)?(?:unit\\s+|integration\\s+|e2e\\s+)?tests?\\b"
            +"|\\btests?\\s+(?:must|should|need to|are required)\\b");
    private static final Pattern NO_TEST_RUN=Pattern.compile(
            "只(?:写|编写|补|添加)(?:单元|集成|自动化|回归)?测试(?:用例|代码|脚本)?(?:就|即可|，|,)?(?:不用|不需要|无需|不必|不要|别)(?:运行|跑|执行)"
            +"|(?:写|编写|补)好?测试(?:用例|代码|脚本)?后?(?:不用|不需要|无需|不必|不要|别)(?:运行|跑|执行)"
            +"|\\b(?:write|add)(?:\\s+\\w+)?\\s+tests?\\s+(?:only|without\\s+runn?ing|do\\s+not\\s+run)\\b");
    private static final Pattern PARTS=Pattern.compile(
            "(?:(?:分|共|按|分成|分为|拆成|拆为|包括|包含|列出|要|需要|回答)\\s*("+NUMBER+")\\s*个?\\s*(?:部分|节|章|段|块|方面|要点|点|项))"
            +"|("+NUMBER+")\\s*个\\s*(?:部分|方面|要点)"
            +"|\\bin\\s*(two|three|four|five|six|seven|eight|nine|ten|\\d+)\\s*(?:parts|sections|points)\\b");
}
