package com.minion.core.cli;

import com.minion.core.config.Config;
import com.minion.core.plugins.PluginConfigStore;
import com.minion.core.plugins.PluginDataStore;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginManifest;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.plugins.PluginUserConfig;
import com.minion.core.plugins.PluginValidator;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * {@code minion plugin config …}（能力补齐 WP16）：没有界面时管插件的用户配置——脚本、批处理、无人值守的机器上用。
 * 界面、无界面、SDK 读写的是同一份（{@link PluginConfigStore}）。
 * {@code minion plugin validate …}（能力补齐 WP18）：作者 / 管理员用的包体检，见 {@link PluginValidator}。
 *
 * <pre>
 * minion plugin config &lt;插件名&gt;                          看它声明了哪些配置项、现在缺什么
 * minion plugin config set &lt;插件名&gt; &lt;配置项&gt; &lt;值&gt;       非敏感项
 * minion plugin config set &lt;插件名&gt; &lt;配置项&gt;              敏感项：从标准输入读第一行
 * minion plugin config unset &lt;插件名&gt; &lt;配置项&gt;
 * minion plugin config purge &lt;插件名&gt;                      抹掉它的全部配置与密钥
 * minion plugin validate &lt;目录|.zip&gt;                     包体检：装不装得上、合不合打包脚本的规矩、装上去之后会怎样
 * </pre>
 *
 * <p>敏感项的值不接受写在命令行上（会留在 shell 历史和进程列表里）：写了就拒绝，退出码 1。
 * 清单里敏感项只显示有没有设置，保存成功也不回显值。出错是退出码 1 + stderr 上一句说明；成功 0。
 * 看清单时配置不齐（缺必填项）也是退出码 1，方便脚本判断。体检不通过也是退出码 1。
 */
public final class PluginCli {

    private PluginCli() { }

    private static final String USAGE = "用法: minion plugin config <插件名>（它声明了哪些配置项、现在缺什么）\n"
            + "      minion plugin config set <插件名> <配置项> <值>（非敏感项）\n"
            + "      minion plugin config set <插件名> <配置项>（敏感项：从标准输入读第一行，例如 < 文件，或 echo 值 | ）\n"
            + "      minion plugin config unset <插件名> <配置项>\n"
            + "      minion plugin config purge <插件名>（抹掉它的全部配置与密钥）\n"
            + "      minion plugin data（有哪些数据目录、用了多少）｜minion plugin data show <插件名>｜"
            + "minion plugin data purge <插件名>（删掉它的数据目录）\n"
            + "      minion plugin validate <目录|.zip>（作者用的包体检：装不装得上、合不合打包脚本的规矩、装上去之后会怎样；"
            + "合格 0，不合格 1）";

    public static int run(String[] args) {
        return run(args, jarDir(), System.out, System.err, System.in);
    }

