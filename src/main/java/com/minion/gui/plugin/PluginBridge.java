package com.minion.gui.plugin;

import com.minion.core.plugins.PluginManifest;
import com.minion.core.plugins.PluginMarketplace;

import java.util.List;

/**
 * 「扩展插件包」面板与装配方之间的桥（2026-12-07 内网效能升级 W9）。界面上的实现是 {@code SessionManager#pluginBridge()}
 * （它知道 jar 目录、配置、信任库与各个会话）；单测可以给别的实现。
 *
 * <p>线程约定：除 {@link #reload} 外，方法都由面板的<b>后台线程</b>调用——里面的文件 I/O、解压、克隆、健康检查
 * 不在界面线程上跑。{@link #reload} 在哪个线程上调都可以：扫盘装载放在后台线程，回到界面线程对各会话生效，
 * 然后在界面线程上调用回调。
 *
 * <p>例外是三个只读内存、不读盘的方法：{@link #lastInstalled}、{@link #pending}、{@link #approvalText}，
 * 界面线程上也可以调（审批弹窗是在重载生效之后、界面线程上决定弹不弹的）。
 */
public interface PluginBridge {

    /** 列表里一行要显示的全部数据（后台线程上一次取齐，界面线程只负责摆） */
    final class Row {
        public String name;
        public String version;
        /** 来源：本地目录 / ZIP / 内网 Git（认不出的写市场名） */
        public String source;
        /** 贡献能力：「技能 2、子代理 1、命令 1、脚本工具 1、Hook 1、MCP 1」；什么都没有 = 空串 */
        public String contributions;
        /** 权限声明的摘要（已启用的带批准状态）；没声明 = 空串 */
        public String permissions;
        /** 健康检查：「健康」或「异常：…」 */
        public String health;
        public boolean enabled;
        public boolean healthy;
        /** 缓存里有更早的版本可以回退 */
        public boolean canRollback;
        /** 还有几项权限声明 / 可执行能力没批准（没启用的插件没有待批准项） */
        public int pending;
        /** WP16：声明了用户配置（这样的插件在行上才有「配置…」） */
        public boolean userConfig;
    }

    /** 已安装的包插件（安装记录里的顺序） */
    List<Row> rows();

    /** 已登记的离线市场源 */
    List<PluginMarketplace.Source> markets();

    /** 某个市场源里的插件 */
    List<PluginManifest> marketPlugins(PluginMarketplace.Source market);

    /** 登记市场源：type 为 directory（本地目录）或 git（内网 git 服务器地址，当场克隆）。返回一句结果 */
    String addMarket(String name, String type, String location);

    String removeMarket(String name);

    /** git 市场源 git pull --ff-only；directory 直接读目录，无需更新 */
    String updateMarket(String name);

    /** 启停一个包插件（经 PluginControl；只改落盘状态，生效靠后面的 reload）。返回一句结果 */
    String enable(String plugin, boolean enabled);

    /** 安装（经 PluginControl）：参数是一个存在的 .zip 文件就按离线包导入，否则到已登记的市场里找同名插件（含传递依赖）。返回一句结果 */
    String install(String nameOrArchive);

    /** 最近一次装成功的插件名（.zip 导入时参数是文件路径，界面要从这里拿名字）；没装过 = null */
    String lastInstalled();

    String uninstall(String plugin);

    /** 回退到上一个版本。返回一句结果 */
    String rollback(String plugin);

    /** 按当前落盘状态装载，并对所有会话生效（命令、Hook、MCP、脚本工具立即；技能与子代理定义各会话下一轮起） */
    void reload(Runnable done);

    /** 它还有几项权限声明 / 可执行能力没批准 */
    int pending(String plugin);

    /** 审批弹窗的正文：逐项列出要执行什么（权限声明在第一项） */
    String approvalText(String plugin);

    /** 批准它的全部待批准项（指纹写进 jar 目录的用户级信任库）。返回一句结果；之后要 reload 才生效 */
    String approve(String plugin);

    /** 详情：健康、来源、贡献、权限声明、每项可执行能力要执行什么与批准状态、依赖 */
    String detail(String plugin);

    /** WP16：这个插件的用户配置声明；没声明（或读不出来）= null。后台线程 */
    com.minion.core.plugins.PluginUserConfig userConfig(String plugin);

    /** WP16：设置页配置表单要的数据（元数据、非敏感项现在的值、敏感项有没有设置、现在哪里不齐）。没声明用户配置 = null。后台线程 */
    PluginConfigForm.Model configForm(String plugin);

    /** WP16：保存配置表单上的改动（敏感项的值进密钥库，配置文件里只留引用）。返回一句结果，失败以「失败」开头。后台线程 */
    String saveConfig(String plugin, PluginConfigForm.Change change);
}
