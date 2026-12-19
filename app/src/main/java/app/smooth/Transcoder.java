package app.smooth;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The compression engine: MediaExtractor -> MediaCodec decode (to Image) ->
 * nearest-neighbour YUV420 scale -> MediaCodec H.264 encode -> MediaMuxer,
 * with AAC audio copied through (audio pumped from a second extractor so
 * samples interleave with video timestamps). Sequential feed/drain pattern -
 * the same shape proven in the PenguDroid guest spike (see docs).
 *
 * On a real device MediaExtractor reads the source; in the headless guest
 * the extractor service does not exist, and transcode() fails cleanly with
 * an IOException the caller records as a FAILED ledger entry.
 */
public final class Transcoder {
    private static final String TAG = "SmoothTranscoder";

    public interface Listener {
        void onProgress(double fraction, long ptsUs, long durationUs);
        void onLog(String msg);
        /** Short human status for the current encoder attempt (v1.4.1). */
        void onStatus(String msg);
    }

    public static final class Result {
        public long outBytes;
        public int width, height, frames;
        public boolean audioCopied;
        public boolean audioReencoded;
        public boolean audioPresent;
        /** Attempt.key() of the configuration that produced this result (v1.4.1 learning). */
        public String attemptKey = "";
    }

    public static final class Cancelled extends Exception {
        Cancelled() { super("cancelled"); }
    }

    private final AtomicBoolean cancel;
    private final AtomicBoolean pauseFlag;
    private final Listener listener;

    // encoder/muxer drain state
    private MediaCodec enc;
    private MediaMuxer muxer;
    private int muxVideo = -1;
    private int muxAudio = -1;
    private boolean muxStarted = false;
    private int framesEncoded = 0;
    private final MediaCodec.BufferInfo encBi = new MediaCodec.BufferInfo();

    // v1.3.1: encoder input path + diagnostics. The colour format is now
    // negotiated with the encoder instead of assuming flexible YUV, and the
    // failure message carries enough state to tell the two "no frames" causes
    // apart (nothing decoded vs. encoder silent).
    //
    // v1.4.0: user devices showed fed>0/out=0 on flexible-Image input for
    // BOTH c2.qti AVC and HEVC encoders (the format-changed callback fires,
    // zero data samples ever dequeue) - that input path is silently broken
    // on those components. transcode() now walks an attempt ladder
    // (flexible-image -> semi-planar byte -> planar byte -> plain variants)
    // and abandons a silent attempt early instead of decoding the whole
    // file into a dead encoder.
    private static final int EARLY_ABORT_FED = 300;

    private int colorFormat = EncoderDiagnostics.CF_FLEXIBLE;
    private boolean imageInput = true;
    private String encName = "?";
    private String encMimeUsed = "?";
    private String encAttemptLabel = "?";
    private EncoderDiagnostics.Attempt currentAttempt;
    private int framesOut = 0;
    private int encOutBuffers = 0;      // every ei>=0 dequeue, incl. codec-config
    private long encOutBytesTotal = 0;  // sum of BufferInfo.size over those
    private int configSamples = 0;
    private int dstW, dstH, outFps;
    private boolean flushTimedOut = false;
    private boolean muxFallbackLogged = false;
    private long lastFedPts = -1;
    private int ptsCorrections = 0;
    private boolean loggedDstImage = false;
    private boolean loggedGetImageFail = false;

    public Transcoder(AtomicBoolean cancelFlag, Listener listener) {
        this(cancelFlag, null, listener);
    }

    public Transcoder(AtomicBoolean cancelFlag, AtomicBoolean pauseFlag, Listener listener) {
        this.cancel = cancelFlag != null ? cancelFlag : new AtomicBoolean(false);
        this.pauseFlag = pauseFlag != null ? pauseFlag : new AtomicBoolean(false);
        this.listener = listener;
    }

    private void log(String s) {
        AppLog.i(TAG, s);
        Log.i(TAG, s);
        if (listener != null) listener.onLog(s);
    }

    private void checkCancel() throws Cancelled {
        if (cancel.get()) throw new Cancelled();
    }

    /**
     * Phone-guard pause (v1.5.0): while the service's monitor says the
     * phone is hot/low, stop feeding codecs and wait. The encode is
     * never cancelled or restarted by pausing - codec state is simply
     * held (no frames are fed, decoder/encoder buffers stay queued).
     * Cancel still wins immediately.
     */
    private void waitWhilePaused() throws Cancelled {
        if (!pauseFlag.get()) return;
        log("phone guard: pausing encode (battery/heat) - work is held, not cancelled");
        if (listener != null) listener.onStatus("paused - phone guard (battery/heat)");
        while (pauseFlag.get()) {
            checkCancel();
            try {
                Thread.sleep(250);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                checkCancel();
            }
        }
        log("phone guard: resuming encode");
    }

