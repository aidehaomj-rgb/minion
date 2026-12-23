package com.minion.core.tools;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** R2 第二波常驻摘要；仅改变发给模型的展示，不改变工具自身文档与行为。 */
final class CompactToolDescriptions {
    private static final Map<String,String> SUMMARY;
    static {
        Map<String,String> map=new HashMap<String,String>();
        map.put("discovertools","按关键词或名字发现工具并返回完整 Schema；不改变权限");
        map.put("artwork","离线生成 SVG/PNG；读模板或写工作区产物，覆盖须确认");
        map.put("sessionrecall","只读检索会话历史，支持关键词、时间和偏移");
        map.put("clipboard","读写系统剪贴板；写入按现有权限确认");
        map.put("codeindex","代码索引、符号与引用检索；按路径和语言只读查询");
        map.put("artifactverification","核验文件、Office、图片、网页与数据报告；data的expectedText=行数/总计/小计期望或csv真值；存在不等于业务正确");
        map.put("computercontrol","桌面接管、恢复与限时限次授权；恢复须用户确认和有效令牌");
        map.put("computerbatch","执行桌面步骤批次；写动作逐步授权并回执");
        map.put("launchapp","启动指定本机应用，须确认");
        map.put("keyboard","发送键盘文本/按键；写动作须授权");
        map.put("viewimage","读取工作区图片并返回有界视觉内容；不写文件");
        map.put("mouse","发送鼠标移动、点击与滚动；写动作须授权");
        map.put("screen","屏幕/窗口截图与 OCR；activate=true 非只读");
        map.put("runtimejobs","只读查看/核验作业。Never reconnect, retry, cancel or promote UNKNOWN to completed");
        map.put("openurl","用系统浏览器打开明确 URL；不抓取正文，打开动作需确认");
        map.put("dbmysql","MySQL 只读查询/export CSV；覆盖须确认");
        map.put("dbpostgres","PostgreSQL 只读查询/export CSV；覆盖须确认");
        map.put("dboracle","Oracle 只读查询/export CSV；覆盖须确认");
        map.put("excel","Excel/CSV 读取、分析、对账与写出；写操作须 outputPath，分页样本不是全表");
        map.put("chart","按真实数据生成图表；写 PNG/SVG 须 outputPath，输入数据须可核验");
        map.put("browserbatch","逐行运行已存浏览器流程；start 须确认，支持状态、停止与安全续跑");
        map.put("bash","执行工作区 shell；写入、联网和未知命令须确认");
        map.put("grep","按正则搜索文件内容；支持路径、glob、上下文与分页，只读");
        map.put("cron","管理本地计划任务；创建和修改须确认，授权范围由用户控制");
        map.put("askuserquestion","向用户提出结构化问题并等待真实回答");
        map.put("browser","浏览器连接、打开、导航与状态；页面语义动作用 BrowserAction");
        map.put("read","读取工作区文本；path/offset/limit 分页，full 须显式指定");
        SUMMARY=Collections.unmodifiableMap(map);
    }
    static String of(String name,String original) {
        String key=name==null?"":name.toLowerCase(java.util.Locale.ROOT);
        String summary=SUMMARY.get(key);
        if(summary==null)return original;
        if((key.equals("dbmysql")||key.equals("dbpostgres")||key.equals("dboracle"))&&original!=null) {
            int from=original.indexOf('（'),to=from<0?-1:original.indexOf('）',from);
            if(from>=0&&to>from)return summary+"；"+original.substring(from+1,to);
        }
        return summary;
    }
}
