package com.github.vanes430.zenstart;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches the wanted release asset from GitHub, verifies its SHA-256 against
 * the digest published with the release asset, and atomically installs it as
 * the server jar. No external dependencies: JDK {@link HttpClient} only.
 */
public final class Updater {

    private static final Pattern NAME_RE = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern URL_RE = Pattern.compile("\"browser_download_url\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern DIGEST_RE = Pattern.compile("\"digest\"\\s*:\\s*\"sha256:([0-9a-fA-F]{64})\"");
    private static final Pattern SIZE_RE = Pattern.compile("\"size\"\\s*:\\s*(\\d+)");

    private final Config cfg;
    private final HttpClient http;

    public Updater(Config cfg) {
        this.cfg = cfg;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public record Asset(String name, String url, String sha256 /* nullable */) {
    }

    /**
     * Ensures {@code t.serverJar()} matches the wanted release asset.
     * Downloads + verifies + swaps atomically when the local hash differs.
     * Never destroys a working existing jar on failure.
     */
    public void ensureUpdated(Config.Target t) throws IOException, InterruptedException {
        Path target = t.serverJar();
        String p = "[" + t.name() + "] ";
        if (cfg.skipUpdate) {
            if (!Files.isRegularFile(target)) {
                throw new IOException("skip-update set but server jar does not exist: " + target);
            }
            log(p + "update check skipped (skip.update), using existing " + target.getFileName());
            return;
        }

        Asset asset = fetchAsset(t);
        log(p + "release " + t.repo() + "@" + t.tag() + " asset: " + asset.name());
        String expected = asset.sha256();

        if (Files.isRegularFile(target)) {
            String local = sha256(target);
            if (expected != null && expected.equalsIgnoreCase(local)) {
                log(p + "already up to date (" + shortHash(local) + "), skipping download");
                return;
            }
            log(p + "update available (local " + shortHash(local) + " -> " + shortHash(expected) + ")");
        } else {
            log(p + "no local server jar yet, downloading " + asset.name());
        }

        Path dir = target.toAbsolutePath().getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Path temp = target.resolveSibling(target.getFileName() + ".zenpart");
        Files.deleteIfExists(temp);

        log(p + "downloading " + asset.url());
        HttpRequest req = HttpRequest.newBuilder(URI.create(asset.url()))
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", "ZenStart/1.0")
                .GET()
                .build();
        HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(temp));
        if (resp.statusCode() != 200) {
            Files.deleteIfExists(temp);
            throw new IOException("download failed: HTTP " + resp.statusCode() + " for " + asset.name());
        }

        String got = sha256(temp);
        if (expected != null) {
            if (!expected.equalsIgnoreCase(got)) {
                Files.deleteIfExists(temp);
                throw new IOException("SHA-256 mismatch for " + asset.name()
                        + " (expected " + expected + ", got " + got + "); keeping existing jar");
            }
            log(p + "SHA-256 verified (" + shortHash(got) + ")");
        } else {
            log(p + "WARN: release carries no digest, cannot verify authenticity; downloaded SHA-256 = " + got);
        }

        if (cfg.keepBackup && Files.isRegularFile(target)) {
            Path prev = target.resolveSibling(target.getFileName() + ".prev");
            Files.copy(target, prev, StandardCopyOption.REPLACE_EXISTING);
            log(p + "previous jar kept as " + prev.getFileName());
        }
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        log(p + "installed " + target.getFileName() + " (" + Files.size(target) + " bytes, sha256 " + shortHash(got) + ")");
    }

