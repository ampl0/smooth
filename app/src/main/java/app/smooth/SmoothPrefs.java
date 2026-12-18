package app.smooth;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings + watched folders, in SharedPreferences (framework only).
 * Folder list is a small JSON array; everything else is scalar keys.
 */
public final class SmoothPrefs {
    private static final String NAME = "smooth_prefs";
    private final SharedPreferences sp;

    public SmoothPrefs(Context ctx) {
        sp = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    // ---- shrink settings ---------------------------------------------------

    public CompressPlanner.Mode mode() {
        try { return CompressPlanner.Mode.valueOf(sp.getString("mode", CompressPlanner.Mode.BALANCED.name())); }
        catch (Exception e) { return CompressPlanner.Mode.BALANCED; }
    }
    public void setMode(CompressPlanner.Mode m) { sp.edit().putString("mode", m.name()).apply(); }

    public int percent() { return sp.getInt("percent", 50); }
    public void setPercent(int v) { sp.edit().putInt("percent", v).apply(); }

    public int targetMb() { return sp.getInt("target_mb", 10); }
    public void setTargetMb(int v) { sp.edit().putInt("target_mb", v).apply(); }

    public int minSizeMb() { return sp.getInt("min_mb", 5); }
    public void setMinSizeMb(int v) { sp.edit().putInt("min_mb", v).apply(); }

    public long minSizeBytes() { return minSizeMb() * 1024L * 1024L; }

    public boolean keepOriginal() { return sp.getBoolean("keep_original", false); }
    public void setKeepOriginal(boolean v) { sp.edit().putBoolean("keep_original", v).apply(); }

    public boolean autoScan() { return sp.getBoolean("auto_scan", true); }
    public void setAutoScan(boolean v) { sp.edit().putBoolean("auto_scan", v).apply(); }

    public boolean chargingOnly() { return sp.getBoolean("charging_only", false); }
    public void setChargingOnly(boolean v) { sp.edit().putBoolean("charging_only", v).apply(); }

    /** 0 = original frame rate; otherwise cap fps at this value. */
    public int fpsCap() { return sp.getInt("fps_cap", 0); }
    public void setFpsCap(int v) { sp.edit().putInt("fps_cap", v).apply(); }

    /** Battery/heat-friendly: low encoder complexity, earlier thermal pause, stop under 15% battery unplugged. */
    public boolean gentle() { return sp.getBoolean("gentle", false); }
    public void setGentle(boolean v) { sp.edit().putBoolean("gentle", v).apply(); }

    public boolean pauseWhenHot() { return sp.getBoolean("pause_hot", true); }
    public void setPauseWhenHot(boolean v) { sp.edit().putBoolean("pause_hot", v).apply(); }

    /** 0 = Auto (HEVC only with a hardware encoder), 1 = H.264 always, 2 = HEVC preferred. */
    public int outputCodec() { return sp.getInt("output_codec", 0); }
    public void setOutputCodec(int v) { sp.edit().putInt("output_codec", v).apply(); }

    /** WatchJobService: compress newly found large videos instead of only notifying. */
    public boolean autoShrinkNew() { return sp.getBoolean("auto_shrink_new", false); }
    public void setAutoShrinkNew(boolean v) { sp.edit().putBoolean("auto_shrink_new", v).apply(); }

    private static String cachedAutoMime;

    /** Resolve the output encoder mime from the setting + device capabilities (cached). */
    public String resolveOutputMime() {
        int want = outputCodec();
        if (want == 1) return "video/avc";
        boolean hevc = hasHardwareHevcEncoder();
        if (want == 2) return hevc ? "video/hevc" : "video/avc";
        return hevc ? "video/hevc" : "video/avc"; // Auto
    }

    static boolean hasHardwareHevcEncoder() {
        if (cachedAutoMime != null) return "video/hevc".equals(cachedAutoMime);
        boolean ok = false;
        try {
            android.media.MediaCodecList list = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            for (android.media.MediaCodecInfo ci : list.getCodecInfos()) {
                if (!ci.isEncoder()) continue;
                boolean isHevc = false;
                for (String t : ci.getSupportedTypes()) if ("video/hevc".equals(t)) { isHevc = true; break; }
                if (!isHevc) continue;
                if (android.os.Build.VERSION.SDK_INT >= 29 && ci.isHardwareAccelerated()) { ok = true; break; }
            }
        } catch (Exception ignored) {}
        cachedAutoMime = ok ? "video/hevc" : "video/avc";
        return ok;
    }

    public boolean notifAsked() { return sp.getBoolean("notif_asked", false); }
    public void setNotifAsked(boolean v) { sp.edit().putBoolean("notif_asked", v).apply(); }

    public long lastScanAt() { return sp.getLong("last_scan_at", 0); }
    public void setLastScanAt(long v) { sp.edit().putLong("last_scan_at", v).apply(); }

    public boolean firstRunDone() { return sp.getBoolean("first_run_done", false); }
    public void setFirstRunDone(boolean v) { sp.edit().putBoolean("first_run_done", v).apply(); }

    private CompressPlanner.Plan decorate(CompressPlanner.Plan p) {
        p.fpsCap = fpsCap();
        p.gentle = gentle();
        p.outputMime = resolveOutputMime();
        if ("video/hevc".equals(p.outputMime)) p.summary = p.summary + " · HEVC";
        return p;
    }

    public CompressPlanner.Plan planFor(VideoProbe probe, long fileSize) {
        return decorate(CompressPlanner.plan(probe, fileSize, mode(), percent(), targetMb()));
    }

    /** Plan for a candidate, honoring its folder's mode override when set. */
    public CompressPlanner.Plan planForCandidate(ScanEngine.Candidate cand) {
        CompressPlanner.Mode m = mode();
        if (cand != null && cand.folderKey != null) {
            for (FolderEntry f : folders()) {
                if (f.key().equals(cand.folderKey) && f.mode != null && !f.mode.isEmpty()) {
                    try { m = CompressPlanner.Mode.valueOf(f.mode); } catch (Exception ignored) {}
                    break;
                }
            }
        }
        return decorate(CompressPlanner.plan(cand != null ? cand.probe : null,
                cand != null ? cand.size : 0, m, percent(), targetMb()));
    }

    // ---- folders ------------------------------------------------------------

    public List<FolderEntry> folders() {
        List<FolderEntry> out = new ArrayList<>();
        String raw = sp.getString("folders", null);
        if (raw == null) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                FolderEntry f = new FolderEntry();
                f.type = o.optString("t", FolderEntry.TYPE_FS);
                f.path = o.optString("p", "");
                f.label = o.optString("l", "");
                f.mode = o.optString("m", "");
                if (!f.path.isEmpty()) out.add(f);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public void setFolders(List<FolderEntry> folders) {
        try {
            JSONArray arr = new JSONArray();
            for (FolderEntry f : folders) {
                JSONObject o = new JSONObject();
                o.put("t", f.type);
                o.put("p", f.path);
                o.put("l", f.label);
                o.put("m", f.mode == null ? "" : f.mode);
                arr.put(o);
            }
            sp.edit().putString("folders", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public void addFolder(FolderEntry f) {
        List<FolderEntry> fs = folders();
        for (FolderEntry x : fs) if (x.key().equals(f.key())) return;
        fs.add(f);
        setFolders(fs);
    }

    public void removeFolder(FolderEntry f) {
        List<FolderEntry> fs = folders();
        List<FolderEntry> keep = new ArrayList<>();
        for (FolderEntry x : fs) if (!x.key().equals(f.key())) keep.add(x);
        setFolders(keep);
    }
}
