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
        map.put("artwork","离线生成 SVG/PNG 绘图；读取模板或写出工作区产物，覆盖须确认");
        map.put("sessionrecall","只读检索当前会话历史；按关键词、时间和偏移读取，不修改会话");
        map.put("clipboard","读写系统剪贴板；写入按现有权限确认");
        map.put("codeindex","代码索引、符号与引用检索；按路径和语言只读查询");
        map.put("artifactverification","核验文件、Office、图片、HTTP 与网页证据；文件存在不等于业务正确");
        map.put("computercontrol","桌面 UIA 控件树、查找与操作；写动作经授权，密码值不回读");
        map.put("computerbatch","执行桌面步骤批次；写动作逐步授权，支持取消与状态回执");
        map.put("launchapp","启动明确指定的本机应用；路径与参数须清楚，启动需确认");
        map.put("keyboard","发送键盘文本和按键；可能修改桌面或提交，按现有授权执行");
        map.put("viewimage","读取工作区图片并返回有界视觉内容；不写文件");
        map.put("mouse","发送鼠标移动、点击和滚动；可能改变桌面状态，按现有授权执行");
        map.put("screen","屏幕/窗口截图、OCR 与差异观察；activate=true 非只读");
        map.put("runtimejobs","查看和核验后台作业状态与回执；控制动作按现有权限执行");
        map.put("openurl","用系统浏览器打开明确 URL；不抓取正文，打开动作需确认");
        map.put("dbmysql","MySQL 只读查询；SQL 经 SqlGuard，连接只读，结果分页");
        map.put("dbpostgres","PostgreSQL 只读查询；SQL 经 SqlGuard，连接只读，结果分页");
        map.put("dboracle","Oracle 只读查询；SQL 经 SqlGuard，连接只读，结果分页");
        map.put("excel","Excel/CSV 读取、分析、对账与写出；写操作须 outputPath，分页样本不是全表");
        map.put("chart","按真实数据生成图表；写 PNG/SVG 须 outputPath，输入数据须可核验");
        map.put("browserbatch","按输入表逐行运行已存浏览器流程；start 需总确认，status/stop/list 管批次，支持安全续跑");
        map.put("bash","在工作区执行 shell；仅可证明只读的命令免确认，写入、联网和未知命令按权限确认");
        map.put("grep","按正则搜索文件内容；支持路径、glob、上下文与分页，只读");
        map.put("cron","管理本地计划任务；创建和修改须确认，授权范围由用户控制");
        map.put("askuserquestion","向用户提出结构化选择或澄清问题；等待真实用户回答，不自行编造");
        map.put("browser","浏览器连接、打开、导航与状态；页面语义动作用 BrowserAction");
        map.put("read","读取工作区文本或支持的分页内容；path/offset/limit，full 仅用于显式完整读取");
        SUMMARY=Collections.unmodifiableMap(map);
    }
    static String of(String name,String original) {
        String summary=SUMMARY.get(name==null?"":name.toLowerCase(java.util.Locale.ROOT));
        return summary==null?original:summary;
    }
}
