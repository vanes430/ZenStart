package com.github.vanes430.zenstart;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * ZenStart configuration.
 *
 * Resolution order (highest wins): command-line flags handled by {@link Main},
 * then {@code -Dzenstart.*} system properties, then environment variables
 * ({@code ZENSTART_*} / {@code GH_TOKEN} for the token), then the files in
 * {@code ./zenstart_config/} ({@code config.yml} for settings,
 * {@code flags.txt} for the child JVM flags; directory overridable via
 * {@code -Dzenstart.config.dir} / {@code ZENSTART_CONFIG_DIR}), then a legacy
 * {@code zenstart.properties} in the working directory, then built-in defaults.
 *
 * The GitHub token is intentionally <b>never</b> read from a file: only from the
 * environment, so it is never persisted next to the server.
 */
public final class Config {

    /**
     * Mandatory portable-JDK source: Amazon Corretto 25 (latest alias),
     * fetched as-is with no hash pinning by default. Opt out with
     * {@code jdk-url: none}; pin {@code jdk-sha256} only together with a
     * versioned tarball URL if byte-exact pinning is wanted.
     */
    public static final String DEFAULT_JDK_URL =
            "https://corretto.aws/downloads/latest/amazon-corretto-25-x64-linux-jdk.tar.gz";

    public final String repo;
    public final String tag;
    public final String assetPattern;
    public final Path serverJar;
    public final Path serverDir;
    public final String javaPath;
    public final List<String> jvmFlags;
    public final List<String> serverArgs;
    public final List<String> forwardedArgs;
    public final boolean skipUpdate;
    public final boolean checkOnly;
    public final boolean keepBackup;
    public final int restartExitCode;
    public final int maxRestarts;
    public final Path restartFile;
    public final int stopTimeoutSeconds;
    public final String githubToken; // nullable, env-only
    public final String jdkUrl; // nullable: portable JDK tar.gz to auto-provision into the volume
    public final String jdkSha256; // nullable: expected tarball SHA-256 (sidecar .sha256 tried when null)
    public final Path jdkDir;

    private Config(Builder b) {
        this.repo = b.repo;
        this.tag = b.tag;
        this.assetPattern = b.assetPattern;
        this.serverJar = b.serverJar;
        this.serverDir = b.serverDir;
        this.javaPath = b.javaPath;
        this.jvmFlags = b.jvmFlags;
        this.serverArgs = b.serverArgs;
        this.forwardedArgs = b.forwardedArgs;
        this.skipUpdate = b.skipUpdate;
        this.checkOnly = b.checkOnly;
        this.keepBackup = b.keepBackup;
        this.restartExitCode = b.restartExitCode;
        this.maxRestarts = b.maxRestarts;
        this.restartFile = b.restartFile;
        this.stopTimeoutSeconds = b.stopTimeoutSeconds;
        this.githubToken = b.githubToken;
        this.jdkUrl = b.jdkUrl;
        this.jdkSha256 = b.jdkSha256;
        this.jdkDir = b.jdkDir;
    }

