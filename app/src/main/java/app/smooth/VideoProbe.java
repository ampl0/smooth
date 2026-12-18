package app.smooth;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * Pure-Java MP4/MOV metadata reader: duration, dimensions, rotation (tkhd
 * matrix), video/audio codec (stsd), and a bitrate estimate from
 * fileSize/duration. Streams with seeks - never loads the file (mdat is
 * skipped). No Android imports, so it unit-tests on a desktop JVM.
 *
 * Returns null fields (not null object) for anything it could not find;
 * returns null object only when the file is not a readable MP4-ish container.
 */
public final class VideoProbe {
    public String videoCodec;   // "avc1", "hev1", "mp4v", ... null if unknown
    public String audioCodec;   // "mp4a", ... null if no/unknown audio track
    public int width;           // stored (pre-rotation) pixels; tkhd fixed point
    public int height;
    public int rotation;        // 0 / 90 / 180 / 270 from the tkhd matrix
    public long durationMs;     // mvhd (or video mdhd); 0 if unknown
    public long bitrateBps;     // estimated from file size / duration; 0 if unknown
    public long fileSize;

    private RandomAccessFile raf;
    private int depthGuard;

    public static VideoProbe probe(File f) {
        if (f == null || !f.isFile() || f.length() == 0) return null;
        VideoProbe p = new VideoProbe();
        p.fileSize = f.length();
        try {
            p.raf = new RandomAccessFile(f, "r");
            p.depthGuard = 0;
            Box root = new Box(0, f.length());
            p.parseChildren(p, root, 0, f.length());
            p.raf.close();
            p.raf = null;
            if (p.durationMs > 0 && p.fileSize > 0) {
                p.bitrateBps = p.fileSize * 8L * 1000L / p.durationMs;
            }
            // A file with neither dims nor duration nor codec is not a video we understand.
            if (p.width == 0 && p.durationMs == 0 && p.videoCodec == null) return null;
            return p;
        } catch (Exception e) {
            if (System.getProperty("probe.debug") != null) e.printStackTrace();
            try { if (p.raf != null) p.raf.close(); } catch (Exception ignored) {}
            return null;
        }
    }

    /** Display (post-rotation) width. */
    public int displayWidth() { return (rotation == 90 || rotation == 270) ? height : width; }
    /** Display (post-rotation) height. */
    public int displayHeight() { return (rotation == 90 || rotation == 270) ? width : height; }

    // ---- box walking -------------------------------------------------------

    private static final class Box {
        final long start;      // content start
        final long end;        // content end (exclusive)
        final String type;
        Box(long start, long end, String type) { this.start = start; this.end = end; this.type = type; }
        Box(long start, long end) { this.start = start; this.end = end; this.type = ""; }
        long size() { return end - start; }
    }

    private static boolean isContainer(String t) {
        return t.equals("moov") || t.equals("trak") || t.equals("mdia") || t.equals("minf")
                || t.equals("stbl") || t.equals("edts") || t.equals("dinf") || t.equals("udta")
                || t.equals("mvex") || t.equals("moof") || t.equals("traf");
    }

    private void parseChildren(VideoProbe p, Box parent, long from, long to) throws IOException {
        if (++p.depthGuard > 8) return;
        long pos = from;
        // per-trak scratch, reset on each trak
        while (pos + 8 <= to) {
            p.raf.seek(pos);
            long size32 = p.raf.readInt() & 0xFFFFFFFFL;
            byte[] tb = new byte[4];
            p.raf.readFully(tb);
            String type = new String(tb, "ISO-8859-1");
            long header = 8;
            long boxSize = size32;
            if (size32 == 1) { // largesize
                boxSize = p.raf.readLong();
                header = 16;
            } else if (size32 == 0) { // to EOF
                boxSize = to - pos;
            }
            if (boxSize < header || pos + boxSize > to + 8) break; // corrupt; stop this level
            long contentStart = pos + header;
            long contentEnd = Math.min(to, pos + boxSize);
            Box box = new Box(contentStart, contentEnd, type);
            if (System.getProperty("probe.debug") != null) {
                System.out.println("box " + type + " @" + pos + " size=" + boxSize + " depth=" + p.depthGuard);
            }

            if (type.equals("trak")) {
                // fresh per-track scratch (first video/audio codec found wins)
                p.inVideoTrak = false;
                p.inAudioTrak = false;
                parseChildren(p, box, contentStart, contentEnd);
            } else if (isContainer(type)) {
                parseChildren(p, box, contentStart, contentEnd);
            } else if (type.equals("mvhd")) {
                long[] tsDur = readTimescaleDuration(contentStart, contentEnd);
                if (tsDur != null && tsDur[0] > 0) p.durationMs = tsDur[1] * 1000L / tsDur[0];
            } else if (type.equals("mdhd")) {
                long[] tsDur = readTimescaleDuration(contentStart, contentEnd);
                if (tsDur != null && tsDur[0] > 0 && p.durationMs == 0) {
                    // only used if mvhd missing; video mdhd preferred by parse order (mvhd first usually)
                    p.durationMs = tsDur[1] * 1000L / tsDur[0];
                }
            } else if (type.equals("tkhd")) {
                readTkhd(p, contentStart, contentEnd);
            } else if (type.equals("hdlr")) {
                String h = readHandler(contentStart, contentEnd);
                if ("vide".equals(h)) p.inVideoTrak = true;
                else if ("soun".equals(h)) p.inAudioTrak = true;
            } else if (type.equals("stsd")) {
                String fmt = readStsdFirstFormat(contentStart, contentEnd);
                if (fmt != null) {
                    if (p.inVideoTrak && p.videoCodec == null) p.videoCodec = fmt;
                    else if (p.inAudioTrak && p.audioCodec == null) p.audioCodec = fmt;
                }
            }
            // everything else (mdat, free, stsz, ...) is skipped by seeking
            long nextPos = contentStart + (boxSize - header);
            if (nextPos <= pos) break; // no progress (corrupt size): stop this level
            pos = nextPos;
        }
        p.depthGuard--;
    }

