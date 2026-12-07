package com.minion.core.plugins;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 插件依赖解析（2026-12-07 内网效能升级 W8）：从要装的那个插件出发做深度优先的传递解析，全程只看
 * 「已安装的」与「本地市场里的」，不联网。结果按「被依赖的在前」排好，照着顺序装就不会出现先装了依赖方；
 * 循环依赖、版本冲突、缺依赖都在动任何文件之前报清楚。
 *
 * <p>版本冲突的口径：一个插件名在这次解析里只能定下一个版本，所有人对它的约束都要满足——包括别的
 * <b>已安装</b>插件对它的约束（升级一个公共依赖不能把别的插件弄坏）。
 */
final class PluginDependencies {
    private PluginDependencies() { }

    /** 解析结果 */
    static final class Plan {
        /** 要装的插件，被依赖的在前，最后一个是要装的那个 */
        final List<PluginManifest> order = new ArrayList<PluginManifest>();
        /** 其中属于自动安装的依赖（不含最后一个） */
        final List<String> dependencies = new ArrayList<String>();
        /** 已安装、版本也满足、这次直接沿用的依赖 */
        final List<String> reused = new ArrayList<String>();

        /** 自动安装的依赖的「名@版本」列表 */
        List<String> dependencyLabels() {
            List<String> out = new ArrayList<String>();
            for (PluginManifest m : order) if (dependencies.contains(m.name)) out.add(m.name + "@" + m.version);
            return out;
        }
    }

    /** 怎么找已安装的插件与本地市场里的插件（由 PluginInstaller 提供） */
    interface Sources {
        /** 已安装的版本号；没装 = null */
        String installedVersion(String name);
        /** 已安装版本的清单（读不出来抛 IOException）；没装 = null */
        PluginManifest installedManifest(String name) throws IOException;
        /** 本地市场里的清单；没有 = null */
        PluginManifest marketManifest(String name);
        /** 所有已安装插件的清单（冲突复核用；读不出来的跳过） */
        List<PluginManifest> allInstalled();
    }

    /**
     * @param root 要装的那个插件（市场里的，或离线包解出来的）
     * @throws IOException 缺依赖 / 版本不满足 / 循环依赖 / 版本冲突，消息即失败说明
     */
    static Plan resolve(PluginManifest root, Sources sources) throws IOException {
        Plan plan = new Plan();
        Resolver resolver = new Resolver(plan, sources);
        resolver.visit(root, root.name);
        plan.order.add(root);
        // 冲突复核：别的已安装插件对这次定下版本的插件的约束也要满足
        for (PluginManifest installed : sources.allInstalled()) {
            if (installed.name.equals(root.name) || resolver.visited.contains(installed.name)) continue;
            for (Map.Entry<String, String> requirement : installed.dependencies.entrySet()) {
                String chosen = resolver.chosen.get(requirement.getKey());
                if (chosen != null && !PluginVersion.satisfies(chosen, requirement.getValue()))
                    throw new IOException("版本冲突：已安装的 " + installed.name + " 要求 " + requirement.getKey() + " "
                            + requirement.getValue() + "，而 " + root.name + " 这次要用 " + requirement.getKey() + "@"
                            + chosen + "（装了它 " + installed.name + " 就坏了；本地市场没有同时满足两边的版本）");
            }
        }
        return plan;
    }

    private static final class Resolver {
        final Plan plan;
        final Sources sources;
        /** 这次解析定下版本的插件 → 版本（已满足的已安装版本，或这次要装的版本） */
        final Map<String, String> chosen = new LinkedHashMap<String, String>();
        /** 已经把依赖核对过的插件 */
        final java.util.Set<String> visited = new java.util.HashSet<String>();
        /** 正在走的那条依赖链（查循环） */
        final Deque<String> stack = new ArrayDeque<String>();

        Resolver(Plan plan, Sources sources) {
            this.plan = plan;
            this.sources = sources;
        }

        void visit(PluginManifest plugin, String path) throws IOException {
            if (visited.contains(plugin.name)) return;
            stack.push(plugin.name);
            chosen.put(plugin.name, plugin.version);
            try {
                for (Map.Entry<String, String> requirement : plugin.dependencies.entrySet()) {
                    String name = requirement.getKey(), constraint = requirement.getValue();
                    if (stack.contains(name))
                        throw new IOException("循环依赖: " + path + " → " + name + "（" + chain() + name + "）");
                    String settled = chosen.get(name);
                    if (settled != null) {
                        if (!PluginVersion.satisfies(settled, constraint))
                            throw new IOException("版本冲突：" + plugin.name + " 要求 " + name + " " + constraint
                                    + "，而同一次安装里 " + name + " 已定为 " + settled
                                    + "（本地市场没有同时满足两边的版本）");
                        continue;
                    }
                    String installedVersion = sources.installedVersion(name);
                    if (installedVersion != null && PluginVersion.satisfies(installedVersion, constraint)) {
                        chosen.put(name, installedVersion);
                        plan.reused.add(name);
                        visit(sources.installedManifest(name), path + " → " + name);   // 它自己的依赖也要核对
                        continue;
                    }
                    PluginManifest source = sources.marketManifest(name);
                    if (source != null && PluginVersion.satisfies(source.version, constraint)) {
                        chosen.put(name, source.version);
                        visit(source, path + " → " + name);
                        plan.order.add(source);          // 后序：它自己的依赖都排在它前面
                        plan.dependencies.add(name);
                        continue;
                    }
                    String version = source != null ? source.version : installedVersion;
                    if (version == null)
                        throw new IOException("缺少依赖 " + name + "（本地市场无此插件，禁止联网解析）");
                    throw new IOException("依赖 " + name + " " + PluginVersion.describeError(version, constraint)
                            + "（" + plugin.name + " 要求）");
                }
            } finally {
                stack.pop();
                visited.add(plugin.name);
            }
        }

        /** 这条依赖链从哪里走下来的（栈顶是当前插件） */
        private String chain() {
            List<String> links = new ArrayList<String>();
            for (String link : stack) links.add(link);
            return String.join(" → ", links) + " → ";
        }
    }
}
