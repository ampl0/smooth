package app.smooth;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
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
    }

    public static final class Result {
        public long outBytes;
        public int width, height, frames;
        public boolean audioCopied;
        public boolean audioReencoded;
        public boolean audioPresent;
    }

    public static final class Cancelled extends Exception {
        Cancelled() { super("cancelled"); }
    }

    private final AtomicBoolean cancel;
    private final Listener listener;

    // encoder/muxer drain state
    private MediaCodec enc;
    private MediaMuxer muxer;
    private int muxVideo = -1;
    private int muxAudio = -1;
    private boolean muxStarted = false;
    private int framesEncoded = 0;
    private final MediaCodec.BufferInfo encBi = new MediaCodec.BufferInfo();

    public Transcoder(AtomicBoolean cancelFlag, Listener listener) {
        this.cancel = cancelFlag != null ? cancelFlag : new AtomicBoolean(false);
        this.listener = listener;
    }

    private void log(String s) {
        Log.i(TAG, s);
        if (listener != null) listener.onLog(s);
    }

    private void checkCancel() throws Cancelled {
        if (cancel.get()) throw new Cancelled();
    }

    /** Drain encoder output into the muxer. Returns true when EOS was seen. */
    private boolean drainEncoder(long timeoutMs) {
        boolean first = true;
        while (true) {
            int ei = enc.dequeueOutputBuffer(encBi, first ? timeoutMs : 0);
            first = false;
            if (ei == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (ei == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxStarted) {
                    muxVideo = muxer.addTrack(enc.getOutputFormat());
                    if (pendingAudioFormat != null) {
                        try { muxAudio = muxer.addTrack(pendingAudioFormat); } catch (Exception e) { muxAudio = -1; }
                        pendingAudioFormat = null;
                    }
                    muxer.start();
                    muxStarted = true;
                    log("muxer started");
                }
            } else if (ei >= 0) {
                if (encBi.size > 0 && muxStarted && (encBi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    muxer.writeSampleData(muxVideo, enc.getOutputBuffer(ei), encBi);
                    framesEncoded++;
                }
                enc.releaseOutputBuffer(ei, false);
                if ((encBi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            }
        }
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
            Log.w(TAG, "audio write failed: " + e);
        }
    }

    private static int mapSampleFlags(int exFlags) {
        int f = 0;
        if ((exFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) f |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
        if ((exFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) f |= MediaCodec.BUFFER_FLAG_PARTIAL_FRAME;
        return f;
    }

    /**
     * Configure the video encoder (H.264, or HEVC when the plan asks for it
     * and the device has an encoder for it). Near-lossless tries
     * constant-quality mode; balanced/resolution modes try variable bitrate
     * with the plan bitrate as ceiling; Gentle asks for the lowest encoder
     * complexity. Failures fall back through plain-bitrate tries, and HEVC
     * falls back to H.264 before giving up.
     */
    private MediaCodec configureEncoder(int dstW, int dstH, int fps, CompressPlanner.Plan plan, boolean plain) throws Exception {
        String wantMime = plan.outputMime == null || plan.outputMime.isEmpty() ? "video/avc" : plan.outputMime;
        String[] tries = "video/hevc".equals(wantMime)
                ? new String[]{"video/hevc", "video/hevc", "video/avc"}
                : new String[]{"video/avc", "video/avc"};
        for (int attempt = 0; attempt < tries.length; attempt++) {
            String encMime = tries[attempt];
            // In plain mode we skip CQ/VBR/quality/complexity extras and use a
            // strict CBR bitrate only - the fallback used when a first pass
            // configured fine but produced no output (some device encoders
            // mis-handle the flexible/extras combination).
            boolean extras = attempt == 0 && !plain;
            MediaCodec e = MediaCodec.createEncoderByType(encMime);
            MediaFormat efmt = MediaFormat.createVideoFormat(encMime, dstW, dstH);
            efmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            efmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            efmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            boolean cq = false;
            if (extras) {
                MediaCodecInfo.EncoderCapabilities caps = null;
                try {
                    MediaCodecInfo.CodecCapabilities cc = e.getCodecInfo().getCapabilitiesForType(encMime);
                    if (cc != null) caps = cc.getEncoderCapabilities();
                } catch (Exception ignored) {}
                try {
                    if (plan.preferCq && caps != null && caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)) {
                        efmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ);
                        try {
                            android.util.Range<Integer> qr = caps.getQualityRange();
                            if (qr != null) {
                                int q = qr.getLower() + (qr.getUpper() - qr.getLower()) * 90 / 100;
                                efmt.setInteger("quality", q);
                            }
                        } catch (Exception ignored) {}
                        cq = true;
                        log("encoder: constant-quality mode (" + encMime + ")");
                    } else if (plan.preferVbr && caps != null && caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                        efmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                        log("encoder: variable-bitrate mode (" + encMime + ")");
                    }
                    if (plan.gentle && caps != null) {
                        try {
                            android.util.Range<Integer> cr = caps.getComplexityRange();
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
                if (!encMime.equals(wantMime)) log("encoder: fell back to H.264");
                return e;
            } catch (Exception ex) {
                log("encoder configure (" + encMime + ") attempt " + attempt + " failed: " + ex.getMessage());
                try { e.release(); } catch (Exception ignored) {}
                if (attempt == tries.length - 1) throw ex;
                // retry: plain bitrate, then H.264
            }
        }
        throw new IOException("encoder configure failed");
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
    private boolean transcodeAudioToAac(File src, int aTrack, File dst) throws Exception {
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
            efmt.setInteger(MediaFormat.KEY_BIT_RATE, channels >= 2 ? 128000 : 96000);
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
        try {
            return transcodeOnce(in, out, plan, false);
        } catch (IOException e) {
            // If the encoder configured but produced zero muxed frames, retry
            // once with the conservative plain-CBR config. Some device encoders
            // (and unusual colour-format/tuning combinations) silently never
            // emit output on the first, "richer" configuration.
            if (e.getMessage() == null || !e.getMessage().contains("encoder produced no frames")) throw e;
        }
        log("no frames on first pass - retrying with plain-CBR encoder config");
        return transcodeOnce(in, out, plan, true); // exactly one fallback pass
    }

    private Result transcodeOnce(File in, File out, CompressPlanner.Plan plan, boolean plainEncoder) throws Exception {
        if (out.exists()) out.delete();
        MediaExtractor exV = new MediaExtractor();
        MediaCodec dec = null;
        Result res = new Result();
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
            // Near-lossless keeps the source resolution exactly.
            int capLong = plan.preferCq ? Math.max(srcW, srcH) : Math.max(plan.width, plan.height);
            int[] dims = CompressPlanner.fitDims(srcW, srcH, capLong);
            int dstW = dims[0], dstH = dims[1];
            res.width = dstW; res.height = dstH;
            int outFps = srcFps;
            if (plan.fpsCap > 0 && plan.fpsCap < outFps) outFps = plan.fpsCap;
            log("target " + dstW + "x" + dstH + " @" + plan.videoBitrate + " bps fps=" + outFps
                    + (plan.preferCq ? " (CQ preferred)" : "") + (plan.gentle ? " (gentle)" : ""));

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
                if ("audio/mp4a-latm".equals(am)) {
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
                    log("audio: " + am + " will be re-encoded to AAC");
                }
            }

            if (wantAudioReencode) {
                audioTmp = new File(out.getAbsolutePath() + ".audio.mp4");
                videoTmp = new File(out.getAbsolutePath() + ".video.mp4");
                try {
                    if (transcodeAudioToAac(in, aTrack, audioTmp)) {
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

            enc = configureEncoder(dstW, dstH, outFps, plan, plainEncoder);

            File muxTarget = videoTmp != null ? videoTmp : out;
            muxer = new MediaMuxer(muxTarget.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 90 || rotation == 180 || rotation == 270) {
                try { muxer.setOrientationHint(rotation); } catch (Exception ignored) {}
            }
            framesEncoded = 0;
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
                if (bi.size > 0) {
                    Image src = dec.getOutputImage(oi);
                    if (src == null) throw new IOException("decoder produced no image");
                    int ei = -1;
                    int tries = 0;
                    while (ei < 0) {
                        checkCancel();
                        ei = enc.dequeueInputBuffer(0);
                        if (ei >= 0) break;
                        drainEncoder(3000);
                        if (++tries > 40) throw new IOException("encoder input starved (device encoder unresponsive)");
                    }
                    Image dst = enc.getInputImage(ei);
                    if (dst == null) throw new IOException("encoder input image unavailable");
                    copyScaled(src, dst, dstW, dstH);
                    enc.queueInputBuffer(ei, 0, 0, bi.presentationTimeUs, 0);
                    framesDecoded++;
                    res.frames = framesDecoded;

                    pumpAudio(bi.presentationTimeUs);

                    if (listener != null && durationUs > 0 && bi.presentationTimeUs != lastProgressPts) {
                        lastProgressPts = bi.presentationTimeUs;
                        listener.onProgress(Math.min(1.0, (double) bi.presentationTimeUs / durationUs),
                                bi.presentationTimeUs, durationUs);
                    }
                }
                dec.releaseOutputBuffer(oi, false);
                drainEncoder(0);
                if (eosFrame) decFinished = true;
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
            if (!flushed) log("encoder flush ended without EOS after 90s (frames=" + framesEncoded + ")");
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
            if (framesEncoded == 0 || res.outBytes <= 0) throw new IOException("encoder produced no frames");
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

    /** Nearest-neighbour YUV420 Image-to-Image scale (handles planar/semi-planar strides). */
    static void copyScaled(Image src, Image dst, int outW, int outH) {
        Rect sc = src.getCropRect();
        Rect dc = dst.getCropRect();
        Image.Plane[] sp = src.getPlanes();
        Image.Plane[] dp = dst.getPlanes();
        if (sp.length < 3 || dp.length < 3) return;
        scalePlane(sp[0], sc.left, sc.top, sc.width(), sc.height(), dp[0], dc.left, dc.top, outW, outH);
        scalePlane(sp[1], sc.left / 2, sc.top / 2, Math.max(1, sc.width() / 2), Math.max(1, sc.height() / 2),
                dp[1], dc.left / 2, dc.top / 2, Math.max(1, outW / 2), Math.max(1, outH / 2));
        scalePlane(sp[2], sc.left / 2, sc.top / 2, Math.max(1, sc.width() / 2), Math.max(1, sc.height() / 2),
                dp[2], dc.left / 2, dc.top / 2, Math.max(1, outW / 2), Math.max(1, outH / 2));
    }

    private static void scalePlane(Image.Plane sp, int sx0, int sy0, int sw, int sh,
                                   Image.Plane dp, int dx0, int dy0, int dw, int dh) {
        ByteBuffer sb = sp.getBuffer();
        ByteBuffer db = dp.getBuffer();
        int sr = sp.getRowStride(), sPixel = sp.getPixelStride();
        int dr = dp.getRowStride(), dPixel = dp.getPixelStride();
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
