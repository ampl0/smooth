package app.smooth;

/**
 * One watched folder. Two kinds:
 *  - FS:  a real filesystem path (preset folders like Download, and the app's
 *         own watch folder under external-files).
 *  - SAF: a Storage Access Framework tree picked with the system picker,
 *         stored as its document URI string.
 */
public final class FolderEntry {
    public static final String TYPE_FS = "fs";
    public static final String TYPE_SAF = "saf";

    public String type = TYPE_FS;
    public String path = "";   // FS: absolute path. SAF: tree document URI string.
    public String label = "";
    /** Per-folder shrink-mode override (CompressPlanner.Mode name); "" = use the global setting. */
    public String mode = "";

    public FolderEntry() {}

    public FolderEntry(String type, String path, String label) {
        this.type = type;
        this.path = path;
        this.label = label;
    }

    public boolean isSaf() { return TYPE_SAF.equals(type); }

    /** Stable identity for matching scan results back to this folder. */
    public String key() { return type + ":" + path; }

    public String displayPath() {
        if (!isSaf()) return path;
        // Best-effort human label for a tree uri: last segment, decoded crudely.
        String p = path;
        int slash = p.lastIndexOf('/');
        String tail = slash >= 0 ? p.substring(slash + 1) : p;
        try { tail = java.net.URLDecoder.decode(tail, "UTF-8"); } catch (Exception ignored) {}
        return tail.isEmpty() ? "Picked folder" : tail;
    }
}
