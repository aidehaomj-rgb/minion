package com.minion.core.context;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 可丢弃的本地倒排索引。调用方惰性装载当前项目/会话，绝不自行扫描磁盘。 */
public final class LocalMemoryIndex<T> {
    private final Map<String, Document<T>> documents = new LinkedHashMap<String, Document<T>>();
    private final Map<String, Map<String, Integer>> postings = new HashMap<String, Map<String, Integer>>();
    private long totalLength;
    private long updates;
    private final boolean strictNumericMatch;

    public LocalMemoryIndex(){this(true);}
    public LocalMemoryIndex(boolean strictNumericMatch){this.strictNumericMatch=strictNumericMatch;}

    public static final class Document<T> {
        public final String id, text;
        public final T value;
        private final Map<String, Integer> frequencies;
        private final int length;
        public Document(String id, String text, T value) {
            this.id = id; this.text = text == null ? "" : text; this.value = value;
            frequencies = frequencies(this.text);
            int size = 0;
            for (int n : frequencies.values()) size += n;
            length = Math.max(1, size);
        }
        private Document(String id, Document<T> prior, T value) {
            this.id = id; this.text = prior.text; this.value = value;
            frequencies = prior.frequencies; length = prior.length;
        }
    }

    public static final class Match<T> {
        public final T value;
        public final double score;
        public final boolean exact;
        private Match(T value, double score, boolean exact) { this.value = value; this.score = score; this.exact = exact; }
    }

    public synchronized void put(String id, String text, T value) {
        Document<T> previous = documents.get(id);
        // 正文未变化不重新分词，但核验/过滤所需的 payload 必须更新。
        if (previous != null && previous.text.equals(text)) {
            documents.put(id, new Document<T>(id, previous, value));
            return;
        }
        remove(id);
        Document<T> doc = new Document<T>(id, text, value);
        documents.put(id, doc); totalLength += doc.length; updates++;
        for (Map.Entry<String, Integer> term : doc.frequencies.entrySet()) {
            Map<String, Integer> row = postings.get(term.getKey());
            if (row == null) { row = new HashMap<String, Integer>(); postings.put(term.getKey(), row); }
            row.put(id, term.getValue());
        }
    }

    public synchronized void remove(String id) {
        Document<T> doc = documents.remove(id);
        if (doc == null) return;
        totalLength -= doc.length;
        for (String term : doc.frequencies.keySet()) {
            Map<String, Integer> row = postings.get(term);
            row.remove(id);
            if (row.isEmpty()) postings.remove(term);
        }
    }

    public synchronized void retain(Set<String> ids) {
        for (String id : new ArrayList<String>(documents.keySet())) if (!ids.contains(id)) remove(id);
    }

    public synchronized long updateCount() { return updates; }
    public synchronized int size() { return documents.size(); }

