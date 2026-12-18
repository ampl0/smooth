package app.smooth;

/**
 * Pure helpers for the v1.3.1 encoder-input fix: choosing an input colour
 * format from what a codec advertises, naming it for logs, building the
 * "no frames" diagnostic, and deciding whether the one-shot plain-CBR retry
 * should fire. Kept free of android.* types so the host tests can exercise
 * every branch.
 */
public final class EncoderDiagnostics {

    /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible */
    public static final int CF_FLEXIBLE = 0x7F420888;
    /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar */
    public static final int CF_SEMIPLANAR = 21;
    /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar */
    public static final int CF_PLANAR = 19;

    /** Prefix kept stable: the retry decision matches on it. */
    public static final String NO_FRAMES = "encoder produced no frames";

    private EncoderDiagnostics() {}

    /**
     * Flexible YUV first (Image input, no packing or stride guessing), then
     * semi-planar (NV12-style), then planar (I420). An empty or unknown list
     * still asks for flexible: encoders that advertise nothing usable are the
     * ones the diagnostics exist for.
     */
    public static int pickColorFormat(int[] advertised) {
        if (advertised == null || advertised.length == 0) return CF_FLEXIBLE;
        int[] pref = {CF_FLEXIBLE, CF_SEMIPLANAR, CF_PLANAR};
        for (int p : pref) {
            for (int c : advertised) if (c == p) return p;
        }
        return CF_FLEXIBLE;
    }

    public static String colorFormatName(int cf) {
        if (cf == CF_FLEXIBLE) return "flexible";
        if (cf == CF_SEMIPLANAR) return "semi-planar";
        if (cf == CF_PLANAR) return "planar";
        return "0x" + Integer.toHexString(cf);
    }

    public static String colorFormatList(int[] advertised) {
        if (advertised == null || advertised.length == 0) return "none";
        StringBuilder sb = new StringBuilder();
        for (int c : advertised) {
            if (sb.length() > 0) sb.append(',');
            sb.append(colorFormatName(c));
        }
        return sb.toString();
    }

    /**
     * True when an encoder that produced no muxed frames is worth one more
     * attempt with the plain-CBR/Baseline config. Any other failure (extractor,
     * decoder, muxer) is not helped by changing encoder tuning.
     */
    public static boolean shouldRetry(String message) {
        return message != null && message.contains(NO_FRAMES);
    }

    /**
     * Failure text for a pass that muxed nothing. {@code fed == 0} means the
     * decoder side never handed over a usable image; {@code fed > 0} with
     * {@code out == 0} means the encoder accepted frames and stayed silent.
     */
    public static String noFramesMessage(String encName, String encMime, int colorFormat,
                                         int dstW, int dstH, int bitrate, int fps, int pass,
                                         int fed, int out, boolean muxStarted,
                                         boolean flushTimedOut, long bytes) {
        return NO_FRAMES + " ["
                + encName + " " + encMime + " " + colorFormatName(colorFormat)
                + " " + dstW + "x" + dstH + " @" + bitrate + "bps"
                + " fps=" + fps + " pass=" + pass
                + " fed=" + fed + " out=" + out
                + " muxStarted=" + muxStarted + " flushTimedOut=" + flushTimedOut
                + " bytes=" + bytes + "]";
    }
}
