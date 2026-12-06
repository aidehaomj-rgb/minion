package com.minion.core.tools.data;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class OfficeBatchConversionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path input(String name) throws Exception {
        Path file = tmp.getRoot().toPath().resolve(name);
        Files.write(file, new byte[]{1});
        return file;
    }

    @Test public void convertsValidFilesAndKeepsPerFileFailureReceipt() throws Exception {
        Path a = input("a.docx"), b = input("b.docx"), out = tmp.newFolder("out").toPath();
        OfficeBatchConversion.Converter converter = source -> {
            if (source.equals(b)) throw new IllegalStateException("simulated office failure");
            Path pdf = tmp.getRoot().toPath().resolve("made.pdf");
            Files.write(pdf, "%PDF-1.4\n%%EOF".getBytes(StandardCharsets.UTF_8));
            return new OfficeBatchConversion.Result(pdf, "fake-office");
        };
        OfficeBatchConversion.Summary summary = OfficeBatchConversion.run(
                Arrays.asList(a, b), out, "error", false, true, converter);
        assertEquals(1, summary.created);
        assertEquals(1, summary.failed);
        assertTrue(Files.exists(out.resolve("a.pdf")));
        assertTrue(summary.text().contains("存在失败项"));
        String receipt = new String(Files.readAllBytes(summary.receiptFile), StandardCharsets.UTF_8);
        assertTrue(receipt.contains("simulated office failure"));
        assertTrue(receipt.contains("fake-office"));
    }

    @Test public void resumeSkipsWithoutInvokingConverterAndConflictDefaultsToError() throws Exception {
        Path a = input("same.docx"), out = tmp.newFolder("resume").toPath();
        Files.write(out.resolve("same.pdf"), new byte[]{1});
        final int[] calls = {0};
        OfficeBatchConversion.Converter converter = source -> { calls[0]++; throw new AssertionError("must skip"); };
        OfficeBatchConversion.Summary skipped = OfficeBatchConversion.run(
                Collections.singletonList(a), out, "error", true, true, converter);
        assertEquals(1, skipped.skipped);
        assertEquals(0, calls[0]);
        OfficeBatchConversion.Summary failed = OfficeBatchConversion.run(
                Collections.singletonList(a), out, "error", false, true, converter);
        assertEquals(1, failed.failed);
        assertEquals(0, calls[0]);
    }

    @Test public void rejectsNonPdfAndStopsWhenConfigured() throws Exception {
        Path a = input("a.pptx"), b = input("b.xlsx"), out = tmp.newFolder("bad").toPath();
        final int[] calls = {0};
        OfficeBatchConversion.Summary summary = OfficeBatchConversion.run(Arrays.asList(a, b), out,
                "overwrite", false, false, source -> {
                    calls[0]++;
                    Path invalid = tmp.getRoot().toPath().resolve("invalid.pdf");
                    Files.write(invalid, "not pdf".getBytes(StandardCharsets.UTF_8));
                    return new OfficeBatchConversion.Result(invalid, "fake");
                });
        assertEquals(1, calls[0]);
        assertEquals(1, summary.failed);
        assertFalse(Files.exists(out.resolve("a.pdf")));
        assertFalse(Files.exists(out.resolve("b.pdf")));
    }
}
