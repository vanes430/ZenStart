package com.github.vanes430.zenstart;

import java.nio.file.Files;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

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
 * untargeted lines are rejected instead of being broadcast. Targeted
 * {@code start}/{@code stop}/{@code restart} lines are intercepted as lifecycle
 * commands (Ctrl+C via SIGINT, a 3-second pause after a full stop before
 * restart), and plain {@code exit} gracefully stops everything.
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
        AtomicBoolean shuttingDown = new AtomicBoolean(false);
        Updater updater = new Updater(cfg);
        Supervisor supervisor = new Supervisor(cfg, updater, shuttingDown);

        String sourceDesc = cfg.targets.size() > 1
                ? "all targets (canvas, velocity, geyser)"
                : (cfg.directUrl != null ? cfg.directUrl : cfg.repo + "@" + cfg.tag);
        log("ZenStart " + VERSION + " starting (mode=" + cfg.mode + ", source=" + sourceDesc
                + ", serverJar=" + cfg.serverJar.getFileName()
                + (cfg.targets.size() > 1 ? ", targets=" + cfg.targets.size() : "") + ")");

        // Forward termination signals to every child.
        Runtime.getRuntime().addShutdownHook(new Thread(supervisor::shutdownAll, "zenstart-shutdown"));

        supervisor.cleanupStaleTouchFiles();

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

        supervisor.startWatcher();
        Thread pump = new Thread(new ConsolePump(supervisor, shuttingDown), "zenstart-stdin-pump");
        pump.setDaemon(true);
        pump.start();

        List<Thread> threads = supervisor.startTargets();
        supervisor.joinTargets(threads);

        if (shuttingDown.get()) {
            return 0;
        }
        return supervisor.firstNonZeroExit();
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
                untargeted lines are rejected. Lifecycle lines are intercepted:
                  canvas:stop / velocity:restart / geyser:start  (space form works too)
                  stop sends Ctrl+C to that server only; restart waits for a full
                  stop, pauses 3s, then starts it again. Plain exit Ctrl+C's every
                  running server, waits for all of them to stop, then ZenStart exits.

                Configuration (highest wins): -Dzenstart.* > ZENSTART_* env >
                  zenstart_config/flags.txt (JVM flags only) + zenstart_config/config.yml >
                  built-in defaults. Config dir defaults to ./zenstart_config
                  (override: -Dzenstart.config.dir / ZENSTART_CONFIG_DIR).
                  zenstart.mode          target server(s): canvas (default), velocity, geyser or all (all three at once)
                  zenstart.canvas.*      canvas-mode keys (repo/tag/asset/jar/dir; defaults: vanes430/Canvas,
                                         latest, *paperclip*.jar, canvas-server/canvas.jar, canvas-server)
                  zenstart.velocity.*    velocity-mode keys (repo/tag/asset/jar/dir;
                                         defaults: GemstoneGG/Velocity-CTD, latest, *fatjar*.jar, velocity/velocity.jar, velocity)
                  zenstart.geyser.*      geyser-mode keys (url/sha256/jar/dir;
                                         defaults: GeyserMC latest standalone, geyser/geyser.jar, geyser)
                  zenstart.repo/tag/asset/server.jar/server.dir  generic fallbacks for any mode (mode keys win)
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
