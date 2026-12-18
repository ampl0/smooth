package app.smooth;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The permanent record of what Smooth did to which file - including what it
 * deleted. One tab-separated line per entry in a plain file (no database, no
 * Android imports: host-testable on a desktop JVM).
 *
 * Format v1: status \t createdAt \t origSize \t newSize \t durationMs \t
 *            origPath \t newPath \t name \t plan \t error
 * Backslash-escaped fields (\\, \t, \n) so paths with tabs/newlines survive.
 */
public final class Ledger {

    public enum Status { COMPRESSED, FAILED, SKIPPED, DELETED }

    public static final class Entry {
        public Status status;
        public long createdAt;      // epoch ms
        public long origSize;       // bytes before
        public long newSize;        // bytes after (0 for FAILED/SKIPPED/DELETED-of-original)
        public long durationMs;     // video duration when known
        public String origPath = ""; // filesystem path, or "saf:<uri>" for SAF folders
        public String newPath = "";  // where the compressed file went ("" if none)
        public String name = "";
        public String plan = "";     // human summary, e.g. "720p · 1.8 Mbps · ~24 MB"
        public String error = "";

        public long savedBytes() {
            return status == Status.COMPRESSED ? Math.max(0, origSize - newSize) : 0;
        }

        /** Key used to suppress re-surfacing an already-handled file in scans. */
        public String key() { return origPath + "|" + origSize; }
    }

    private final File file;
    private final List<Entry> entries = new ArrayList<>();

    public Ledger(File file) { this.file = file; }

    public synchronized List<Entry> entries() { return new ArrayList<>(entries); }

    public synchronized void load() {
        entries.clear();
        if (file == null || !file.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                Entry e = parse(line);
                if (e != null) entries.add(e);
            }
        } catch (Exception ignored) {
            // A corrupt ledger must never wedge the app; start empty.
        }
    }

    public synchronized void save() {
        if (file == null) return;
        try {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            File tmp = new File(file.getAbsolutePath() + ".tmp");
            try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                for (Entry e : entries) w.write(format(e) + "\n");
            }
            // Atomic-ish replace.
            if (!tmp.renameTo(file)) {
                // Fallback: copy over.
                try (FileInputStream in = new FileInputStream(tmp);
                     FileOutputStream out = new FileOutputStream(file)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized void add(Entry e) {
        entries.add(0, e); // newest first
        save();
    }

    public synchronized void remove(Entry e) {
        entries.remove(e);
        save();
    }

    public synchronized void clear() {
        entries.clear();
        save();
    }

    /** Remove every shrink-result entry (compressed/failed/skipped) but keep
     *  DELETED tombstones. Returns how many entries were forgotten. */
    public synchronized int forgetShrinkResults() {
        List<Entry> keep = new ArrayList<>();
        int n = 0;
        for (Entry e : entries) {
            if (e.status != Status.DELETED) { n++; continue; }
            keep.add(e);
        }
        if (n == 0) return 0;
        entries.clear();
        entries.addAll(keep);
        save();
        return n;
    }

    /** True if this exact file (path+size) was already compressed/skipped/failed. */
    public boolean knows(String path, long size) {
        String k = path + "|" + size;
        for (Entry e : entries) {
            if (e.key().equals(k) && e.status != Status.DELETED) return true;
        }
        return false;
    }

    /** True if path is one of our own compressed outputs (so scans ignore it). */
    public boolean isOurOutput(String path, long size) {
        for (Entry e : entries) {
            if (e.status == Status.COMPRESSED && e.newPath.equals(path) && e.newSize == size) return true;
        }
        return false;
    }

    public long totalSaved() {
        long s = 0;
        for (Entry e : entries) s += e.savedBytes();
        return s;
    }

    public int count(Status st) {
        int n = 0;
        for (Entry e : entries) if (e.status == st) n++;
        return n;
    }

    // ---- line format -------------------------------------------------------

    static String format(Entry e) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.status.name());
        sb.append('\t').append(e.createdAt);
        sb.append('\t').append(e.origSize);
        sb.append('\t').append(e.newSize);
        sb.append('\t').append(e.durationMs);
        sb.append('\t').append(esc(e.origPath));
        sb.append('\t').append(esc(e.newPath));
        sb.append('\t').append(esc(e.name));
        sb.append('\t').append(esc(e.plan));
        sb.append('\t').append(esc(e.error == null ? "" : e.error));
        return sb.toString();
    }

    static Entry parse(String line) {
        String[] f = line.split("\t", -1);
        if (f.length < 10) return null;
        try {
            Entry e = new Entry();
            e.status = Status.valueOf(f[0]);
            e.createdAt = Long.parseLong(f[1]);
            e.origSize = Long.parseLong(f[2]);
            e.newSize = Long.parseLong(f[3]);
            e.durationMs = Long.parseLong(f[4]);
            e.origPath = unesc(f[5]);
            e.newPath = unesc(f[6]);
            e.name = unesc(f[7]);
            e.plan = unesc(f[8]);
            e.error = unesc(f[9]);
            return e;
        } catch (Exception ex) {
            return null;
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') sb.append("\\\\");
            else if (c == '\t') sb.append("\\t");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String unesc(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 't': sb.append('\t'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
