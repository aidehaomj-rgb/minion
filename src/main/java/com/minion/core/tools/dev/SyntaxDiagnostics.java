package com.minion.core.tools.dev;

import com.google.gson.JsonParser;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.TextFiles;
import com.minion.core.tools.Workspace;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Fast, offline, non-executing checks used immediately after edits. */
public final class SyntaxDiagnostics {
    private SyntaxDiagnostics(){}

    /** JS/TS：这些关键字后面出现的 / 是正则字面量的开头，不是除法 */
    private static final Set<String> REGEX_KEYWORDS=new HashSet<String>(Arrays.asList(
            "return","case","typeof","instanceof","in","of","new","delete","void","throw","do","else","yield","await"));

    public static String check(Workspace workspace,Path file){
        if(file==null)return "";
        try{
            Path root=java.nio.file.Paths.get(workspace.workDir()).toAbsolutePath().normalize();
            Path real=file.toAbsolutePath().normalize();
            if(!PathsGuard.inside(root.toString(),real)||!Files.isRegularFile(real))return "";
            if(Files.size(real)>2L*1024*1024)return "";
            String text=TextFiles.decode(Files.readAllBytes(real)).text;
            String ext=extension(real);
            String problem="";
            if("json".equals(ext)){
                try{JsonParser.parseString(text);}catch(RuntimeException e){problem="JSON 解析失败: "+e.getMessage();}
            }else if("yaml".equals(ext)||"yml".equals(ext)){
                try{
                    for(Object ignored:new org.yaml.snakeyaml.Yaml().loadAll(text)){ }
                }catch(RuntimeException e){problem="YAML 解析失败: "+e.getMessage();}
            }else if(Arrays.asList("java","js","ts","jsx","tsx","kt","kts","c","cc","cpp","h","hpp","cs","go","rs","py").contains(ext)){
                problem=bracketProblem(text,ext);
            }
            return problem.isEmpty()?"":real.getFileName()+"："+problem;
        }catch(Exception failed){
            return file.getFileName()+"：诊断失败 "+failed.getMessage();
        }
    }

    private static String bracketProblem(String text,String language){
        Deque<Character> stack=new ArrayDeque<Character>();
        boolean single=false,doubleQuote=false,backtick=false,lineComment=false,blockComment=false;
        String triple="";
        boolean python="py".equals(language),rust="rs".equals(language);
        boolean js=Arrays.asList("js","ts","jsx","tsx").contains(language);
        // 三引号字符串：Python、Java 文本块、Kotlin 原始字符串、C# 原始字符串。以前只认 Python，
        // Java 文本块里的每个 " 都按普通字符串开/闭来数，块里有一个落单的引号或一个撇号，后面的代码就全部数错
        boolean tripleQuotes=python||Arrays.asList("java","kt","kts","cs").contains(language);
        for(int i=0;i<text.length();i++){
            char c=text.charAt(i),n=i+1<text.length()?text.charAt(i+1):0;
            if(lineComment){if(c=='\n')lineComment=false;continue;}
            if(blockComment){if(c=='*'&&n=='/'){blockComment=false;i++;}continue;}
            if(!triple.isEmpty()){
                // 连续四个以上引号时前一个是内容、最后三个才是结束（"""" = 一个引号 + 结束符）
                if(text.startsWith(triple,i)&&!(i+3<text.length()&&text.charAt(i+3)==triple.charAt(0))){triple="";i+=2;}
                else if(c=='\\')i++;
                continue;
            }
            if(single||doubleQuote||backtick){
                if(c=='\\'){i++;continue;}
                if((single&&c=='\'')||(doubleQuote&&c=='"'))single=doubleQuote=false;
                if(backtick&&c=='`')backtick=false;
                continue;
            }
            if(!python&&c=='/'&&n=='/'){lineComment=true;i++;continue;}
            if(c=='/'&&n=='*'){blockComment=true;i++;continue;}
            if(js&&c=='/'){
                int p=i-1;while(p>=0&&Character.isWhitespace(text.charAt(p)))p--;
                boolean regex=p<0||"=(:,[!&|?{};>".indexOf(text.charAt(p))>=0;
                if(!regex&&p>=0&&(Character.isLetter(text.charAt(p))||text.charAt(p)=='_')){
                    // return /[(]/ 、 case /x/: 、 typeof /x/ 后面的斜杠是正则不是除法
                    int s=p;while(s>=0&&(Character.isLetterOrDigit(text.charAt(s))||text.charAt(s)=='_'))s--;
                    regex=REGEX_KEYWORDS.contains(text.substring(s+1,p+1));
                }
                if(regex){
                    boolean inClass=false;
                    for(i=i+1;i<text.length();i++){
                        char r=text.charAt(i);
                        if(r=='\\'){i++;continue;}
                        if(r=='[')inClass=true;
                        else if(r==']')inClass=false;
                        else if(r=='/'&&!inClass){break;}
                        else if(r=='\n')break;
                    }
                    continue;
                }
            }
            if(python&&c=='#'){lineComment=true;continue;}
            if((tripleQuotes&&text.startsWith("\"\"\"",i))||(python&&text.startsWith("'''",i))){
                triple=text.substring(i,i+3);i+=2;continue;
            }
            if(c=='`'&&!python){backtick=true;continue;}
            if(c=='\''){
                if(rust&&n!=0&&n!='\\'&&(Character.isLetter(n)||n=='_')
                        &&!(i+2<text.length()&&text.charAt(i+2)=='\'')){
                    // Rust lifetime such as 'a, not an unterminated character literal.
                    continue;
                }
                single=true;continue;
            }
            if(c=='"'){doubleQuote=true;continue;}
            if(c=='{'||c=='['||c=='(')stack.push(c);
            else if(c=='}'||c==']'||c==')'){
                char want=c=='}'?'{':c==']'?'[':'(';
                if(stack.isEmpty()||stack.pop()!=want)return "括号不匹配（位置 "+(i+1)+"）";
            }
        }
        if(!stack.isEmpty())return "存在未闭合的括号";
        return "";
    }

    private static String extension(Path file){
        String name=file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot=name.lastIndexOf('.');
        return dot<0?"":name.substring(dot+1);
    }
}
