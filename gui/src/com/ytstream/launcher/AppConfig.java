package com.ytstream.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

public final class AppConfig {

    private static final String KEY_JAR = "server.jar";
    private static final String KEY_PORT = "server.port";
    private static final String KEY_JVM_ARGS = "jvm.args";
    private static final String KEY_JAVA = "java.exe";
    private static final String KEY_TIMESTAMPS = "log.timestamps";
    private static final String KEY_AUTOSCROLL = "log.autoscroll";

    private final Properties props = new Properties();
    private final Path file;

    public AppConfig() {
        Path dir = launcherDir();
        Path local = dir == null ? null : dir.resolve("streamtube-gui.properties");
        file = isWritableDir(dir) ? local : homeFile();
        load();
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
        } catch (IOException ignored) {
        }
    }

    public void save() {
        if (file == null) {
            return;
        }
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (OutputStream out = Files.newOutputStream(file)) {
                props.store(out, "streamTube GUI launcher settings");
            }
        } catch (IOException ignored) {
        }
    }

    public String serverJar() {
        return props.getProperty(KEY_JAR, "");
    }

    public void setServerJar(String value) {
        set(KEY_JAR, value);
    }

    public int port() {
        try {
            return Integer.parseInt(props.getProperty(KEY_PORT, "8080").trim());
        } catch (NumberFormatException e) {
            return 8080;
        }
    }

    public void setPort(int value) {
        set(KEY_PORT, String.valueOf(value));
    }

    public String jvmArgs() {
        return props.getProperty(KEY_JVM_ARGS, "");
    }

    public void setJvmArgs(String value) {
        set(KEY_JVM_ARGS, value == null ? "" : value.trim());
    }

    public boolean timestamps() {
        return Boolean.parseBoolean(props.getProperty(KEY_TIMESTAMPS, "true"));
    }

    public void setTimestamps(boolean value) {
        set(KEY_TIMESTAMPS, String.valueOf(value));
    }

    public boolean autoScroll() {
        return Boolean.parseBoolean(props.getProperty(KEY_AUTOSCROLL, "true"));
    }

    public void setAutoScroll(boolean value) {
        set(KEY_AUTOSCROLL, String.valueOf(value));
    }

    public Path javaExePath() {
        String saved = props.getProperty(KEY_JAVA, "").trim();
        if (!saved.isEmpty()) {
            Path p = Paths.get(saved);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        String exe = isWindows() ? "java.exe" : "java";
        Path javaHome = Paths.get(System.getProperty("java.home", ""));
        Path bundled = javaHome.resolve("bin").resolve(exe);
        if (Files.isRegularFile(bundled)) {
            return bundled;
        }
        return Paths.get(exe);
    }

    public Path configFile() {
        return file;
    }

    private void set(String key, String value) {
        if (value == null || value.isBlank()) {
            props.remove(key);
        } else {
            props.setProperty(key, value.trim());
        }
    }

    public static Path launcherDir() {
        try {
            URL location = AppConfig.class.getProtectionDomain().getCodeSource().getLocation();
            if (location != null) {
                Path path = Paths.get(location.toURI());
                if (Files.isRegularFile(path)) {
                    return path.getParent();
                }
                if (Files.isDirectory(path)) {
                    return path;
                }
            }
        } catch (URISyntaxException | RuntimeException ignored) {
        }
        return Paths.get("").toAbsolutePath();
    }

    public static Path discoverServerJar(String saved) {
        List<Path> candidates = new ArrayList<>();
        if (saved != null && !saved.isBlank()) {
            candidates.add(Paths.get(saved));
        }
        String env = System.getenv("YT_STREAM_JAR");
        if (env != null && !env.isBlank()) {
            candidates.add(Paths.get(env));
        }
        Path dir = launcherDir();
        if (dir != null) {
            addCandidates(candidates, dir);
            if (dir.getParent() != null) {
                addCandidates(candidates, dir.getParent());
            }
        }
        addCandidates(candidates, Paths.get("").toAbsolutePath());

        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        for (Path candidate : candidates) {
            Path target = candidate.toAbsolutePath().normalize().getParent();
            Path found = findInTarget(target == null ? null : target.resolve("target"));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static void addCandidates(List<Path> out, Path dir) {
        out.add(dir.resolve("yt-stream.jar"));
        out.add(dir.resolve("streamtube.jar"));
        out.add(dir.resolve("target").resolve("yt-stream-1.0.0.jar"));
    }

    private static Path findInTarget(Path target) {
        if (target == null || !Files.isDirectory(target)) {
            return null;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(target, "yt-stream-*.jar")) {
            for (Path jar : stream) {
                String name = jar.getFileName().toString();
                if (!name.endsWith(".original")) {
                    return jar.toAbsolutePath().normalize();
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static boolean isWritableDir(Path dir) {
        return dir != null && Files.isDirectory(dir) && Files.isWritable(dir);
    }

    private static Path homeFile() {
        String home = System.getProperty("user.home", ".");
        return Paths.get(home, ".streamtube-gui.properties");
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