    private boolean inVideoTrak;
    private boolean inAudioTrak;

    /** timescale/duration for mvhd/mdhd. Returns {timescale, duration}. */
    private long[] readTimescaleDuration(long start, long end) throws IOException {
        long len = end - start;
        if (len < 12) return null;
        pSeek(start);
        int version = pReadU8();
        skip(3); // flags
        long timescale, duration;
        if (version == 1) {
            skip(16); // creation + modification (64-bit each)
            timescale = pReadU32();
            duration = pReadU64();
        } else {
            skip(8);
            timescale = pReadU32();
            duration = pReadU32();
        }
        if (timescale <= 0) return null;
        return new long[]{timescale, duration};
    }

    private void readTkhd(VideoProbe p, long start, long end) throws IOException {
        // tkhd content layout: ver/flags(4), then v1: creation8 mod8 trackId4 reserved4
        // duration8 (32) / v0: creation4 mod4 trackId4 reserved4 duration4 (20), then
        // reserved8 layer2 altgroup2 volume2 reserved2 (16), matrix (36), width4 height4.
        if (end - start < 28) return;
        pSeek(start);
        int version = pReadU8();
        long matrixOff = start + (version == 1 ? 52 : 40);
        if (matrixOff + 16 > end) return;
        pSeek(matrixOff);
        int a = pReadI32(); // matrix[0]
        skip(4);            // matrix[1] (b)
        skip(4);            // matrix[2] (u)
        int c = pReadI32(); // matrix[3]
        long whOff = start + (version == 1 ? 88 : 76);
        if (whOff + 8 <= end) {
            pSeek(whOff);
            int w = pReadI32() >>> 16;
            int h = pReadI32() >>> 16;
            if (w > 0 && h > 0) { p.width = w; p.height = h; }
        }
        // Rotation from a,c (16.16 fixed point): 90deg CW stores a=0,c=-1; 270 stores a=0,c=+1.
        // Only a non-zero result is recorded: audio traks carry the identity matrix and
        // must not erase a video trak's rotation.
        int r = 0;
        if (a == 0 && c < 0) r = 90;
        else if (a == 0 && c > 0) r = 270;
        else if (a < 0) r = 180;
        if (r != 0) p.rotation = r;
    }

    private String readHandler(long start, long end) throws IOException {
        if (end - start < 12) return null;
        // ver/flags(4) + pre_defined(4) + handler_type(4)
        pSeek(start + 8);
        byte[] b = new byte[4];
        raf.readFully(b);
        return new String(b, "ISO-8859-1");
    }

    private String readStsdFirstFormat(long start, long end) throws IOException {
        // ver/flags(4) + entry_count(4), then first entry: size(4)+format(4)
        if (end - start < 16) return null;
        pSeek(start + 8);
        skip(4); // entry size
        byte[] b = new byte[4];
        raf.readFully(b);
        return new String(b, "ISO-8859-1");
    }

    // ---- tiny raf helpers (instance state avoided; uses p.raf via this) ----

    private void pSeek(long pos) throws IOException { raf.seek(pos); }
    private int pReadU8() throws IOException { return raf.readUnsignedByte(); }
    private int pReadU32() throws IOException { return raf.readInt(); }
    private long pReadU64() throws IOException { return raf.readLong(); }
    private int pReadI32() throws IOException { return raf.readInt(); }
    private void skip(long n) throws IOException { raf.seek(raf.getFilePointer() + n); }
}