    /** Drain encoder output into the muxer. Returns true when EOS was seen. */
    private boolean drainEncoder(long timeoutMs) {
        boolean first = true;
        while (true) {
            int ei = enc.dequeueOutputBuffer(encBi, first ? timeoutMs : 0);
            first = false;
            if (ei == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (ei == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try {
                    startMuxer();
                } catch (Exception e) {
                    throw new IllegalStateException("muxer start failed: " + e.getMessage(), e);
                }
            } else if (ei >= 0) {
                encOutBuffers++;
                if (encBi.size > 0) encOutBytesTotal += encBi.size;
                if ((encBi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) configSamples++;
                if (encBi.size > 0 && (encBi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    framesOut++;
                    // Some encoders hand out samples before (or without) an
                    // INFO_OUTPUT_FORMAT_CHANGED callback. Start the muxer from
                    // the output format on the first real sample - but only if
                    // it already carries codec config, otherwise the file would
                    // have a track nobody can decode.
                    if (!muxStarted) {
                        try {
                            startMuxer(true);
                        } catch (Exception e) {
                            if (!muxFallbackLogged) {
                                muxFallbackLogged = true;
                                log("muxer start from first sample deferred: " + e.getMessage());
                            }
                        }
                    }
                    if (muxStarted) {
                        muxer.writeSampleData(muxVideo, enc.getOutputBuffer(ei), encBi);
                        framesEncoded++;
                    }
                }
                enc.releaseOutputBuffer(ei, false);
                if ((encBi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            }
        }
    }

    /**
     * Add the video track (plus the pending audio track) and start the muxer.
     * When called from a sample rather than from INFO_OUTPUT_FORMAT_CHANGED,
     * the output format must already contain codec config; otherwise there is
     * nothing valid to mux yet.
     */
    private void startMuxer() throws Exception {
        startMuxer(false);
    }

    private void startMuxer(boolean fromSample) throws Exception {
        if (muxStarted) return;
        MediaFormat of = enc.getOutputFormat();
        if (fromSample && !of.containsKey("csd-0")) {
            throw new IllegalStateException("output format has no codec config yet");
        }
        muxVideo = muxer.addTrack(of);
        if (pendingAudioFormat != null) {
            try {
                muxAudio = muxer.addTrack(pendingAudioFormat);
            } catch (Exception e) {
                muxAudio = -1;
            }
            pendingAudioFormat = null;
        }
        muxer.start();
        muxStarted = true;
        String mime = of.containsKey(MediaFormat.KEY_MIME) ? of.getString(MediaFormat.KEY_MIME) : "?";
        log("muxer started (" + mime + " "
                + (of.containsKey(MediaFormat.KEY_WIDTH) ? of.getInteger(MediaFormat.KEY_WIDTH) : -1) + "x"
                + (of.containsKey(MediaFormat.KEY_HEIGHT) ? of.getInteger(MediaFormat.KEY_HEIGHT) : -1) + ")");
    }

    private MediaFormat pendingAudioFormat;

    // audio pump state
    private MediaExtractor exA;
    private boolean audioEos = true;
    private byte[] pendingAudio;
    private long pendingAudioPts;
    private int pendingAudioFlags;

    private void pumpAudio(long upToUs) {
        if (exA == null || !muxStarted || muxAudio < 0) return;
        ByteBuffer ab = ByteBuffer.allocate(1 << 19);
        while (!audioEos) {
            if (pendingAudio != null) {
                if (pendingAudioPts > upToUs) return;
                writeAudio(pendingAudio, pendingAudioPts, pendingAudioFlags);
                pendingAudio = null;
                continue;
            }
            ab.clear();
            int sz = exA.readSampleData(ab, 0);
            if (sz < 0) { audioEos = true; return; }
            long pts = exA.getSampleTime();
            int flags = mapSampleFlags(exA.getSampleFlags());
            byte[] data = new byte[sz];
            ab.get(data, 0, sz);
            exA.advance();
            if (pts > upToUs) {
                pendingAudio = data;
                pendingAudioPts = pts;
                pendingAudioFlags = flags;
                return;
            }
            writeAudio(data, pts, flags);
        }
    }

    private void writeAudio(byte[] data, long ptsUs, int flags) {
        if (muxAudio < 0 || !muxStarted) return;
        MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
        ai.offset = 0;
        ai.size = data.length;
        ai.presentationTimeUs = ptsUs;
        ai.flags = flags;
        try {
            muxer.writeSampleData(muxAudio, ByteBuffer.wrap(data), ai);
        } catch (Exception e) {
            AppLog.w(TAG, "audio write failed: " + e);
            Log.w(TAG, "audio write failed: " + e);
        }
    }

    private static int mapSampleFlags(int exFlags) {
        int f = 0;
        if ((exFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) f |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
        if ((exFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) f |= MediaCodec.BUFFER_FLAG_PARTIAL_FRAME;
        return f;
    }

    private static MediaCodecInfo.CodecCapabilities capsFor(MediaCodec e, String mime) {
        try {
            return e.getCodecInfo().getCapabilitiesForType(mime);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Pick the encoder input colour format from what the codec advertises.
     * Flexible YUV is best (Image input, no packing or stride guessing), then
     * semi-planar (NV12-style), then planar (I420). When the codec lists
     * nothing usable we still ask for flexible - the diagnostics then carry
     * the advertised list so the next report says why.
     */
    static int pickColorFormat(MediaCodecInfo.CodecCapabilities cc) {
        if (cc == null || cc.colorFormats == null || cc.colorFormats.length == 0)
            return EncoderDiagnostics.CF_FLEXIBLE;
        return EncoderDiagnostics.pickColorFormat(cc.colorFormats);
    }

    static String colorFormatName(int cf) {
        return EncoderDiagnostics.colorFormatName(cf);
    }

    private static String colorFormatList(MediaCodecInfo.CodecCapabilities cc) {
        return cc == null ? "none" : EncoderDiagnostics.colorFormatList(cc.colorFormats);
    }

    /**
     * Configure the encoder for ONE ladder attempt: a concrete mime, input
     * colour format and input mode (Image vs byte buffer), with either the
     * plan's rich tuning (quality mode / CRF / GOP / gentle complexity) or
     * the strict plain tuning (CBR, H.264 Baseline on AVC, nothing optional).
     * A configure failure throws an IOException whose message starts with
     * "encoder configure" so transcode() moves on to the next attempt.
     */
    private MediaCodec configureEncoder(int dstW, int dstH, int fps, CompressPlanner.Plan plan,
                                        EncoderDiagnostics.Attempt att) throws Exception {
        String encMime = att.mime;
        int cf = att.colorFormat;
        MediaCodec e = MediaCodec.createEncoderByType(encMime);
        MediaCodecInfo.CodecCapabilities cc = capsFor(e, encMime);
        MediaFormat efmt = MediaFormat.createVideoFormat(encMime, dstW, dstH);
        efmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, cf);
        efmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        int gop = plan.gopSeconds > 0 ? plan.gopSeconds : 2;
        efmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gop);
        MediaCodecInfo.EncoderCapabilities ec = cc != null ? cc.getEncoderCapabilities() : null;
        boolean cq = false;
        String modeDesc = "bitrate";
        if (att.plain) {
            // Strict plain path: CBR, realtime priority, nothing optional.
            efmt.setInteger(MediaFormat.KEY_BIT_RATE, plan.videoBitrate);
            try {
                if (ec != null && ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
                    efmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            } catch (Exception ignored) {}
            try { efmt.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}
            modeDesc = "plain CBR";
            if ("video/avc".equals(encMime)) {
                // Baseline forbids B-frames; the most conservative H.264 shape.
                try {
                    efmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                    efmt.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41);
                } catch (Exception ignored) {}
            }
        } else {
            try {
                boolean wantCq = plan.bitrateMode == CompressPlanner.BR_CQ || plan.preferCq;
                boolean wantVbr = plan.bitrateMode == CompressPlanner.BR_VBR
                        || (plan.bitrateMode == CompressPlanner.BR_AUTO && plan.preferVbr);
                boolean wantCbr = plan.bitrateMode == CompressPlanner.BR_CBR;
                if (wantCq && ec != null && ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)) {
                    efmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ);
                    int q = -1;
                    try {
                        android.util.Range<Integer> qr = ec.getQualityRange();
                        if (qr != null) {
                            if (plan.crf >= 0) {
                                q = EncoderDiagnostics.cqQualityForCrf(plan.crf, qr.getLower(), qr.getUpper());
                            } else {
                                q = qr.getLower() + (qr.getUpper() - qr.getLower()) * 90 / 100;
                            }
                            efmt.setInteger("quality", q);
                        }
                    } catch (Exception ignored) {}
                    cq = true;
                    modeDesc = "CQ" + (plan.crf >= 0 ? " CRF " + plan.crf + "->q" + q : "");
                } else if (wantCq) {
                    modeDesc = "CQ unsupported, bitrate fallback";
                } else if (wantVbr && ec != null && ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                    efmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                    modeDesc = "VBR";
                } else if (wantCbr && ec != null && ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                    efmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                    modeDesc = "CBR";
                }
                if (plan.gentle && ec != null) {
                    try {
                        android.util.Range<Integer> cr = ec.getComplexityRange();
                        if (cr != null) efmt.setInteger("complexity", cr.getLower());
                    } catch (Exception ignored) {}
                }
            } catch (Exception ex) {
                log("encoder extras unavailable: " + ex.getMessage());
            }
        }
        if (!cq) efmt.setInteger(MediaFormat.KEY_BIT_RATE, plan.videoBitrate);
        try {
            e.configure(efmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            e.start();
        } catch (Exception ex) {
            log("encoder configure (" + encMime + ", " + att.label() + ") failed: " + ex.getMessage());
            try { e.release(); } catch (Exception ignored) {}
            throw new IOException("encoder configure (" + encMime + ", " + att.label() + ") failed: " + ex.getMessage());
        }
        this.colorFormat = cf;
        this.imageInput = att.imageInput;
        this.encName = e.getName();
        this.encMimeUsed = encMime;
        this.encAttemptLabel = att.label();
        this.currentAttempt = att;
        log("encoder: " + e.getName() + " · " + encMime + " · " + att.label() + " (" + cf + ")"
                + " · " + dstW + "x" + dstH + " fps=" + fps + " @" + plan.videoBitrate + " bps"
                + " · " + modeDesc + " · gop=" + gop
                + " · advertised [" + colorFormatList(cc) + "]");
        return e;
    }

    /** Colour formats advertised by the preferred encoder for a mime
     *  (hardware-accelerated preferred when the API offers the choice),
     *  or null when no encoder for the mime was found. */
    private int[] advertisedFormats(String mime) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            MediaCodecInfo found = null;
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (!ci.isEncoder()) continue;
                boolean sup = false;
                for (String t : ci.getSupportedTypes()) if (mime.equals(t)) { sup = true; break; }
                if (!sup) continue;
                if (found == null) { found = ci; continue; }
                if (Build.VERSION.SDK_INT >= 29) {
                    boolean fHw = false, cHw = false;
                    try { fHw = found.isHardwareAccelerated(); } catch (Exception ignored) {}
                    try { cHw = ci.isHardwareAccelerated(); } catch (Exception ignored) {}
                    if (cHw && !fHw) found = ci;
                }
            }
            if (found == null) return null;
            MediaCodecInfo.CodecCapabilities cc = null;
            try { cc = found.getCapabilitiesForType(mime); } catch (Exception ignored) {}
            return cc == null ? null : cc.colorFormats;
        } catch (Exception e) {
            log("advertisedFormats(" + mime + "): " + e.getMessage());
            return null;
        }
    }

    /** One peeked packet for the remux merge. */
    private static final class SampleBuf {
        byte[] data; long pts; int flags;
    }

    private static SampleBuf readNextSample(MediaExtractor ex) {
        ByteBuffer buf = ByteBuffer.allocate(1 << 19);
        int sz = ex.readSampleData(buf, 0);
        if (sz < 0) return null;
        SampleBuf s = new SampleBuf();
        s.data = new byte[sz];
        buf.get(s.data, 0, sz);
        s.pts = ex.getSampleTime();
        s.flags = mapSampleFlags(ex.getSampleFlags());
        ex.advance();
        return s;
    }

    /** Packet-copy merge of a video-only MP4 and an audio-only M4A into one MP4 (no codecs involved). */
    private void remuxCopy(File videoFile, File audioFile, File outFile) throws Exception {
        MediaExtractor exV = new MediaExtractor();
        MediaExtractor exA2 = new MediaExtractor();
        MediaMuxer mux = null;
        try {
            exV.setDataSource(videoFile.getAbsolutePath());
            exA2.setDataSource(audioFile.getAbsolutePath());
            int vT = -1, aT = -1;
            for (int i = 0; i < exV.getTrackCount(); i++) {
                String m = exV.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (vT < 0 && m != null && m.startsWith("video/")) vT = i;
            }
            for (int i = 0; i < exA2.getTrackCount(); i++) {
                String m = exA2.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (aT < 0 && m != null && m.startsWith("audio/")) aT = i;
            }
            if (vT < 0) throw new IOException("remux: no video track");
            exV.selectTrack(vT);
            if (aT >= 0) exA2.selectTrack(aT);
            mux = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                MediaFormat vf = exV.getTrackFormat(vT);
                int rot = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : 0;
                if (rot == 90 || rot == 180 || rot == 270) mux.setOrientationHint(rot);
            } catch (Exception ignored) {}
            int muxV = mux.addTrack(exV.getTrackFormat(vT));
            int muxA = aT >= 0 ? mux.addTrack(exA2.getTrackFormat(aT)) : -1;
            mux.start();
            SampleBuf sv = readNextSample(exV);
            SampleBuf sa = aT >= 0 ? readNextSample(exA2) : null;
            while (sv != null || sa != null) {
                checkCancel();
                boolean takeVideo;
                if (sa == null) takeVideo = true;
                else if (sv == null) takeVideo = false;
                else takeVideo = sv.pts <= sa.pts;
                if (takeVideo) {
                    MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                    bi.offset = 0; bi.size = sv.data.length; bi.presentationTimeUs = sv.pts; bi.flags = sv.flags;
                    mux.writeSampleData(muxV, ByteBuffer.wrap(sv.data), bi);
                    sv = readNextSample(exV);
                } else {
                    MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                    bi.offset = 0; bi.size = sa.data.length; bi.presentationTimeUs = sa.pts; bi.flags = sa.flags;
                    mux.writeSampleData(muxA, ByteBuffer.wrap(sa.data), bi);
                    sa = readNextSample(exA2);
                }
            }
            mux.stop();
        } finally {
            if (mux != null) try { mux.release(); } catch (Exception ignored) {}
            try { exV.release(); } catch (Exception ignored) {}
            try { exA2.release(); } catch (Exception ignored) {}
        }
    }

    /**
     * Decode one audio track to PCM and re-encode it as AAC into an
     * audio-only M4A (used when the source audio is not AAC and must not be
     * dropped). Returns false when nothing usable was produced.
     */
    private boolean transcodeAudioToAac(File src, int aTrack, File dst, int audioBitrateBps) throws Exception {
        if (dst.exists()) dst.delete();
        MediaExtractor ex = new MediaExtractor();
        MediaCodec decA = null, encA = null;
        MediaMuxer muxA = null;
        try {
            ex.setDataSource(src.getAbsolutePath());
            MediaFormat afmt = ex.getTrackFormat(aTrack);
            String amime = afmt.getString(MediaFormat.KEY_MIME);
            int sampleRate = afmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? afmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            if (sampleRate < 8000 || sampleRate > 192000) sampleRate = 44100;
            int channels = afmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? afmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            if (channels < 1) channels = 1;
            if (channels > 2) channels = 2;
            ex.selectTrack(aTrack);

            decA = MediaCodec.createDecoderByType(amime);
            decA.configure(afmt, null, null, 0);
            decA.start();
            encA = MediaCodec.createEncoderByType("audio/mp4a-latm");
            MediaFormat efmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
            int aBitrate = audioBitrateBps > 0 ? audioBitrateBps : (channels >= 2 ? 128000 : 96000);
            efmt.setInteger(MediaFormat.KEY_BIT_RATE, aBitrate);
            efmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            encA.configure(efmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encA.start();

            muxA = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            final MediaCodec encAF = encA;
            final MediaMuxer muxAF = muxA;
            final int[] muxTrack = {-1};
            final boolean[] muxOn = {false};
            final int[] framesOut = {0};
            final MediaCodec.BufferInfo encBi = new MediaCodec.BufferInfo();
            java.util.function.Supplier<Boolean> drainEncA = () -> {
                boolean first = true;
                while (true) {
                    int oi = encAF.dequeueOutputBuffer(encBi, first ? 2000 : 0);
                    first = false;
                    if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxOn[0]) { muxTrack[0] = muxAF.addTrack(encAF.getOutputFormat()); muxAF.start(); muxOn[0] = true; }
                    } else if (oi >= 0) {
                        if (encBi.size > 0 && muxOn[0] && (encBi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            muxAF.writeSampleData(muxTrack[0], encAF.getOutputBuffer(oi), encBi);
                            framesOut[0]++;
                        }
                        encAF.releaseOutputBuffer(oi, false);
                        if ((encBi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
                    }
                }
            };

            java.util.ArrayDeque<Object[]> pcmQueue = new java.util.ArrayDeque<>();
            int pcmOff = 0;
            MediaCodec.BufferInfo decBi = new MediaCodec.BufferInfo();
            boolean decInEos = false, decDone = false;
            long guard = 0;
            while (!decDone) {
                checkCancel();
                waitWhilePaused();
                if (++guard > 2_000_000) throw new IOException("audio transcode stalled");
                if (!decInEos) {
                    int ii = decA.dequeueInputBuffer(2000);
                    if (ii >= 0) {
                        ByteBuffer ib = decA.getInputBuffer(ii);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            decA.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            decInEos = true;
                        } else {
                            decA.queueInputBuffer(ii, 0, sz, ex.getSampleTime(), mapSampleFlags(ex.getSampleFlags()));
                            ex.advance();
                        }
                    }
                }
                int oi = decA.dequeueOutputBuffer(decBi, 5000);
                if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (decInEos && pcmQueue.isEmpty()) break;
                    continue;
                }
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || oi < 0) continue;
                boolean eosFrame = (decBi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (decBi.size > 0) {
                    byte[] pcm = new byte[decBi.size];
                    decA.getOutputBuffer(oi).get(pcm, 0, decBi.size);
                    pcmQueue.add(new Object[]{pcm, decBi.presentationTimeUs});
                }
                decA.releaseOutputBuffer(oi, false);
                // feed queued PCM into the AAC encoder
                while (!pcmQueue.isEmpty()) {
                    int ei = encA.dequeueInputBuffer(0);
                    if (ei < 0) { drainEncA.get(); break; }
                    ByteBuffer ib = encA.getInputBuffer(ei);
                    ib.clear();
                    long bufPts = (Long) pcmQueue.peek()[1];
                    while (ib.hasRemaining() && !pcmQueue.isEmpty()) {
                        byte[] chunk = (byte[]) pcmQueue.peek()[0];
                        int n = Math.min(ib.remaining(), chunk.length - pcmOff);
                        ib.put(chunk, pcmOff, n);
                        pcmOff += n;
                        if (pcmOff >= chunk.length) { pcmQueue.poll(); pcmOff = 0; }
                    }
                    encA.queueInputBuffer(ei, 0, ib.position(), bufPts, 0);
                }
                drainEncA.get();
                if (eosFrame) decDone = true;
            }
            // flush encoder
            int ei = encA.dequeueInputBuffer(10000);
            int tries = 0;
            while (ei < 0 && tries++ < 40) {
                if (drainEncA.get()) break;
                ei = encA.dequeueInputBuffer(3000);
            }
            if (ei >= 0) {
                try { encA.queueInputBuffer(ei, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); } catch (Exception ignored) {}
            }
            for (int i = 0; i < 200; i++) { if (drainEncA.get()) break; }
            if (muxOn[0]) { try { muxA.stop(); } catch (Exception ignored) {} }
            log("audio re-encode frames=" + framesOut[0] + " bytes=" + dst.length());
            return framesOut[0] > 0 && dst.length() > 0;
        } finally {
            try { if (decA != null) { decA.stop(); decA.release(); } } catch (Exception ignored) {}
            try { if (encA != null) { encA.stop(); encA.release(); } } catch (Exception ignored) {}
            try { if (muxA != null) muxA.release(); } catch (Exception ignored) {}
            try { ex.release(); } catch (Exception ignored) {}
        }
    }

    public Result transcode(File in, File out, CompressPlanner.Plan plan) throws Exception {
        // Walk the encoder attempt ladder. A failed attempt (no muxed frames,
        // configure rejected, input buffer unusable, muxer could not start)
        // moves to the next configuration; anything else (extractor, decoder,
        // source file) fails fast because no encoder config can fix it.
        String wantMime = plan.outputMime == null || plan.outputMime.isEmpty() ? "video/avc" : plan.outputMime;
        String[] mimes = "video/hevc".equals(wantMime)
                ? new String[]{"video/hevc", "video/avc"}
                : new String[]{"video/avc"};
        List<EncoderDiagnostics.Attempt> attempts = new ArrayList<>();
        for (String m : mimes) {
            int[] adv = advertisedFormats(m);
            log("encoder formats for " + m + ": [" + EncoderDiagnostics.colorFormatList(adv) + "]");
            attempts.addAll(EncoderDiagnostics.attemptsFor(m, adv));
        }
        attempts = EncoderDiagnostics.preferAttempt(attempts, plan.preferredAttempt);
        if (plan.preferredAttempt != null && !plan.preferredAttempt.isEmpty()) {
            log("encoder learned config first: " + plan.preferredAttempt);
        }
        IOException last = null;
        for (int i = 0; i < attempts.size(); i++) {
            checkCancel();
            EncoderDiagnostics.Attempt att = attempts.get(i);
            log("encoder attempt " + (i + 1) + "/" + attempts.size() + ": " + att.label() + " (" + att.mime + ")");
            if (listener != null) {
                // Reset the bar for this attempt and say what is being tried.
                // Progress only starts moving once this attempt's encoder
                // actually emits frames (see the decode loop), so a silent
                // first attempt no longer fills the bar and then restarts it.
                listener.onProgress(0, 0, 0);
                if (attempts.size() > 1) {
                    listener.onStatus("trying encoder " + att.label()
                            + " (" + (i + 1) + "/" + attempts.size() + ")");
                }
            }
            try {
                return transcodeOnce(in, out, plan, att);
            } catch (IOException e) {
                last = e;
                if (!EncoderDiagnostics.isAttemptFailure(e.getMessage())) throw e;
                log("attempt " + att.label() + " failed: " + e.getMessage()
                        + (i + 1 < attempts.size() ? " - trying next encoder config" : " - no encoder configs left"));
                if (out.exists()) out.delete();
            }
        }
        throw last != null ? last : new IOException(EncoderDiagnostics.NO_FRAMES + " [no encoder attempts]");
    }

    private Result transcodeOnce(File in, File out, CompressPlanner.Plan plan,
                                 EncoderDiagnostics.Attempt att) throws Exception {
        if (out.exists()) out.delete();
        MediaExtractor exV = new MediaExtractor();
        MediaCodec dec = null;
        Result res = new Result();
        currentAttempt = null;
        try {
            try {
                exV.setDataSource(in.getAbsolutePath());
            } catch (IOException e) {
                throw new IOException("extractor: " + e.getMessage());
            }
            int vTrack = -1, aTrack = -1;
            for (int i = 0; i < exV.getTrackCount(); i++) {
                MediaFormat f = exV.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (vTrack < 0 && m.startsWith("video/")) vTrack = i;
                else if (aTrack < 0 && m.startsWith("audio/")) aTrack = i;
            }
            if (vTrack < 0) throw new IOException("no video track");
            MediaFormat vfmt = exV.getTrackFormat(vTrack);
            String vmime = vfmt.getString(MediaFormat.KEY_MIME);
            int srcW = vfmt.getInteger(MediaFormat.KEY_WIDTH);
            int srcH = vfmt.getInteger(MediaFormat.KEY_HEIGHT);
            int rotation = vfmt.containsKey(MediaFormat.KEY_ROTATION) ? vfmt.getInteger(MediaFormat.KEY_ROTATION) : 0;
            int srcFps = vfmt.containsKey(MediaFormat.KEY_FRAME_RATE) ? vfmt.getInteger(MediaFormat.KEY_FRAME_RATE) : 30;
            if (srcFps <= 0 || srcFps > 120) srcFps = 30;
            long durationUs = vfmt.containsKey(MediaFormat.KEY_DURATION) ? vfmt.getLong(MediaFormat.KEY_DURATION) : 0;
            log("source " + vmime + " " + srcW + "x" + srcH + " rot=" + rotation + " fps=" + srcFps);

            // Output dims: never upscale; fit under the plan's longest side.
            // Near-lossless keeps the source resolution exactly. An EXACT
            // custom size (v1.4.0) is honoured verbatim - the user typed it.
            int dstW, dstH;
            if (plan.exactDims && plan.width > 0 && plan.height > 0) {
                dstW = plan.width; dstH = plan.height;
            } else {
                int capLong = plan.keepOriginalRes ? Math.max(srcW, srcH) : Math.max(plan.width, plan.height);
                int[] dims = CompressPlanner.fitDims(srcW, srcH, capLong);
                dstW = dims[0]; dstH = dims[1];
            }
            res.width = dstW; res.height = dstH;
            int outFps = srcFps;
            if (plan.fpsCap > 0 && plan.fpsCap < outFps) outFps = plan.fpsCap;
            this.dstW = dstW; this.dstH = dstH; this.outFps = outFps;
            log("target " + dstW + "x" + dstH + " @" + plan.videoBitrate + " bps fps=" + outFps
                    + (plan.bitrateMode == CompressPlanner.BR_CQ ? " (CQ" + (plan.crf >= 0 ? " CRF " + plan.crf : "") + ")"
                    : plan.bitrateMode == CompressPlanner.BR_CBR ? " (CBR)"
                    : plan.bitrateMode == CompressPlanner.BR_VBR ? " (VBR)" : "")
                    + (plan.gopSeconds > 0 ? " gop=" + plan.gopSeconds + "s" : "")
                    + (plan.gentle ? " (gentle)" : ""));

            // Audio: copy AAC through a second extractor; re-encode anything else to AAC
            // (temp M4A + packet-copy remux) instead of dropping the track.
            MediaFormat audioFmt = null;
            boolean wantAudioReencode = false;
            File audioTmp = null;
            File videoTmp = null;
            if (aTrack >= 0) {
                res.audioPresent = true;
                MediaFormat af = exV.getTrackFormat(aTrack);
                String am = af.getString(MediaFormat.KEY_MIME);
                boolean forceAudioReencode = plan.audioReencodeBitrate > 0;
                if ("audio/mp4a-latm".equals(am) && !forceAudioReencode) {
                    try {
                        exA = new MediaExtractor();
                        exA.setDataSource(in.getAbsolutePath());
                        exA.selectTrack(aTrack);
                        audioFmt = af;
                        audioEos = false;
                        pendingAudio = null;
                        pendingAudioFormat = af;
                        res.audioCopied = true;
                        log("audio: AAC copy");
                    } catch (Exception e) {
                        log("audio copy unavailable: " + e.getMessage());
                        audioFmt = null;
                        res.audioCopied = false;
                    }
                } else {
                    wantAudioReencode = true;
                    log("audio: " + am + (forceAudioReencode ? " will be re-encoded at " + plan.audioReencodeBitrate + " bps (preset)"
                            : " will be re-encoded to AAC"));
                }
            }

            if (wantAudioReencode) {
                audioTmp = new File(out.getAbsolutePath() + ".audio.mp4");
                videoTmp = new File(out.getAbsolutePath() + ".video.mp4");
                try {
                    if (transcodeAudioToAac(in, aTrack, audioTmp, plan.audioReencodeBitrate)) {
                        res.audioReencoded = true;
                    } else {
                        if (audioTmp.exists()) audioTmp.delete();
                        audioTmp = null;
                        videoTmp = null;
                        log("audio re-encode produced nothing; video-only output");
                    }
                } catch (Cancelled c) {
                    throw c;
                } catch (Exception e) {
                    log("audio re-encode failed, video-only output: " + e.getMessage());
                    if (audioTmp.exists()) audioTmp.delete();
                    audioTmp = null;
                    videoTmp = null;
                }
            }

            exV.selectTrack(vTrack);
            dec = MediaCodec.createDecoderByType(vmime);
            dec.configure(vfmt, null, null, 0);
            dec.start();

            enc = configureEncoder(dstW, dstH, outFps, plan, att);

            File muxTarget = videoTmp != null ? videoTmp : out;
            muxer = new MediaMuxer(muxTarget.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 90 || rotation == 180 || rotation == 270) {
                try { muxer.setOrientationHint(rotation); } catch (Exception ignored) {}
            }
            framesEncoded = 0;
            framesOut = 0;
            encOutBuffers = 0;
            encOutBytesTotal = 0;
            configSamples = 0;
            lastFedPts = -1;
            ptsCorrections = 0;
            loggedDstImage = false;
            loggedGetImageFail = false;
            flushTimedOut = false;
            muxFallbackLogged = false;
            muxVideo = -1; muxAudio = -1; muxStarted = false;
            if (audioFmt == null) pendingAudioFormat = null;

            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            int framesDecoded = 0;
            int decIdle = 0;
            boolean decInEos = false, decFinished = false;
            int guard = 0;
            long lastProgressPts = -1;

            while (!decFinished) {
                checkCancel();
                waitWhilePaused();
                if (++guard > 2_000_000) throw new IOException("transcode stalled at frame " + framesDecoded);

                if (!decInEos) {
                    int ii = dec.dequeueInputBuffer(2000);
                    if (ii >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ii);
                        int sz = exV.readSampleData(ib, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            decInEos = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, exV.getSampleTime(), mapSampleFlags(exV.getSampleFlags()));
                            exV.advance();
                        }
                    }
                }

                int oi = dec.dequeueOutputBuffer(bi, 5000);
                if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (decInEos && framesDecoded > 0) break;
                    // Hard cap on consecutive empty dequeues so a never-emitting
                    // decoder fails fast and clearly instead of hanging forever.
                    if (++decIdle > 120) {
                        if (framesDecoded == 0) throw new IOException("decoder produced no video frames");
                        break;
                    }
                    continue;
                }
                decIdle = 0;
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || oi < 0) continue;

                boolean eosFrame = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                // v1.3.1: the Image-mode decoder is the source of truth. Some
                // devices report bi.size == 0 for perfectly valid output
                // buffers, and the old "bi.size > 0" gate then fed the encoder
                // nothing at all - which surfaced as "encoder produced no
                // frames" on every file. Trust the image, not the size field.
                Image src = null;
                try {
                    src = dec.getOutputImage(oi);
                } catch (Exception e) {
                    if (!loggedGetImageFail) {
                        loggedGetImageFail = true;
                        log("decoder getOutputImage: " + e.getMessage());
                    }
                }
                if (framesDecoded < 4) {
                    log("decoded frame " + framesDecoded + ": size=" + bi.size
                            + " flags=0x" + Integer.toHexString(bi.flags)
                            + " pts=" + bi.presentationTimeUs
                            + " image=" + (src != null));
                }
                if (src != null) {
                    int ei = -1;
                    int tries = 0;
                    while (ei < 0) {
                        checkCancel();
                        ei = enc.dequeueInputBuffer(0);
                        if (ei >= 0) break;
                        drainEncoder(3000);
                        if (++tries > 40) throw new IOException("encoder input starved (device encoder unresponsive)");
                    }
                    // Encoder timestamps must strictly increase; VFR/screen
                    // recordings can repeat or rewind pts, which some encoders
                    // answer by silently dropping frames. Correct and count it.
                    long feedPts = EncoderDiagnostics.monotonicPts(lastFedPts, bi.presentationTimeUs, outFps);
                    if (feedPts != bi.presentationTimeUs) {
                        if (++ptsCorrections <= 3) {
                            log("encoder pts corrected " + bi.presentationTimeUs + " -> " + feedPts);
                        }
                    }
                    lastFedPts = feedPts;
                    feedEncoder(src, ei, feedPts);
                    framesDecoded++;
                    res.frames = framesDecoded;

                    pumpAudio(bi.presentationTimeUs);

                    // Report progress only after this attempt's encoder has
                    // emitted at least one data sample. Reporting decoder
                    // progress during a silent attempt made the bar fill
                    // once for the dead attempt and again for the working
                    // one (the "progress bar runs twice per file" bug).
                    if (listener != null && framesOut > 0 && durationUs > 0 && bi.presentationTimeUs != lastProgressPts) {
                        lastProgressPts = bi.presentationTimeUs;
                        listener.onProgress(Math.min(1.0, (double) bi.presentationTimeUs / durationUs),
                                bi.presentationTimeUs, durationUs);
                    }
                } else if (bi.size > 0) {
                    throw new IOException("decoder produced no image");
                }
                dec.releaseOutputBuffer(oi, false);
                drainEncoder(0);
                // Early abort: a healthy encoder emits its first data sample
                // within the first GOP (we set a 2s keyframe interval by
                // default). Hundreds of fed frames with zero output means
                // this input path is silently swallowing frames - abandon
                // the attempt now and let the ladder try the next config
                // instead of decoding the whole file into a dead encoder.
                if (framesDecoded >= EARLY_ABORT_FED && framesOut == 0) {
                    File partial = videoTmp != null ? videoTmp : out;
                    throw new IOException(EncoderDiagnostics.noFramesMessage(
                            encName, encMimeUsed, colorFormat, encAttemptLabel, dstW, dstH,
                            plan.videoBitrate, outFps,
                            framesDecoded, framesOut, encOutBuffers, encOutBytesTotal,
                            muxStarted, flushTimedOut, true,
                            partial != null && partial.exists() ? partial.length() : 0));
                }
                if (eosFrame) decFinished = true;
            }

