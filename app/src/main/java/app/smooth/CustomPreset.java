package app.smooth;

/**
 * A user-created named shrink preset (pure Java, host-testable).
 *
 * Custom presets are the "full control" alternative to the built-in modes:
 * the user picks a resolution (dropdown cap, or a typed custom size such
 * as "720p" / "854x480"), a quality/bitrate combination (CBR, VBR or
 * constant-quality CRF, plus an exact bitrate), an output codec, an FPS
 * cap, a keyframe (GOP) interval and an audio bitrate - and it appears in
 * the Shrink-to list and the per-folder/per-video mode dropdowns like any
 * other mode.
 *
 * Field semantics (0 / -1 = "auto"):
 *  - dimKind/dimValue/dimW/dimH: output size rule. LONGEST caps the longest
 *    side at dimValue (== capLong); HEIGHT/WIDTH set that side to dimValue
 *    px and derive the other side from the source aspect ratio (never
 *    upscale); EXACT forces dimW x dimH. See parseDimension().
 *  - qualityMode: QM_AUTO (bitrate-driven, legacy behaviour), QM_CBR,
 *    QM_VBR, QM_CQ (constant quality - uses crf when set).
 *  - crf: -1 = encoder default quality; otherwise 0..51 ffmpeg-style
 *    (0 best .. 51 worst), mapped onto the encoder's CQ range by
 *    EncoderDiagnostics.cqQualityForCrf().
 *  - bitrateKbps: 0 derives bitrate from the source like Balanced;
 *    otherwise the video encode targets this exact bitrate (ceiling in
 *    CQ mode; ignored as a target in VBR/CQ except as fallback).
 *  - codec: 0 Auto (HEVC only with a hardware encoder), 1 H.264, 2 HEVC.
 *  - fps: 0 keeps the source frame rate; otherwise caps it.
 *  - gopSeconds: 0 = auto (2s keyframe interval); otherwise 1..10.
 *  - audioBitrateKbps: 0 = copy AAC through (or 128k when re-encoded);
 *    otherwise re-encode audio at this bitrate.
 *
 * Serialization lives in SmoothPrefs (org.json); older saved presets load
 * with the new fields at their auto defaults. Nothing here imports Android.
 */
public final class CustomPreset {

    public static final int CODEC_AUTO = 0;
    public static final int CODEC_H264 = 1;
    public static final int CODEC_HEVC = 2;

    // qualityMode values (mirror CompressPlanner BR_* constants)
    public static final int QM_AUTO = 0;
    public static final int QM_CBR = 1;
    public static final int QM_VBR = 2;
    public static final int QM_CQ = 3;

    // dimKind values
    public static final int DIM_LONGEST = 0;
    public static final int DIM_HEIGHT = 1;
    public static final int DIM_WIDTH = 2;
    public static final int DIM_EXACT = 3;

    public static final int CRF_AUTO = -1;
    public static final int MAX_DIM = 7680;

    public String name = "";
    public int capLong = 0;          // legacy longest-side cap (== dimValue when DIM_LONGEST)
    public int bitrateKbps = 0;
    public int codec = CODEC_AUTO;
    public int fps = 0;

    public int qualityMode = QM_AUTO;
    public int crf = CRF_AUTO;
    public int gopSeconds = 0;
    public int audioBitrateKbps = 0;

    public int dimKind = DIM_LONGEST;
    public int dimValue = 0;         // LONGEST: longest-side cap; HEIGHT/WIDTH: that side's px
    public int dimW = 0;             // EXACT only
    public int dimH = 0;             // EXACT only

    public CustomPreset() {}

    public CustomPreset(String name, int capLong, int bitrateKbps, int codec, int fps) {
        this.name = name == null ? "" : name;
        this.capLong = Math.max(0, capLong);
        this.dimValue = this.capLong;
        this.bitrateKbps = Math.max(0, bitrateKbps);
        this.codec = codec;
        this.fps = Math.max(0, fps);
    }

    // ---- custom dimension parsing ------------------------------------------
    // Accepted forms (case-insensitive, surrounding space ignored):
    //   "720p" / "720h" -> HEIGHT 720 (width auto from aspect, never upscale)
    //   "854w"          -> WIDTH 854 (height auto from aspect)
    //   "1280" / "1280px" -> LONGEST side at most 1280 (the preset dropdown rule)
    //   "854x480"       -> EXACT 854x480
    // Returns {dimKind, dimValue, dimW, dimH} or null for blank input
    // (meaning "use the dropdown"). Non-blank garbage throws
    // IllegalArgumentException with a user-facing message. Values are
    // clamped to [16, MAX_DIM].

    public static int[] parseDimension(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase();
        if (s.isEmpty()) return null;
        try {
            if (s.endsWith("px")) {
                int v = Integer.parseInt(s.substring(0, s.length() - 2).trim());
                return new int[]{DIM_LONGEST, clampDim(v), 0, 0};
            }
            int x = s.indexOf('x');
            if (x > 0) {
                int w = Integer.parseInt(s.substring(0, x).trim());
                int h = Integer.parseInt(s.substring(x + 1).trim());
                return new int[]{DIM_EXACT, 0, clampDim(w), clampDim(h)};
            }
            if (s.endsWith("p") || s.endsWith("h")) {
                int v = Integer.parseInt(s.substring(0, s.length() - 1).trim());
                return new int[]{DIM_HEIGHT, clampDim(v), 0, 0};
            }
            if (s.endsWith("w")) {
                int v = Integer.parseInt(s.substring(0, s.length() - 1).trim());
                return new int[]{DIM_WIDTH, clampDim(v), 0, 0};
            }
            int v = Integer.parseInt(s);
            return new int[]{DIM_LONGEST, clampDim(v), 0, 0};
        } catch (NumberFormatException nfe) {
            throw new IllegalArgumentException("Size like 720p, 854w, 1280 or 854x480");
        }
    }

