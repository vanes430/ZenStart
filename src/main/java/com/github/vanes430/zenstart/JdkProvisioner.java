package com.github.vanes430.zenstart;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Ensures the configured Java executable exists.
 *
 * When {@code jdk-url} is configured and the java binary is missing, a
 * portable JDK tarball is downloaded into the server volume, verified
 * against {@code jdk-sha256} (or the {@code <url>.sha256} sidecar), and
 * extracted into {@code jdk.dir} (default {@code zenstart_jdk}). This is the
 * escape hatch for Pterodactyl hosts whose Docker image ships a different
 * Java vendor/version than wanted: ZenStart brings its own JDK along inside
 * the persistent volume, no image change and no shell access required.
 * Subsequent launches reuse the extracted JDK as-is.
 */
public final class JdkProvisioner {

    private static final Pattern SHA_RE = Pattern.compile("[0-9a-fA-F]{64}");

    private JdkProvisioner() {
    }

    public static void ensureJava(Config cfg) throws IOException, InterruptedException {
        Path javaBin = resolve(cfg.javaPath);
        if (Files.isRegularFile(javaBin)) {
            ensureExecutable(javaBin);
            log("using java: " + javaBin);
            return;
        }
        if (cfg.jdkUrl == null) {
            throw new IOException("java executable not found: " + javaBin
                    + " (set java-path in zenstart_config/config.yml,"
                    + " or jdk-url to auto-provision a portable JDK into the volume)");
        }
        provision(cfg, javaBin);
    }

    private static void provision(Config cfg, Path javaBin) throws IOException, InterruptedException {
        Path dir = cfg.jdkDir.toAbsolutePath().normalize();
        Path parent = dir.getParent();
        if (parent == null) {
            parent = Path.of(".").toAbsolutePath();
        }
        Files.createDirectories(parent);
        Path tarTmp = parent.resolve(dir.getFileName() + ".tar.gz.zenpart");
        Files.deleteIfExists(tarTmp);

        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();

        log("custom Java not found at " + javaBin + " - downloading portable JDK from " + cfg.jdkUrl);
        HttpRequest req = HttpRequest.newBuilder(URI.create(cfg.jdkUrl))
                .timeout(Duration.ofMinutes(30))
                .header("User-Agent", "ZenStart/1.0")
                .GET()
                .build();
        HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(tarTmp));
        if (resp.statusCode() != 200) {
            Files.deleteIfExists(tarTmp);
            throw new IOException("JDK download failed: HTTP " + resp.statusCode() + " for " + cfg.jdkUrl);
        }

        String expected = cfg.jdkSha256;
        if (expected == null) {
            expected = fetchSidecarSha(http, cfg.jdkUrl);
        }
        String got = Updater.sha256(tarTmp);
        if (expected != null) {
            if (!expected.equalsIgnoreCase(got)) {
                Files.deleteIfExists(tarTmp);
                throw new IOException("JDK tarball SHA-256 mismatch (expected " + expected + ", got " + got + ")");
            }
            log("JDK SHA-256 verified (" + shortHash(got) + ")");
        } else {
            log("WARN: no jdk-sha256 configured and no .sha256 sidecar found - proceeding unverified, SHA-256 = " + got);
        }

        Files.createDirectories(dir);
        int entries;
        try {
            entries = TarExtractor.extractTarGz(tarTmp, dir);
        } finally {
            Files.deleteIfExists(tarTmp);
        }
        if (!Files.isRegularFile(javaBin)) {
            throw new IOException("JDK extracted to " + dir + " but java binary is missing at " + javaBin
                    + " - check jdk-url layout (expected a top-level JDK directory) or java-path");
        }
        ensureExecutable(javaBin);
        log("custom Java ready: " + javaBin + " (" + entries + " entries extracted to " + dir + ")");
        probeVersion(javaBin);
    }

    private static String fetchSidecarSha(HttpClient http, String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url + ".sha256"))
                    .timeout(Duration.ofSeconds(60))
                    .header("User-Agent", "ZenStart/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null) {
                var m = SHA_RE.matcher(resp.body());
                if (m.find()) {
                    return m.group().toLowerCase(Locale.ROOT);
                }
            }
        } catch (Exception ignored) {
            // fall through: caller logs the unverified warning
        }
        return null;
    }

    private static void ensureExecutable(Path p) {
        try {
            if (Files.isExecutable(p)) {
                return;
            }
            EnumSet<PosixFilePermission> perms = EnumSet.copyOf(Files.getPosixFilePermissions(p));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            perms.add(PosixFilePermission.GROUP_EXECUTE);
            perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(p, perms);
        } catch (Exception ignored) {
            // best effort; launch will fail loudly if the bit is really missing
        }
    }

    private static void probeVersion(Path javaBin) {
        try {
            Process pr = new ProcessBuilder(javaBin.toString(), "-version").redirectErrorStream(true).start();
            byte[] out;
            try (InputStream in = pr.getInputStream()) {
                out = in.readAllBytes();
            }
            if (!pr.waitFor(10, TimeUnit.SECONDS)) {
                pr.destroyForcibly();
                return;
            }
            String first = new String(out, StandardCharsets.UTF_8).lines().findFirst().orElse("").trim();
            if (!first.isEmpty()) {
                log("java version: " + first);
            }
        } catch (Exception e) {
            log("WARN java version probe failed: " + e.getMessage());
        }
    }

    private static Path resolve(String p) {
        Path path = Path.of(p);
        return path.isAbsolute() ? path.normalize() : Path.of(".").toAbsolutePath().normalize().resolve(path).normalize();
    }

    private static String shortHash(String h) {
        return h == null ? "????????????" : (h.length() > 12 ? h.substring(0, 12) : h);
    }

    private static void log(String msg) {
        Config.log(msg);
    }
}
