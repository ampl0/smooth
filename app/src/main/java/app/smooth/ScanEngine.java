package app.smooth;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Filesystem folder scanning (pure Java - also used for the app's own
 * watch folder). SAF folders are listed separately via SafFolders and then
 * merged into the same Candidate shape.
 *
 * A Candidate is a video file that is large enough to be worth shrinking
 * and that the Ledger does not already know about (compressed outputs and
 * skipped/failed originals are suppressed by path+size).
 */
public final class ScanEngine {

    public static final class Candidate {
        public String name = "";
        public String path = "";       // filesystem path, or "saf:<document uri>"
        public String folderLabel = "";
        public String folderKey = "";  // FolderEntry.key() this came from
        public long size;
        public long lastModified;
        public VideoProbe probe;       // may be null (unparsed / non-MP4 container)

        public String ext() {
            int d = name.lastIndexOf('.');
            return d >= 0 ? name.substring(d + 1).toLowerCase(Locale.ROOT) : "";
        }
    }

    private static final Set<String> VIDEO_EXT = new HashSet<>();
    static {
        VIDEO_EXT.add("mp4"); VIDEO_EXT.add("mov"); VIDEO_EXT.add("mkv");
        VIDEO_EXT.add("webm"); VIDEO_EXT.add("m4v"); VIDEO_EXT.add("3gp");
        VIDEO_EXT.add("avi"); VIDEO_EXT.add("ts");
    }

    public static boolean isVideoName(String name) {
        if (name == null) return false;
        int d = name.lastIndexOf('.');
        if (d < 0) return false;
        return VIDEO_EXT.contains(name.substring(d + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * Walk a filesystem folder recursively (bounded) and collect candidates.
     * Symptoms of an unreadable folder (no permission) yield an empty list -
     * the caller surfaces folder health separately.
     */
    public static List<Candidate> scanFileFolder(File root, String folderLabel, String folderKey,
                                                 long minSizeBytes, int maxDepth, int maxFiles) {
        List<Candidate> out = new ArrayList<>();
        if (root == null) return out;
        Set<String> seen = new HashSet<>();
        walk(root, folderLabel, folderKey, minSizeBytes, maxDepth, maxFiles, out, seen, 0);
        Collections.sort(out, new Comparator<Candidate>() {
            @Override public int compare(Candidate a, Candidate b) {
                return Long.compare(b.size, a.size);
            }
        });
        return out;
    }

    private static void walk(File dir, String label, String key, long minSize, int maxDepth,
                             int maxFiles, List<Candidate> out, Set<String> seen, int depth) {
        if (dir == null || out.size() >= maxFiles || depth > maxDepth) return;
        File[] kids;
        try {
            kids = dir.listFiles();
        } catch (Exception e) {
            return;
        }
        if (kids == null) return;
        for (File kid : kids) {
            if (out.size() >= maxFiles) return;
            try {
                if (kid.isDirectory()) {
                    if (depth < maxDepth) walk(kid, label, key, minSize, maxDepth, maxFiles, out, seen, depth + 1);
                } else if (kid.isFile()) {
                    String name = kid.getName();
                    if (name.startsWith(".")) continue;
                    if (!isVideoName(name)) continue;
                    long sz = kid.length();
                    if (sz < minSize) continue;
                    String canon;
                    try { canon = kid.getCanonicalPath(); } catch (Exception e) { canon = kid.getAbsolutePath(); }
                    if (!seen.add(canon)) continue;
                    Candidate c = new Candidate();
                    c.name = name;
                    c.path = kid.getAbsolutePath();
                    c.folderLabel = label;
                    c.folderKey = key;
                    c.size = sz;
                    c.lastModified = kid.lastModified();
                    out.add(c);
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** Attach probe data (MP4 only; failures leave probe null). */
    public static void probeCandidate(Candidate c) {
        if (c == null || c.path == null) return;
        if (c.path.startsWith("saf:")) return; // SAF probing reads via resolver elsewhere
        c.probe = VideoProbe.probe(new File(c.path));
        if (c.probe != null && c.probe.fileSize <= 0) c.probe.fileSize = c.size;
    }

    /**
     * Drop duplicate candidates with the same path+size, keeping the first.
     * Overlapping watched folders (e.g. a preset folder plus the same folder
     * picked via the system picker) used to queue the same file twice, so
     * it was compressed, replaced, and then compressed again as the
     * "next" job - progress completed twice for one file.
     */
    public static List<Candidate> dedupeCandidates(List<Candidate> in) {
        List<Candidate> out = new ArrayList<>();
        if (in == null) return out;
        Set<String> seen = new HashSet<>();
        for (Candidate c : in) {
            if (c == null) continue;
            String k = c.path + "|" + c.size;
            if (seen.add(k)) out.add(c);
        }
        return out;
    }

    public static long totalSize(List<Candidate> cs) {
        long s = 0;
        for (Candidate c : cs) s += c.size;
        return s;
    }
}
