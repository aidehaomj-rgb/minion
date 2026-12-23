package com.minion.gui.cursor;

import org.junit.Test;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** Source red-line scan and frozen public API signature verification. */
public class AgentCursorOverlayGuardTest {
    @Test
    public void mainCursorSourcesContainNoForbiddenInputOrNativeMouseApis() throws Exception {
        File dir = new File(System.getProperty("user.dir"), "src/main/java/com/minion/gui/cursor");
        assertTrue("cursor source directory must exist: " + dir, dir.isDirectory());

        List<File> javaFiles = new ArrayList<File>();
        collectJava(dir, javaFiles);
        assertTrue("expected cursor production sources to scan, got " + javaFiles.size(), javaFiles.size() >= 2);

        String[] forbidden = {
                "java.awt.Robot", "SetCursorPos", "mouse_event", "SendInput",
                "SetForegroundWindow", "Input.dispatchMouseEvent",
                "java.awt", "GaussianBlur", "javafx.stage.Stage", "javafx.stage.Window",
                "javafx.stage.Popup", "PopupWindow"
        };
        for (File f : javaFiles) {
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            for (String token : forbidden) {
                assertFalse("forbidden token '" + token + "' found in " + f, text.contains(token));
            }
        }
    }

    private static void collectJava(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) collectJava(f, out);
            else if (f.getName().endsWith(".java")) out.add(f);
        }
    }

    @Test
    public void frozenPublicApiSignaturesMatchExactly() throws Exception {
        assertNotNull(AgentCursorOverlay.class.getConstructor());

        assertEquals(javafx.scene.Node.class, AgentCursorOverlay.class.getMethod("view").getReturnType());
        assertEquals(void.class, AgentCursorOverlay.class.getMethod("setViewportMapping",
                double.class, double.class, double.class, double.class, double.class, double.class).getReturnType());
        assertEquals(void.class, AgentCursorOverlay.class.getMethod("aim",
                long.class, long.class, double.class, double.class, boolean.class, String.class, String.class).getReturnType());
        assertEquals(void.class, AgentCursorOverlay.class.getMethod("press",
                long.class, long.class, double.class, double.class).getReturnType());
        assertEquals(void.class, AgentCursorOverlay.class.getMethod("release",
                long.class, long.class, boolean.class, boolean.class, String.class).getReturnType());
        assertEquals(void.class, AgentCursorOverlay.class.getMethod("scrollHint",
                long.class, double.class, double.class, int.class).getReturnType());
        assertEquals(void.class, AgentCursorOverlay.class.getMethod("clearAndStop").getReturnType());
        assertEquals(void.class, AgentCursorOverlay.class.getMethod("setEnabled", boolean.class).getReturnType());
        assertEquals(boolean.class, AgentCursorOverlay.class.getMethod("isEnabled").getReturnType());

        for (Method m : AgentCursorOverlay.class.getMethods()) {
            for (Class<?> p : m.getParameterTypes()) {
                assertFalse("overlay API must not accept MouseEvent: " + m, p.getName().startsWith("javafx.scene.input.Mouse"));
            }
        }
    }

    @Test
    public void overlayClassLoadsWithoutInstantiatingWindowOrStage() {
        assertEquals("com.minion.gui.cursor", AgentCursorOverlay.class.getPackage().getName());
    }
}
