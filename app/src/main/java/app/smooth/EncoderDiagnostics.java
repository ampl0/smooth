package app.smooth;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure helpers for the encoder-input fix: choosing an input colour format
 * from what a codec advertises, building the ladder of encoder attempts,
 * mapping a user CRF to the encoder's constant-quality scale, keeping
 * frame timestamps monotonic, and building the "no frames" diagnostic.
 * Kept free of android.* types so the host tests can exercise every branch.
 *
 * Why a ladder (v1.4.0): v1.3.1 negotiated flexible YUV Image input and
 * retried once with plain CBR. On c2.qti.avc/hevc encoders that path
 * accepts every input frame (fed=817/2425) yet dequeues zero output
 * samples (out=0, muxStarted=true) on BOTH codecs and BOTH passes - the
 * flexible Image input is silently swallowed by those C2 components.
 * The fix is to change the input path, not the tuning: try flexible
 * Image first (it works on many devices and preserves their behaviour),
 * then semi-planar and planar byte-buffer input, then plain-CBR variants
 * of the first two. Each attempt that dequeues no data samples after
 * EARLY_ABORT_FED fed frames is abandoned early (see Transcoder) so a
 * broken path costs seconds, not a full decode.
 */
public final class EncoderDiagnostics {

    /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible */
    public static final int CF_FLEXIBLE = 0x7F420888;
    /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar */
    public static final int CF_SEMIPLANAR = 21;
    /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar */
    public static final int CF_PLANAR = 19;

    /** Prefix kept stable: history entries and retries match on it. */
    public static final String NO_FRAMES = "encoder produced no frames";

    private EncoderDiagnostics() {}

    /** One encoder configuration to try: a mime + input colour format +
     *  input mode (Image vs byte buffer) + rich-or-plain tuning. */
    public static final class Attempt {
        public final String mime;
        public final int colorFormat;
        public final boolean imageInput;
        public final boolean plain;

        public Attempt(String mime, int colorFormat, boolean imageInput, boolean plain) {
            this.mime = mime;
            this.colorFormat = colorFormat;
            this.imageInput = imageInput;
            this.plain = plain;
        }

        /** Short label for logs/diagnostics, e.g. "semi-planar-byte/rich". */
        public String label() {
            return colorFormatName(colorFormat) + (imageInput ? "-image" : "-byte")
                    + (plain ? "/plain" : "/rich");
        }

        /** Stable identity used to remember a working configuration
         *  per device (SmoothPrefs "enc_pref_<mime>"). */
        public String key() {
            return mime + "|" + colorFormat + "|" + (imageInput ? "1" : "0") + "|" + (plain ? "1" : "0");
        }
    }

    /**
     * The attempt ladder for one mime, given the colour formats the
     * device's encoder for that mime advertises (null/empty = unknown,
     * try the guesses in preference order):
     *   flexible-Image rich, semi-planar byte rich, planar byte rich,
     *   flexible-Image plain, semi-planar byte plain.
     * Formats the codec does not advertise are skipped (configuring them
     * would just fail); if it advertises none of the three we still guess
     * flexible + semi-planar so the diagnostics can say what happened.
     */
    public static List<Attempt> attemptsFor(String mime, int[] advertised) {
        boolean any = advertised != null && advertised.length > 0;
        boolean flex = !any || contains(advertised, CF_FLEXIBLE);
        boolean semi = !any || contains(advertised, CF_SEMIPLANAR);
        boolean planar = !any || contains(advertised, CF_PLANAR);
        if (!flex && !semi && !planar) { flex = true; semi = true; }
        List<Attempt> out = new ArrayList<>();
        if (flex) out.add(new Attempt(mime, CF_FLEXIBLE, true, false));
        if (semi) out.add(new Attempt(mime, CF_SEMIPLANAR, false, false));
        if (planar) out.add(new Attempt(mime, CF_PLANAR, false, false));
        if (flex) out.add(new Attempt(mime, CF_FLEXIBLE, true, true));
        if (semi) out.add(new Attempt(mime, CF_SEMIPLANAR, false, true));
        return out;
    }

    /**
     * Return the ladder with the remembered-working attempt (by key())
     * moved to the front, keeping the rest as fallbacks in order. Unknown
     * or empty keys return the ladder unchanged. This is the v1.4.1
     * "learned config": after one file proves flexible-Image input is
     * silently dead on this device (and NV12 byte input works), later
     * files start at NV12 instead of re-decoding 300 frames into a dead
     * encoder first - one progress run, no wasted pass.
     */
    public static java.util.List<Attempt> preferAttempt(java.util.List<Attempt> attempts, String key) {
        java.util.List<Attempt> out = new ArrayList<>();
        if (attempts == null) return out;
        Attempt found = null;
        for (Attempt a : attempts) {
            if (a != null && key != null && key.equals(a.key())) found = a;
        }
        if (found == null) {
            out.addAll(attempts);
            return out;
        }
        out.add(found);
        for (Attempt a : attempts) if (a != found) out.add(a);
        return out;
    }

