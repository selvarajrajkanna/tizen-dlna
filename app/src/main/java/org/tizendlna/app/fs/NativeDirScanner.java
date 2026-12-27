package org.tizendlna.app.fs;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * JNI bridge to the Rust {@code libtizendlna_fs.so} zero-stat() folder scanner.
 * Uses POSIX {@code opendir}/{@code readdir} + {@code dirent.d_type} to classify folders
 * and regular files in a single pass without per-file {@code stat()} syscalls.
 * Falls back gracefully to {@code null} if the native library is unavailable.
 */
public final class NativeDirScanner {
    public static final int KIND_UNKNOWN = 0;
    public static final int KIND_DIR = 1;
    public static final int KIND_FILE = 2;

    private static final boolean AVAILABLE;

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("tizendlna_fs");
            loaded = true;
        } catch (UnsatisfiedLinkError ignored) {
            loaded = false;
        }
        AVAILABLE = loaded;
    }

    private NativeDirScanner() {}

    public static final class DirEntry {
        public final String name;
        public final int kind;

        public DirEntry(String name, int kind) {
            this.name = name;
            this.kind = kind;
        }
    }

    public static final class MediaProbe {
        public final long sizeBytes;
        public final long durationMs;
        public final int width;
        public final int height;
        public final String videoCodec;
        public final String audioCodec;
        public final String hdrFormat;

        MediaProbe(
                long sizeBytes,
                long durationMs,
                int width,
                int height,
                String videoCodec,
                String audioCodec,
                String hdrFormat
        ) {
            this.sizeBytes = sizeBytes;
            this.durationMs = durationMs;
            this.width = width;
            this.height = height;
            this.videoCodec = videoCodec != null ? videoCodec : "";
            this.audioCodec = audioCodec != null ? audioCodec : "";
            this.hdrFormat = hdrFormat != null ? hdrFormat : "";
        }

        public String resolutionLabel() {
            int maxDim = Math.max(width, height);
            int minDim = Math.min(width, height);
            if (maxDim <= 0) return "";
            if (maxDim >= 3800 || minDim >= 2100) return "4K";
            if (maxDim >= 2500 || minDim >= 1400) return "1440p";
            if (maxDim >= 1900 || minDim >= 1000) return "1080p";
            if (maxDim >= 1200 || minDim >= 700) return "720p";
            if (minDim >= 460) return "480p";
            return width + "x" + height;
        }
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * Lists non-hidden entries in {@code dir} with their POSIX {@code d_type} kind.
     * Returns {@code null} if native library is unavailable or {@code opendir()} fails.
     */
    public static List<DirEntry> list(File dir) {
        if (!AVAILABLE || dir == null) return null;
        byte[] pathUtf8 = dir.getAbsolutePath().getBytes(StandardCharsets.UTF_8);
        byte[] cPath = new byte[pathUtf8.length + 1];
        System.arraycopy(pathUtf8, 0, cPath, 0, pathUtf8.length);
        // cPath[pathUtf8.length] is already 0 (NUL terminator)

        byte[] packed = nativeListDir(cPath);
        if (packed == null) return null;

        List<DirEntry> result = new ArrayList<>();
        int i = 0;
        int len = packed.length;
        while (i < len) {
            int kind = packed[i++] & 0xFF;
            int start = i;
            while (i < len && packed[i] != 0) {
                i++;
            }
            if (i > start) {
                String name = new String(packed, start, i - start, StandardCharsets.UTF_8);
                result.add(new DirEntry(name, kind));
            }
            i++; // skip NUL terminator
        }
        return result;
    }

    /**
     * Recursively lists all non-hidden folders and regular files under {@code rootDir}
     * using POSIX {@code opendir}/{@code readdir} + {@code d_type} (zero {@code stat()} syscalls).
     * Each returned {@link DirEntry#name} is a relative path (e.g. {@code "Movies/SciFi/Dune.mkv"}).
     * Returns {@code null} if the native library is unavailable.
     */
    public static List<DirEntry> buildTree(File rootDir) {
        if (!AVAILABLE || rootDir == null) return null;
        byte[] pathUtf8 = rootDir.getAbsolutePath().getBytes(StandardCharsets.UTF_8);
        byte[] cPath = new byte[pathUtf8.length + 1];
        System.arraycopy(pathUtf8, 0, cPath, 0, pathUtf8.length);

        byte[] packed = nativeBuildTree(cPath);
        if (packed == null) return null;

        List<DirEntry> result = new ArrayList<>();
        int i = 0;
        int len = packed.length;
        while (i < len) {
            int kind = packed[i++] & 0xFF;
            int start = i;
            while (i < len && packed[i] != 0) {
                i++;
            }
            if (i > start) {
                String relPath = new String(packed, start, i - start, StandardCharsets.UTF_8);
                result.add(new DirEntry(relPath, kind));
            }
            i++; // skip NUL terminator
        }
        return result;
    }

    /**
     * Probes container headers only (duration, resolution, codecs, and live size).
     * Never reads full media payloads and never caches results.
     * Returns {@code null} if native library is unavailable or file is not a regular file.
     */
    public static MediaProbe probeMedia(File file) {
        if (!AVAILABLE || file == null) return null;
        byte[] pathUtf8 = file.getAbsolutePath().getBytes(StandardCharsets.UTF_8);
        byte[] cPath = new byte[pathUtf8.length + 1];
        System.arraycopy(pathUtf8, 0, cPath, 0, pathUtf8.length);

        byte[] packed = nativeProbeMedia(cPath);
        if (packed == null || packed.length < 26) return null;

        long sizeBytes = readLongBe(packed, 0);
        long durationMs = readLongBe(packed, 8);
        int width = readIntBe(packed, 16);
        int height = readIntBe(packed, 20);

        int pos = 24;
        int vStart = pos;
        while (pos < packed.length && packed[pos] != 0) pos++;
        String vCodec = (pos > vStart)
                ? new String(packed, vStart, pos - vStart, StandardCharsets.UTF_8) : "";
        if (pos < packed.length) pos++; // skip NUL

        int aStart = pos;
        while (pos < packed.length && packed[pos] != 0) pos++;
        String aCodec = (pos > aStart)
                ? new String(packed, aStart, pos - aStart, StandardCharsets.UTF_8) : "";
        if (pos < packed.length) pos++; // skip NUL

        int hStart = pos;
        while (pos < packed.length && packed[pos] != 0) pos++;
        String hdrFormat = (pos > hStart)
                ? new String(packed, hStart, pos - hStart, StandardCharsets.UTF_8) : "";

        return new MediaProbe(sizeBytes, durationMs, width, height, vCodec, aCodec, hdrFormat);
    }

    private static long readLongBe(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 56)
                | ((long) (b[off + 1] & 0xFF) << 48)
                | ((long) (b[off + 2] & 0xFF) << 40)
                | ((long) (b[off + 3] & 0xFF) << 32)
                | ((long) (b[off + 4] & 0xFF) << 24)
                | ((long) (b[off + 5] & 0xFF) << 16)
                | ((long) (b[off + 6] & 0xFF) << 8)
                | ((long) (b[off + 7] & 0xFF));
    }

    private static int readIntBe(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static native byte[] nativeListDir(byte[] nullTerminatedPathUtf8);

    private static native byte[] nativeBuildTree(byte[] nullTerminatedRootPathUtf8);

    private static native byte[] nativeProbeMedia(byte[] nullTerminatedPathUtf8);
}
