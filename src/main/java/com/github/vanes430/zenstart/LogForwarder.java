package com.github.vanes430.zenstart;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Multi-target mode only: forwards a child's merged stdout+stderr line by
 * line with a {@code [<target>]} prefix, so Canvas/Velocity/Geyser logs stay
 * distinguishable in the shared panel console. Lines are printed atomically
 * (single lock) so concurrent servers cannot interleave mid-line.
 */
public final class LogForwarder {

    private static final Object OUT_LOCK = new Object();

    private LogForwarder() {
    }

    public static void start(String targetName, Process p) {
        String prefix = "[" + targetName + "] ";
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (OUT_LOCK) {
                        System.out.println(prefix + line);
                        System.out.flush();
                    }
                }
            } catch (IOException ignored) {
                // child stream closed (process exited) - normal end of the forwarder
            }
        }, "zenstart-out-" + targetName);
        t.setDaemon(true);
        t.start();
    }
}
