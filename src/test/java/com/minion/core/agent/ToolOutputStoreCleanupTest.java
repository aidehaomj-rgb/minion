package com.minion.core.agent;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import static org.junit.Assert.*;

public class ToolOutputStoreCleanupTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void deletesOnlyExpiredTextIncludingSubagentOutputs() throws Exception {
        Path root=tmp.newFolder().toPath(),store=root.resolve(".minion/tool-results");
        Path old=Files.createDirectories(store.resolve("session")).resolve("old.txt");
        Path fresh=store.resolve("session/new.txt"),other=store.resolve("session/keep.json");
        Files.write(old,"old".getBytes(StandardCharsets.UTF_8));Files.write(fresh,"new".getBytes(StandardCharsets.UTF_8));
        Files.write(other,"{}".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(old,FileTime.fromMillis(System.currentTimeMillis()-4000));
        Path child=Files.createDirectories(store.resolve("subagent-test"));
        Path active=child.resolve("active.txt"),expired=child.resolve("expired.txt");
        Files.write(active,"running".getBytes(StandardCharsets.UTF_8));Files.write(expired,"old".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(expired,FileTime.fromMillis(System.currentTimeMillis()-4000));
        assertTrue(ToolOutputStore.cleanup(root,3000)>=2);
        assertFalse(Files.exists(old));assertTrue(Files.exists(fresh));assertTrue(Files.exists(other));
        assertTrue(Files.exists(active));assertFalse(Files.exists(expired));assertTrue(Files.exists(child));
    }
    @Test public void skipsSymbolicLinks() throws Exception {
        Path root=tmp.newFolder().toPath(),outside=tmp.newFolder().toPath();
        Path old=outside.resolve("old.txt");Files.write(old,"keep".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(old,FileTime.fromMillis(1));
        Path store=Files.createDirectories(root.resolve(".minion/tool-results"));
        try { Files.createSymbolicLink(store.resolve("linked"),outside); }
        catch(UnsupportedOperationException|java.io.IOException|SecurityException unavailable) { return; }
        ToolOutputStore.cleanup(root,3000);
        assertTrue(Files.exists(old));
    }
}
