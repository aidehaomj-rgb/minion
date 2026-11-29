package com.minion.core.storage;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * Read-only cross-session text search. It streams session JSON and indexes only human-visible
 * messages and deliverable paths; tool payloads and reasoning are never copied into the index.
 */
public final class GlobalSessionSearch {
    private static final int MAX_HITS_PER_SESSION = 4;

    public static final class Project {
        public final String workspaceName;
        public final Path sessionsDir;

        public Project(String workspaceName, Path sessionsDir) {
            this.workspaceName = workspaceName;
            this.sessionsDir = sessionsDir;
        }
    }

    public static final class Result {
        public String workspaceName, sessionId, title, role, snippet, anchorText, workDir;
        public long time;
        public int messageIndex = -1;
        public boolean artifact;
    }

    public List<Result> search(List<Project> projects, String query, int limit) throws IOException {
        return search(projects, query, limit, () -> false);
    }

    public List<Result> search(List<Project> projects, String query, int limit,
                               BooleanSupplier cancelled) throws IOException {
        String wanted = normalize(query);
        if (wanted.isEmpty() || projects == null || projects.isEmpty()) return Collections.emptyList();
        if (cancelled == null) cancelled = () -> false;
        List<Result> out = new ArrayList<Result>();
        for (Project project : projects) {
            if (cancelled.getAsBoolean()) return Collections.emptyList();
            if (project == null || project.sessionsDir == null || !Files.isDirectory(project.sessionsDir))
                continue;
            List<Path> files = new ArrayList<Path>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(project.sessionsDir, "*.json")) {
                for (Path file : stream) {
                    String name = file.getFileName().toString();
                    if (name.endsWith(".queue.json") || name.endsWith(".tmp")
                            || Files.isSymbolicLink(file)) continue;
                    files.add(file);
                }
            }
            files.sort(Comparator.comparingLong(GlobalSessionSearch::modified).reversed());
            List<Result> projectHits = new ArrayList<Result>();
            for (Path file : files) {
                if (cancelled.getAsBoolean()) return Collections.emptyList();
                try {
                    projectHits.addAll(read(file, project.workspaceName, wanted));
                } catch (Exception ignored) {
                    // A damaged single session must not hide other sessions.
                }
                trimNewest(projectHits, Math.max(200, limit * 4));
            }
            trimNewest(projectHits, limit);
            out.addAll(projectHits);
        }
        if (cancelled.getAsBoolean()) return Collections.emptyList();
        out.sort(Comparator.comparingLong((Result result) -> result.time).reversed()
                .thenComparing(result -> result.workspaceName == null ? "" : result.workspaceName)
                .thenComparing(result -> result.sessionId == null ? "" : result.sessionId));
        return out.size() <= limit ? out : new ArrayList<Result>(out.subList(0, Math.max(1, limit)));
    }

    private static List<Result> read(Path file, String workspaceName, String wanted)
            throws IOException {
        String id = file.getFileName().toString();
        id = id.substring(0, id.length() - 5);
        if (!id.matches("[A-Za-z0-9_-]{1,100}")) return Collections.emptyList();
        String title = null, workDir = null, createdAt = null;
        long modified = modified(file);
        List<Result> sessionHits = new ArrayList<Result>();
        String firstUser = "";
        int messageIndex = -1;
        try (JsonReader reader = new JsonReader(Files.newBufferedReader(file, StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("id".equals(name)) {
                    String actual = string(reader);
                    if (actual != null && !actual.equals(id)) throw new IOException("session id mismatch");
                } else if ("title".equals(name)) {
                    title = string(reader);
                } else if ("workDir".equals(name)) {
                    workDir = string(reader);
                } else if ("createdAt".equals(name)) {
                    createdAt = string(reader);
                } else if ("messages".equals(name)) {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull();
                        continue;
                    }
                    reader.beginArray();
                    while (reader.hasNext()) {
                        messageIndex++;
                        MessageView message = readMessage(reader);
                        if (message == null || message.content == null || message.content.trim().isEmpty())
                            continue;
                        if (message.role == null) continue;
                        if ("USER".equals(message.role) && firstUser.isEmpty()) firstUser = message.content;
                        if (!message.searchable()) continue;
                        String match = matchingAnchor(message.content, wanted);
                        if (match == null) continue;
                        Result hit = new Result();
                        hit.workspaceName = workspaceName;
                        hit.sessionId = id;
                        hit.workDir = workDir;
                        hit.role = "USER".equals(message.role) ? "你" : "Minion";
                        hit.snippet = snippet(match, message.content, wanted);
                        hit.anchorText = clip(match, 800);
                        hit.time = message.ts > 0 ? message.ts : modified;
                        hit.messageIndex = messageIndex;
                        sessionHits.add(hit);
                    }
                    reader.endArray();
                } else if ("artifacts".equals(name)) {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull();
                        continue;
                    }
                    reader.beginArray();
                    while (reader.hasNext()) {
                        ArtifactView artifact = readArtifact(reader);
                        if (artifact == null || artifact.path == null) continue;
                        String searchable = artifact.path + " " + (artifact.title == null ? "" : artifact.title);
                        String match = matchingAnchor(searchable, wanted);
                        if (match == null) continue;
                        Result hit = new Result();
                        hit.workspaceName = workspaceName;
                        hit.sessionId = id;
                        hit.workDir = workDir;
                        hit.role = "成果";
                        hit.artifact = true;
                        hit.snippet = snippet(match, searchable, wanted);
                        hit.anchorText = artifact.path;
                        hit.time = artifact.updatedAt > 0 ? artifact.updatedAt : modified;
                        sessionHits.add(hit);
                    }
                    reader.endArray();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
        }
        if (sessionHits.isEmpty() && title != null && normalize(title).contains(wanted)) {
            Result hit = new Result();
            hit.workspaceName = workspaceName;
            hit.sessionId = id;
            hit.workDir = workDir;
            hit.role = "会话";
            hit.snippet = clip(title, 240);
            hit.anchorText = title;
            hit.time = modified;
            sessionHits.add(hit);
        }
        if (sessionHits.isEmpty()) return Collections.emptyList();
        String effectiveTitle = title != null && !title.trim().isEmpty()
                ? title : firstUser.length() > 0 ? clip(firstUser.replaceAll("\\s+", " "), 70)
                : createdAt == null ? id : createdAt;
        for (Result hit : sessionHits) {
            hit.title = effectiveTitle;
            if (hit.workDir == null) hit.workDir = workDir;
        }
        trimNewest(sessionHits, MAX_HITS_PER_SESSION);
        return sessionHits;
    }

    private static void trimNewest(List<Result> hits, int limit) {
        if (hits.size() <= limit) return;
        hits.sort(Comparator.comparingLong((Result result) -> result.time).reversed()
                .thenComparing(result -> result.sessionId == null ? "" : result.sessionId));
        hits.subList(limit, hits.size()).clear();
    }

    private static MessageView readMessage(JsonReader reader) throws IOException {
        MessageView message = new MessageView();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("role".equals(name)) message.role = string(reader);
            else if ("content".equals(name)) message.content = string(reader);
            else if ("ts".equals(name)) message.ts = number(reader);
            else if ("summary".equals(name)) message.summary = bool(reader);
            else if ("pinned".equals(name)) message.pinned = bool(reader);
            else if ("toolImage".equals(name)) message.toolImage = bool(reader);
            else if ("origin".equals(name)) message.origin = string(reader);
            else reader.skipValue();
        }
        reader.endObject();
        return message;
    }

    private static ArtifactView readArtifact(JsonReader reader) throws IOException {
        ArtifactView artifact = new ArtifactView();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("path".equals(name)) artifact.path = string(reader);
            else if ("title".equals(name)) artifact.title = string(reader);
            else if ("updatedAt".equals(name)) artifact.updatedAt = number(reader);
            else reader.skipValue();
        }
        reader.endObject();
        return artifact;
    }

    private static String string(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull();
            return null;
        }
        return reader.nextString();
    }

    private static long number(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull();
            return 0;
        }
        return (long) reader.nextDouble();
    }

    private static boolean bool(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull();
            return false;
        }
        return reader.nextBoolean();
    }

    private static String matchingAnchor(String text, String wanted) {
        if (text == null) return null;
        String normalized = normalize(text);
        int at = normalized.indexOf(wanted);
        if (at < 0) return null;
        int rawAt = text.toLowerCase(Locale.ROOT).indexOf(wanted);
        if (rawAt >= 0) {
            int start = Math.max(0, rawAt - 90);
            int end = Math.min(text.length(), rawAt + wanted.length() + 150);
            return text.substring(start, end);
        }
        // NFKC may change code-unit lengths; normalized fallback remains locatable because
        // MainWindow compares normalized node text.
        int start = Math.max(0, at - 90);
        int end = Math.min(normalized.length(), at + wanted.length() + 150);
        return normalized.substring(start, end);
    }

    private static String snippet(String anchor, String original, String wanted) {
        return clip(anchor.replaceAll("\\s+", " ").trim(), 240);
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    private static String normalize(String value) {
        return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('\r', ' ').replace('\n', ' ');
    }

    private static long modified(Path file) {
        try { return Files.getLastModifiedTime(file).toMillis(); }
        catch (IOException ignored) { return 0; }
    }

    private static final class MessageView {
        String role, content, origin;
        long ts;
        boolean summary, pinned, toolImage;

        boolean searchable() {
            if (!("USER".equals(role) || "ASSISTANT".equals(role))) return false;
            if (summary || pinned || toolImage) return false;
            return !("USER".equals(role) && ("task_control".equals(origin)
                    || "history_recall".equals(origin) || "skill".equals(origin)));
        }
    }

    private static final class ArtifactView {
        String path, title;
        long updatedAt;
    }
}
