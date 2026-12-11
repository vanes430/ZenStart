package com.github.vanes430.zenstart;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Minimal tar.gz extraction: ustar + GNU longname ('L') + pax ('x'),
 * regular files, directories, symlinks, hardlinks. The top-level
 * directory of the archive is stripped (JDK tarballs ship one).
 */
public final class TarExtractor {

    private TarExtractor() {
    }

    public static int extractTarGz(Path tarGz, Path destDir) throws IOException {
        Path dest = destDir.toAbsolutePath().normalize();
        Files.createDirectories(dest);
        int count = 0;
        try (InputStream in = new GZIPInputStream(new java.io.BufferedInputStream(Files.newInputStream(tarGz)))) {
            String pendingName = null;
            String pendingLink = null;
            int zeroBlocks = 0;
            while (true) {
                byte[] header = readBlock(in);
                if (header == null) {
                    break;
                }
                if (isZeroBlock(header)) {
                    if (++zeroBlocks >= 2) {
                        break;
                    }
                    continue;
                }
                zeroBlocks = 0;
                String name = tarString(header, 0, 100);
                String prefix = tarString(header, 345, 155);
                if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
                int mode = (int) parseOctal(header, 100, 8);
                long size = parseOctal(header, 124, 12);
                char type = (char) (header[156] & 0xff);
                String linkname = tarString(header, 157, 100);

                if (type == 'L') {
                    byte[] data = readFully(in, size);
                    skipPadding(in, size);
                    pendingName = beforeNul(new String(data, StandardCharsets.UTF_8));
                    continue;
                }
                if (type == 'x' || type == 'g') {
                    byte[] data = readFully(in, size);
                    skipPadding(in, size);
                    if (type == 'x') {
                        Map<String, String> pax = parsePax(data);
                        if (pax.containsKey("path")) {
                            pendingName = pax.get("path");
                        }
                        if (pax.containsKey("linkpath")) {
                            pendingLink = pax.get("linkpath");
                        }
                    }
                    continue;
                }

                String entryName = pendingName != null ? pendingName : name;
                pendingName = null;
                String entryLink = pendingLink != null ? pendingLink : linkname;
                pendingLink = null;

                String stripped = stripTop(entryName);
                if (stripped.isEmpty()) {
                    skipFully(in, size);
                    continue;
                }
                Path out = dest.resolve(stripped).normalize();
                if (!out.startsWith(dest)) {
                    throw new IOException("unsafe tar entry outside destination: " + entryName);
                }
                switch (type) {
                    case '5' -> {
                        Files.createDirectories(out);
                        applyPerms(out, mode);
                        skipFully(in, size);
                    }
                    case '2' -> {
                        createParent(out);
                        Files.deleteIfExists(out);
                        Files.createSymbolicLink(out, Path.of(entryLink));
                        skipFully(in, size);
                    }
                    case '1' -> {
                        Path src = dest.resolve(stripTop(entryLink)).normalize();
                        createParent(out);
                        Files.deleteIfExists(out);
                        try {
                            Files.createLink(out, src);
                        } catch (IOException e) {
                            Files.copy(src, out);
                        }
                        skipFully(in, size);
                    }
                    case '0', '\0' -> {
                        createParent(out);
                        try (OutputStream os = Files.newOutputStream(out)) {
                            copyFully(in, os, size);
                        }
                        skipPadding(in, size);
                        applyPerms(out, mode);
                    }
                    default -> skipFully(in, size);
                }
                count++;
            }
        }
        return count;
    }

    private static void createParent(Path p) throws IOException {
        Path parent = p.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private static byte[] readBlock(InputStream in) throws IOException {
        byte[] block = new byte[512];
        int off = 0;
        while (off < block.length) {
            int n = in.read(block, off, block.length - off);
            if (n < 0) {
                return off == 0 ? null : block;
            }
            off += n;
        }
        return block;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static byte[] readFully(InputStream in, long size) throws IOException {
        if (size > 64L * 1024 * 1024) {
            throw new IOException("tar header entry too large: " + size);
        }
        byte[] data = in.readNBytes((int) size);
        if (data.length < size) {
            throw new IOException("unexpected EOF in tar archive");
        }
        return data;
    }

    private static void copyFully(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long remaining = size;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                throw new IOException("unexpected EOF in tar archive");
            }
            out.write(buf, 0, n);
            remaining -= n;
        }
    }

    private static void skipFully(InputStream in, long size) throws IOException {
        byte[] scratch = new byte[8192];
        long remaining = size;
        while (remaining > 0) {
            int n = in.read(scratch, 0, (int) Math.min(scratch.length, remaining));
            if (n < 0) {
                throw new IOException("unexpected EOF in tar archive");
            }
            remaining -= n;
        }
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) {
            skipFully(in, pad);
        }
    }

    private static long parseOctal(byte[] field, int off, int len) {
        long val = 0;
        boolean any = false;
        for (int i = off; i < off + len; i++) {
            int c = field[i] & 0xff;
            if (c == 0 || c == ' ') {
                if (any) {
                    break;
                }
                continue;
            }
            if (c < '0' || c > '7') {
                break;
            }
            val = (val << 3) + (c - '0');
            any = true;
        }
        return val;
    }

    private static String tarString(byte[] field, int off, int len) {
        String s = new String(field, off, len, StandardCharsets.UTF_8);
        int nul = s.indexOf('\0');
        return nul >= 0 ? s.substring(0, nul) : s;
    }

    private static String beforeNul(String s) {
        int nul = s.indexOf('\0');
        return nul >= 0 ? s.substring(0, nul) : s;
    }

    private static String stripTop(String path) {
        String p = path.replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        int slash = p.indexOf('/');
        if (slash < 0) {
            return "";
        }
        String rest = p.substring(slash + 1);
        while (rest.startsWith("./")) {
            rest = rest.substring(2);
        }
        return rest;
    }

    private static Map<String, String> parsePax(byte[] data) {
        Map<String, String> out = new HashMap<>();
        String s = new String(data, StandardCharsets.UTF_8);
        int pos = 0;
        while (pos < s.length()) {
            int sp = s.indexOf(' ', pos);
            if (sp < 0) {
                break;
            }
            int len;
            try {
                len = Integer.parseInt(s.substring(pos, sp));
            } catch (NumberFormatException e) {
                break;
            }
            if (len <= 0 || pos + len > s.length()) {
                break;
            }
            String rec = s.substring(sp + 1, pos + len - 1);
            int eq = rec.indexOf('=');
            if (eq > 0) {
                out.put(rec.substring(0, eq), rec.substring(eq + 1));
            }
            pos += len;
        }
        return out;
    }

    private static void applyPerms(Path p, int mode) {
        if (mode == 0) {
            return;
        }
        try {
            EnumSet<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
            if ((mode & 0400) != 0) perms.add(PosixFilePermission.OWNER_READ);
            if ((mode & 0200) != 0) perms.add(PosixFilePermission.OWNER_WRITE);
            if ((mode & 0100) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE);
            if ((mode & 0040) != 0) perms.add(PosixFilePermission.GROUP_READ);
            if ((mode & 0020) != 0) perms.add(PosixFilePermission.GROUP_WRITE);
            if ((mode & 0010) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE);
            if ((mode & 0004) != 0) perms.add(PosixFilePermission.OTHERS_READ);
            if ((mode & 0002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE);
            if ((mode & 0001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(p, perms);
        } catch (Exception ignored) {
            // non-POSIX filesystems: permissions are best-effort here
        }
    }
}
