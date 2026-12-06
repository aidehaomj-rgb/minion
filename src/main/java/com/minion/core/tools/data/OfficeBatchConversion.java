package com.minion.core.tools.data;

import com.google.gson.Gson;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 有界、可续跑的 Office 转 PDF 队列；每个文件独立提交并写逐文件回执。 */
final class OfficeBatchConversion {
    interface Converter { Result convert(Path input) throws Exception; }

    static final class Result {
        final Path pdf;
        final String engine;
        Result(Path pdf, String engine) { this.pdf = pdf; this.engine = engine; }
    }

    static final class Summary {
        int created, skipped, failed;
        final List<Map<String, Object>> receipts = new ArrayList<Map<String, Object>>();
        Path receiptFile;

        String text() {
            return "Office批量转换完成：成功 " + created + "，跳过 " + skipped + "，失败 " + failed
                    + "\n逐文件回执: " + receiptFile
                    + (failed > 0 ? "\n存在失败项，请按回执排障；失败不影响已成功文件。" : "");
        }
    }

    private OfficeBatchConversion() { }

    static Summary run(List<Path> inputs, Path outputDirectory, String conflict,
            boolean resume, boolean continueOnError, Converter converter) throws Exception {
        if (inputs == null || inputs.isEmpty() || inputs.size() > 200)
            throw new IllegalArgumentException("批量转换须包含1到200个输入文件");
        if (!"error".equals(conflict) && !"skip".equals(conflict) && !"overwrite".equals(conflict))
            throw new IllegalArgumentException("conflict仅支持error/skip/overwrite");
        Files.createDirectories(outputDirectory);
        Summary summary = new Summary();
        for (Path input : inputs) {
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("source", input.toString());
            Path output = null;
            try {
                String filename = input.getFileName().toString();
                int dot = filename.lastIndexOf('.');
                String base = dot > 0 ? filename.substring(0, dot) : filename;
                output = outputDirectory.resolve(base + ".pdf");
                row.put("output", output.toString());
                if (Files.exists(output)) {
                    if (resume || "skip".equals(conflict)) {
                        row.put("status", "skipped_existing");
                        summary.skipped++;
                        summary.receipts.add(row);
                        continue;
                    }
                    if ("error".equals(conflict)) throw new IllegalStateException("输出已存在，默认不覆盖");
                }
                Result converted = converter.convert(input);
                if (converted == null || converted.pdf == null || !Files.isRegularFile(converted.pdf))
                    throw new IllegalStateException("未找到可用Office/WPS/LibreOffice，或转换未生成PDF");
                try (InputStream in = Files.newInputStream(converted.pdf)) {
                    byte[] magic = new byte[5];
                    int read = in.read(magic);
                    if (read != 5 || magic[0] != '%' || magic[1] != 'P' || magic[2] != 'D'
                            || magic[3] != 'F' || magic[4] != '-') throw new IllegalStateException("转换结果不是PDF");
                }
                Path stage = Files.createTempFile(outputDirectory, ".batch-convert-", ".pdf");
                try {
                    Files.copy(converted.pdf, stage, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(stage, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                        Files.move(stage, output, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(stage);
                }
                row.put("status", "created");
                row.put("engine", converted.engine == null ? "unknown" : converted.engine);
                row.put("bytes", Files.size(output));
                summary.created++;
            } catch (Exception error) {
                row.put("status", "failed");
                row.put("error", String.valueOf(error.getMessage()));
                summary.failed++;
            }
            summary.receipts.add(row);
            if (summary.failed > 0 && "failed".equals(row.get("status")) && !continueOnError) break;
        }
        summary.receiptFile = outputDirectory.resolve("office-batch-receipt.json");
        Map<String, Object> report = new LinkedHashMap<String, Object>();
        report.put("created", summary.created);
        report.put("skipped", summary.skipped);
        report.put("failed", summary.failed);
        report.put("receipts", summary.receipts);
        Path stage = outputDirectory.resolve(".office-batch-receipt-" + UUID.randomUUID().toString() + ".tmp");
        try {
            Files.write(stage, new Gson().toJson(report).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(stage, summary.receiptFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(stage, summary.receiptFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(stage);
        }
        return summary;
    }
}
