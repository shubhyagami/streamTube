package com.ytstream.launcher;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class ServerProcess {

    private Process process;
    private long startedAtMillis;

    public synchronized boolean isRunning() {
        return process != null && process.isAlive();
    }

    public synchronized long startedAtMillis() {
        return startedAtMillis;
    }

    public synchronized long pid() {
        return process == null ? -1L : process.pid();
    }

    public synchronized String exitCode() {
        if (process == null || process.isAlive()) {
            return null;
        }
        return String.valueOf(process.exitValue());
    }

    public synchronized void start(List<String> command, Path workDir, Map<String, String> env,
                                   Path logFile, Consumer<String> exitSink) throws IOException {
        if (isRunning()) {
            throw new IllegalStateException("server is already running");
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        if (workDir != null) {
            builder.directory(workDir.toFile());
        }
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        builder.redirectError(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        if (env != null && !env.isEmpty()) {
            builder.environment().putAll(env);
        }
        Process started = builder.start();
        process = started;
        startedAtMillis = System.currentTimeMillis();
        started.onExit().thenAccept(ended ->
                exitSink.accept("[launcher] server exited with code " + ended.exitValue()));
    }

    public synchronized boolean stop(long timeoutMs) {
        Process p = process;
        if (p == null) {
            return true;
        }
        if (!p.isAlive()) {
            process = null;
            return true;
        }
        p.descendants().forEach(ProcessHandle::destroy);
        p.destroy();
        boolean stopped = waitFor(p, timeoutMs);
        if (!stopped) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            stopped = waitFor(p, 4000);
        }
        if (stopped) {
            process = null;
        }
        return stopped;
    }

    private boolean waitFor(Process p, long timeoutMs) {
        try {
            return p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return !p.isAlive();
        }
    }
}