    public static Config load(String[] args) {
        Builder b = new Builder();

        // --- file layer: zenstart_config/config.yml + flags.txt
        //     (legacy zenstart.properties in cwd still honoured as fallback, lowest) ---
        Path configDir = resolveConfigDir();
        Map<String, String> file = loadFileLayer(configDir);
        List<String> flagsFileTokens = loadFlagsFile(configDir); // null when flags.txt absent

        b.repo = pick(file, "repo", "ZENSTART_REPO", "vanes430/Canvas");
        b.tag = pick(file, "tag", "ZENSTART_TAG", "latest");
        b.assetPattern = pick(file, "asset", "ZENSTART_ASSET", "*paperclip*.jar");
        b.serverJar = Path.of(pick(file, "server.jar", "ZENSTART_SERVER_JAR", "canvas-server/canvas.jar")).toAbsolutePath().normalize();
        // Child working directory: explicit server-dir > the jar's own folder
        // (default canvas-server/), so world/plugins/config live beside the jar
        // exactly like a manual "cd canvas-server && java -jar canvas.jar".
        String explicitServerDir = pickNullable(file, "server.dir", "ZENSTART_SERVER_DIR");
        if (explicitServerDir != null) {
            b.serverDir = Path.of(explicitServerDir).toAbsolutePath().normalize();
        } else {
            Path parent = b.serverJar.getParent();
            b.serverDir = parent != null ? parent : Path.of(".").toAbsolutePath().normalize();
        }
        String jdkRaw = pickNullable(file, "jdk.url", "ZENSTART_JDK_URL");
        if (jdkRaw != null && (jdkRaw.equalsIgnoreCase("none") || jdkRaw.equalsIgnoreCase("off")
                || jdkRaw.equalsIgnoreCase("disabled") || jdkRaw.equalsIgnoreCase("system"))) {
            b.jdkUrl = null; // explicitly disabled: use the image/system java
        } else if (jdkRaw != null) {
            b.jdkUrl = jdkRaw;
        } else {
            b.jdkUrl = DEFAULT_JDK_URL; // mandatory vendor: Amazon Corretto 25
        }
        b.jdkSha256 = pickNullable(file, "jdk.sha256", "ZENSTART_JDK_SHA256"); // optional pin; null = follow URL as-is
        b.jdkDir = Path.of(pick(file, "jdk.dir", "ZENSTART_JDK_DIR", "zenstart_jdk")).toAbsolutePath().normalize();
        // Java resolution: explicit java-path > bundled JDK in volume (jdk.dir) > this JVM's java.
        String explicitJava = pickNullable(file, "java.path", "ZENSTART_JAVA");
        if (explicitJava != null) {
            b.javaPath = explicitJava;
        } else if (b.jdkUrl != null) {
            String exe = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";
            b.javaPath = b.jdkDir.resolve("bin").resolve(exe).toString();
        } else {
            b.javaPath = defaultJava();
        }
        // JVM flags precedence: sysprop/env > flags.txt > config.yml "jvm-flags" > none.
        String jvmOverride = firstNonBlank(System.getProperty("zenstart.jvm.flags"), System.getenv("ZENSTART_JVM_FLAGS"));
        if (jvmOverride != null) {
            b.jvmFlags = splitFlags(jvmOverride);
        } else if (flagsFileTokens != null) {
            b.jvmFlags = flagsFileTokens;
        } else {
            b.jvmFlags = splitFlags(file.getOrDefault("jvm.flags", ""));
        }
        b.serverArgs = splitFlags(pick(file, "server.args", "ZENSTART_SERVER_ARGS", ""));
        b.skipUpdate = pickBool(file, "skip.update", "ZENSTART_SKIP_UPDATE", false);
        b.keepBackup = pickBool(file, "keep.backup", "ZENSTART_KEEP_BACKUP", true);
        b.restartExitCode = pickInt(file, "restart.exit.code", "ZENSTART_RESTART_EXIT_CODE", 42);
        b.maxRestarts = pickInt(file, "max.restarts", "ZENSTART_MAX_RESTARTS", 0);
        b.restartFile = Path.of(pick(file, "restart.file", "ZENSTART_RESTART_FILE", "zenstart.restart")).toAbsolutePath().normalize();
        b.stopTimeoutSeconds = pickInt(file, "stop.timeout.seconds", "ZENSTART_STOP_TIMEOUT", 15);

        // Token: environment only, never from file or system property file on disk.
        String tok = System.getenv("ZENSTART_GITHUB_TOKEN");
        if (tok == null || tok.isBlank()) {
            tok = System.getenv("GH_TOKEN");
        }
        b.githubToken = (tok == null || tok.isBlank()) ? null : tok.trim();

        // --- CLI ---
        List<String> forwarded = new ArrayList<>();
        for (String a : args) {
            switch (a) {
                case "--check-only" -> b.checkOnly = true;
                case "--skip-update" -> b.skipUpdate = true;
                case "--help", "-h", "--version", "-V" -> { /* handled in Main before load */ }
                default -> forwarded.add(a);
            }
        }
        b.forwardedArgs = List.copyOf(forwarded);
        return new Config(b);
    }

    private static Path resolveConfigDir() {
        String d = System.getProperty("zenstart.config.dir");
        if (d == null || d.isBlank()) {
            d = System.getenv("ZENSTART_CONFIG_DIR");
        }
        if ((d == null || d.isBlank())) {
            String c = System.getProperty("zenstart.config");
            if (c == null || c.isBlank()) {
                c = System.getenv("ZENSTART_CONFIG");
            }
            if (c != null && !c.isBlank() && Files.isDirectory(Path.of(c.trim()))) {
                d = c;
            }
        }
        if (d == null || d.isBlank()) {
            d = "zenstart_config";
        }
        return Path.of(d.trim());
    }

    /**
     * Loads the file layer as a flat key/value map (canonical dotted keys):
     * legacy {@code zenstart.properties} first (lowest), then
     * {@code zenstart_config/config.yml} on top of it.
     */
    private static Map<String, String> loadFileLayer(Path configDir) {
        Map<String, String> file = new HashMap<>();
        Path legacy = Path.of("zenstart.properties");
        if (Files.isRegularFile(legacy)) {
            try (Reader r = Files.newBufferedReader(legacy, StandardCharsets.UTF_8)) {
                Properties p = new Properties();
                p.load(r);
                for (String name : p.stringPropertyNames()) {
                    file.put(name, p.getProperty(name));
                }
                log("loaded legacy config file " + legacy.toAbsolutePath() + " (prefer zenstart_config/config.yml)");
            } catch (IOException e) {
                log("WARN: cannot read legacy config file " + legacy + ": " + e.getMessage());
            }
        }
        Path yml = configDir.resolve("config.yml");
        if (Files.isRegularFile(yml)) {
            try {
                file.putAll(parseYamlFlat(Files.readAllLines(yml, StandardCharsets.UTF_8)));
                log("loaded config file " + yml.toAbsolutePath());
            } catch (IOException e) {
                log("WARN: cannot read config file " + yml + ": " + e.getMessage());
            }
        }
        return file;
    }

