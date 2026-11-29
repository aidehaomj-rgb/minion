package com.minion.core.tools;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class ToolOutputTest {

    @Test public void streamCoalescesAndFlushes() {
        final List<String> chunks = new ArrayList<String>();
        try (ToolOutput.Scope ignored = ToolOutput.bind((chunk, stderr) -> chunks.add(chunk))) {
            ToolOutput.Stream stream = ToolOutput.stream();
            stream.emit("a", false);
            stream.emit("b", false);
            stream.flush();
        }
        assertEquals(1, chunks.size());
        assertEquals("ab", chunks.get(0));
    }

    @Test public void bindingIsInheritedByReaderThread() throws Exception {
        final List<String> chunks = new ArrayList<String>();
        try (ToolOutput.Scope ignored = ToolOutput.bind((chunk, stderr) -> chunks.add(chunk))) {
            Thread reader = new Thread(() -> {
                ToolOutput.Stream stream = ToolOutput.stream();
                stream.emit("worker-output", false);
                stream.flush();
            });
            reader.start();
            reader.join();
        }
        assertEquals(1, chunks.size());
        assertEquals("worker-output", chunks.get(0));
    }
}
