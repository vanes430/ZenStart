package com.github.vanes430.zenstart;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Supervises every configured target {@link Config.Target}: update check,
 * launch, touch-file/exit-code/command restarts, lifecycle commands and
 * graceful shutdown of all children.
 */
public final class Supervisor {

    private final Config cfg;
    private final Updater updater;
    private final AtomicBoolean shuttingDown;
    private final List<ChildState> states = new ArrayList<>();
    private final boolean multi;

    static final class ChildState {
        final Config.Target target;
        volatile Process process;
        volatile OutputStream stdin;
        volatile boolean wantRunning = true;
        final AtomicBoolean restartRequested = new AtomicBoolean(false); // touch-file restart
        final AtomicBoolean stopRequested = new AtomicBoolean(false); // console stop
        final AtomicBoolean commandRestartRequested = new AtomicBoolean(false); // console restart
        volatile int exitCode;

        ChildState(Config.Target target) {
            this.target = target;
        }
    }

    public Supervisor(Config cfg, Updater updater, AtomicBoolean shuttingDown) {
        this.cfg = cfg;
        this.updater = updater;
        this.shuttingDown = shuttingDown;
        for (Config.Target t : cfg.targets) {
            states.add(new ChildState(t));
        }
        this.multi = states.size() > 1;
    }

    public List<ChildState> states() {
        return states;
    }

    public boolean isShuttingDown() {
        return shuttingDown.get();
    }

    public void cleanupStaleTouchFiles() {
        deleteTouchFile(cfg.restartFile);
        for (ChildState s : states) {
            deleteTouchFile(perTargetTouchFile(cfg, s.target));
        }
    }

    public void startWatcher() {
        Thread watcher = new Thread(this::watchTouchFiles, "zenstart-restart-watcher");
        watcher.setDaemon(true);
        watcher.start();
    }

    public List<Thread> startTargets() {
        List<Thread> threads = new ArrayList<>();
        for (ChildState s : states) {
            Thread th = new Thread(() -> runTargetLoop(s), "zenstart-" + s.target.name());
            threads.add(th);
            th.start();
        }
        return threads;
    }

    public void joinTargets(List<Thread> threads) {
        for (Thread th : threads) {
            boolean joined = false;
            while (!joined) {
                try {
                    th.join();
                    joined = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    shutdownAll();
                }
            }
        }
    }

    public int firstNonZeroExit() {
        for (ChildState s : states) {
            if (s.exitCode != 0) {
                return s.exitCode;
            }
        }
        return 0;
    }

    // ------------------------------------------------------------------
    // Target loops
    // ------------------------------------------------------------------

