package com.github.vanes430.zenstart;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the panel console stdin and routes each line:
 * <ul>
 *   <li>{@code <target> <command>} / {@code <target>:<command>} — forwarded
 *       (prefix stripped) to that target only; the lifecycle verbs
 *       {@code start}/{@code stop}/{@code restart} are intercepted by the
 *       {@link Supervisor} instead of being forwarded.</li>
 *   <li>plain {@code exit} — graceful shutdown of everything.</li>
 *   <li>single-target mode: any other plain line goes to the one server.</li>
 *   <li>multi-target mode: untargeted lines are rejected, never broadcast.</li>
 * </ul>
 */
public final class ConsolePump implements Runnable {

    private static final Pattern ROUTE_RE = Pattern.compile("(?i)^(canvas|velocity|geyser)(?::|\\s+)\\s*(.*)$");

    private final Supervisor supervisor;
    private final AtomicBoolean shuttingDown;

    public ConsolePump(Supervisor supervisor, AtomicBoolean shuttingDown) {
        this.supervisor = supervisor;
        this.shuttingDown = shuttingDown;
    }

    @Override
    public void run() {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            String line;
            while (!shuttingDown.get() && (line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                Matcher m = ROUTE_RE.matcher(line);
                if (m.matches()) {
                    String name = m.group(1).toLowerCase(Locale.ROOT);
                    String rest = m.group(2).trim();
                    if (rest.isEmpty()) {
                        Main.log("command rejected (empty after target '" + name + "'): type e.g. " + name + " list");
                    } else if (supervisor.handleLifecycle(name, rest)) {
                        // consumed by ZenStart
                    } else if (!supervisor.sendTo(name, rest)) {
                        Main.log("no alive target named '" + name + "' for routed console line");
                    }
                } else if (line.trim().equalsIgnoreCase("exit")) {
                    supervisor.initiateExit();
                } else if (supervisor.sendToSingle(line)) {
                    // single-target mode: plain lines go to the one server as-is
                } else {
                    // Never guess a destination: an untargeted line is rejected outright.
                    Main.log("command rejected (no target): prefix with canvas:/velocity:/geyser: or e.g. canvas list");
                }
            }
        } catch (IOException ignored) {
            // stdin closed: panel console gone, children keep running on their pipes
        }
    }
}
