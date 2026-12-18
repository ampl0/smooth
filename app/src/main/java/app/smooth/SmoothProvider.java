package app.smooth;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;

/**
 * Framework-only content provider for sharing files Smooth owns (app files /
 * cache copies). Serves direct children and one level of subdirectories
 * under the allowed roots; anything else is refused.
 */
public final class SmoothProvider extends ContentProvider {

    private List<File> roots() {
        List<File> rs = new ArrayList<>();
        try { if (getContext() != null) {
            File c = getContext().getCacheDir(); if (c != null) rs.add(c);
            File f = getContext().getFilesDir(); if (f != null) rs.add(f);
            File e = getContext().getExternalFilesDir(null); if (e != null) rs.add(e);
        } } catch (Exception ignored) {}
        return rs;
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        String path = uri.getPath();
        if (path == null) throw new FileNotFoundException("bad uri");
        // Strip the leading authority segment pattern "/<rootIdx>/rest"
        String[] parts = path.split("/", -1);
        // path like /0/watch/clip.mp4 after authority
        int idx = -1;
        String rest = "";
        if (parts.length >= 2 && parts[1].matches("\\d+")) {
            try { idx = Integer.parseInt(parts[1]); } catch (Exception ignored) {}
            StringBuilder sb = new StringBuilder();
            for (int i = 2; i < parts.length; i++) { if (sb.length() > 0) sb.append('/'); sb.append(parts[i]); }
            rest = sb.toString();
        } else {
            rest = path.startsWith("/") ? path.substring(1) : path;
        }
        List<File> rs = roots();
        if (idx < 0 || idx >= rs.size()) throw new FileNotFoundException("unknown root");
        File root;
        try { root = rs.get(idx).getCanonicalFile(); } catch (Exception e) { throw new FileNotFoundException("root"); }
        File f = new File(root, rest);
        try {
            String canon = f.getCanonicalPath();
            if (!canon.startsWith(root.getPath() + File.separator) && !canon.equals(root.getPath())) {
                throw new FileNotFoundException("outside roots");
            }
            f = new File(canon);
        } catch (FileNotFoundException e) { throw e; } catch (Exception e) { throw new FileNotFoundException("bad path"); }
        if (!f.isFile()) throw new FileNotFoundException("not a file: " + rest);
        return f;
    }

    public static Uri uriForFile(android.content.Context ctx, File file) {
        try {
            File canon = file.getCanonicalFile();
            File[] rootsArr = new File[]{
                    ctx.getCacheDir(), ctx.getFilesDir(), ctx.getExternalFilesDir(null)};
            for (int i = 0; i < rootsArr.length; i++) {
                if (rootsArr[i] == null) continue;
                String rootPath = rootsArr[i].getCanonicalPath();
                String fp = canon.getPath();
                if (fp.startsWith(rootPath + File.separator)) {
                    String rel = fp.substring(rootPath.length() + 1);
                    return new Uri.Builder()
                            .scheme("content")
                            .authority(ctx.getPackageName() + ".fileprovider")
                            .path("/" + i + "/" + rel)
                            .build();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    @Override public boolean onCreate() { return true; }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolve(uri);
            MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            c.addRow(new Object[]{f.getName(), f.length()});
            return c;
        } catch (Exception e) {
            return new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        }
    }

    @Override public String getType(Uri uri) {
        try {
            File f = resolve(uri);
            String n = f.getName().toLowerCase();
            if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
            if (n.endsWith(".mov")) return "video/quicktime";
            if (n.endsWith(".mkv")) return "video/x-matroska";
            if (n.endsWith(".webm")) return "video/webm";
            return "application/octet-stream";
        } catch (Exception e) {
            return "application/octet-stream";
        }
    }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        return new AssetFileDescriptor(pfd, 0, f.length());
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