    private static boolean contains(int[] arr, int v) {
        if (arr == null) return false;
        for (int c : arr) if (c == v) return true;
        return false;
    }

    /**
     * Flexible YUV first (Image input, no packing or stride guessing), then
     * semi-planar (NV12-style), then planar (I420). Kept for compatibility;
     * the ladder above is what Transcoder actually walks.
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
     * Map a user CRF (ffmpeg-style: 0 = lossless/best .. 51 = worst) onto
     * an encoder's constant-quality range [lo, hi], where HIGHER means
     * better. CRF 0 maps to hi, CRF 51 maps to lo, linear in between.
     * Out-of-range CRF values are clamped.
     */
    public static int cqQualityForCrf(int crf, int lo, int hi) {
        if (hi <= lo) return lo;
        int c = Math.max(0, Math.min(51, crf));
        double q = 1.0 - c / 51.0;
        return lo + (int) Math.round(q * (hi - lo));
    }

    /**
     * Encoder input timestamps must be strictly increasing; some sources
     * (screen recordings, VFR downloads) repeat or rewind pts, and encoders
     * silently drop frames with non-increasing timestamps. Returns pts
     * unchanged when it is already past prevPts, otherwise prevPts + one
     * frame duration at the output fps.
     */
    public static long monotonicPts(long prevPts, long pts, int fps) {
        if (prevPts < 0) return Math.max(0, pts);
        if (pts > prevPts) return pts;
        long step = 1_000_000L / Math.max(1, Math.min(120, fps));
        return prevPts + step;
    }

    /**
     * True when a failure is specific to this encoder attempt (a different
     * mime / colour format / input mode / tuning might succeed) and the
     * ladder should move on to the next attempt. Extractor, decoder and
     * source-file failures are NOT attempt failures: no encoder config
     * fixes them, so they fail fast.
     */
    public static boolean isAttemptFailure(String message) {
        if (message == null) return false;
        return message.contains(NO_FRAMES)
                || message.contains("encoder configure")
                || message.contains("encoder input buffer")
                || message.contains("encoder input image")
                || message.contains("muxer start failed");
    }

    /** Backwards-compatible retry predicate (kept for callers/tests). */
    public static boolean shouldRetry(String message) {
        return message != null && message.contains(NO_FRAMES);
    }

    /**
     * Failure text for an attempt that muxed nothing. {@code fed == 0}
     * means the decoder never handed over a usable image; {@code fed > 0}
     * with {@code out == 0} means the encoder took frames and stayed
     * silent. {@code encOut}/{@code encBytes} count every output buffer
     * the encoder dequeued (including codec-config), {@code earlyAbort}
     * marks attempts abandoned by the fed-frame threshold rather than
     * decoded to the end.
     */
    public static String noFramesMessage(String encName, String encMime, int colorFormat,
                                         String attemptLabel, int dstW, int dstH,
                                         int bitrate, int fps, int fed, int out,
                                         int encOut, long encBytes, boolean muxStarted,
                                         boolean flushTimedOut, boolean earlyAbort, long bytes) {
        return NO_FRAMES + " ["
                + encName + " " + encMime + " " + colorFormatName(colorFormat)
                + " " + (attemptLabel == null || attemptLabel.isEmpty() ? "?" : attemptLabel)
                + " " + dstW + "x" + dstH + " @" + bitrate + "bps"
                + " fps=" + fps
                + " fed=" + fed + " out=" + out + " encOut=" + encOut + " encBytes=" + encBytes
                + " muxStarted=" + muxStarted + " flushTimedOut=" + flushTimedOut
                + " earlyAbort=" + earlyAbort
                + " bytes=" + bytes + "]";
    }

    /** Legacy signature (pass-based) kept delegating to the full form. */
    public static String noFramesMessage(String encName, String encMime, int colorFormat,
                                         int dstW, int dstH, int bitrate, int fps, int pass,
                                         int fed, int out, boolean muxStarted,
                                         boolean flushTimedOut, long bytes) {
        return noFramesMessage(encName, encMime, colorFormat, "pass=" + pass,
                dstW, dstH, bitrate, fps, fed, out, out, bytes,
                muxStarted, flushTimedOut, false, bytes);
    }
}
