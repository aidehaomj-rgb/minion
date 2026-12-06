package com.minion.core.tools.data;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.Base64;

/** Offline RFC 5322 MIME and iCalendar drafts; no SMTP, IMAP or calendar server is contacted. */
public final class OfflineDraftTool implements Tool {
    private final Workspace workspace;
    private final CheckpointStore checkpoints;
    public OfflineDraftTool(Workspace workspace, CheckpointStore checkpoints) { this.workspace=workspace; this.checkpoints=checkpoints; }
    public OfflineDraftTool(Workspace workspace) { this(workspace,null); }
    @Override public String name() { return "OfflineDraft"; }
    @Override public String description() {
        return "完全离线生成标准邮件草稿EML和日历事件ICS；email支持中文正文/HTML及工作区附件，calendar支持显式时区、UTC时间和提醒。只写文件，不连接SMTP/IMAP/邮件或日历服务器，不表示已发送或已邀请";
    }
    @Override public JsonObject schema() {
        JsonObject schema=SchemaGenerator.objectSchema("离线邮件与日历草稿",new String[]{"action","outputPath","data"},new String[]{"action"});
        schema.getAsJsonObject("properties").getAsJsonObject("data").addProperty("description",
                "email:{from:可选,to:[地址],cc:[地址],subject,text,html:可选,attachments:[工作区相对文件]}；calendar:{title,start:'2026-12-06 09:00',end:'2026-12-06 10:00',timezone:'Asia/Shanghai',description,location,uid:可选,reminderMinutes:15}。只生成草稿文件");
        return schema;
    }
    @Override public boolean isHighRisk(JsonObject args) {
        String out=text(args,"outputPath");return out.isEmpty()||Files.exists(resolve(out));
    }
    @Override public ToolResult execute(JsonObject args)throws Exception {
        String action=text(args,"action").toLowerCase(Locale.ROOT);Path output=requireOutput(text(args,"outputPath"),action);
        if(Files.exists(output,LinkOption.NOFOLLOW_LINKS))return ToolResult.error("草稿输出必须不存在，不覆盖: "+output);
        JsonObject data=parse(text(args,"data"));String content;
        if("email".equals(action))content=email(data,output);
        else if("calendar".equals(action))content=calendar(data);
        else return ToolResult.error("未知action（支持email/calendar）");
        checkpoint(output,"OfflineDraft."+action);AtomicFiles.writeBytes(output,content.getBytes("email".equals(action)?StandardCharsets.US_ASCII:StandardCharsets.UTF_8));
        return ToolResult.success(("email".equals(action)?"邮件EML草稿":"日历ICS事件")+"已生成: "+output
                +"\nSHA-256="+sha256(output)+"\n仅生成本地文件，未连接服务器、未发送、未邀请；请在对应客户端打开并人工复核。");
    }
    private String email(JsonObject data,Path output)throws Exception {
        List<String> to=addresses(data,"to",true),cc=addresses(data,"cc",false);String from=text(data,"from").trim();
        if(!from.isEmpty())validateAddress(from);String subject=required(data,"subject",998),body=text(data,"text"),html=text(data,"html");
        if(body.isEmpty()&&html.isEmpty())throw new IllegalArgumentException("email需要text或html正文");if(body.length()>1000000||html.length()>1000000)throw new IllegalArgumentException("邮件正文超过100万字符");
        JsonArray attachments=data.has("attachments")&&data.get("attachments").isJsonArray()?data.getAsJsonArray("attachments"):new JsonArray();
        if(attachments.size()>10)throw new IllegalArgumentException("邮件附件最多10个");List<Path> files=new ArrayList<Path>();long total=0;
        for(JsonElement value:attachments){Path file=resolve(value.getAsString());
            if(!PathsGuard.inside(workspace.workDir(),file)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(file))throw new IllegalArgumentException("附件须为工作区普通文件: "+value.getAsString());
            if(file.equals(output))throw new IllegalArgumentException("输出不能作为自身附件");total+=Files.size(file);if(Files.size(file)>50L*1024*1024||total>100L*1024*1024)throw new IllegalArgumentException("单附件限50MB，总附件限100MB");files.add(file);}
        String boundary="----minion-"+UUID.randomUUID(),alternative="----minion-alt-"+UUID.randomUUID();StringBuilder out=new StringBuilder();
        if(!from.isEmpty())header(out,"From",from);header(out,"To",String.join(", ",to));if(!cc.isEmpty())header(out,"Cc",String.join(", ",cc));
        header(out,"Subject",encodeWord(subject));header(out,"Date",new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z",Locale.US).format(new Date()));
        header(out,"Message-ID","<"+UUID.randomUUID()+"@minion.local>");header(out,"MIME-Version","1.0");header(out,"X-Minion-Draft","not-sent");
        header(out,"Content-Type","multipart/mixed; boundary=\""+boundary+"\"");out.append("\r\n");
        out.append("--").append(boundary).append("\r\nContent-Type: multipart/alternative; boundary=\"").append(alternative).append("\"\r\n\r\n");
        mimeText(out,alternative,"plain",body);if(!html.isEmpty())mimeText(out,alternative,"html",html);out.append("--").append(alternative).append("--\r\n\r\n");
        for(Path file:files){String filename=file.getFileName().toString();if(filename.length()>200||filename.indexOf('\r')>=0||filename.indexOf('\n')>=0||filename.indexOf('"')>=0)throw new IllegalArgumentException("附件文件名非法");
            out.append("--").append(boundary).append("\r\nContent-Type: application/octet-stream; name=\"").append(encodeWord(filename)).append("\"\r\n")
                    .append("Content-Transfer-Encoding: base64\r\nContent-Disposition: attachment; filename=\"").append(encodeWord(filename)).append("\"\r\n\r\n")
                    .append(base64Lines(Files.readAllBytes(file))).append("\r\n");}
        out.append("--").append(boundary).append("--\r\n");return out.toString();
    }
    private void mimeText(StringBuilder out,String boundary,String type,String body) {
        out.append("--").append(boundary).append("\r\nContent-Type: text/").append(type).append("; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n")
                .append(base64Lines(body.getBytes(StandardCharsets.UTF_8))).append("\r\n");
    }
    private String calendar(JsonObject data) {
        String title=required(data,"title",500),description=text(data,"description"),location=text(data,"location");if(description.length()>10000||location.length()>1000)throw new IllegalArgumentException("日历描述或地点过长");
        String timezone=text(data,"timezone").trim();if(timezone.isEmpty())timezone="Asia/Shanghai";if(!java.util.Arrays.asList(TimeZone.getAvailableIDs()).contains(timezone))throw new IllegalArgumentException("未知时区: "+timezone);
        Date start=date(required(data,"start",40),timezone),end=date(required(data,"end",40),timezone);if(!end.after(start))throw new IllegalArgumentException("日历end必须晚于start");
        if(end.getTime()-start.getTime()>366L*24*60*60*1000)throw new IllegalArgumentException("单个日历事件最长366天");
        String uid=text(data,"uid").trim();if(uid.isEmpty())uid=UUID.randomUUID()+"@minion.local";if(!uid.matches("[A-Za-z0-9.@_-]{1,200}"))throw new IllegalArgumentException("日历uid格式非法");
        int reminder=integer(data,"reminderMinutes",15);if(reminder<0||reminder>10080)throw new IllegalArgumentException("reminderMinutes须为0到10080");
        SimpleDateFormat utc=new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'",Locale.ROOT);utc.setTimeZone(TimeZone.getTimeZone("UTC"));List<String> lines=new ArrayList<String>();
        lines.add("BEGIN:VCALENDAR");lines.add("VERSION:2.0");lines.add("PRODID:-//Minion//Offline Draft//ZH");lines.add("CALSCALE:GREGORIAN");lines.add("METHOD:PUBLISH");
        lines.add("BEGIN:VEVENT");lines.add("UID:"+uid);lines.add("DTSTAMP:"+utc.format(new Date()));lines.add("DTSTART:"+utc.format(start));lines.add("DTEND:"+utc.format(end));
        lines.add("SUMMARY:"+icsEscape(title));if(!description.isEmpty())lines.add("DESCRIPTION:"+icsEscape(description));if(!location.isEmpty())lines.add("LOCATION:"+icsEscape(location));
        lines.add("BEGIN:VALARM");lines.add("TRIGGER:-PT"+reminder+"M");lines.add("ACTION:DISPLAY");lines.add("DESCRIPTION:"+icsEscape(title));lines.add("END:VALARM");
        lines.add("END:VEVENT");lines.add("END:VCALENDAR");StringBuilder out=new StringBuilder();for(String line:lines)out.append(fold(line)).append("\r\n");return out.toString();
    }
    private Date date(String raw,String timezone) {
        SimpleDateFormat format=new SimpleDateFormat(raw.contains("T")?"yyyy-MM-dd'T'HH:mm":"yyyy-MM-dd HH:mm",Locale.ROOT);format.setLenient(false);format.setTimeZone(TimeZone.getTimeZone(timezone));
        try{return format.parse(raw);}catch(ParseException e){throw new IllegalArgumentException("日期须为yyyy-MM-dd HH:mm或yyyy-MM-ddTHH:mm: "+raw);}
    }
    private List<String> addresses(JsonObject data,String name,boolean required) {
        List<String> result=new ArrayList<String>();Set<String> unique=new HashSet<String>();JsonArray values=data.has(name)&&data.get(name).isJsonArray()?data.getAsJsonArray(name):new JsonArray();
        if(required&&values.size()==0)throw new IllegalArgumentException("email需要非空to数组");if(values.size()>100)throw new IllegalArgumentException("收件人最多100个");
        for(JsonElement value:values){String address=value.getAsString().trim();validateAddress(address);if(!unique.add(address.toLowerCase(Locale.ROOT)))throw new IllegalArgumentException("收件人重复: "+address);result.add(address);}return result;
    }
    private void validateAddress(String address) {if(!address.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[A-Za-z0-9.-]{1,190}\\.[A-Za-z]{2,63}"))throw new IllegalArgumentException("邮件地址非法或含换行: "+address);}
    private Path requireOutput(String raw,String action) {
        if(raw==null||raw.trim().isEmpty())throw new IllegalArgumentException("缺少outputPath");Path output=resolve(raw);
        String extension=output.getFileName().toString().toLowerCase(Locale.ROOT);String expected="email".equals(action)?".eml":".ics";
        if(!PathsGuard.inside(workspace.workDir(),output)||!extension.endsWith(expected))throw new IllegalArgumentException("outputPath须为工作区内"+expected);
        try{if(output.getParent()!=null)Files.createDirectories(output.getParent());}catch(Exception e){throw new IllegalArgumentException("无法创建草稿目录",e);}return output;
    }
    private Path resolve(String raw){return PathsGuard.resolve(workspace.cwd().toString(),raw==null?"":raw).toAbsolutePath().normalize();}
    private void checkpoint(Path output,String reason)throws Exception{if(checkpoints!=null)checkpoints.create(output,reason);}
    private static JsonObject parse(String raw){JsonObject data=new Gson().fromJson(raw,JsonObject.class);if(data==null)throw new IllegalArgumentException("data须为JSON对象");return data;}
    private static String required(JsonObject data,String name,int max){String value=text(data,name).trim();if(value.isEmpty()||value.length()>max||value.indexOf('\r')>=0||value.indexOf('\n')>=0)throw new IllegalArgumentException(name+"为空、过长或含换行");return value;}
    private static int integer(JsonObject data,String name,int fallback){if(!data.has(name))return fallback;int value=data.get(name).getAsInt();if(data.get(name).getAsDouble()!=value)throw new IllegalArgumentException(name+"须为整数");return value;}
    private static String text(JsonObject data,String name){return data.has(name)&&!data.get(name).isJsonNull()?data.get(name).getAsString():"";}
    private static void header(StringBuilder out,String name,String value){out.append(name).append(": ").append(value).append("\r\n");}
    static String encodeWord(String value) {
        StringBuilder out=new StringBuilder(),chunk=new StringBuilder();int bytes=0;
        for(int offset=0;offset<value.length();){int codePoint=value.codePointAt(offset);String part=new String(Character.toChars(codePoint));int size=part.getBytes(StandardCharsets.UTF_8).length;
            if(bytes+size>30&&chunk.length()>0){appendWord(out,chunk.toString());chunk.setLength(0);bytes=0;}chunk.append(part);bytes+=size;offset+=Character.charCount(codePoint);}
        if(chunk.length()>0)appendWord(out,chunk.toString());return out.toString();
    }
    private static void appendWord(StringBuilder out,String value){if(out.length()>0)out.append("\r\n ");out.append("=?UTF-8?B?").append(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))).append("?=");}
    private static String base64Lines(byte[] bytes){String encoded=Base64.getEncoder().encodeToString(bytes);StringBuilder out=new StringBuilder();for(int at=0;at<encoded.length();at+=76){if(at>0)out.append("\r\n");out.append(encoded,at,Math.min(encoded.length(),at+76));}return out.toString();}
    private static String icsEscape(String value){return value.replace("\\","\\\\").replace("\r\n","\\n").replace('\r',' ').replace("\n","\\n").replace(";","\\;").replace(",","\\,");}
    static String fold(String line) {
        StringBuilder out=new StringBuilder(),part=new StringBuilder();int bytes=0,limit=75;
        for(int offset=0;offset<line.length();){int cp=line.codePointAt(offset);String value=new String(Character.toChars(cp));int size=value.getBytes(StandardCharsets.UTF_8).length;
            if(bytes+size>limit){out.append(part).append("\r\n ");part.setLength(0);bytes=1;limit=74;}part.append(value);bytes+=size;offset+=Character.charCount(cp);}return out.append(part).toString();
    }
    private static String sha256(Path file)throws Exception{java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");byte[] bytes=Files.readAllBytes(file);StringBuilder out=new StringBuilder();for(byte b:digest.digest(bytes))out.append(String.format(Locale.ROOT,"%02x",b&0xff));return out.toString();}
}
