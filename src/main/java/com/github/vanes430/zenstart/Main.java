package com.github.vanes430.zenstart;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ZenStart entry point: an auto-updating launcher/supervisor that replaces
 * the server jar ({@code canvas-server/canvas.jar} by default) as the process started by the panel.
 * The child runs with working directory {@code server-dir} (default: the jar's
 * folder), so world/plugins/config live beside the jar exactly like
 * {@code cd canvas-server && java -jar canvas.jar}.
 *
 * Each (re)launch first makes sure the server jar matches the wanted GitHub
 * release (see {@link Updater}), then spawns the real server as a child
 * process with the configured JVM flags. The server is restarted in-place —
 * without restarting the container/panel — when either:
 * <ul>
 *   <li>the touch-file {@code zenstart.restart} appears in the working
 *       directory (ZenStart deletes it, stops the child, re-checks for
 *       updates and relaunches), or</li>
 *   <li>the child exits with {@code zenstart.restart.exit.code} (default 42).</li>
 * </ul>
 * SIGTERM/SIGINT (panel stop) is forwarded to the child gracefully.
 */
public final class Main {

    public static final String VERSION = "1.0.0";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss");

    private volatile Process child;
    private final AtomicBoolean restartRequested = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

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
        log("ZenStart " + VERSION + " starting (repo=" + cfg.repo + "@" + cfg.tag
                + ", serverJar=" + cfg.serverJar.getFileName() + ")");

        // Forward termination signals to the child.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            shuttingDown.set(true);
            Process c = child;
            if (c != null && c.isAlive()) {
                log("shutdown signal: stopping server gracefully");
                c.destroy();
                try {
                    if (!c.waitFor(Duration.ofSeconds(cfg.stopTimeoutSeconds).toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        c.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "zenstart-shutdown"));

        // Drop a stale restart request from a previous run.
        deleteRestartFile(cfg);

        // Restart-file watcher.
        Thread watcher = new Thread(() -> watchRestartFile(cfg), "zenstart-restart-watcher");
        watcher.setDaemon(true);
        watcher.start();

        Updater updater = new Updater(cfg);
        int restarts = 0;
        while (true) {
            try {
                updater.ensureUpdated();
            } catch (Exception e) {
                log("ERROR update check failed: " + e.getMessage());
                if (!Files.isRegularFile(cfg.serverJar)) {
                    log("no usable server jar, exiting");
                    return 2;
                }
                log("continuing with existing server jar");
            }
            if (cfg.checkOnly) {
                log("check-only done, not launching server");
                return 0;
            }
            try {
                JdkProvisioner.ensureJava(cfg);
            } catch (Exception e) {
                log("ERROR custom Java unavailable: " + e.getMessage());
                return 2;
            }

            List<String> cmd = new ArrayList<>();
            cmd.add(cfg.javaPath);
            cmd.addAll(cfg.jvmFlags);
            cmd.add("-jar");
            cmd.add(cfg.serverJar.toString());
            cmd.addAll(cfg.serverArgs);
            cmd.addAll(cfg.forwardedArgs);
            Files.createDirectories(cfg.serverDir);
            log("launching in " + cfg.serverDir + ": " + String.join(" ", cmd));

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cfg.serverDir.toFile());
            pb.inheritIO();
            Process p;
            try {
                p = pb.start();
            } catch (IOException e) {
                log("ERROR cannot start server (" + cfg.javaPath + "): " + e.getMessage());
                return 2;
            }
            child = p;
            if (restartRequested.get()) {
                log("restart already requested, stopping just-launched server");
                p.destroy();
            }
            int exitCode = p.waitFor();
            child = null;

            boolean byFile = restartRequested.getAndSet(false);
            boolean byCode = cfg.restartExitCode >= 0 && exitCode == cfg.restartExitCode;
            if (shuttingDown.get()) {
                return exitCode;
            }
            if (!byFile && !byCode) {
                log("server exited with code " + exitCode);
                return exitCode;
            }
            restarts++;
            if (cfg.maxRestarts > 0 && restarts > cfg.maxRestarts) {
                log("restart limit reached (" + cfg.maxRestarts + "), exiting with " + exitCode);
                return exitCode;
            }
            log("restarting server (trigger: " + (byFile ? "touch file" : "exit code " + exitCode)
                    + ", restart #" + restarts + ") - re-checking for updates");
            Thread.sleep(500);
        }
    }

    private void watchRestartFile(Config cfg) {
        while (!shuttingDown.get()) {
            try {
                if (Files.exists(cfg.restartFile)) {
                    deleteRestartFile(cfg);
                    restartRequested.set(true);
                    log("restart requested via touch file " + cfg.restartFile.getFileName());
                    Process c = child;
                    if (c != null && c.isAlive()) {
                        c.destroy();
                        // Escalate if the child ignores SIGTERM.
                        Thread escalator = new Thread(() -> {
                            try {
                                if (!c.waitFor(Duration.ofSeconds(cfg.stopTimeoutSeconds).toMillis(),
                                        java.util.concurrent.TimeUnit.MILLISECONDS)) {
                                    if (c.isAlive()) {
                                        log("server did not stop in time, forcing");
                                        c.destroyForcibly();
                                    }
                                }
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                        }, "zenstart-escalator");
                        escalator.setDaemon(true);
                        escalator.start();
                    }
                }
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void deleteRestartFile(Config cfg) {
        try {
            if (Files.deleteIfExists(cfg.restartFile)) {
                log("removed restart touch file " + cfg.restartFile.getFileName());
            }
        } catch (IOException e) {
            log("WARN cannot delete restart file: " + e.getMessage());
        }
    }

    private static void printUsage() {
        System.out.println("""
                ZenStart %s - auto-updating launcher/supervisor (default server jar: canvas-server/canvas.jar)

                Usage:
                  java -jar ZenStart.jar [options] [server args...]

                Options:
                  --check-only    only fetch/verify/install the update, do not launch the server
                  --skip-update   do not contact GitHub, launch the existing server jar
                  --help          show this help
                  --version       show version

                Any other argument is forwarded to the server process
                (after the -jar argument), e.g.:  java -jar ZenStart.jar nogui

                Restart the server without restarting the panel/container:
                  touch zenstart.restart
                or make the server exit with code 42 (zenstart.restart.exit.code).

                Configuration (highest wins): -Dzenstart.* > ZENSTART_* env >
                  zenstart_config/flags.txt (JVM flags only) + zenstart_config/config.yml >
                  legacy zenstart.properties > defaults. Config dir defaults to ./zenstart_config
                  (override: -Dzenstart.config.dir / ZENSTART_CONFIG_DIR).
                  zenstart.repo          GitHub repo (default: vanes430/Canvas)
                  zenstart.tag           release tag (default: latest)
                  zenstart.asset         asset glob (default: *paperclip*.jar)
                  zenstart.server.jar    server jar path (default: canvas-server/canvas.jar)
                  zenstart.server.dir    child working directory (default: the server jar's folder)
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
