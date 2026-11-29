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
}
