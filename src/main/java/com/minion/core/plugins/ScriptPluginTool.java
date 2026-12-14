package com.minion.core.plugins;

import com.google.gson.JsonObject;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.TrustedExecutable;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;
import com.minion.core.tools.Workspace;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 声明式脚本工具（2026-12-07 内网效能升级 W7）：外部包（插件 / 技能）里 {@code tools/<名>.json} 声明的工具。
 * 执行交给 {@link ScriptToolRunner}；这里管的是四重闸门里属于「工具」这一层的几道：
 *
 * <ol>
 *   <li>参数按声明的 JSON Schema 校验（{@link #validateInput}，调度侧在权限确认之前调用）；</li>
 *   <li>执行前按信任规格复核：脚本在批准之后被改过、或批准被撤销，不起进程；</li>
 *   <li>每次调用都要用户确认（{@link #isHighRisk}）——只有声明了 readOnly、确实经过批准、且配置
 *       {@code plugins.scriptTools.readOnlySkipConfirm=true} 时才免确认；声明里写 highRisk=true 的永远确认。
 *       确认之后用户仍可以用权限规则（「总是允许」）放行，口径与 MCP 工具相同；</li>
 *   <li>资源锁：工具不自述只读，调度侧按「未知代码」给它工作区写锁，计划 / 只读回合里不执行。</li>
 * </ol>
 *
 * <p>进程治理（Job、超时强杀、输出截断落盘）在 {@link ScriptToolRunner} 里。这不是 OS 沙箱。
 *
 * <p>环境变量（WP15）：脚本只拿到系统基础项和声明里写明的变量，确认卡上列出这些变量的名字；
 * 声明的必填变量在宿主环境里没有值时，装载和健康检查那一层就不放行，这里不会再遇到。
 *
 * <p>插件的用户配置（WP16）：声明里写了 {@code userConfig} 的工具，运行时才把那几项的值放进子进程的环境
 * （确认卡与批准材料上只列「哪个变量读哪个配置项」）。配置不齐的插件整包不装载，走不到这里。
 */
public final class ScriptPluginTool implements Tool {
    private final ScriptToolDeclaration declaration;
    /** 执行前复核用的信任库；null = 装配方关了信任复核（trust.store.v2=false），不复核，也绝不免确认 */
    private final ProjectTrustStore trust;
    private final boolean readOnlySkipConfirm;
    private final ScriptToolRunner runner;
    private final Workspace workspace;
    private final Path tmpDir;
    private final String origin;

    public ScriptPluginTool(ScriptToolDeclaration declaration, ProjectTrustStore trust, boolean readOnlySkipConfirm,
                            ScriptToolRunner runner, Workspace workspace, Path tmpDir) {
        this.declaration = declaration;
        this.trust = trust;
        this.readOnlySkipConfirm = readOnlySkipConfirm;
        this.runner = runner;
        this.workspace = workspace;
        this.tmpDir = tmpDir;
        this.origin = (ScriptToolDeclaration.KIND_SKILL.equals(declaration.kind) ? "技能 " : "插件 ") + declaration.owner;
    }

    public ScriptToolDeclaration declaration() { return declaration; }

    /** 批准命令里的写法：插件名，或 skill:&lt;技能名&gt; */
    public String ownerKey() { return declaration.ownerKey(); }

    @Override public String name() { return declaration.toolName; }
    @Override public String description() { return "脚本工具（" + origin + "）：" + declaration.description; }
    @Override public JsonObject schema() { return declaration.parameters; }

    @Override public boolean isHighRisk(JsonObject args) {
        if (declaration.alwaysConfirm || !declaration.readOnly || !readOnlySkipConfirm) return true;
        return !approved() || !permitted();   // 免确认只认「声明只读 + 脚本与权限声明的批准都仍然有效」
    }

    /** 不自述只读：脚本能碰任何东西，调度侧给它写锁，计划 / 只读回合里不执行 */
    @Override public boolean isReadOnly(JsonObject args) { return false; }
    @Override public boolean isConcurrencySafe(JsonObject args) { return false; }
    @Override public boolean isDestructive(JsonObject args) { return !declaration.readOnly; }

    @Override public ValidationResult validateInput(JsonObject args) { return declaration.validate(args); }

    /** 确认卡上的说明：哪个包的哪个脚本；WP15：声明了要从宿主环境读取变量时一并列出名字（值不显示） */
    @Override public String riskDetail(JsonObject args) {
        return declaration.toolName + "（" + origin + " 的脚本工具：" + declaration.summary() + "）" + declaration.envNote();
    }

    private boolean approved() {
        TrustedExecutable spec = declaration.spec();
        return trust != null && spec != null && trust.isTrusted(spec);
    }

    /** 所属插件的权限声明（W8）是否仍然有效；技能目录的脚本工具、没声明权限的插件恒为 true */
    private boolean permitted() {
        TrustedExecutable permission = declaration.permissionSpec;
        return permission == null || (trust != null && trust.isTrusted(permission));
    }

    @Override public ToolResult execute(JsonObject args) throws Exception {
        TrustedExecutable spec = declaration.spec();
        if (trust != null && (spec == null || !trust.isTrusted(spec)))
            return ToolResult.errorWithoutSideEffects(declaration.toolName + " 的脚本（或脚本目录）在批准之后发生了变化"
                    + "（或批准已被撤销），重新批准前不执行：/plugin approve " + declaration.ownerKey()
                    // 核对不了（脚本目录里有字节码缓存、符号链接或文件过多）时批准不了，得把原因说出来
                    + (spec == null ? "\n无法核对的原因：" + declaration.unverifiableReason() + "\n处理之后再次调用即可；批准记录不用动" : ""));
        if (!permitted())
            return ToolResult.errorWithoutSideEffects(declaration.toolName + " 所属插件的权限声明在批准之后发生了变化"
                    + "（或批准已被撤销），重新批准前不执行：/plugin approve " + declaration.ownerKey());
        ScriptToolRunner.Outcome o;
        try {
            o = runner.run(declaration, args, workspace, tmpDir);
        } catch (IOException failed) {
            return ToolResult.errorWithoutSideEffects(declaration.toolName + " 没能运行: " + failed.getMessage());
        }
        StringBuilder text = new StringBuilder();
        if (o.timedOut) text.append("脚本超过 ").append(declaration.timeoutSeconds).append(" 秒没有结束，已终止（连同它启动的子进程）。\n");
        else if (o.exitCode != 0) text.append("脚本退出码 ").append(o.exitCode).append('\n');
        String body = o.stdout == null ? "" : o.stdout.trim();
        text.append(body.isEmpty() ? "(脚本没有输出)" : body);
        if (!o.stderr.isEmpty()) text.append("\n[stderr]\n").append(o.stderr);
        // WP15：脚本没继承宿主的全部环境，又没有声明任何变量，还失败了——多半是它悄悄依赖了某个环境变量。把原因指出来
        // （WP16：读了插件用户配置的工具不算——它拿到的已经不只是系统基础项）
        if (!o.ok() && !o.timedOut && !runner.inheritsFullHostEnv() && declaration.env.isEmpty()
                && declaration.userConfig.isEmpty())
            text.append("\n（这个脚本没有继承宿主的全部环境变量，只拿到系统基础项；它如果依赖别的环境变量，"
                    + "要在这个工具的声明里用 env 写明并重新批准）");
        if (!o.ok()) return ToolResult.error(text.toString());
        if (!o.artifacts.isEmpty()) {
            text.append("\n[成果文件]\n");
            for (ToolResult.Artifact artifact : o.artifacts) text.append("- ").append(artifact.path).append('\n');
        }
        ToolResult result = ToolResult.success(text.toString());
        if (!o.artifacts.isEmpty()) result.artifacts = o.artifacts;
        return result;
    }
}
