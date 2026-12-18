package app.smooth;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Storage Access Framework helpers (framework DocumentsContract only, no
 * AndroidX DocumentFile). A "SAF candidate" carries path = "saf:" + the
 * document URI string, so the rest of the app treats it like a file path.
 */
public final class SafFolders {

    public static String docUriOf(String candidatePath) {
        return candidatePath != null && candidatePath.startsWith("saf:")
                ? candidatePath.substring(4) : candidatePath;
    }

    public static boolean isSafPath(String path) {
        return path != null && path.startsWith("saf:");
    }

    private static String mimeFor(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".3gp")) return "video/3gpp";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".ts")) return "video/mp2t";
        return "video/mp4";
    }

    /** Recursively list video documents (>= minSizeBytes) under a tree uri. */
    public static List<ScanEngine.Candidate> listTree(Context ctx, FolderEntry folder, long minSizeBytes, int maxFiles) {
        List<ScanEngine.Candidate> out = new ArrayList<>();
        try {
            Uri treeUri = Uri.parse(folder.path);
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            listDoc(ctx, treeUri, rootDocId, folder, minSizeBytes, maxFiles, out, 0);
        } catch (Exception ignored) {
        }
        java.util.Collections.sort(out, new java.util.Comparator<ScanEngine.Candidate>() {
            @Override public int compare(ScanEngine.Candidate a, ScanEngine.Candidate b) {
                return Long.compare(b.size, a.size);
            }
        });
        return out;
    }

    private static void listDoc(Context ctx, Uri treeUri, String docId, FolderEntry folder,
                                long minSizeBytes, int maxFiles, List<ScanEngine.Candidate> out, int depth) {
        if (depth > 3 || out.size() >= maxFiles) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        String[] proj = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(children, proj, null, null, null);
            if (c == null) return;
            while (c.moveToNext() && out.size() < maxFiles) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.getLong(3);
                long modified = c.getLong(4);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    if (depth < 3) listDoc(ctx, treeUri, id, folder, minSizeBytes, maxFiles, out, depth + 1);
                    continue;
                }
                if (name == null || !ScanEngine.isVideoName(name)) continue;
                if (size < minSizeBytes) continue;
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                ScanEngine.Candidate cand = new ScanEngine.Candidate();
                cand.name = name;
                cand.path = "saf:" + docUri.toString();
                cand.folderLabel = folder.label;
                cand.folderKey = folder.key();
                cand.size = size;
                cand.lastModified = modified;
                out.add(cand);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
    }

    /** Copy a SAF document into a local temp file. Returns bytes copied or -1. */
    public static long copyToFile(Context ctx, String candidatePath, File dest) {
        try {
            Uri uri = Uri.parse(docUriOf(candidatePath));
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(dest)) {
                if (in == null) return -1;
                byte[] buf = new byte[1 << 16];
                long total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
                return total;
            }
        } catch (Exception e) {
            return -1;
        }
    }

    /** Probe a SAF candidate by copying metadata only is impossible; callers copy first. */
    public static VideoProbe probeViaCopy(Context ctx, String candidatePath, File scratch) {
        long n = copyToFile(ctx, candidatePath, scratch);
        if (n <= 0) return null;
        VideoProbe p = VideoProbe.probe(scratch);
        return p;
    }

    /**
     * Write a local file into the tree root folder (createDocument). Returns
     * "saf:<uri>" of the new document, or null on failure. If a name clash
     * exists the provider may create "name (1).mp4" - acceptable and honest.
     */
    public static String writeIntoTree(Context ctx, FolderEntry folder, String displayName, File src) {
        try {
            Uri treeUri = Uri.parse(folder.path);
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId);
            Uri newDoc = DocumentsContract.createDocument(
                    ctx.getContentResolver(), parentUri, mimeFor(displayName), displayName);
            if (newDoc == null) return null;
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = ctx.getContentResolver().openOutputStream(newDoc, "wt")) {
                if (out == null) return null;
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return "saf:" + newDoc.toString();
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean deleteDocument(Context ctx, String candidatePath) {
        try {
            Uri uri = Uri.parse(docUriOf(candidatePath));
            return DocumentsContract.deleteDocument(ctx.getContentResolver(), uri);
        } catch (Exception e) {
            return false;
        }
    }
}
