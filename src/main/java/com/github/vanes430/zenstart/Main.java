package com.github.vanes430.zenstart;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ZenStart entry point: an auto-updating launcher/supervisor that replaces
 * the server jar ({@code canvas-server/canvas.jar} by default) as the process
 * started by the panel. The child runs with working directory {@code server-dir}
 * (default: the jar's folder), so world/plugins/config live beside the jar
 * exactly like {@code cd canvas-server && java -jar canvas.jar}.
 *
 * <p>Modes: {@code canvas}, {@code velocity} and {@code geyser} supervise a
 * single target; {@code all} supervises all three at once (each in its own
 * folder, sharing the one provisioned JDK). In multi-target mode every console
 * line must name its target ({@code canvas list} or {@code canvas:list});
 * untargeted lines are rejected instead of being broadcast.
 *
 * <p>Each (re)launch first makes sure the target jar matches the wanted
 * release (see {@link Updater}), then spawns the real server as a child
 * process with the configured JVM flags. A target restarts in place — without
 * restarting the container/panel — when its touch file appears
 * ({@code zenstart.restart} for all targets, {@code zenstart-<target>.restart}
 * for one) or when the child exits with {@code zenstart.restart.exit.code}
 * (default 42). SIGTERM/SIGINT (panel stop) is forwarded to every child.
 */
public final class Main {

    public static final String VERSION = "1.0.0";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final Pattern ROUTE_RE = Pattern.compile("(?i)^(canvas|velocity|geyser)(?::|\\s+)\\s*(.*)$");
    private static final Object OUT_LOCK = new Object();

    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final List<ChildState> states = new ArrayList<>();

    private static final class ChildState {
        final Config.Target target;
        volatile Process process;
        volatile OutputStream stdin; // multi-target mode only
        final AtomicBoolean restartRequested = new AtomicBoolean(false);
        volatile int exitCode;

        ChildState(Config.Target target) {
            this.target = target;
        }
    }

    public static void main(String[] args) {
        for (String a : args) {
            if (a.equals("--help") || a.equals("-h")) {
                printUsage();
                return;
            }
            if (a.equals("--version") || a.equals("-V")) {
                System.out.println("ZenStart " + VERSION);
                return;
            }
        }
        int code;
        try {
            code = new Main().run(args);
        } catch (Throwable t) {
            System.err.println("[ZenStart " + now() + "] fatal: " + t);
            t.printStackTrace(System.err);
            code = 1;
        }
        System.exit(code);
    }

    private int run(String[] args) throws Exception {
        Config cfg = Config.load(args);
        for (Config.Target t : cfg.targets) {
            states.add(new ChildState(t));
        }
        String sourceDesc = cfg.targets.size() > 1
                ? "all targets (canvas, velocity, geyser)"
                : (cfg.directUrl != null ? cfg.directUrl : cfg.repo + "@" + cfg.tag);
        log("ZenStart " + VERSION + " starting (mode=" + cfg.mode + ", source=" + sourceDesc
                + ", serverJar=" + cfg.serverJar.getFileName()
                + (cfg.targets.size() > 1 ? ", targets=" + cfg.targets.size() : "") + ")");

        // Forward termination signals to every child.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdownAll(cfg), "zenstart-shutdown"));

        // Drop stale restart requests from a previous run.
        deleteTouchFile(cfg.restartFile);
        for (ChildState s : states) {
            deleteTouchFile(perTargetTouchFile(cfg, s.target));
        }

        Updater updater = new Updater(cfg);
        if (cfg.checkOnly) {
            boolean anyMissing = false;
            for (Config.Target t : cfg.targets) {
                try {
                    updater.ensureUpdated(t);
                } catch (Exception e) {
                    log("[" + t.name() + "] ERROR update check failed: " + e.getMessage());
                    if (!Files.isRegularFile(t.serverJar())) {
                        anyMissing = true;
                    }
                }
            }
            log("check-only done, not launching servers");
            return anyMissing ? 2 : 0;
        }

        try {
            JdkProvisioner.ensureJava(cfg);
        } catch (Exception e) {
            log("ERROR custom Java unavailable: " + e.getMessage());
            return 2;
        }

        Thread watcher = new Thread(() -> watchTouchFiles(cfg), "zenstart-restart-watcher");
        watcher.setDaemon(true);
        watcher.start();
        if (states.size() > 1) {
            Thread pump = new Thread(this::pumpStdin, "zenstart-stdin-pump");
            pump.setDaemon(true);
            pump.start();
        }

        List<Thread> threads = new ArrayList<>();
        for (ChildState s : states) {
            Thread th = new Thread(() -> runTargetLoop(s, cfg, updater), "zenstart-" + s.target.name());
            threads.add(th);
            th.start();
        }
        for (Thread th : threads) {
            boolean joined = false;
            while (!joined) {
                try {
                    th.join();
                    joined = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    shutdownAll(cfg);
                }
            }
        }
        if (shuttingDown.get()) {
            return 0;
        }
        for (ChildState s : states) {
            if (s.exitCode != 0) {
                return s.exitCode;
            }
        }
        return 0;
    }

    private void runTargetLoop(ChildState state, Config cfg, Updater updater) {
        Config.Target t = state.target;
        boolean multi = states.size() > 1;
        int restarts = 0;
        while (!shuttingDown.get()) {
            try {
                updater.ensureUpdated(t);
            } catch (Exception e) {
                log("[" + t.name() + "] ERROR update check failed: " + e.getMessage());
                if (!Files.isRegularFile(t.serverJar())) {
                    log("[" + t.name() + "] no usable server jar, target stopped");
                    state.exitCode = 2;
                    return;
                }
                log("[" + t.name() + "] continuing with existing server jar");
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
            if (multi) {
                pb.redirectInput(ProcessBuilder.Redirect.PIPE);
                pb.redirectErrorStream(true); // merged stdout+stderr pipe, reprinted with a [target] prefix
            } else {
                pb.inheritIO();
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
            state.stdin = multi ? p.getOutputStream() : null;
            if (multi) {
                startOutputPrefixer(state);
            }
            if (state.restartRequested.get()) {
                p.destroy();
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
            boolean byCode = cfg.restartExitCode >= 0 && exitCode == cfg.restartExitCode;
            if (!byTouch && !byCode) {
                log("[" + t.name() + "] server exited with code " + exitCode);
                return;
            }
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
        }
    }

    private void watchTouchFiles(Config cfg) {
        while (!shuttingDown.get()) {
            try {
                if (Files.exists(cfg.restartFile)) {
                    deleteTouchFile(cfg.restartFile);
                    log("restart requested via touch file " + cfg.restartFile.getFileName() + " (all targets)");
                    for (ChildState s : states) {
                        requestRestart(s, cfg);
                    }
                }
                for (ChildState s : states) {
                    Path pf = perTargetTouchFile(cfg, s.target);
                    if (Files.exists(pf)) {
                        deleteTouchFile(pf);
                        log("restart requested via touch file " + pf.getFileName() + " (" + s.target.name() + ")");
                        requestRestart(s, cfg);
                    }
                }
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void requestRestart(ChildState state, Config cfg) {
        if (!state.restartRequested.compareAndSet(false, true)) {
            return;
        }
        Process c = state.process;
        if (c != null && c.isAlive()) {
            c.destroy();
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
    }

    /**
     * Multi-target mode only: forwards the child's merged stdout+stderr line by
     * line with a {@code [<target>]} prefix, so Canvas/Velocity/Geyser logs stay
     * distinguishable in the shared panel console. Lines are printed atomically
     * (single lock) so concurrent servers cannot interleave mid-line.
     */
    private void startOutputPrefixer(ChildState state) {
        Process p = state.process;
        String prefix = "[" + state.target.name() + "] ";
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
        }, "zenstart-out-" + state.target.name());
        t.setDaemon(true);
        t.start();
    }

    private void pumpStdin() {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            String line;
            while (!shuttingDown.get() && (line = in.readLine()) != null) {
                Matcher m = ROUTE_RE.matcher(line);
                if (line.isBlank()) {
                    continue;
                }
                if (m.matches()) {
                    String name = m.group(1).toLowerCase(Locale.ROOT);
                    String rest = m.group(2).trim();
                    if (rest.isEmpty()) {
                        log("command rejected (empty after target '" + name + "'): type e.g. " + name + " list");
                    } else if (!sendTo(name, rest)) {
                        log("no alive target named '" + name + "' for routed console line");
                    }
                } else {
                    // Never guess a destination: an untargeted line is rejected outright.
                    log("command rejected (no target): prefix with canvas:/velocity:/geyser: or e.g. canvas list");
                }
            }
        } catch (IOException ignored) {
            // stdin closed: panel console gone, children keep running on their pipes
        }
    }

    private boolean sendTo(String targetName, String text) {
        for (ChildState s : states) {
            if (s.target.name().equals(targetName)) {
                sendLine(s, text);
                return true;
            }
        }
        return false;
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

    private void shutdownAll(Config cfg) {
        shuttingDown.set(true);
        long deadline = System.currentTimeMillis() + Duration.ofSeconds(cfg.stopTimeoutSeconds).toMillis();
        for (ChildState s : states) {
            Process c = s.process;
            if (c != null && c.isAlive()) {
                c.destroy();
            }
        }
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

    private static void printUsage() {
        System.out.println("""
                ZenStart %s - auto-updating launcher/supervisor (default server jar: canvas-server/canvas.jar)

                Usage:
                  java -jar ZenStart.jar [options] [server args...]

                Options:
                  --check-only    only fetch/verify/install updates, do not launch any server
                  --skip-update   do not contact GitHub, launch the existing server jars
                  --help          show this help
                  --version       show version

                Any other argument is forwarded to the server process
                (after the -jar argument), e.g.:  java -jar ZenStart.jar nogui
                In multi-target mode (mode=all) forwarded args go to the canvas target only.

                Restart servers without restarting the panel/container:
                  touch zenstart.restart              (all targets)
                  touch zenstart-<target>.restart     (one target: canvas/velocity/geyser)
                or make a server exit with code 42 (zenstart.restart.exit.code).
                In mode=all, console lines are never broadcast: prefix every line
                with its target (canvas list, velocity:glist, geyser:version);
                untargeted lines are rejected.

                Configuration (highest wins): -Dzenstart.* > ZENSTART_* env >
                  zenstart_config/flags.txt (JVM flags only) + zenstart_config/config.yml >
                  legacy zenstart.properties > defaults. Config dir defaults to ./zenstart_config
                  (override: -Dzenstart.config.dir / ZENSTART_CONFIG_DIR).
                  zenstart.mode          target server(s): canvas (default), velocity, geyser or all (all three at once)
                  zenstart.repo          GitHub repo (default: vanes430/Canvas; velocity: GemstoneGG/Velocity-CTD)
                  zenstart.tag           release tag (default: latest)
                  zenstart.asset         asset glob (default: *paperclip*.jar; velocity: *fatjar*.jar)
                  zenstart.server.jar    server jar path (default: canvas-server/canvas.jar; velocity: velocity/velocity.jar)
                  zenstart.server.dir    child working directory (default: the server jar's folder)
                  zenstart.velocity.*    velocity-mode overrides (repo/tag/asset/jar/dir;
                                         defaults: GemstoneGG/Velocity-CTD, latest, *fatjar*.jar, velocity/velocity.jar)
                  zenstart.geyser.url     direct jar download URL (geyser mode default: GeyserMC latest standalone)
                  zenstart.geyser.sha256  optional SHA-256 pin for that download (else build-metadata checksum is used)
                  zenstart.java.path     java executable for the child (default: current JVM's java;
                                         or zenstart_jdk/bin/java when jdk.url is set)
                  zenstart.jdk.url       portable JDK tar.gz to auto-provision into the volume
                                         (default: Amazon Corretto 25 latest; "none" disables)
                  zenstart.jdk.sha256    expected SHA-256 (optional; empty = follow the URL as-is, no pin)
                  zenstart.jdk.dir       extraction dir for the bundled JDK (default: zenstart_jdk)
                  zenstart.jvm.flags     JVM flags for the CHILD server (flags.txt wins over config.yml)
                  zenstart.server.args   server args (e.g. nogui)
                  zenstart.skip.update   true/false (default: false)
                  zenstart.keep.backup   keep previous jar as canvas.jar.prev (default: true)
                  zenstart.restart.exit.code  child exit code that triggers restart (default: 42, -1 disables)
                  zenstart.max.restarts  0 = unlimited (default: 0)
                  zenstart.restart.file  touch file path (default: zenstart.restart)
                  zenstart.stop.timeout.seconds  grace before force-kill (default: 15)
                  ZENSTART_GITHUB_TOKEN / GH_TOKEN  optional GitHub token (env only, never stored in files)
                """.formatted(VERSION));
    }

    static void log(String msg) {
        System.out.println("[ZenStart " + now() + "] " + msg);
        System.out.flush();
    }

    private static String now() {
        return LocalTime.now().format(TS);
    }
}