    static int clampDim(int v) {
        return Math.max(16, Math.min(MAX_DIM, v));
    }

    /** Apply a parseDimension() result to this preset (null = no change). */
    public void applyDimension(int[] spec) {
        if (spec == null || spec.length < 4) return;
        dimKind = spec[0];
        dimValue = spec[1];
        dimW = spec[2];
        dimH = spec[3];
        if (dimKind == DIM_LONGEST) capLong = dimValue;
    }

    /** The dimension spec as text for the editor's custom-size field. */
    public String dimensionText() {
        switch (dimKind) {
            case DIM_HEIGHT: return dimValue + "p";
            case DIM_WIDTH: return dimValue + "w";
            case DIM_EXACT: return dimW + "x" + dimH;
            default: return "";
        }
    }

    /**
     * Output dims for source (sw, sh) under this preset's size rule.
     * Longest/height/width never upscale and always return even numbers;
     * EXACT returns the requested even numbers verbatim (the user asked
     * for exactly that size). Unknown source -> the safe 1280x720 default
     * (the transcoder re-reads real dims).
     */
    public static int[] fitDimsFor(int dimKind, int dimValue, int dimW, int dimH, int sw, int sh) {
        if (dimKind == DIM_EXACT) {
            // Exact sizes are known even before the source is probed.
            return new int[]{Math.max(2, even(dimW)), Math.max(2, even(dimH))};
        }
        if (sw <= 0 || sh <= 0) return new int[]{1280, 720};
        if (dimKind == DIM_HEIGHT && dimValue > 0) {
            double scale = sh > dimValue ? (double) dimValue / sh : 1.0;
            int ow = Math.max(2, even(Math.round(sw * scale)));
            int oh = Math.max(2, even(Math.round(sh * scale)));
            if (oh > dimValue) oh = Math.max(2, dimValue - (dimValue % 2));
            return new int[]{ow, oh};
        }
        if (dimKind == DIM_WIDTH && dimValue > 0) {
            double scale = sw > dimValue ? (double) dimValue / sw : 1.0;
            int ow = Math.max(2, even(Math.round(sw * scale)));
            int oh = Math.max(2, even(Math.round(sh * scale)));
            if (ow > dimValue) ow = Math.max(2, dimValue - (dimValue % 2));
            return new int[]{ow, oh};
        }
        int cap = dimValue > 0 ? dimValue : Integer.MAX_VALUE; // LONGEST / original
        double scale = Math.max(sw, sh) > cap ? (double) cap / Math.max(sw, sh) : 1.0;
        return new int[]{Math.max(2, even(Math.round(sw * scale))),
                Math.max(2, even(Math.round(sh * scale)))};
    }

    public int[] fitDimsFor(int sw, int sh) {
        return fitDimsFor(dimKind, dimValue, dimW, dimH, sw, sh);
    }

    private static int even(long v) {
        return (int) (Math.round(v / 2.0) * 2);
    }

    public static int clampCrf(int v) {
        if (v < 0) return CRF_AUTO;
        return Math.min(51, v);
    }

    // ---- labels ---------------------------------------------------------------

    /** Resolution label for the editor dropdown / preset rows. */
    public String capLabel() {
        switch (dimKind) {
            case DIM_HEIGHT: return dimValue + "p (height)";
            case DIM_WIDTH: return dimValue + "w (width)";
            case DIM_EXACT: return dimW + "×" + dimH;
            default:
                switch (capLong) {
                    case 854: return "480p (854px)";
                    case 1280: return "720p (1280px)";
                    case 1920: return "1080p (1920px)";
                    case 3840: return "4K (3840px)";
                    case 0: return "Original";
                    default: return capLong + "px";
                }
        }
    }

    public String bitrateLabel() {
        if (bitrateKbps <= 0) return "Auto (from source)";
        if (bitrateKbps >= 1000) {
            double m = bitrateKbps / 1000.0;
            return (m == Math.floor(m) ? Long.toString(Math.round(m)) : String.format("%.1f", m)) + " Mbps";
        }
        return bitrateKbps + " kbps";
    }

    public String codecLabel() {
        return codec == CODEC_H264 ? "H.264" : codec == CODEC_HEVC ? "HEVC" : "Auto";
    }

    public String fpsLabel() {
        return fps <= 0 ? "Original" : fps + " fps";
    }

    public String qualityLabel() {
        switch (qualityMode) {
            case QM_CBR: return "CBR";
            case QM_VBR: return "VBR";
            case QM_CQ: return crf >= 0 ? "CRF " + crf : "CQ";
            default: return "";
        }
    }

    public String gopLabel() {
        return gopSeconds <= 0 ? "" : "keyframe " + gopSeconds + "s";
    }

    public String audioLabel() {
        return audioBitrateKbps <= 0 ? "" : "audio " + audioBitrateKbps + "k";
    }

    /** Compact description used in the mode list and ledger plans. */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append(capLabel()).append(" · ").append(bitrateLabel()).append(" · ").append(codecLabel());
        String q = qualityLabel();
        if (!q.isEmpty()) sb.append(" · ").append(q);
        if (fps > 0) sb.append(" · ").append(fpsLabel());
        String g = gopLabel();
        if (!g.isEmpty()) sb.append(" · ").append(g);
        String a = audioLabel();
        if (!a.isEmpty()) sb.append(" · ").append(a);
        return sb.toString();
    }
}