    private void runTargetLoop(ChildState state) {
        Config.Target t = state.target;
        int restarts = 0;
        boolean first = true;
        while (!shuttingDown.get()) {
            if (state.process == null) {
                if (!first && !state.wantRunning) {
                    // Parked stopped via lifecycle command: wait until started again.
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                first = false;
                try {
                    updater.ensureUpdated(t);
                } catch (Exception e) {
                    log("[" + t.name() + "] ERROR update check failed: " + e.getMessage());
                    if (!Files.isRegularFile(t.serverJar())) {
                        log("[" + t.name() + "] no usable server jar, target stopped");
                        state.exitCode = 2;
                        if (multi) {
                            state.wantRunning = false;
                            continue;
                        }
                        return;
                    }
                    log("[" + t.name() + "] continuing with existing server jar");
                }
                if (shuttingDown.get()) {
                    return;
                }

                List<String> cmd = new ArrayList<>();
                cmd.add(cfg.javaPath);
                cmd.addAll(cfg.jvmFlags);
                cmd.add("-jar");
                cmd.add(t.serverJar().toString());
                cmd.addAll(cfg.serverArgs);
                if (!multi || t.name().equals("canvas")) {
                    cmd.addAll(cfg.forwardedArgs);
                }
                try {
                    Files.createDirectories(t.serverDir());
                } catch (IOException e) {
                    log("[" + t.name() + "] ERROR cannot create server dir " + t.serverDir() + ": " + e.getMessage());
                    state.exitCode = 2;
                    return;
                }
                log("[" + t.name() + "] launching in " + t.serverDir() + ": " + String.join(" ", cmd));

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(t.serverDir().toFile());
                pb.redirectInput(ProcessBuilder.Redirect.PIPE);
                if (multi) {
                    pb.redirectErrorStream(true); // merged pipe, reprinted with a [target] prefix
                } else {
                    pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
                    pb.redirectError(ProcessBuilder.Redirect.INHERIT);
                }
                Process p;
                try {
                    p = pb.start();
                } catch (IOException e) {
                    log("[" + t.name() + "] ERROR cannot start server (" + cfg.javaPath + "): " + e.getMessage());
                    state.exitCode = 2;
                    return;
                }
                state.process = p;
                state.stdin = p.getOutputStream();
                if (multi) {
                    LogForwarder.start(t.name(), p);
                }
                if (state.restartRequested.get() || state.commandRestartRequested.get()) {
                    sendCtrlC(p);
                }
            }

            Process p = state.process;
            if (p == null) {
                continue;
            }
            int exitCode;
            try {
                exitCode = p.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
                return;
            }
            state.process = null;
            state.stdin = null;
            state.exitCode = exitCode;

            if (shuttingDown.get()) {
                return;
            }
            boolean byTouch = state.restartRequested.getAndSet(false);
            boolean byCommandRestart = state.commandRestartRequested.getAndSet(false);
            boolean byStop = state.stopRequested.getAndSet(false);
            boolean byCode = cfg.restartExitCode >= 0 && exitCode == cfg.restartExitCode;

            if (byCommandRestart) {
                log("[" + t.name() + "] stopped via command, restarting in 3s...");
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            if (byTouch || byCode) {
                restarts++;
                if (cfg.maxRestarts > 0 && restarts > cfg.maxRestarts) {
                    log("[" + t.name() + "] restart limit reached (" + cfg.maxRestarts + "), exiting with " + exitCode);
                    return;
                }
                log("[" + t.name() + "] restarting server (trigger: " + (byTouch ? "touch file" : "exit code " + exitCode)
                        + ", restart #" + restarts + ") - re-checking for updates");
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            if (byStop) {
                state.wantRunning = false;
                log("[" + t.name() + "] stopped via command (type '" + t.name() + " start' to launch again)");
                continue;
            }
            // Natural exit (server stopped itself / crashed).
            log("[" + t.name() + "] server exited with code " + exitCode);
            if (multi) {
                state.wantRunning = false;
                log("[" + t.name() + "] staying stopped (type '" + t.name() + " start' to launch again)");
                continue;
            }
            return;
        }
    }

    // ------------------------------------------------------------------
    // Touch-file watcher
    // ------------------------------------------------------------------

    private void watchTouchFiles() {
        while (!shuttingDown.get()) {
            try {
                if (Files.exists(cfg.restartFile)) {
                    deleteTouchFile(cfg.restartFile);
                    log("restart requested via touch file " + cfg.restartFile.getFileName() + " (all targets)");
                    for (ChildState s : states) {
                        requestRestart(s);
                    }
                }
                for (ChildState s : states) {
                    Path pf = perTargetTouchFile(cfg, s.target);
                    if (Files.exists(pf)) {
                        deleteTouchFile(pf);
                        log("restart requested via touch file " + pf.getFileName() + " (" + s.target.name() + ")");
                        requestRestart(s);
                    }
                }
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void requestRestart(ChildState state) {
        state.wantRunning = true;
        Process c = state.process;
        if (c == null || !c.isAlive()) {
            return; // plain (re)start via the target loop
        }
        if (!state.restartRequested.compareAndSet(false, true)) {
            return;
        }
        sendCtrlC(c);
        startEscalator(state, c);
    }

    private void startEscalator(ChildState state, Process c) {
        Thread escalator = new Thread(() -> {
            try {
                if (!c.waitFor(Duration.ofSeconds(cfg.stopTimeoutSeconds).toMillis(), TimeUnit.MILLISECONDS)) {
                    if (c.isAlive()) {
                        log("[" + state.target.name() + "] server did not stop in time, forcing");
                        c.destroyForcibly();
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "zenstart-escalator-" + state.target.name());
        escalator.setDaemon(true);
        escalator.start();
    }

    // ------------------------------------------------------------------
    // Lifecycle commands (invoked by ConsolePump)
    // ------------------------------------------------------------------

    /**
     * Intercepts targeted lifecycle commands ({@code <target> start|stop|restart}).
     * Returns true when the line was consumed as a lifecycle command.
     */
    public boolean handleLifecycle(String targetName, String rest) {
        String verb = rest.split("\\s+", 2)[0].toLowerCase(java.util.Locale.ROOT);
        if (!verb.equals("start") && !verb.equals("stop") && !verb.equals("restart")) {
            return false;
        }
        if (!rest.trim().equalsIgnoreCase(verb)) {
            return false; // lifecycle word with extra args: forward as a normal command
        }
        ChildState state = null;
        for (ChildState s : states) {
            if (s.target.name().equals(targetName)) {
                state = s;
                break;
            }
        }
        if (state == null) {
            log("no target named '" + targetName + "' for lifecycle command");
            return true;
        }
        Process c = state.process;
        boolean alive = c != null && c.isAlive();
        switch (verb) {
            case "stop" -> {
                if (!alive) {
                    log("[" + targetName + "] stop requested via console, but it is not running");
                } else {
                    state.wantRunning = false;
                    state.stopRequested.set(true);
                    log("[" + targetName + "] stop requested via console (Ctrl+C)");
                    sendCtrlC(c);
                    startEscalator(state, c);
                }
            }
            case "start" -> {
                if (alive) {
                    log("[" + targetName + "] start requested via console, but it is already running");
                } else {
                    state.wantRunning = true;
                    log("[" + targetName + "] start requested via console");
                }
            }
            case "restart" -> {
                if (!alive) {
                    state.wantRunning = true;
                    log("[" + targetName + "] restart requested via console, but it is not running - starting it");
                } else {
                    state.wantRunning = true;
                    state.commandRestartRequested.set(true);
                    log("[" + targetName + "] restart requested via console (Ctrl+C, 3s pause after stop)");
                    sendCtrlC(c);
                    startEscalator(state, c);
                }
            }
        }
        return true;
    }

    /** Console {@code exit}: Ctrl+C every running server, wait for all stops, then ZenStart exits. */
    public void initiateExit() {
        if (!shuttingDown.compareAndSet(false, true)) {
            return;
        }
        log("exit requested via console: stopping all servers gracefully (Ctrl+C)...");
        stopAllChildren();
    }

    /** Panel stop (SIGTERM/SIGINT): same graceful path as console exit. */
    public void shutdownAll() {
        if (!shuttingDown.compareAndSet(false, true)) {
            return;
        }
        stopAllChildren();
    }

    private void stopAllChildren() {
        for (ChildState s : states) {
            sendCtrlC(s.process);
        }
        long deadline = System.currentTimeMillis() + Duration.ofSeconds(cfg.stopTimeoutSeconds).toMillis();
        for (ChildState s : states) {
            Process c = s.process;
            if (c != null && c.isAlive()) {
                long remain = deadline - System.currentTimeMillis();
                try {
                    if (remain > 0) {
                        c.waitFor(remain, TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (c.isAlive()) {
                    c.destroyForcibly();
                }
            }
        }
    }

    /**
     * Sends SIGINT (Ctrl+C) to the child via {@code kill -INT}; falls back to
     * SIGTERM ({@link Process#destroy()}) when no {@code kill} binary answers.
     */
    private void sendCtrlC(Process p) {
        if (p == null || !p.isAlive()) {
            return;
        }
        try {
            Process k = new ProcessBuilder("/bin/kill", "-INT", Long.toString(p.pid()))
                    .redirectErrorStream(true).start();
            boolean done = k.waitFor(5, TimeUnit.SECONDS);
            if (!done) {
                k.destroyForcibly();
            } else if (k.exitValue() == 0) {
                return;
            }
        } catch (Exception ignored) {
            // fall through to SIGTERM
        }
        p.destroy();
    }

    // ------------------------------------------------------------------
    // Console forwarding (used by ConsolePump)
    // ------------------------------------------------------------------

    public boolean sendTo(String targetName, String text) {
        for (ChildState s : states) {
            if (s.target.name().equals(targetName)) {
                sendLine(s, text);
                return true;
            }
        }
        return false;
    }

    /** Forwards a plain line in single-target mode. Returns false when not single-target. */
    public boolean sendToSingle(String text) {
        if (states.size() != 1) {
            return false;
        }
        sendLine(states.get(0), text);
        return true;
    }

    private void sendLine(ChildState state, String text) {
        Process p = state.process;
        OutputStream out = state.stdin;
        if (p == null || !p.isAlive() || out == null) {
            return;
        }
        try {
            synchronized (out) {
                out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (IOException ignored) {
            // child went away mid-write
        }
    }

    // ------------------------------------------------------------------
    // Touch files
    // ------------------------------------------------------------------

    private static Path perTargetTouchFile(Config cfg, Config.Target t) {
        Path global = cfg.restartFile;
        String name = global.getFileName().toString();
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        return global.resolveSibling(base + "-" + t.name() + ext);
    }

    private void deleteTouchFile(Path f) {
        try {
            if (Files.deleteIfExists(f)) {
                log("removed restart touch file " + f.getFileName());
            }
        } catch (IOException e) {
            log("WARN cannot delete restart file " + f + ": " + e.getMessage());
        }
    }

    private void log(String msg) {
        Main.log(msg);
    }
}