            if (framesDecoded == 0) {
                throw new IOException("decoder reached end of stream without a usable image ("
                        + vmime + " " + srcW + "x" + srcH + ")");
            }

            // flush remaining audio, then encoder EOS
            long endPts = durationUs > 0 ? durationUs : lastProgressPts;
            if (muxStarted) pumpAudio(Long.MAX_VALUE);
            int ei = enc.dequeueInputBuffer(10000);
            int eosWaits = 0;
            while (ei < 0) {
                if (drainEncoder(3000)) break;
                ei = enc.dequeueInputBuffer(3000);
                checkCancel();
                if (++eosWaits > 40) break; // give up cleanly; the flush below still drains
            }
            if (ei >= 0) enc.queueInputBuffer(ei, 0, 0, Math.max(0, endPts), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            long flushDeadline = System.currentTimeMillis() + 90_000;
            boolean flushed = false;
            for (int i = 0; i < 200; i++) {
                if (System.currentTimeMillis() > flushDeadline) break;
                if (drainEncoder(4000)) { flushed = true; break; }
            }
            if (!flushed) {
                flushTimedOut = true;
                log("encoder flush ended without EOS after 90s (frames=" + framesEncoded + ")");
            }
            if (muxStarted) pumpAudio(Long.MAX_VALUE);
            if (muxStarted) {
                try { muxer.stop(); } catch (Exception e) { log("muxer stop: " + e.getMessage()); }
            }
            muxer.release();
            muxer = null;
            dec.stop(); dec.release(); dec = null;
            enc.stop(); enc.release(); enc = null;
            exV.release();
            if (exA != null) { exA.release(); exA = null; }

            if (videoTmp != null) {
                // merge the re-encoded audio back in (packet copy, no codecs)
                try {
                    if (audioTmp != null && audioTmp.isFile() && audioTmp.length() > 0) {
                        remuxCopy(videoTmp, audioTmp, out);
                    } else if (!videoTmp.renameTo(out)) {
                        try (java.io.InputStream in2 = new java.io.FileInputStream(videoTmp);
                             java.io.OutputStream out2 = new java.io.FileOutputStream(out)) {
                            byte[] buf = new byte[1 << 16];
                            int n;
                            while ((n = in2.read(buf)) > 0) out2.write(buf, 0, n);
                        }
                    }
                } finally {
                    if (videoTmp.exists()) videoTmp.delete();
                    if (audioTmp != null && audioTmp.exists()) audioTmp.delete();
                }
            }

            res.outBytes = out.length();
            res.frames = framesEncoded;
            res.attemptKey = currentAttempt != null ? currentAttempt.key() : "";
            if (framesEncoded == 0 || res.outBytes <= 0) {
                // The message keeps its historic prefix and adds every number
                // that tells the failure shapes apart: fed=0 means the
                // decoder side produced nothing usable, fed>0 with out=0
                // means the encoder took frames and stayed silent,
                // encOut>0 means it emitted buffers our drain did not mux.
                throw new IOException(EncoderDiagnostics.noFramesMessage(
                        encName, encMimeUsed, colorFormat, encAttemptLabel, dstW, dstH,
                        plan.videoBitrate, outFps,
                        framesDecoded, framesOut, encOutBuffers, encOutBytesTotal,
                        muxStarted, flushTimedOut, false, res.outBytes));
            }
            if (listener != null && durationUs > 0) {
                // Encoders that only emit at flush time never crossed the
                // framesOut gate during decoding; land the bar on 100%.
                listener.onProgress(1.0, durationUs, durationUs);
            }
            return res;
        } catch (Cancelled c) {
            cleanup(dec, exV);
            if (out.exists()) out.delete();
            try { new File(out.getAbsolutePath() + ".audio.mp4").delete(); } catch (Exception ignored) {}
            try { new File(out.getAbsolutePath() + ".video.mp4").delete(); } catch (Exception ignored) {}
            throw c;
        } catch (Exception e) {
            cleanup(dec, exV);
            try { new File(out.getAbsolutePath() + ".audio.mp4").delete(); } catch (Exception ignored) {}
            try { new File(out.getAbsolutePath() + ".video.mp4").delete(); } catch (Exception ignored) {}
            if (!(e instanceof IOException)) throw new IOException(String.valueOf(e.getMessage()), e);
            throw e;
        }
    }

    private void cleanup(MediaCodec dec, MediaExtractor exV) {
        try { if (dec != null) { dec.stop(); dec.release(); } } catch (Exception ignored) {}
        try { if (enc != null) { enc.stop(); enc.release(); enc = null; } } catch (Exception ignored) {}
        try { if (muxer != null) { muxer.release(); muxer = null; } } catch (Exception ignored) {}
        try { exV.release(); } catch (Exception ignored) {}
        try { if (exA != null) { exA.release(); exA = null; } } catch (Exception ignored) {}
    }

    /**
     * Hand one decoded image to the encoder. Prefers Image input (flexible
     * YUV); if the codec refuses it, falls back to writing I420/NV12 bytes
     * into the input ByteBuffer. A null Image from getInputImage is a real
     * device behaviour, not an error, so it is not fatal any more.
     */
    private void feedEncoder(Image src, int ei, long ptsUs) throws IOException {
        if (imageInput) {
            Image dst = null;
            try {
                dst = enc.getInputImage(ei);
            } catch (Exception e) {
                log("encoder getInputImage: " + e.getMessage());
            }
            if (dst != null) {
                if (!loggedDstImage) {
                    loggedDstImage = true;
                    try {
                        Image.Plane[] dp = dst.getPlanes();
                        log("encoder input image " + dst.getWidth() + "x" + dst.getHeight()
                                + " fmt=" + dst.getFormat() + " planes=" + dp.length
                                + (dp.length > 0 ? " strides=" + dp[0].getRowStride() : ""));
                    } catch (Exception ignored) {}
                }
                if (!copyScaled(src, dst, dstW, dstH)) {
                    // Queueing an unfilled image would encode garbage or
                    // nothing; fail this attempt so the ladder moves on.
                    throw new IOException("encoder input image planes unusable for "
                            + colorFormatName(colorFormat));
                }
                enc.queueInputBuffer(ei, 0, 0, ptsUs, 0);
                return;
            }
            log("encoder has no input Image; switching to byte-buffer input ("
                    + colorFormatName(colorFormat) + ")");
            imageInput = false;
        }
        ByteBuffer buf = enc.getInputBuffer(ei);
        int need = dstW * dstH * 3 / 2;
        if (buf == null) throw new IOException("encoder input buffer unavailable");
        if (buf.capacity() < need) {
            throw new IOException("encoder input buffer too small: " + buf.capacity() + " < " + need);
        }
        writeYuv(src, buf, dstW, dstH, colorFormat == EncoderDiagnostics.CF_SEMIPLANAR);
        enc.queueInputBuffer(ei, 0, need, ptsUs, 0);
    }

    /**
     * Nearest-neighbour scale from a decoded Image into a contiguous YUV420
     * encoder input buffer (I420, or NV12 when semiPlanar). Used only when the
     * encoder does not accept Image input.
     */
    static void writeYuv(Image src, ByteBuffer out, int w, int h, boolean semiPlanar) {
        Rect sc = src.getCropRect();
        Image.Plane[] sp = src.getPlanes();
        if (sp.length < 3) return;
        int cw = Math.max(1, w / 2), ch = Math.max(1, h / 2);
        out.clear();
        int yOff = 0, cOff = w * h;
        for (int y = 0; y < h; y++) {
            int sy = sc.top + (int) ((long) y * sc.height() / h);
            int srow = sy * sp[0].getRowStride();
            for (int x = 0; x < w; x++) {
                int sx = sc.left + (int) ((long) x * sc.width() / w);
                out.put(yOff + y * w + x, sp[0].getBuffer().get(srow + sx * sp[0].getPixelStride()));
            }
        }
        for (int y = 0; y < ch; y++) {
            int sy = sc.top / 2 + (int) ((long) y * Math.max(1, sc.height() / 2) / ch);
            int srowU = sy * sp[1].getRowStride();
            int srowV = sy * sp[2].getRowStride();
            for (int x = 0; x < cw; x++) {
                int sx = sc.left / 2 + (int) ((long) x * Math.max(1, sc.width() / 2) / cw);
                byte u = sp[1].getBuffer().get(srowU + sx * sp[1].getPixelStride());
                byte v = sp[2].getBuffer().get(srowV + sx * sp[2].getPixelStride());
                if (semiPlanar) {
                    int o = cOff + y * cw * 2 + x * 2;
                    out.put(o, u);
                    out.put(o + 1, v);
                } else {
                    out.put(cOff + y * cw + x, u);
                    out.put(cOff + cw * ch + y * cw + x, v);
                }
            }
        }
    }

    /** Nearest-neighbour YUV420 Image-to-Image scale (handles planar/semi-planar strides).
     *  Returns false when either image does not have the expected 3 planes. */
    static boolean copyScaled(Image src, Image dst, int outW, int outH) {
        Rect sc = src.getCropRect();
        Rect dc = dst.getCropRect();
        Image.Plane[] sp = src.getPlanes();
        Image.Plane[] dp = dst.getPlanes();
        if (sp.length < 3 || dp.length < 3) return false;
        scalePlane(sp[0], sc.left, sc.top, sc.width(), sc.height(), dp[0], dc.left, dc.top, outW, outH);
        scalePlane(sp[1], sc.left / 2, sc.top / 2, Math.max(1, sc.width() / 2), Math.max(1, sc.height() / 2),
                dp[1], dc.left / 2, dc.top / 2, Math.max(1, outW / 2), Math.max(1, outH / 2));
        scalePlane(sp[2], sc.left / 2, sc.top / 2, Math.max(1, sc.width() / 2), Math.max(1, sc.height() / 2),
                dp[2], dc.left / 2, dc.top / 2, Math.max(1, outW / 2), Math.max(1, outH / 2));
        return true;
    }

    private static void scalePlane(Image.Plane sp, int sx0, int sy0, int sw, int sh,
                                   Image.Plane dp, int dx0, int dy0, int dw, int dh) {
        ByteBuffer sb = sp.getBuffer();
        ByteBuffer db = dp.getBuffer();
        int sr = sp.getRowStride(), sPixel = sp.getPixelStride();
        int dr = dp.getRowStride(), dPixel = dp.getPixelStride();
        // Fast path (v1.5.0 CPU saving): unscaled 1:1 copy moves whole rows
        // in bulk - byte-identical to the per-pixel loop below, but without
        // per-pixel ByteBuffer bounds checks. Common when the target size
        // equals the source (no-resize jobs, chroma planes at same size).
        if (sx0 == dx0 && sy0 == dy0 && sw == dw && sh == dh && sPixel == 1 && dPixel == 1) {
            int rowLen = Math.min(dw, Math.min(sr - sx0, dr - dx0));
            if (rowLen > 0) {
                ByteBuffer s2 = sb.duplicate();
                ByteBuffer d2 = db.duplicate();
                byte[] row = new byte[rowLen];
                for (int y = 0; y < dh; y++) {
                    s2.position((sy0 + y) * sr + sx0);
                    s2.get(row, 0, rowLen);
                    d2.position((dy0 + y) * dr + dx0);
                    d2.put(row, 0, rowLen);
                }
                return;
            }
        }
        for (int y = 0; y < dh; y++) {
            int sy = sy0 + (int) ((long) y * sh / dh);
            int srow = sy * sr;
            int drow = (dy0 + y) * dr;
            for (int x = 0; x < dw; x++) {
                int sx = sx0 + (int) ((long) x * sw / dw);
                db.put(drow + (dx0 + x) * dPixel, sb.get(srow + sx * sPixel));
            }
        }
    }
}
