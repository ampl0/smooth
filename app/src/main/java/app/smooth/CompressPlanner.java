package app.smooth;

/**
 * Turns a probe + user settings into a concrete transcode plan. Pure math,
 * no Android imports - unit-tested on the host JVM.
 *
 * Modes:
 *  - BALANCED:    cap longest side at 1280, video bitrate ~60% of source (clamped)
 *  - SMALLER:     cap longest side at 854, video bitrate ~35% of source (clamped)
 *  - RES_480/720/1080: explicit longest-side caps (854/1280/1920)
 *  - LOSSLESS:    original resolution, max quality (CQ when the encoder supports it)
 *  - PERCENT:     aim for p% of the original file size
 *  - TARGET_SIZE: aim for at most N MB
 */
public final class CompressPlanner {

    public enum Mode { BALANCED, SMALLER, RES_480, RES_720, RES_1080, LOSSLESS, PERCENT, TARGET_SIZE, CUSTOM }

    // bitrateMode values (mirror CustomPreset QM_* constants)
    public static final int BR_AUTO = 0;
    public static final int BR_CBR = 1;
    public static final int BR_VBR = 2;
    public static final int BR_CQ = 3;

    public static final class Plan {
        public int width;          // output pixels (even numbers, pre-rotation storage dims)
        public int height;
        public int videoBitrate;   // bps (ceiling when preferCq)
        public int audioBitrate;   // bps reserved for AAC copy estimate (128k typical)
        public long estOutBytes;   // estimated output size
        public boolean willShrink; // estimate says smaller than the source
        public boolean preferCq;   // LOSSLESS or a CQ preset: constant-quality encode when supported
        public boolean preferVbr;  // variable bitrate with plan bitrate as ceiling
        public String outputMime = "video/avc"; // set from settings by SmoothPrefs (Auto may pick HEVC)
        public int fpsCap;         // 0 = original frame rate; set from settings by SmoothPrefs
        public boolean gentle;     // battery/heat-friendly encoder settings; set by SmoothPrefs
        public String summary = "";

        // v1.4.0 full-customization fields (set from a CUSTOM preset; defaults = legacy behaviour)
        public int bitrateMode = BR_AUTO; // BR_AUTO/BR_CBR/BR_VBR/BR_CQ
        public int crf = -1;              // -1 = encoder-default quality; else 0..51
        public int gopSeconds = 0;        // 0 = auto (2s)
        public int audioReencodeBitrate = 0; // >0 = re-encode audio at this bitrate (forces re-encode)
        public boolean exactDims = false; // EXACT custom size: transcoder uses width/height verbatim
        public boolean keepOriginalRes = false; // LOSSLESS only: transcoder keeps source resolution
        public String preferredAttempt = ""; // learned working encoder config key for outputMime (v1.4.1)

        public String dimsLabel() { return width + "×" + height; }
    }

    private static final int AUDIO_RESERVE_BPS = 128_000;

    public static Plan plan(VideoProbe probe, long fileSize, Mode mode, int percent, int targetMb) {
        return plan(probe, fileSize, mode, percent, targetMb, null);
    }

