package com.minion;

import java.io.InputStream;
import java.util.Properties;

/** Version originates from the Maven manifest/pom metadata, never a second hard-coded value. */
public final class Version {
    private Version() { }

    public static String current() {
        Package pkg = Version.class.getPackage();
        String manifest = pkg == null ? null : pkg.getImplementationVersion();
        if (manifest != null && !manifest.trim().isEmpty()) return manifest.trim();
        try (InputStream in = Version.class.getResourceAsStream(
                "/META-INF/maven/com.minion/minion/pom.properties")) {
            if (in != null) {
                Properties properties = new Properties();
                properties.load(in);
                String version = properties.getProperty("version");
                if (version != null && !version.trim().isEmpty()) return version.trim();
            }
        } catch (Exception ignored) { }
        return "dev";
    }
}