    /**
     * Loads {@code zenstart_config/flags.txt}: one flag per line recommended;
     * blank lines and lines starting with {@code #} are ignored; each line is
     * tokenised with {@link #splitFlags(String)} (quotes honoured).
     * Returns {@code null} when the file is absent.
     */
    private static List<String> loadFlagsFile(Path configDir) {
        Path f = configDir.resolve("flags.txt");
        if (!Files.isRegularFile(f)) {
            return null;
        }
        try {
            List<String> tokens = new ArrayList<>();
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                tokens.addAll(splitFlags(t));
            }
            log("loaded flags file " + f.toAbsolutePath() + " (" + tokens.size() + " flags)");
            return List.copyOf(tokens);
        } catch (IOException e) {
            log("WARN: cannot read flags file " + f + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Minimal flat-YAML reader (no external dependency): {@code key: value}
     * lines, {@code #} comments, optional single/double quotes around values.
     * Keys are lower-cased and dashes become dots, so {@code server-jar} and
     * {@code server.jar} both address the canonical {@code server.jar} key.
     * Nested structures and lists are intentionally unsupported.
     */
    private static Map<String, String> parseYamlFlat(List<String> lines) {
        Map<String, String> out = new HashMap<>();
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("- ")) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                log("WARN: ignoring malformed config line: " + line);
                continue;
            }
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT).replace('-', '.');
            String val = line.substring(colon + 1).trim();
            boolean quoted = val.length() >= 2
                    && ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'")));
            if (!quoted) {
                int hash = val.indexOf(" #");
                if (hash >= 0) {
                    val = val.substring(0, hash).trim();
                }
                if (val.startsWith("#")) {
                    val = "";
                }
            }
            if (val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) {
                val = val.substring(1, val.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
            } else if (val.length() >= 2 && val.startsWith("'") && val.endsWith("'")) {
                val = val.substring(1, val.length() - 1).replace("''", "'");
            }
            out.put(key, val);
        }
        return out;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return null;
    }

    private static String pick(Map<String, String> file, String key, String env, String def) {
        String sys = System.getProperty("zenstart." + key);
        if (sys != null && !sys.isBlank()) {
            return sys.trim();
        }
        String e = System.getenv(env);
        if (e != null && !e.isBlank()) {
            return e.trim();
        }
        String f = file.get(key);
        if (f != null && !f.isBlank()) {
            return f.trim();
        }
        return def;
    }

    private static String pickNullable(Map<String, String> file, String key, String env) {
        String sys = System.getProperty("zenstart." + key);
        if (sys != null && !sys.isBlank()) {
            return sys.trim();
        }
        String e = System.getenv(env);
        if (e != null && !e.isBlank()) {
            return e.trim();
        }
        String f = file.get(key);
        return (f != null && !f.isBlank()) ? f.trim() : null;
    }

    private static boolean pickBool(Map<String, String> file, String key, String env, boolean def) {        String v = pick(file, key, env, Boolean.toString(def));
        String s = v.toLowerCase(Locale.ROOT);
        return s.equals("true") || s.equals("1") || s.equals("yes") || s.equals("on");
    }

    private static int pickInt(Map<String, String> file, String key, String env, int def) {
        String v = pick(file, key, env, Integer.toString(def));
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException ex) {
            log("WARN: invalid integer for " + key + ": '" + v + "', using " + def);
            return def;
        }
    }

    private static String defaultJava() {
        String home = System.getProperty("java.home", "");
        String exe = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";
        if (!home.isBlank()) {
            return Path.of(home, "bin", exe).toString();
        }
        return exe;
    }

    /**
     * Splits a flags string on whitespace, honouring single/double quotes.
     * Double-quoted segments keep their content without the quotes; a backslash
     * escapes the next character inside double quotes.
     */
    public static List<String> splitFlags(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isBlank()) {
            return List.of();
        }
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        boolean has = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escaped) {
                cur.append(c);
                escaped = false;
                has = true;
                continue;
            }
            if (inDouble && c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                has = true;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                has = true;
                continue;
            }
            if (!inSingle && !inDouble && Character.isWhitespace(c)) {
                if (has) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    has = false;
                }
                continue;
            }
            cur.append(c);
            has = true;
        }
        if (has) {
            out.add(cur.toString());
        }
        return List.copyOf(out);
    }

    static void log(String msg) {
        System.out.println("[ZenStart] " + msg);
        System.out.flush();
    }

    private static final class Builder {
        String repo;
        String tag;
        String assetPattern;
        Path serverJar;
        Path serverDir;
        String javaPath;
        List<String> jvmFlags;
        List<String> serverArgs;
        List<String> forwardedArgs = List.of();
        boolean skipUpdate;
        boolean checkOnly;
        boolean keepBackup = true;
        int restartExitCode = 42;
        int maxRestarts = 0;
        Path restartFile;
        int stopTimeoutSeconds = 15;
        String githubToken;
        String jdkUrl;
        String jdkSha256;
        Path jdkDir;
    }
}