    public static Plan plan(VideoProbe probe, long fileSize, Mode mode, int percent, int targetMb, CustomPreset preset) {
        long size = fileSize > 0 ? fileSize : (probe != null ? probe.fileSize : 0);
        int sw = probe != null ? probe.width : 0;
        int sh = probe != null ? probe.height : 0;
        long durMs = probe != null ? probe.durationMs : 0;
        long srcBitrate = probe != null && probe.bitrateBps > 0 ? probe.bitrateBps : 0;
        if (srcBitrate <= 0 && durMs > 0 && size > 0) srcBitrate = size * 8L * 1000L / durMs;

        // A video bitrate estimate for percent/target math needs a duration.
        // Without one we fall back to mode defaults below.
        double durSec = durMs > 0 ? durMs / 1000.0 : 0;

        int capLong;
        long targetBytes = -1;
        double bitrateFactor;
        long bitrateMin, bitrateMax;
        switch (mode) {
            case CUSTOM: {
                // User preset: resolution cap and bitrate come from the preset.
                if (preset != null && preset.capLong > 0) capLong = preset.capLong;
                else capLong = Math.max(sw, sh); // original resolution
                if (capLong <= 0) capLong = 1280; // unknown source fallback
                bitrateFactor = 0.60; bitrateMin = 100_000; bitrateMax = 40_000_000;
                break;
            }
            case SMALLER:
                capLong = 854; bitrateFactor = 0.35; bitrateMin = 250_000; bitrateMax = 1_200_000;
                break;
            case RES_480:
                capLong = 854; bitrateFactor = 0.35; bitrateMin = 250_000; bitrateMax = 1_200_000;
                break;
            case RES_720:
                capLong = 1280; bitrateFactor = 0.60; bitrateMin = 400_000; bitrateMax = 3_000_000;
                break;
            case RES_1080:
                capLong = 1920; bitrateFactor = 0.85; bitrateMin = 800_000; bitrateMax = 8_000_000;
                break;
            case LOSSLESS:
                // No downscale; bitrate at/above source (CQ ceiling in the transcoder).
                capLong = 7680; bitrateFactor = 1.20; bitrateMin = 8_000_000; bitrateMax = 25_000_000;
                break;
            case PERCENT:
                capLong = 1920; bitrateFactor = -1; bitrateMin = 150_000; bitrateMax = 12_000_000;
                targetBytes = (long) (size * (percent / 100.0));
                break;
            case TARGET_SIZE:
                capLong = 1920; bitrateFactor = -1; bitrateMin = 150_000; bitrateMax = 12_000_000;
                targetBytes = targetMb * 1024L * 1024L;
                break;
            case BALANCED:
            default:
                capLong = 1280; bitrateFactor = 0.60; bitrateMin = 400_000; bitrateMax = 3_000_000;
                break;
        }

        long vBitrate;
        if (mode == Mode.CUSTOM && preset != null && preset.bitrateKbps > 0) {
            vBitrate = preset.bitrateKbps * 1000L;
        } else if (targetBytes > 0 && durSec > 0) {
            long totalBps = (long) (targetBytes * 8.0 / durSec);
            vBitrate = totalBps - AUDIO_RESERVE_BPS;
        } else if (bitrateFactor > 0 && srcBitrate > 0) {
            vBitrate = (long) (srcBitrate * bitrateFactor);
        } else {
            // No usable duration/bitrate: pick a sane default for the capped size.
            vBitrate = (mode == Mode.SMALLER || mode == Mode.RES_480) ? 900_000
                    : mode == Mode.LOSSLESS ? 16_000_000 : 1_800_000;
        }
        vBitrate = clamp(vBitrate, bitrateMin, bitrateMax);

        int[] dims;
        if (mode == Mode.CUSTOM && preset != null) {
            dims = preset.fitDimsFor(sw, sh);
        } else {
            dims = fitDims(sw, sh, capLong);
        }
        Plan p = new Plan();
        p.width = dims[0];
        p.height = dims[1];
        p.videoBitrate = (int) vBitrate;
        p.audioBitrate = AUDIO_RESERVE_BPS;
        if (durSec > 0) {
            p.estOutBytes = (long) ((vBitrate + AUDIO_RESERVE_BPS) * durSec / 8.0);
        } else {
            p.estOutBytes = 0;
        }
        p.willShrink = p.estOutBytes > 0 && size > 0 ? p.estOutBytes < size * 0.98 : true;
        p.preferCq = mode == Mode.LOSSLESS;
        p.preferVbr = (mode == Mode.BALANCED || mode == Mode.SMALLER
                || mode == Mode.RES_480 || mode == Mode.RES_720 || mode == Mode.RES_1080)
                || (mode == Mode.CUSTOM && (preset == null || preset.bitrateKbps <= 0));
        p.keepOriginalRes = mode == Mode.LOSSLESS;
        if (mode == Mode.LOSSLESS) p.bitrateMode = BR_CQ;
        else if (p.preferVbr) p.bitrateMode = BR_VBR;
        if (mode == Mode.CUSTOM && preset != null) {
            // The preset's own quality/size/audio choices win outright.
            p.bitrateMode = preset.qualityMode;
            p.crf = CustomPreset.clampCrf(preset.crf);
            p.gopSeconds = Math.max(0, Math.min(10, preset.gopSeconds));
            p.audioReencodeBitrate = preset.audioBitrateKbps > 0 ? preset.audioBitrateKbps * 1000 : 0;
            if (p.audioReencodeBitrate > 0) p.audioBitrate = p.audioReencodeBitrate;
            p.preferCq = p.bitrateMode == BR_CQ;
            p.preferVbr = p.bitrateMode == BR_VBR
                    || (p.bitrateMode == BR_AUTO && preset.bitrateKbps <= 0);
            p.exactDims = preset.dimKind == CustomPreset.DIM_EXACT;
            if (p.bitrateMode == BR_CQ) {
                // CQ size estimates are ceilings; keep willShrink honest.
                p.willShrink = p.estOutBytes > 0 && size > 0 ? p.estOutBytes < size * 0.98 : p.willShrink;
            }
        }
        p.summary = summary(p, mode, preset);
        return p;
    }