    /** 先召回再由调用方做任务/路径/核验过滤；不提前截断导致有效候选被挤掉。 */
    public synchronized List<Match<T>> search(String query) {
        if (query == null || query.trim().isEmpty() || documents.isEmpty()) return Collections.emptyList();
        String exact = normalize(query);
        Map<String, Double> scores = new HashMap<String, Double>();
        Map<String, Integer> matched = new HashMap<String, Integer>();
        Map<String, Integer> terms = frequencies(query);
        Set<String> meaningful=meaningfulQueryUnits(query);
        double avg = Math.max(1.0, (double) totalLength / documents.size());
        for (String term : terms.keySet()) {
            Map<String, Integer> row = postings.get(term);
            if (row == null) continue;
            double idf = Math.log(1.0 + (documents.size() - row.size() + 0.5) / (row.size() + 0.5));
            for (Map.Entry<String, Integer> hit : row.entrySet()) {
                Document<T> doc = documents.get(hit.getKey());
                double tf = hit.getValue();
                double score = idf * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * doc.length / avg));
                if (term.startsWith("字:")) score *= 0.12;
                scores.put(hit.getKey(), scores.getOrDefault(hit.getKey(), 0.0) + score);
                if (meaningful.contains(term) || exact.length() == 1&&term.startsWith("字:"))
                    matched.put(hit.getKey(), matched.getOrDefault(hit.getKey(), 0) + 1);
            }
        }
        List<Match<T>> out = new ArrayList<Match<T>>();
        for (Map.Entry<String, Double> scored : scores.entrySet()) {
            Document<T> doc = documents.get(scored.getKey());
            String body = normalize(doc.text);
            boolean literal = body.contains(exact);
            int units = matched.getOrDefault(scored.getKey(), 0);
            if (!literal && units == 0) continue;
            if (strictNumericMatch&&hasNumericQuery(exact) && !sharesNumericUnit(exact, body)) continue;
            double numericBoost=numericBoost(exact,body);
            double finalScore=scored.getValue()+(literal?4.0:0.0)+numericBoost;
            if(finalScore<=0)continue;
            out.add(new Match<T>(doc.value,finalScore,literal));
        }
        out.sort(Comparator.comparingDouble((Match<T> h) -> h.score).reversed());
        return out;
    }

    private static final String[][] SYNONYMS={
            {"单元测试","unit tests"},{"单元测试","unit test"},{"单元测试","单测"},{"数据库","资料库"},
            {"周报","每周报告"},{"周报","每周汇报"},{"月报","每月报告"},{"月报","每月汇报"},{"年报","年度报告"},
            {"内网","局域网"},{"外网","互联网"},{"登录","登陆"},{"账号","帐户"},{"部署","发布上线"},
            {"构建","编译"},{"回滚","版本回退"},{"代码审查","代码评审"},{"异常","报错"},{"离线","断网"},
            {"办公自动化","办公自动化系统"},{"工作表","数据表"},{"报表","统计报表"},{"附件","附带文件"},
            {"截图","屏幕截图"},{"网页","网站页面"},{"会话","对话记录"},{"偏好","使用偏好"},{"反馈","纠正意见"},
            {"约定","项目规范"},{"规则","约束规则"},{"任务","工作事项"}
    };
    private static final String[][] WORD_SYNONYMS={
            {"database","数据库"},{"rollback","回滚"},{"code review","代码审查"},{"offline","离线"},
            {"document","文档"},{"spreadsheet","表格"},{"worksheet","工作表"},{"report","报表"},
            {"export","导出"},{"import","导入"},{"attachment","附件"},{"screenshot","截图"},
            {"browser","浏览器"},{"webpage","网页"},{"session","会话"},{"history","历史"},
            {"memory","记忆"},{"preference","偏好"},{"feedback","反馈"},{"project","项目"},
            {"task","任务"},{"file","文件"},{"path","路径"},{"command","命令"},
            {"rule","规则"},{"convention","约定"},{"cache","缓存"},{"log","日志"}
    };

    private static final Pattern[] WORD_SYNONYM_PATTERNS=new Pattern[WORD_SYNONYMS.length];
    static{for(int i=0;i<WORD_SYNONYMS.length;i++)WORD_SYNONYM_PATTERNS[i]=Pattern.compile("\\b"+Pattern.quote(WORD_SYNONYMS[i][0])+"\\b");}
    private static final Pattern WORD=Pattern.compile("[\\p{L}\\p{N}_]+");
    private static final Pattern LATIN_WORD=Pattern.compile("[a-z][a-z0-9_]*");

    /** 小而保守的内置同义词；业务别名由条目 aliases 显式提供。 */
    public static String normalize(String text) {
        String s = Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        for(String[] pair:SYNONYMS)s=s.replace(pair[1],pair[0]);
        for(int i=0;i<WORD_SYNONYMS.length;i++)s=WORD_SYNONYM_PATTERNS[i].matcher(s).replaceAll(WORD_SYNONYMS[i][1]);
        return s.replace('\\', '/');
    }

    private static final Set<String> QUERY_STOP_WORDS=Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "请帮","帮我","我记","你记","记住","记得","请问","一下","这个","那个","这些","那些","我们","你们","它们","咱们",
            "如何","怎么","什么","为何","为什","是否","可以","需要","应该","现在","目前","之前","以后","告诉","说明","相关","有关",
            "内容","情况","东西","问题","工作","进行","处理","使用","根据","通过","对于","以及","或者","如果","因为","所以","已经",
            "还是","就是","不要","没有","给我","查看","查找","检索","回忆","想要","知道","哪些","哪里","何时","我想","想知",
            "the","and","for","with","what","when","where","how","why","please","could","would","about","from","that","this"
    )));

    static Set<String> meaningfulQueryUnits(String query){
        Set<String> out=new HashSet<String>();
        String normalized=normalize(query);
        Matcher words=WORD.matcher(normalized);
        while(words.find()){
            String word=words.group();int[] offsets=codePointOffsets(word);
            boolean han=false;
            for(int i=0;i+1<offsets.length;i++){
                int cp=word.codePointAt(offsets[i]);
                if(Character.UnicodeScript.of(cp)==Character.UnicodeScript.HAN){han=true;break;}
            }
            if(han){
                for(int i=0;i+2<offsets.length;i++){
                    String unit=word.substring(offsets[i],offsets[i+2]);
                    if(!QUERY_STOP_WORDS.contains(unit))out.add(unit);
                }
            }else if(word.length()>=2&&word.length()<=32&&!QUERY_STOP_WORDS.contains(word))out.add(word);
        }
        Matcher latin=LATIN_WORD.matcher(normalized);
        while(latin.find()){
            String word=latin.group();
            if(word.length()>=2&&word.length()<=32&&!QUERY_STOP_WORDS.contains(word))out.add(word);
        }
        return out;
    }

    private static int[] codePointOffsets(String text){
        int[] offsets=new int[text.codePointCount(0,text.length())+1];
        int at=0;for(int i=0;i<offsets.length-1;i++){offsets[i]=at;int cp=text.codePointAt(at);at+=Character.charCount(cp);}
        offsets[offsets.length-1]=text.length();return offsets;
    }

    private static final Pattern NUMBERS = Pattern.compile("[0-9]+");
    private static boolean isAsciiDigit(char c) { return c >= '0' && c <= '9'; }

    /** 与正则 (?<![0-9])number(?![0-9]) 等价：命中位置两侧紧邻字符（若有）都不是 ASCII 0-9；number 为纯数字串。 */
    private static boolean containsBoundedNumber(String body, String number) {
        if (body == null || number == null || number.isEmpty()) return false;
        int from = 0;
        final int len = number.length();
        while (true) {
            int idx = body.indexOf(number, from);
            if (idx < 0) return false;
            boolean leftOk = idx == 0 || !isAsciiDigit(body.charAt(idx - 1));
            int end = idx + len;
            boolean rightOk = end >= body.length() || !isAsciiDigit(body.charAt(end));
            if (leftOk && rightOk) return true;
            from = idx + 1;
        }
    }

    private static double numericBoost(String query, String body) {
        double boost=0;
        Matcher numbers = NUMBERS.matcher(query);
        while (numbers.find()) {
            String number=numbers.group();
            if (containsBoundedNumber(body, number)) boost+=0.8;
            else boost-=0.15;
        }
        return boost;
    }

    private static boolean hasNumericQuery(String query){
        return NUMBERS.matcher(query==null?"":query).find();
    }

    private static boolean sharesNumericUnit(String query,String body){
        Matcher numbers=NUMBERS.matcher(query==null?"":query);
        while(numbers.find()){
            String number=numbers.group();
            if(containsBoundedNumber(body,number))return true;
        }
        return false;
    }

    private static Map<String, Integer> frequencies(String text) {
        Map<String, Integer> out = new HashMap<String, Integer>();
        String normalized=normalize(text);
        Matcher words = WORD.matcher(normalized);
        while (words.find()) {
            String word = words.group();int[] offsets=codePointOffsets(word);
            if (word.length() <= 32) add(out, word);
            for(int i=0;i+1<offsets.length;i++){
                int cp=word.codePointAt(offsets[i]);
                if(Character.UnicodeScript.of(cp)==Character.UnicodeScript.HAN)
                    add(out,"字:"+new String(Character.toChars(cp)));
                if(i+2<offsets.length){
                    int next=word.codePointAt(offsets[i+1]);
                    if(Character.UnicodeScript.of(cp)==Character.UnicodeScript.HAN
                            ||Character.UnicodeScript.of(next)==Character.UnicodeScript.HAN)
                        add(out,word.substring(offsets[i],offsets[i+2]));
                }
            }
        }
        Matcher latin=LATIN_WORD.matcher(normalized);
        while(latin.find())if(latin.group().length()<=32)add(out,latin.group());
        return out;
    }

    private static void add(Map<String, Integer> out, String term) {
        out.put(term, Math.min(20, out.getOrDefault(term, 0) + 1));
    }
}
