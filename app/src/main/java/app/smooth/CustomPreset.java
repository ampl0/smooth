package app.smooth;

/**
 * A user-created named shrink preset (pure Java, host-testable).
 *
 * Custom presets are the "full control" alternative to the built-in modes:
 * the user picks a resolution cap, a video bitrate, an output codec and an
 * FPS cap, gives the combination a name, and it appears in the Shrink-to
 * list and the per-folder mode dropdown like any other mode.
 *
 * Field semantics (0 = "auto"/original):
 *  - capLong:    0 keeps the source resolution; otherwise cap longest side.
 *  - bitrateKbps:0 derives bitrate from the source like the Balanced mode;
 *                otherwise the video encode targets this exact bitrate.
 *  - codec:      0 Auto (HEVC only with a hardware encoder), 1 H.264, 2 HEVC.
 *  - fps:        0 keeps the source frame rate; otherwise caps it.
 * Serialization/IPC lives in SmoothPrefs (uses org.json); nothing here may
 * import Android.
 */
public final class CustomPreset {

    public static final int CODEC_AUTO = 0;
    public static final int CODEC_H264 = 1;
    public static final int CODEC_HEVC = 2;

    public String name = "";
    public int capLong = 0;
    public int bitrateKbps = 0;
    public int codec = CODEC_AUTO;
    public int fps = 0;

    public CustomPreset() {}

    public CustomPreset(String name, int capLong, int bitrateKbps, int codec, int fps) {
        this.name = name == null ? "" : name;
        this.capLong = Math.max(0, capLong);
        this.bitrateKbps = Math.max(0, bitrateKbps);
        this.codec = codec;
        this.fps = Math.max(0, fps);
    }

    /** Resolution label for the editor dropdown. */
    public String capLabel() {
        switch (capLong) {
            case 854: return "480p (854px)";
            case 1280: return "720p (1280px)";
            case 1920: return "1080p (1920px)";
            case 3840: return "4K (3840px)";
            case 0: return "Original";
            default: return capLong + "px";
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

    /** Compact description used in the mode list and ledger plans. */
    public String describe() {
        return capLabel() + " · " + bitrateLabel() + " · " + codecLabel();
    }
}
