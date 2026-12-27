package com.minion.core.tools.browser;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;

/**
 * P1-2 上传/下载文件真值回执：绑定具体 guid 的落盘路径做大小稳定性与受限大小内 SHA-256 计算。
 * 任何 IO/权限/中断异常都转成回执字段而不抛崩工具；路径边界由传入的 allowed 谓词强制把关。
 */
public final class FileReceiptSupport {
    public static final String DOWNLOAD_SCOPE = "download_terminal_and_file";
    public static final String UPLOAD_SCOPE = "page_receipt_not_server_content_hash";

    public interface SizeSampler {
        long size(Path file) throws IOException;
        void pause(long ms) throws InterruptedException;
    }

    private static final SizeSampler REAL_SAMPLER = new SizeSampler() {
        @Override public long size(Path file) throws IOException { return Files.size(file); }
        @Override public void pause(long ms) throws InterruptedException { if (ms > 0) Thread.sleep(ms); }
    };

    private FileReceiptSupport() { }

    public static JsonObject downloadReceipt(Path file, String browserState, String guid, Path workspaceRoot,
                                             int limitMb, long stableWindowMs, java.util.function.Predicate<Path> allowed) {
        return downloadReceipt(file, browserState, guid, workspaceRoot, limitMb, stableWindowMs, allowed, REAL_SAMPLER);
    }

    public static JsonObject downloadReceipt(Path file, String browserState, String guid, Path workspaceRoot,
                                             int limitMb, long stableWindowMs, java.util.function.Predicate<Path> allowed,
                                             SizeSampler sampler) {
        JsonObject r = base(file, workspaceRoot, guid, DOWNLOAD_SCOPE);
        r.addProperty("hashInterrupted", false);
        if (file == null || (allowed != null && !allowed.test(file))) {
            r.addProperty("terminalState", "unknown");
            r.addProperty("hashSkipped", true);
            r.addProperty("reason", "path_not_allowed");
            return r;
        }

        boolean exists = isRegular(file);
        boolean tempPresent = hasCrdownload(file);
        long size = exists ? file.toFile().length() : 0L;
        long mtime = exists ? file.toFile().lastModified() : 0L;
        r.addProperty("size", size);
        r.addProperty("mtime", mtime);

        String state = browserState == null ? "" : browserState.trim();
        boolean browserCompleted = "completed".equalsIgnoreCase(state) || "passed".equalsIgnoreCase(state);
        boolean sizeStable = false;
        if (browserCompleted && exists && !tempPresent) {
            try {
                long first = sampler.size(file);
                sampler.pause(Math.max(0L, Math.min(5000L, stableWindowMs)));
                if (Thread.currentThread().isInterrupted()) {
                    r.addProperty("hashInterrupted", true);
                    r.addProperty("reason", "hashInterrupted");
                    r.addProperty("hashSkipped", false);
                    r.addProperty("terminalState", "unknown");
                    r.addProperty("sizeStable", false);
                    return r;
                }
                long second = sampler.size(file);
                sizeStable = first >= 0L && first == second && isRegular(file);
                r.addProperty("size", second);
                mtime = file.toFile().lastModified();
                r.addProperty("mtime", mtime);
            } catch (IOException | SecurityException e) {
                sizeStable = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                r.addProperty("hashInterrupted", true);
                r.addProperty("hashSkipped", false);
                r.addProperty("reason", "hashInterrupted");
                r.addProperty("sizeStable", false);
                r.addProperty("terminalState", "unknown");
                return r;
            }
        }
        r.addProperty("sizeStable", sizeStable);

        String terminalState, reason;
        if (!exists) {
            terminalState = "unknown"; reason = "file_missing";
        } else if (tempPresent) {
            terminalState = "inProgress".equalsIgnoreCase(state) ? "in_progress" : "partial";
            reason = "crdownload_present";
        } else if (browserCompleted) {
            if (sizeStable) { terminalState = "completed"; reason = "ok"; }
            else { terminalState = "partial"; reason = "size_not_stable"; }
        } else if ("inprogress".equalsIgnoreCase(state) || "in_progress".equalsIgnoreCase(state)) {
            terminalState = "in_progress"; reason = "browser_in_progress";
        } else if ("failed".equalsIgnoreCase(state)) {
            terminalState = "failed"; reason = "browser_failed";
        } else if ("canceled".equalsIgnoreCase(state) || "cancelled".equalsIgnoreCase(state)) {
            terminalState = "canceled"; reason = "browser_canceled";
        } else {
            terminalState = "partial"; reason = "browser_state_unconfirmed";
        }
        r.addProperty("terminalState", terminalState);
        r.addProperty("reason", reason);

        applyHash(r, file, exists, size, limitMb);
        return r;
    }

