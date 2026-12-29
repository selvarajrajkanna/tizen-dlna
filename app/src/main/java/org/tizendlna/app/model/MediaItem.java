package org.tizendlna.app.model;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.tizendlna.app.fs.NativeDirScanner;

import java.io.File;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class MediaItem {
    public static final long SIZE_UNKNOWN = -1L;

    public final long id;
    public final File videoFile; // Media file (video or audio)
    public final String title;
    public final String folderName;
    public final long sizeBytes;
    public final long durationMs;
    public final String mimeType;
    public final boolean isAudio;
    public final File subtitleFile;
    public final String subtitleType; // e.g. "srt", "smi", "ass", "vtt"

    private static final String[] SUB_EXTS = {"srt", "smi", "vtt", "ass", "ssa", "sub"};

    private static final Set<String> VIDEO_EXTS = new HashSet<>(Arrays.asList(
            "mkv", "mp4", "m4v", "webm", "mov", "ts", "m2ts", "mts",
            "avi", "wmv", "mpg", "mpeg", "flv", "3gp"
    ));

    private static final Set<String> AUDIO_EXTS = new HashSet<>(Arrays.asList(
            "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma"
    ));

    public MediaItem(
            long id,
            File mediaFile,
            String title,
            String folderName,
            long sizeBytes,
            long durationMs,
            String mimeType,
            boolean isAudio,
            File subtitleFile,
            String subtitleType
    ) {
        this.id = id;
        this.videoFile = mediaFile;
        this.title = title;
        this.folderName = folderName;
        this.sizeBytes = sizeBytes;
        this.durationMs = durationMs;
        this.mimeType = mimeType;
        this.isAudio = isAudio;
        this.subtitleFile = subtitleFile;
        this.subtitleType = subtitleType;
    }

    public static MediaItem fromFile(File file) {
        return fromFile(file, null);
    }

    public static MediaItem fromFile(File file, File[] directorySiblings) {
        boolean audio = isAudioFile(file.getName());
        File sub = audio ? null : findMatchingSubtitle(file, directorySiblings);
        return fromFileInternal(file, file.length(), audio, sub);
    }

    public static MediaItem fromFile(File file, long sizeBytes, SubtitleIndex subtitleIndex) {
        String name = file.getName();
        boolean audio = isAudioFile(name);
        File sub = (!audio && subtitleIndex != null) ? subtitleIndex.findMatch(name) : null;
        return fromFileInternal(file, sizeBytes, audio, sub);
    }

    /**
     * Zero-syscall constructor used during fast directory listing (dir.list()).
     * Size is left as SIZE_UNKNOWN and resolved lazily for visible rows and freshly on cast.
     */
    public static MediaItem fromName(File parentDir, String name, SubtitleIndex subtitleIndex) {
        File file = new File(parentDir, name);
        boolean audio = isAudioFile(name);
        File sub = (!audio && subtitleIndex != null) ? subtitleIndex.findMatch(name) : null;
        return fromFileInternal(file, SIZE_UNKNOWN, audio, sub);
    }

    /**
     * Reads the live file size via a single Os.stat() syscall (never cached).
     */
    public long freshSizeBytes() {
        try {
            StructStat st = Os.stat(videoFile.getAbsolutePath());
            return st.st_size;
        } catch (ErrnoException e) {
            return videoFile.length();
        }
    }

    /**
     * Re-stats the media file (and matching subtitle, if any) live from disk, probing
     * container headers via Rust when available to populate live duration and size.
     * Returns null if the file no longer exists or is not a regular file.
     */
    public MediaItem withFreshMetadata() {
        long liveSize;
        long liveDuration = 0L;
        NativeDirScanner.MediaProbe probe = NativeDirScanner.probeMedia(videoFile);
        if (probe != null) {
            liveSize = probe.sizeBytes;
            liveDuration = probe.durationMs;
        } else {
            try {
                StructStat st = Os.stat(videoFile.getAbsolutePath());
                if (!OsConstants.S_ISREG(st.st_mode)) return null;
                liveSize = st.st_size;
            } catch (ErrnoException e) {
                return null;
            }
        }

        File liveSub = null;
        if (!isAudio && subtitleFile != null) {
            try {
                StructStat subSt = Os.stat(subtitleFile.getAbsolutePath());
                if (OsConstants.S_ISREG(subSt.st_mode) && subtitleFile.canRead()) {
                    liveSub = subtitleFile;
                }
            } catch (ErrnoException ignored) {
                liveSub = null;
            }
        }
        return fromFileInternal(videoFile, liveSize, liveDuration, isAudio, liveSub);
    }

    private static MediaItem fromFileInternal(File file, long sizeBytes, long durationMs, boolean audio, File sub) {
        String subType = sub != null ? subtitleTypeOf(sub) : "";
        File parent = file.getParentFile();
        String folder = parent != null ? parent.getName() : "Storage";
        return new MediaItem(
                stableIdForPath(file.getAbsolutePath()),
                file,
                file.getName(),
                folder,
                sizeBytes,
                durationMs,
                dlnaMimeForFile(file),
                audio,
                sub,
                subType
        );
    }

    private static MediaItem fromFileInternal(File file, long sizeBytes, boolean audio, File sub) {
        return fromFileInternal(file, sizeBytes, 0L, audio, sub);
    }

    public boolean hasSubtitle() {
        return !isAudio && subtitleFile != null;
    }

    public static boolean isVideoFile(String name) {
        String ext = extensionOf(name);
        return !ext.isEmpty() && VIDEO_EXTS.contains(ext);
    }

    public static boolean isAudioFile(String name) {
        String ext = extensionOf(name);
        return !ext.isEmpty() && AUDIO_EXTS.contains(ext);
    }

    public static boolean isSubtitleFile(String name) {
        return subtitleExtRank(extensionOf(name)) >= 0;
    }

    public static boolean isPlayableMediaName(String name) {
        return isVideoFile(name) || isAudioFile(name);
    }

    public static boolean isPlayableMedia(File file) {
        if (file == null || !file.isFile()) return false;
        return isPlayableMediaName(file.getName());
    }

    public static String extensionOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static long stableIdForPath(String path) {
        long h = 1125899906842597L;
        for (int i = 0; i < path.length(); i++) {
            h = 31L * h + path.charAt(i);
        }
        return (h & 0x7FFF_FFFF_FFFF_FFFFL) | 1L;
    }

    /**
     * Finds a matching subtitle in the exact same directory as {@code videoFile}.
     * Priority:
     * 1. Exact basename match (Movie.srt before Movie.vtt / Movie.ass, etc.)
     * 2. English-tagged match (Movie.en.srt, Movie.eng.srt, Movie.english.srt)
     * 3. Any language-tagged match (Movie.<lang>.srt)
     */
    public static File findMatchingSubtitle(File videoFile) {
        return findMatchingSubtitle(videoFile, null);
    }

    public static File findMatchingSubtitle(File videoFile, File[] cachedSiblings) {
        if (videoFile == null) return null;
        File[] files = cachedSiblings;
        if (files == null) {
            File dir = videoFile.getParentFile();
            if (dir == null || !dir.isDirectory()) return null;
            files = dir.listFiles();
        }
        if (files == null || files.length == 0) return null;

        String name = videoFile.getName();
        int dot = name.lastIndexOf('.');
        String base = (dot > 0) ? name.substring(0, dot) : name;
        String baseLower = base.toLowerCase(Locale.ROOT);

        File bestExact = null;
        int bestExactRank = Integer.MAX_VALUE;

        File bestLangEn = null;
        int bestLangEnRank = Integer.MAX_VALUE;

        File bestLangAny = null;
        int bestLangAnyRank = Integer.MAX_VALUE;

        for (File f : files) {
            if (!f.isFile() || !f.canRead()) continue;
            String fn = f.getName();
            int fdot = fn.lastIndexOf('.');
            if (fdot <= 0 || fdot == fn.length() - 1) continue;

            String ext = fn.substring(fdot + 1).toLowerCase(Locale.ROOT);
            int rank = subtitleExtRank(ext);
            if (rank < 0) continue;

            String fbaseLower = fn.substring(0, fdot).toLowerCase(Locale.ROOT);
            if (fbaseLower.equals(baseLower)) {
                if (rank < bestExactRank) {
                    bestExact = f;
                    bestExactRank = rank;
                }
            } else if (fbaseLower.startsWith(baseLower + ".")) {
                String suffix = fbaseLower.substring(baseLower.length() + 1);
                if (suffix.equals("en") || suffix.equals("eng") || suffix.equals("english")
                        || suffix.startsWith("en.") || suffix.startsWith("eng.")) {
                    if (rank < bestLangEnRank) {
                        bestLangEn = f;
                        bestLangEnRank = rank;
                    }
                } else if (rank < bestLangAnyRank) {
                    bestLangAny = f;
                    bestLangAnyRank = rank;
                }
            }
        }

        if (bestExact != null) return bestExact;
        if (bestLangEn != null) return bestLangEn;
        return bestLangAny;
    }

    private static boolean isEnglishSuffix(String suffix) {
        return suffix.equals("en") || suffix.equals("eng") || suffix.equals("english")
                || suffix.startsWith("en.") || suffix.startsWith("eng.");
    }

    /**
     * Pre-indexed subtitle lookup for a single directory.
     * Builds in O(S) over subtitle candidates and resolves each video's best subtitle in O(1)
     * with zero filesystem syscalls per video, preventing O(N^2) stalls in large folders.
     */
    public static final class SubtitleIndex {
        private static final class RankedSub {
            final File file;
            final int rank;

            RankedSub(File file, int rank) {
                this.file = file;
                this.rank = rank;
            }
        }

        private final Map<String, RankedSub> exactMap = new HashMap<>();
        private final Map<String, RankedSub> langEnMap = new HashMap<>();
        private final Map<String, RankedSub> langAnyMap = new HashMap<>();

        private SubtitleIndex() {
        }

        public static SubtitleIndex build(List<File> subtitleCandidates) {
            SubtitleIndex idx = new SubtitleIndex();
            if (subtitleCandidates == null || subtitleCandidates.isEmpty()) return idx;
            for (File f : subtitleCandidates) {
                if (f == null || !f.isFile() || !f.canRead()) continue;
                idx.addSubtitle(f);
            }
            return idx;
        }

        /**
         * Builds the subtitle index purely from filenames returned by dir.list() with zero syscalls.
         * Subtitle existence/readability is verified live when casting or serving.
         */
        public static SubtitleIndex buildFromNames(File parentDir, List<String> subtitleNames) {
            SubtitleIndex idx = new SubtitleIndex();
            if (parentDir == null || subtitleNames == null || subtitleNames.isEmpty()) return idx;
            for (String name : subtitleNames) {
                if (name == null || name.isEmpty()) continue;
                idx.addSubtitle(new File(parentDir, name));
            }
            return idx;
        }

        private void addSubtitle(File f) {
            String fn = f.getName();
            int fdot = fn.lastIndexOf('.');
            if (fdot <= 0 || fdot == fn.length() - 1) return;

            String ext = fn.substring(fdot + 1).toLowerCase(Locale.ROOT);
            int rank = subtitleExtRank(ext);
            if (rank < 0) return;

            String fbaseLower = fn.substring(0, fdot).toLowerCase(Locale.ROOT);
            putIfBetter(exactMap, fbaseLower, f, rank);

            int dot = fbaseLower.indexOf('.');
            while (dot > 0 && dot < fbaseLower.length() - 1) {
                String prefix = fbaseLower.substring(0, dot);
                String suffix = fbaseLower.substring(dot + 1);
                if (isEnglishSuffix(suffix)) {
                    putIfBetter(langEnMap, prefix, f, rank);
                } else {
                    putIfBetter(langAnyMap, prefix, f, rank);
                }
                dot = fbaseLower.indexOf('.', dot + 1);
            }
        }

        private static void putIfBetter(Map<String, RankedSub> map, String key, File file, int rank) {
            RankedSub cur = map.get(key);
            if (cur == null || rank < cur.rank) {
                map.put(key, new RankedSub(file, rank));
            }
        }

        public File findMatch(String videoFileName) {
            if (videoFileName == null || exactMap.isEmpty()) return null;
            int dot = videoFileName.lastIndexOf('.');
            String base = (dot > 0) ? videoFileName.substring(0, dot) : videoFileName;
            String baseLower = base.toLowerCase(Locale.ROOT);

            RankedSub match = exactMap.get(baseLower);
            if (match != null) return match.file;
            match = langEnMap.get(baseLower);
            if (match != null) return match.file;
            match = langAnyMap.get(baseLower);
            return match != null ? match.file : null;
        }
    }

    private static int subtitleExtRank(String ext) {
        for (int i = 0; i < SUB_EXTS.length; i++) {
            if (SUB_EXTS[i].equals(ext)) return i;
        }
        return -1;
    }

    public static String subtitleTypeOf(File subFile) {
        if (subFile == null) return "";
        String ext = extensionOf(subFile.getName());
        return ext.isEmpty() ? "srt" : ext;
    }

    public static String dlnaMimeForFile(File file) {
        String ext = extensionOf(file.getName());
        return switch (ext) {
            case "mkv" -> "video/x-matroska";
            case "mp4", "m4v" -> "video/mp4";
            case "webm" -> "video/webm";
            case "mov" -> "video/quicktime";
            case "ts", "m2ts", "mts" -> "video/MP2T";
            case "avi" -> "video/x-msvideo";
            case "wmv" -> "video/x-ms-wmv";
            case "mpg", "mpeg" -> "video/mpeg";
            case "flv" -> "video/x-flv";
            case "3gp" -> "video/3gpp";
            case "mp3" -> "audio/mpeg";
            case "flac" -> "audio/flac";
            case "m4a", "aac" -> "audio/mp4";
            case "ogg", "opus" -> "audio/ogg";
            case "wav" -> "audio/wav";
            case "wma" -> "audio/x-ms-wma";
            default -> "application/octet-stream";
        };
    }

    public static String dlnaMimeForSubtitle(String subType) {
        if ("smi".equalsIgnoreCase(subType)) return "smi/caption";
        if ("vtt".equalsIgnoreCase(subType)) return "text/vtt";
        return "text/srt";
    }

    public static String formatDlnaDuration(long durationMs) {
        if (durationMs <= 0) return "0:00:00.000";
        long totalSec = durationMs / 1000;
        long ms = durationMs % 1000;
        long hrs = totalSec / 3600;
        long mins = (totalSec % 3600) / 60;
        long secs = totalSec % 60;
        return String.format(Locale.US, "%d:%02d:%02d.%03d", hrs, mins, secs, ms);
    }

    public static String formatHumanPosition(long positionMs) {
        if (positionMs <= 0) return "0:00";
        return formatHumanDuration(positionMs);
    }

    public static String formatHumanDuration(long durationMs) {
        if (durationMs <= 0) return "";
        long totalSec = durationMs / 1000;
        long hrs = totalSec / 3600;
        long mins = (totalSec % 3600) / 60;
        long secs = totalSec % 60;
        if (hrs > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs);
        }
        return String.format(Locale.US, "%d:%02d", mins, secs);
    }

    public static String formatHumanSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }
}
