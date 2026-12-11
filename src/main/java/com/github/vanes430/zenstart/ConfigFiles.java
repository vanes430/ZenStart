package com.github.vanes430.zenstart;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * File-based config layer: {@code zenstart_config/config.yml} (flat YAML
 * subset) and {@code zenstart_config/flags.txt} (child JVM flags).
 */
public final class ConfigFiles {

    private ConfigFiles() {
    }

    public static Path resolveConfigDir() {
        String d = System.getProperty("zenstart.config.dir");
        if (d == null || d.isBlank()) {
            d = System.getenv("ZENSTART_CONFIG_DIR");
        }
        if (d == null || d.isBlank()) {
            d = "zenstart_config";
        }
        return Path.of(d.trim());
    }

    /**
     * Loads {@code zenstart_config/config.yml} as a flat key/value map
     * (canonical dotted keys). This is the only file-based config layer.
     */
    public static Map<String, String> loadFileLayer(Path configDir) {
        Map<String, String> file = new HashMap<>();
        Path yml = configDir.resolve("config.yml");
        if (Files.isRegularFile(yml)) {
            try {
                file.putAll(parseYamlFlat(Files.readAllLines(yml, StandardCharsets.UTF_8)));
                Config.log("loaded config file " + yml.toAbsolutePath());
            } catch (IOException e) {
                Config.log("WARN: cannot read config file " + yml + ": " + e.getMessage());
            }
        }
        return file;
    }

    /**
     * Loads {@code zenstart_config/flags.txt}: one flag per line recommended;
     * blank lines and lines starting with {@code #} are ignored; each line is
     * tokenised with {@link FlagTokenizer#splitFlags(String)} (quotes honoured).
     * Returns {@code null} when the file is absent.
     */
    public static List<String> loadFlagsFile(Path configDir) {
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
                tokens.addAll(FlagTokenizer.splitFlags(t));
            }
            Config.log("loaded flags file " + f.toAbsolutePath() + " (" + tokens.size() + " flags)");
            return List.copyOf(tokens);
        } catch (IOException e) {
            Config.log("WARN: cannot read flags file " + f + ": " + e.getMessage());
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
                Config.log("WARN: ignoring malformed config line: " + line);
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
}