    private HttpResponse<String> getReleaseJson(String api) throws IOException, InterruptedException {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(api))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "ZenStart/1.0")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("Accept-Encoding", "identity");
        if (cfg.githubToken != null) {
            rb.header("Authorization", "Bearer " + cfg.githubToken);
        }
        return http.send(rb.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private Asset fetchDirectAsset(Config.Target t) {
        String sha = t.directSha256();
        String name = directAssetName(t.directUrl());
        String metaUrl = metadataUrlFor(t.directUrl());
        if (metaUrl != null) {
            try {
                // Plain request on purpose: the GitHub-specific Accept headers
                // make non-GitHub metadata servers (e.g. GeyserMC) answer 406.
                HttpRequest mreq = HttpRequest.newBuilder(URI.create(metaUrl))
                        .timeout(Duration.ofSeconds(30))
                        .header("User-Agent", "ZenStart/1.0")
                        .header("Accept", "application/json")
                        .GET().build();
                HttpResponse<String> resp = http.send(mreq, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200 && resp.body() != null) {
                    String body = resp.body();
                    int at = body.indexOf("\"standalone\"");
                    String seg = at >= 0 ? body.substring(at, Math.min(body.length(), at + 600)) : "";
                    Matcher nm = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(seg);
                    if (nm.find()) {
                        name = nm.group(1);
                    }
                    if (sha == null) {
                        Matcher sm = Pattern.compile("\"sha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"").matcher(seg);
                        if (sm.find()) {
                            sha = sm.group(1).toLowerCase(Locale.ROOT);
                        }
                    }
                }
            } catch (Exception e) {
                log("WARN could not fetch direct-source metadata checksum: " + e.getMessage());
            }
        }
        return new Asset(name, t.directUrl(), sha);
    }

    private static String directAssetName(String url) {
        String last = url.substring(url.lastIndexOf('/') + 1);
        int q = last.indexOf('?');
        if (q >= 0) {
            last = last.substring(0, q);
        }
        return last.toLowerCase(Locale.ROOT).endsWith(".jar") ? last : "geyser-standalone.jar";
    }

    private static String metadataUrlFor(String directUrl) {
        int i = directUrl.indexOf("/downloads/standalone");
        return i >= 0 ? directUrl.substring(0, i) : null;
    }

    private Asset fetchAsset(Config.Target t) throws IOException, InterruptedException {
        if (t.directUrl() != null) {
            return fetchDirectAsset(t);
        }
        String api = "https://api.github.com/repos/" + t.repo() + "/releases/tags/" + t.tag();
        HttpResponse<String> resp = getReleaseJson(api);
        if (resp.statusCode() == 404 && t.tag().equalsIgnoreCase("latest")) {
            // No rolling "latest" tag in this repo (e.g. Velocity-CTD tags
            // builds as build-NNN): fall back to the newest-release endpoint.
            log("[" + t.name() + "] no release tagged 'latest' in " + t.repo() + ", falling back to newest release");
            String latestApi = "https://api.github.com/repos/" + t.repo() + "/releases/latest";
            resp = getReleaseJson(latestApi);
        }
        if (resp.statusCode() != 200) {
            String body = resp.body() == null ? "" : resp.body().replaceAll("\\s+", " ").trim();
            if (body.length() > 240) {
                body = body.substring(0, 240) + "...";
            }
            throw new IOException("GitHub API HTTP " + resp.statusCode() + " for " + t.repo() + "@" + t.tag() + ": " + body);
        }
        return selectAsset(resp.body(), t);
    }

    private Asset selectAsset(String json, Config.Target t) throws IOException {
        int assetsAt = json.indexOf("\"assets\"");
        String scope = assetsAt >= 0 ? json.substring(assetsAt) : json;

        // Collect every "name" occurrence, then look for the download URL and
        // digest inside the slice that belongs to that asset object (up to the
        // next asset's name). Good enough for the GitHub releases payload and
        // dependency-free.
        record Hit(int start, String name) {
        }
        List<Hit> hits = new ArrayList<>();
        Matcher nm = NAME_RE.matcher(scope);
        while (nm.find()) {
            hits.add(new Hit(nm.start(), nm.group(1)));
        }
        List<Asset> jars = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            String name = hits.get(i).name();
            if (!name.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                continue;
            }
            int end = (i + 1 < hits.size()) ? hits.get(i + 1).start() : scope.length();
            String seg = scope.substring(hits.get(i).start(), end);
            Matcher um = URL_RE.matcher(seg);
            if (!um.find()) {
                continue;
            }
            String digest = null;
            Matcher dm = DIGEST_RE.matcher(seg);
            if (dm.find()) {
                digest = dm.group(1).toLowerCase(Locale.ROOT);
            }
            jars.add(new Asset(name, um.group(1), digest));
        }
        if (jars.isEmpty()) {
            throw new IOException("no .jar asset found in release " + t.repo() + "@" + t.tag());
        }
        List<Asset> matching = jars.stream().filter(a -> globMatch(t.assetPattern(), a.name())).toList();
        if (matching.size() == 1) {
            return matching.get(0);
        }
        if (matching.isEmpty() && jars.size() == 1) {
            log("WARN: single jar asset does not match pattern '" + t.assetPattern() + "', using it anyway: " + jars.get(0).name());
            return jars.get(0);
        }
        List<Asset> pool = matching.isEmpty() ? jars : matching;
        StringBuilder names = new StringBuilder();
        for (Asset a : pool) {
            names.append(a.name()).append(' ');
        }
        throw new IOException("cannot pick a unique jar asset for pattern '" + t.assetPattern() + "'. Candidates: " + names.toString().trim());
    }

    static boolean globMatch(String pattern, String value) {
        if (pattern == null || pattern.isBlank()) {
            return true;
        }
        StringBuilder rx = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                rx.append(".*");
            } else if (c == '?') {
                rx.append('.');
            } else {
                rx.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(rx.toString(), Pattern.CASE_INSENSITIVE).matcher(value).matches();
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest md = newSha256();
        try (var in = Files.newInputStream(file)) {
            byte[] buf = new byte[1024 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static String shortHash(String h) {
        return h == null ? "????????????" : (h.length() > 12 ? h.substring(0, 12) : h);
    }

    private static void log(String msg) {
        Config.log(msg);
    }
}
