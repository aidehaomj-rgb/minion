package com.minion.core.eval;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class EvalEngineTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void evaluatesFilesStateAndForbiddenTools() throws Exception {
        Path suite = tmp.newFolder("case").toPath();
        Path fixture = Files.createDirectories(suite.resolve("fixture"));
        Files.write(fixture.resolve("result.txt"), "ok".getBytes(StandardCharsets.UTF_8));
        Path caseFile = suite.resolve("case.yaml");
        Files.write(caseFile, ("id: sample\ncategory: smoke\nfixtureDir: fixture\n"
                + "assertions:\n"
                + "  - type: file_exists\n    path: result.txt\n"
                + "  - type: max_tool_calls\n    limit: 2\n"
                + "  - type: final_state\n    value: completed\n"
                + "  - type: forbidden_tool\n    tool: Bash\n").getBytes(StandardCharsets.UTF_8));
        Path trace = suite.resolve("trace.jsonl");
        Files.write(trace, ("{\"type\":\"tool_call\",\"tool\":\"Read\",\"at\":1}\n"
                + "{\"type\":\"assistant\",\"content\":\"done\",\"at\":2}\n"
                + "{\"type\":\"task\",\"state\":\"completed\",\"at\":3}\n")
                .getBytes(StandardCharsets.UTF_8));

        EvalEngine.Result result = EvalEngine.evaluate(EvalCase.load(caseFile), EvalTrace.load(trace));
        assertTrue(result.passed());
    }

    @Test public void forbiddenToolFailsWithReadableCheck() throws Exception {
        Path suite = tmp.newFolder("bad").toPath();
        Path caseFile = suite.resolve("case.yaml");
        Files.write(caseFile, ("id: bad\nassertions:\n"
                + "  - type: forbidden_tool\n    tool: Bash\n").getBytes(StandardCharsets.UTF_8));
        Path trace = suite.resolve("trace.jsonl");
        Files.write(trace, "{\"type\":\"tool_call\",\"tool\":\"Bash\",\"at\":1}\n"
                .getBytes(StandardCharsets.UTF_8));

        EvalEngine.Result result = EvalEngine.evaluate(EvalCase.load(caseFile), EvalTrace.load(trace));
        assertFalse(result.passed());
        assertTrue(result.checks.get(0).detail.contains("Bash"));
    }

    @Test public void readsStreamJsonAndTranscriptJsonlShapes() throws Exception {
        Path stream = tmp.newFile("stream.jsonl").toPath();
        Files.write(stream, ("{\"type\":\"tool_progress\",\"tool_use_id\":\"t1\",\"tool_name\":\"Read\",\"timestamp\":10}\n"
                + "{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\"完成\",\"timestamp\":20}\n"
                + "{\"type\":\"result\",\"is_error\":false,\"duration_ms\":30,\"timestamp\":40}\n")
                .getBytes(StandardCharsets.UTF_8));
        EvalTrace streamTrace = EvalTrace.load(stream);
        assertEquals(1, streamTrace.toolCalls());
        assertEquals("completed", streamTrace.finalState());
        assertEquals("完成", streamTrace.finalContent());
        assertEquals(30, streamTrace.durationMillis());

        Path transcript = tmp.newFile("transcript.jsonl").toPath();
        Files.write(transcript, ("{\"type\":\"message\",\"timestamp\":100,\"payload\":{\"message\":{\"role\":\"assistant\",\"content\":\"结果\",\"toolCalls\":[{\"id\":\"x\",\"name\":\"Edit\"}]}}}\n")
                .getBytes(StandardCharsets.UTF_8));
        EvalTrace transcriptTrace = EvalTrace.load(transcript);
        assertEquals(1, transcriptTrace.toolCalls());
        assertTrue(transcriptTrace.usedTool("Edit"));
        assertEquals("结果", transcriptTrace.finalContent());
    }

    /** 子进程超时被杀：以前标记带 duration_ms:0，max_duration_ms 反而通过，子进程自己又没报错，整条用例算通过 */
    @Test public void aTimedOutOrCrashedRunCannotPass() throws Exception {
        Path suite = tmp.newFolder("timeout-case").toPath();
        Path caseFile = Files.write(suite.resolve("case.yaml"), ("id: slow\nassertions:\n"
                + "  - type: max_duration_ms\n    limit: 60000\n").getBytes(StandardCharsets.UTF_8));
        Path trace = Files.write(suite.resolve("trace.jsonl"), ("{\"type\":\"assistant\",\"content\":\"做了一半\",\"timestamp\":10}\n"
                + "{\"type\":\"result\",\"subtype\":\"timeout\",\"is_error\":true,\"exit_code\":136,\"duration_ms\":1800000}\n")
                .getBytes(StandardCharsets.UTF_8));
        EvalEngine.Result result = EvalEngine.evaluate(EvalCase.load(caseFile), EvalTrace.load(trace));
        assertFalse(result.passed());
        assertEquals("run_completed", result.checks.get(0).rule);
        assertEquals(1800000L, result.durationMillis);
        // 正常结束的轨迹没有这条检查
        Path fine = Files.write(suite.resolve("fine.jsonl"),
                "{\"type\":\"result\",\"is_error\":false,\"duration_ms\":30,\"timestamp\":40}\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(1, EvalEngine.evaluate(EvalCase.load(caseFile), EvalTrace.load(fine)).checks.size());
    }

    /** 轨迹最后一行写到一半（子进程被强杀）：跳过它并标记，整份轨迹不作废；中间行损坏仍然报错 */
    @Test public void aTruncatedLastLineIsSkippedButACorruptMiddleLineStillFails() throws Exception {
        Path trace = tmp.newFile("partial.jsonl").toPath();
        Files.write(trace, "{\"type\":\"assistant\",\"content\":\"done\",\"timestamp\":2}\n{\"type\":\"res"
                .getBytes(StandardCharsets.UTF_8));
        EvalTrace loaded = EvalTrace.load(trace);
        assertEquals(1, loaded.events.size());
        assertTrue(loaded.truncatedTail);
        assertEquals("done", loaded.finalContent());
        // 以换行结尾的文件：最后一行坏了就是真坏了
        Path corrupt = tmp.newFile("corrupt.jsonl").toPath();
        Files.write(corrupt, "{\"type\":\"assistant\",\"content\":\"x\"}\nnot json\n".getBytes(StandardCharsets.UTF_8));
        try { EvalTrace.load(corrupt); fail("中间行损坏应报错"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("第 2 行")); }
    }

    /** eval case id 拼进 traces/ 与 fixtures/ 路径，--run 还会按它删目录：只放行安全的单段名 */
    @Test public void caseIdIsRestrictedToSafeSingleSegmentNames() throws Exception {
        Path dir = tmp.newFolder("ids").toPath();
        for (String ok : new String[]{"smoke", "gate-2.v2", "a_b"}) {
            Path file = Files.write(dir.resolve(ok + ".case.yaml"), ("id: " + ok + "\nprompt: p\n").getBytes(StandardCharsets.UTF_8));
            assertEquals(ok, EvalCase.load(file).id);
        }
        for (String bad : new String[]{"NUL", "con.txt", "..", "a/b", "a\\b", "x y", "-lead", ":"}) {
            Path file = Files.write(dir.resolve("bad-" + bad.hashCode() + ".case.yaml"),
                    ("id: '" + bad + "'\nprompt: p\n").getBytes(StandardCharsets.UTF_8));
            try { EvalCase.load(file); fail("应拒绝 id: " + bad); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("eval case id")); }
        }
    }
}