    /** PluginCli 所在 jar（IDE 下是 classes 目录）的上级目录，与 Boot 的口径一致 */
    static Path jarDir() {
        try {
            Path dir = Paths.get(PluginCli.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
            return dir != null ? dir : Paths.get(".");
        } catch (Exception e) {
            return Paths.get(".");
        }
    }

    /** 同上；输出与输入给测试替换。返回进程退出码 */
    static int run(String[] args, Path jarDir, java.io.PrintStream out, java.io.PrintStream err, InputStream in) {
        try {
            return execute(args, jarDir, out, in);
        } catch (Exception failed) {
            err.println("[minion] " + (failed.getMessage() == null ? failed.toString() : failed.getMessage()));
            return 1;
        }
    }

    /** 参数：{@code config <子命令> <插件名> …} 或 {@code data [list|show|purge] <插件名>}；没有子命令、只给插件名 = 看清单 */
    private static int execute(String[] args, Path jarDir, java.io.PrintStream out, InputStream in) throws Exception {
        String[] rest = args == null ? new String[0] : args;
        if (rest.length >= 1 && "data".equals(rest[0])) return data(rest, jarDir, out);
        if (rest.length >= 2 && "validate".equals(rest[0])) return validate(rest[1], jarDir, out);
        if (rest.length < 2 || !"config".equals(rest[0])) return usage(out);
        String sub = rest[1];
        String plugin = rest.length > 2 ? rest[2] : "";
        boolean known = "set".equals(sub) || "unset".equals(sub) || "purge".equals(sub);
        if (!known && rest.length == 2) return list(sub, jarDir, out);
        if ("set".equals(sub) && rest.length >= 4)
            return set(plugin, rest[3], rest.length > 4 ? rest[4] : null, jarDir, out, in);
        if ("unset".equals(sub) && rest.length == 4) {
            Schema s = schema(plugin, jarDir);
            boolean removed = s.store.unset(s.plugin, s.schema, rest[3]);
            out.println(removed ? "已清除 " + s.plugin + " 的 " + rest[3] : s.plugin + " 的 " + rest[3] + " 本来就没有存过值");
            return 0;
        }
        if ("purge".equals(sub) && rest.length == 3) {
            Schema s = schema(plugin, jarDir);
            out.println(s.store.purge(s.plugin, s.schema));
            return 0;
        }
        return usage(out);
    }

    /**
     * {@code minion plugin validate <目录|.zip>}（能力补齐 WP18）：作者 / 管理员用的包体检（{@link PluginValidator}）——
     * 不安装、不执行任何脚本。体检通过 0；不通过 1；路径找不到 / 不成样子 1。结论打在标准输出上，一句一行
     */
    private static int validate(String target, Path jarDir, PrintStream out) throws IOException {
        Path path;
        try {
            path = Paths.get(target);
        } catch (java.nio.file.InvalidPathException unparsable) {
            throw new IOException("路径不成样子: " + target);
        }
        Config config = Config.load(jarDir);
        // 只要程序目录的两个口径（受信公钥、要不要强制验签）；不开正式的配置存储和密钥库——空跑用的都在临时目录里
        PluginInstaller installer = new PluginInstaller(jarDir, new PluginMarketplace(jarDir), config.pluginsRequireSignature());
        PluginValidator.Report report = PluginValidator.validate(installer, config.secretStoreV2(), path);
        for (String line : report.lines()) out.println(line);
        return report.valid() ? 0 : 1;
    }

    private static int usage(java.io.PrintStream out) {
        out.println(USAGE);
        return 1;
    }

    /**
     * {@code minion plugin data …}（能力补齐 WP16 第 5 条）：插件的数据目录。清单和 show 成功是 0（show 的插件没有数据目录是 1）；
     * purge 删掉了是 0、本来就没有是 1
     */
    private static int data(String[] rest, Path jarDir, java.io.PrintStream out) throws IOException {
        Config config = Config.load(jarDir);
        PluginInstaller installer = new PluginInstaller(jarDir, new PluginMarketplace(jarDir),
                config.pluginsRequireSignature(), config.secretStoreV2());
        PluginDataStore store = installer.dataStore();
        if (store == null) throw new IOException("这里没有接入插件数据目录");
        java.util.Set<String> installed = new java.util.HashSet<String>();
        for (PluginInstaller.Installed i : installer.installed()) installed.add(i.name);
        String sub = rest.length > 1 ? rest[1] : "";
        if (sub.isEmpty() || "list".equals(sub) && rest.length == 2) {
            out.println(store.listing(installed));
            return 0;
        }
        if ("show".equals(sub) && rest.length == 3) {
            String plugin = rest[2];
            out.println(store.detail(plugin, installed.contains(plugin)));
            return store.marker(plugin) == null && !java.nio.file.Files.isDirectory(store.dir(plugin)) ? 1 : 0;
        }
        if ("purge".equals(sub) && rest.length == 3) {
            String plugin = rest[2];
            boolean removed = store.purge(plugin);
            out.println(removed ? store.purgedMessage(plugin) : PluginDataStore.nothingToPurge(plugin));
            return removed ? 0 : 1;
        }
        return usage(out);
    }

    /** 一个已安装插件的配置声明与存储；没安装、没声明各是一句错 */
    private static Schema schema(String plugin, Path jarDir) throws IOException {
        Config config = Config.load(jarDir);
        PluginInstaller installer = new PluginInstaller(jarDir, new PluginMarketplace(jarDir),
                config.pluginsRequireSignature(), config.secretStoreV2());
        PluginInstaller.Installed installed = null;
        for (PluginInstaller.Installed i : installer.installed()) if (i.name.equals(plugin)) installed = i;
        if (installed == null) throw new IOException("未安装: " + plugin);
        PluginUserConfig schema;
        try {
            schema = PluginManifest.load(installed.cacheDir).userConfigSchema();
        } catch (IOException invalid) {
            throw invalid;
        } catch (Exception unreadable) {
            throw new IOException("插件 " + plugin + " 的 manifest 读不出来: " + unreadable.getMessage());
        }
        if (schema == null || schema.fields.isEmpty()) throw new IOException("插件 " + plugin + " 没有声明用户配置（userConfig）");
        return new Schema(installed.name, schema, installer.configStore());
    }

    private static final class Schema {
        final String plugin;
        final PluginUserConfig schema;
        final PluginConfigStore store;

        Schema(String plugin, PluginUserConfig schema, PluginConfigStore store) {
            this.plugin = plugin;
            this.schema = schema;
            this.store = store;
        }
    }

    private static int list(String plugin, Path jarDir, java.io.PrintStream out) throws IOException {
        Schema s = schema(plugin, jarDir);
        out.println("插件 " + s.plugin + " 的用户配置（敏感项只显示有没有设置）：");
        Map<String, String> status = s.store.status(s.plugin, s.schema);
        for (PluginUserConfig.Field f : s.schema.fields.values())
            out.println("  " + f.key + "  " + f.title + "：" + f.summary() + (f.description.isEmpty() ? "" : "；" + f.description)
                    + "；现在 " + status.get(f.key));
        String problem = s.store.problem(s.plugin, s.schema);
        out.println("现在的状态：" + (problem == null ? "配置可用，这个插件按这份配置装载" : problem));
        return problem == null ? 0 : 1;
    }

    private static int set(String plugin, String key, String value, Path jarDir, java.io.PrintStream out, InputStream in)
            throws IOException {
        Schema s = schema(plugin, jarDir);
        PluginUserConfig.Field field = s.schema.fields.get(key);
        if (field == null)
            throw new IOException("插件 " + s.plugin + " 没有声明配置项 " + key + "（minion plugin config " + s.plugin + " 查看）");
        if (field.sensitive) {
            if (value != null)
                throw new IOException("「" + key + "」是敏感配置项，值不要写在命令行上（会留在 shell 历史和进程列表里）。"
                        + "省略值、从标准输入读：minion plugin config set " + s.plugin + " " + key
                        + " < 文件，或 echo 值 | minion plugin config set " + s.plugin + " " + key);
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line = reader.readLine();
            s.store.set(s.plugin, s.schema, key, line == null ? "" : line);
            out.println("已保存 " + s.plugin + " 的 " + key + "（敏感项的值不回显）");
            return 0;
        }
        if (value == null)
            throw new IOException("没有给 " + key + " 的值（用法: minion plugin config set " + s.plugin + " " + key + " <值>）");
        s.store.set(s.plugin, s.schema, key, value);
        out.println("已保存 " + s.plugin + " 的 " + key);
        return 0;
    }
}