    public static JsonObject uploadReceipt(List<Path> files, Path workspaceRoot, int limitMb,
                                           java.util.function.Predicate<Path> allowed) {
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        int fileCount = files != null ? files.size() : 0;
        int hashFileCount = 0;
        boolean anyInterrupted = false;
        for (int i = 0; i < fileCount; i++) {
            JsonObject item = uploadFileItem(files.get(i), workspaceRoot, limitMb, allowed);
            arr.add(item);
            boolean skipped = item.has("hashSkipped") && item.get("hashSkipped").getAsBoolean();
            boolean interrupted = item.has("hashInterrupted") && item.get("hashInterrupted").getAsBoolean();
            if (interrupted) anyInterrupted = true;
            if (!skipped && !interrupted && item.get("sha256").getAsString().length() == 64) hashFileCount++;
        }
        Path first = fileCount > 0 ? files.get(0) : null;
        JsonObject r = base(first, workspaceRoot, "", UPLOAD_SCOPE);
        r.addProperty("hashInterrupted", anyInterrupted);
        r.addProperty("fileCount", fileCount);
        r.addProperty("hashFileCount", hashFileCount);
        r.add("files", arr);
        if (fileCount == 0) {
            r.addProperty("terminalState", "unknown");
            r.addProperty("reason", "file_missing");
            r.addProperty("hashSkipped", true);
            return r;
        }
        JsonObject f0 = arr.get(0).getAsJsonObject();
        r.addProperty("size", f0.get("size").getAsLong());
        r.addProperty("mtime", f0.get("mtime").getAsLong());
        r.addProperty("sizeStable", f0.get("sizeStable").getAsBoolean());
        r.addProperty("terminalState", f0.get("terminalState").getAsString());
        if (fileCount == 1) {
            r.addProperty("sha256", f0.get("sha256").getAsString());
            r.addProperty("hashSkipped", f0.get("hashSkipped").getAsBoolean());
            r.addProperty("reason", f0.get("reason").getAsString());
        } else {
            r.addProperty("sha256", "");
            r.addProperty("hashSkipped", true);
            r.addProperty("reason", "see_files_array");
        }
        return r;
    }

    private static JsonObject uploadFileItem(Path file, Path workspaceRoot, int limitMb,
                                             java.util.function.Predicate<Path> allowed) {
        JsonObject item = base(file, workspaceRoot, "", UPLOAD_SCOPE);
        item.addProperty("hashInterrupted", false);
        item.addProperty("hashSkipped", false);
        if (file == null || (allowed != null && !allowed.test(file))) {
            item.addProperty("reason", "path_not_allowed");
            item.addProperty("hashSkipped", true);
            return item;
        }
        boolean exists = isRegular(file);
        long size = exists ? readSize(file, REAL_SAMPLER) : 0L;
        item.addProperty("size", size);
        item.addProperty("mtime", exists ? file.toFile().lastModified() : 0L);
        item.addProperty("sizeStable", exists);
        item.addProperty("terminalState", exists ? "completed" : "unknown");
        item.addProperty("reason", exists ? "ok" : "file_missing");
        applyHash(item, file, exists, size, limitMb);
        if ("hashInterrupted".equals(item.get("reason").getAsString())) item.addProperty("hashSkipped", true);
        return item;
    }

    private static void applyHash(JsonObject r, Path file, boolean exists, long size, int limitMb) {
        if (!exists) {
            r.addProperty("hashSkipped", true);
            r.addProperty("sha256", "");
            if (r.get("reason") != null && !"hashInterrupted".equals(r.get("reason").getAsString())) r.addProperty("reason", "file_missing");
            return;
        }
        int mb = Math.max(1, Math.min(200, limitMb));
        long maxBytes = mb * 1024L * 1024L;
        if (size > maxBytes) {
            r.addProperty("hashSkipped", true);
            r.addProperty("sha256", "");
            r.addProperty("reason", "size_limit");
            return;
        }
        r.addProperty("hashSkipped", false);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            try (InputStream in = Files.newInputStream(file)) {
                int n;
                while (true) {
                    if (Thread.currentThread().isInterrupted()) {
                        r.addProperty("sha256", "");
                        r.addProperty("hashInterrupted", true);
                        r.addProperty("reason", "hashInterrupted");
                        return;
                    }
                    n = in.read(buf);
                    if (n < 0) break;
                    if (n > 0) md.update(buf, 0, n);
                }
            }
            r.addProperty("sha256", hex(md.digest()));
        } catch (java.security.NoSuchAlgorithmException | IOException | SecurityException e) {
            r.addProperty("sha256", "");
            r.addProperty("hashSkipped", true);
            r.addProperty("reason", "hash_unavailable");
        }
    }

    private static JsonObject base(Path file, Path workspaceRoot, String guid, String scope) {
        JsonObject o = new JsonObject();
        o.addProperty("path", displayPath(file, workspaceRoot));
        if (guid != null) o.addProperty("guid", guid);
        o.addProperty("size", 0L);
        o.addProperty("mtime", 0L);
        o.addProperty("terminalState", "unknown");
        o.addProperty("sizeStable", false);
        o.addProperty("sha256", "");
        o.addProperty("hashSkipped", false);
        o.addProperty("reason", "unknown");
        o.addProperty("scope", scope);
        return o;
    }

    private static String displayPath(Path file, Path workspaceRoot) {
        if (file == null) return "";
        Path abs = file.toAbsolutePath().normalize();
        if (workspaceRoot != null) {
            Path root = workspaceRoot.toAbsolutePath().normalize();
            try {
                if (abs.startsWith(root)) return root.relativize(abs).toString().replace('\\', '/');
            } catch (RuntimeException ignored) { }
        }
        return abs.toString().replace('\\', '/');
    }

    private static boolean isRegular(Path file) {
        try { return file != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS); }
        catch (RuntimeException e) { return false; }
    }

    private static boolean hasCrdownload(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".crdownload")) return true;
        Path sibling = file.resolveSibling(file.getFileName().toString() + ".crdownload");
        return Files.exists(sibling);
    }

    private static long readSize(Path file, SizeSampler sampler) {
        try { return isRegular(file) ? sampler.size(file) : 0L; }
        catch (IOException | RuntimeException e) { return 0L; }
    }

    private static String hex(byte[] digest) {
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        return sb.toString();
    }
}