    /** Scale (w,h) so the longest side <= capLong; even dimensions, never upscale. */
    public static int[] fitDims(int w, int h, int capLong) {
        if (w <= 0 || h <= 0) return new int[]{1280, 720}; // unknown source: safe default, transcoder re-reads real dims
        double scale = 1.0;
        int longest = Math.max(w, h);
        if (longest > capLong) scale = (double) capLong / longest;
        int ow = even(Math.round(w * scale));
        int oh = even(Math.round(h * scale));
        if (ow < 2) ow = 2;
        if (oh < 2) oh = 2;
        return new int[]{ow, oh};
    }

    private static int even(long v) {
        long r = Math.round(v / 2.0) * 2;
        return (int) r;
    }

    private static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String summary(Plan p, Mode mode) {
        return summary(p, mode, null);
    }

    private static String summary(Plan p, Mode mode, CustomPreset preset) {
        StringBuilder sb = new StringBuilder();
        if (mode == Mode.CUSTOM) {
            if (preset != null && !preset.name.isEmpty()) sb.append(preset.name).append(" · ");
            else sb.append("custom · ");
            sb.append(capTier(p));
            if (preset != null && !preset.qualityLabel().isEmpty()) {
                sb.append(" · ").append(preset.qualityLabel());
            }
        } else {
            int longest = Math.max(p.width, p.height);
            String tier;
            if (longest <= 640) tier = "480p";
            else if (longest <= 900) tier = "540p";
            else if (longest <= 1300) tier = "720p";
            else if (longest <= 2000) tier = "1080p";
            else tier = "orig";
            if (mode == Mode.LOSSLESS) sb.append("near-lossless");
            else sb.append(longest > 0 ? tier : "auto");
        }
        sb.append(" · ");
        long kbps = p.videoBitrate / 1000;
        if (kbps >= 1000) sb.append(String.format("%.1f Mbps", kbps / 1000.0));
        else sb.append(kbps).append(" kbps");
        if (p.estOutBytes > 0) sb.append(" · ~").append(Fmt.size(p.estOutBytes));
        return sb.toString();
    }

    private static String capTier(Plan p) {
        int longest = Math.max(p.width, p.height);
        if (longest <= 640) return "480p";
        if (longest <= 900) return "540p";
        if (longest <= 1300) return "720p";
        if (longest <= 2000) return "1080p";
        return "orig";
    }

    /** Tiny shared formatter (also used by the UI). Pure Java. */
    public static final class Fmt {
        public static String size(long bytes) {
            if (bytes < 0) return "0 B";
            if (bytes < 1024) return bytes + " B";
            double kb = bytes / 1024.0;
            if (kb < 1024) return trim(kb) + " KB";
            double mb = kb / 1024.0;
            if (mb < 1024) return trim(mb) + " MB";
            return trim(mb / 1024.0) + " GB";
        }

        private static String trim(double v) {
            if (v >= 100 || v == Math.floor(v)) return Long.toString(Math.round(v));
            return String.format("%.1f", v);
        }

        public static String duration(long ms) {
            if (ms <= 0) return "—";
            long s = ms / 1000;
            long m = s / 60;
            long r = s % 60;
            if (m >= 60) return (m / 60) + ":" + String.format("%02d:%02d", m % 60, r);
            return m + ":" + String.format("%02d", r);
        }

        public static String bitrate(long bps) {
            if (bps <= 0) return "—";
            long kbps = bps / 1000;
            if (kbps >= 1000) return String.format("%.1f Mbps", kbps / 1000.0);
            return kbps + " kbps";
        }
    }
}
