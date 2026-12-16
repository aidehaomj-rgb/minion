package com.minion.gui.session;

import com.minion.core.config.WorkspaceManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

/**
 * 测试用的工作空间表（能力补齐 WP10）：读进来之后把当前空间（default）的项目路径指到临时目录——程序目录下的 {@code project/}。
 *
 * <p>缺省的项目路径是 "."，也就是进程当前目录；跑测试时它是仓库根。不指走的话，会话的运行期状态
 * （{@code checkpoints/}、{@code traces/}、{@code reports/}、{@code reliability/}、{@code progress/}……）
 * 会写进仓库根的 {@code .minion/}，工具写的文件落在仓库里（{@code sample.txt}、{@code result.txt}），
 * 每跑一遍都多出一些会话目录（12-10 记在后续待完善清单 §5 第 7 条）。
 *
 * <p>路径放在程序目录下面，是临时的、随程序目录一起清；同一个程序目录再读一次（模拟重启）得到的是同一个项目路径。
 */
final class TempWorkspaces {
    private TempWorkspaces() { }

    static WorkspaceManager load(Path jar) {
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = jar.resolve("project");
        try {
            Files.createDirectories(project);
        } catch (IOException cannotCreate) {
            throw new UncheckedIOException("测试工作空间建不出临时目录: " + project, cannotCreate);
        }
        assertTrue("测试工作空间指不到临时目录: " + project,
                ws.update(ws.currentName(), project.toString(), null, null));
        return ws;
    }
}
