package app.smooth;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/**
 * Smooth's internal logcat: a bounded, thread-safe, in-memory ring buffer
 * of the app's own log lines (the same lines Transcoder/CompressService
 * send to android.util.Log), mirrored to filesDir/smooth-log.txt so the
 * Logs tab survives process death. Pure Java (no android.*) so the host
 * tests can exercise the ring/file behaviour; the UI in MainActivity
 * renders snapshot() and offers copy/share/clear.
 *
 * This is deliberately NOT a reader of the system logcat buffers: since
 * Android 4.1 an app may only read its own lines there, and our own
 * Log.* calls are far more useful (encoder attempts, fed/out counters,
 * muxer state) than whatever else happens to be buffered system-wide.
 */
public final class AppLog {

    public static final int MAX_LINES = 1000;
    private static final long MAX_FILE_BYTES = 512 * 1024;

    private static final Deque<String> LINES = new ArrayDeque<>();
    private static File sinkFile;
    private static boolean initialised = false;
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private AppLog() {}

    /**
     * Point the log at a backing file and preload its tail (idempotent:
     * the first call wins, later calls from other components are no-ops).
     */
    public static synchronized void init(File file) {
        if (initialised) return;
        initialised = true;
        sinkFile = file;
        if (file != null && file.isFile()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.isEmpty()) push(line);
                }
            } catch (Exception ignored) {
                // Corrupt/absent log file must never wedge startup.
            }
        }
    }

    public static void i(String tag, String msg) { add("I", tag, msg); }
    public static void w(String tag, String msg) { add("W", tag, msg); }
    public static void e(String tag, String msg) { add("E", tag, msg); }
    public static void d(String tag, String msg) { add("D", tag, msg); }

    public static synchronized void add(String level, String tag, String msg) {
        String line = TIME.format(new Date()) + " " + level + "/" + (tag == null ? "" : tag)
                + ": " + (msg == null ? "" : msg.replace('\n', ' ').replace('\r', ' '));
        push(line);
        appendToFile(line);
    }

    private static void push(String line) {
        LINES.addLast(line);
        while (LINES.size() > MAX_LINES) LINES.removeFirst();
    }

    private static void appendToFile(String line) {
        File f = sinkFile;
        if (f == null) return;
        try {
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            boolean rotate = f.isFile() && f.length() > MAX_FILE_BYTES;
            try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(f, !rotate), StandardCharsets.UTF_8))) {
                if (rotate) {
                    for (String l : LINES) bw.write(l + "\n");
                } else {
                    bw.write(line + "\n");
                }
            }
        } catch (Exception ignored) {
            // Logging must never crash the logger's caller.
        }
    }

    public static synchronized int size() { return LINES.size(); }

    /** Oldest-to-newest formatted lines (a copy; safe to hand to the UI). */
    public static synchronized String[] snapshot() {
        return LINES.toArray(new String[0]);
    }

    /** All lines joined, optionally keeping only the last {@code last} ones. */
    public static synchronized String dump(int last) {
        String[] arr = snapshot();
        int from = last > 0 && arr.length > last ? arr.length - last : 0;
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < arr.length; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(arr[i]);
        }
        return sb.toString();
    }

    public static String dump() { return dump(0); }

    /** Forget everything, in memory and on disk. */
    public static synchronized void clear() {
        LINES.clear();
        File f = sinkFile;
        if (f != null) {
            try { new FileOutputStream(f, false).close(); } catch (Exception ignored) {}
        }
    }

    /** Test/restart hook: forget init state (not used by the app itself). */
    public static synchronized void resetForTest() {
        LINES.clear();
        sinkFile = null;
        initialised = false;
    }
}
