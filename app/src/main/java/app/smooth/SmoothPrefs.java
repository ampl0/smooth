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

    /** Battery & heat guard (v1.5.0): continuously pause - never cancel -
     *  compression when the phone is thermally throttling, the battery
     *  is hot, or the battery is low while unplugged. Default on. */
    public boolean batteryGuard() { return sp.getBoolean("battery_guard", true); }
    public void setBatteryGuard(boolean v) { sp.edit().putBoolean("battery_guard", v).apply(); }

    /** Unplugged-battery pause threshold in percent (5..50, default 15). */
    public int batteryPausePct() { return sp.getInt("battery_pause_pct", 15); }
    public void setBatteryPausePct(int v) {
        sp.edit().putInt("battery_pause_pct", Math.max(5, Math.min(50, v))).apply();
    }

    public boolean pauseWhenHot() { return sp.getBoolean("pause_hot", true); }
    public void setPauseWhenHot(boolean v) { sp.edit().putBoolean("pause_hot", v).apply(); }

    /** 0 = Auto (HEVC only with a hardware encoder), 1 = H.264 always, 2 = HEVC preferred. */
    public int outputCodec() { return sp.getInt("output_codec", 0); }
    public void setOutputCodec(int v) { sp.edit().putInt("output_codec", v).apply(); }

    // ---- custom named presets -------------------------------------------------

    private static final String PRESETS_KEY = "custom_presets";
    private static final String ACTIVE_PRESET_KEY = "active_preset";

    public List<CustomPreset> presets() {
        List<CustomPreset> out = new ArrayList<>();
        String raw = sp.getString(PRESETS_KEY, null);
        if (raw == null) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                CustomPreset p = new CustomPreset(
                        o.optString("n", ""),
                        o.optInt("cl", 0),
                        o.optInt("br", 0),
                        o.optInt("co", 0),
                        o.optInt("f", 0));
                // v1.4.0 fields; older presets simply lack them (auto defaults).
                p.qualityMode = o.optInt("qm", CustomPreset.QM_AUTO);
                p.crf = o.optInt("crf", CustomPreset.CRF_AUTO);
                p.gopSeconds = o.optInt("gop", 0);
                p.audioBitrateKbps = o.optInt("abr", 0);
                p.dimKind = o.optInt("dk", CustomPreset.DIM_LONGEST);
                p.dimValue = o.optInt("dv", o.optInt("cl", 0));
                p.dimW = o.optInt("dw", 0);
                p.dimH = o.optInt("dh", 0);
                if (p.dimKind == CustomPreset.DIM_LONGEST) p.capLong = p.dimValue;
                out.add(p);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public void setPresets(List<CustomPreset> ps) {
        try {
            JSONArray arr = new JSONArray();
            for (CustomPreset p : ps) {
                JSONObject o = new JSONObject();
                o.put("n", p.name);
                o.put("cl", p.capLong);
                o.put("br", p.bitrateKbps);
                o.put("co", p.codec);
                o.put("f", p.fps);
                o.put("qm", p.qualityMode);
                o.put("crf", p.crf);
                o.put("gop", p.gopSeconds);
                o.put("abr", p.audioBitrateKbps);
                o.put("dk", p.dimKind);
                o.put("dv", p.dimValue);
                o.put("dw", p.dimW);
                o.put("dh", p.dimH);
                arr.put(o);
            }
            sp.edit().putString(PRESETS_KEY, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** Add a preset, or replace the one with the same name. */
    public void upsertPreset(CustomPreset p) {
        List<CustomPreset> ps = presets();
        List<CustomPreset> out = new ArrayList<>();
        boolean replaced = false;
        for (CustomPreset x : ps) {
            if (x.name.equals(p.name)) { out.add(p); replaced = true; }
            else out.add(x);
        }
        if (!replaced) out.add(p);
        setPresets(out);
        if (activePresetName().isEmpty()) setActivePresetName(p.name);
    }

    public void deletePreset(String name) {
        List<CustomPreset> out = new ArrayList<>();
        for (CustomPreset x : presets()) if (!x.name.equals(name)) out.add(x);
        setPresets(out);
        if (name.equals(activePresetName())) {
            sp.edit().putString(ACTIVE_PRESET_KEY, out.isEmpty() ? "" : out.get(0).name).apply();
        }
    }

    /** The preset used when mode == CUSTOM (falls back to the first saved one). */
    public CustomPreset activePreset() {
        List<CustomPreset> ps = presets();
        if (ps.isEmpty()) return null;
        String n = activePresetName();
        for (CustomPreset p : ps) if (p.name.equals(n)) return p;
        return ps.get(0);
    }

    public String activePresetName() { return sp.getString(ACTIVE_PRESET_KEY, ""); }
    public void setActivePresetName(String n) { sp.edit().putString(ACTIVE_PRESET_KEY, n).apply(); }

    // ---- per-video shrink mode overrides --------------------------------------
    // keyed by path|size so a re-compressed file (different size) starts fresh.

    private static final String CAND_MODES_KEY = "candidate_modes";

    /** "" = use the folder/global mode for this file. */
    public String candidateMode(String path, long size) {
        String k = path + "|" + size;
        String raw = sp.getString(CAND_MODES_KEY, null);
        if (raw == null) return "";
        try {
            JSONObject o = new JSONObject(raw);
            String v = o.optString(k, "");
            return v;
        } catch (Exception e) {
            return "";
        }
    }

    /** Set (mode non-empty) or clear (empty) a per-video mode override. */
    public void setCandidateMode(String path, long size, String mode) {
        try {
            JSONObject o = new JSONObject(sp.getString(CAND_MODES_KEY, "{}"));
            String k = path + "|" + size;
            if (mode == null || mode.isEmpty()) o.remove(k);
            else o.put(k, mode);
            sp.edit().putString(CAND_MODES_KEY, o.toString()).apply();
        } catch (Exception e) {
            sp.edit().putString(CAND_MODES_KEY, "{}").apply();
        }
    }

    /** WatchJobService: compress newly found large videos instead of only notifying. */
    public boolean autoShrinkNew() { return sp.getBoolean("auto_shrink_new", false); }
    public void setAutoShrinkNew(boolean v) { sp.edit().putBoolean("auto_shrink_new", v).apply(); }

    private static String cachedAutoMime;

    /** Resolve the output encoder mime from the setting + device capabilities (cached). */
    public String resolveOutputMime() {
        return resolveOutputMime(outputCodec());
    }

    /** Resolve a concrete codec choice (0 auto, 1 H.264, 2 HEVC) to a mime. */
    public String resolveOutputMime(int codec) {
        if (codec == 1) return "video/avc";
        boolean hevc = hasHardwareHevcEncoder();
        if (codec == 2) return hevc ? "video/hevc" : "video/avc";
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

    /** Learned working encoder configuration per output mime (v1.4.1):
     *  the Attempt.key() that last produced frames on this device. Lets
     *  later compressions skip configurations already proven silent. */
    public String preferredAttemptFor(String mime) {
        if (mime == null || mime.isEmpty()) return "";
        return sp.getString("enc_pref_" + mime, "");
    }

    public void setPreferredAttemptFor(String mime, String attemptKey) {
        if (mime == null || mime.isEmpty() || attemptKey == null || attemptKey.isEmpty()) return;
        sp.edit().putString("enc_pref_" + mime, attemptKey).apply();
    }

    public boolean notifAsked() { return sp.getBoolean("notif_asked", false); }
    public void setNotifAsked(boolean v) { sp.edit().putBoolean("notif_asked", v).apply(); }

    public long lastScanAt() { return sp.getLong("last_scan_at", 0); }
    public void setLastScanAt(long v) { sp.edit().putLong("last_scan_at", v).apply(); }

    public boolean firstRunDone() { return sp.getBoolean("first_run_done", false); }
    public void setFirstRunDone(boolean v) { sp.edit().putBoolean("first_run_done", v).apply(); }

    private CompressPlanner.Plan decorate(CompressPlanner.Plan p, CustomPreset preset) {
        if (preset != null) {
            // A custom preset carries its own codec + FPS overrides.
            p.fpsCap = preset.fps;
            p.outputMime = resolveOutputMime(preset.codec);
        } else {
            p.fpsCap = fpsCap();
            p.outputMime = resolveOutputMime();
        }
        p.gentle = gentle();
        p.preferredAttempt = preferredAttemptFor(p.outputMime);
        if ("video/hevc".equals(p.outputMime)) p.summary = p.summary + " · HEVC";
        return p;
    }

    public CompressPlanner.Plan planFor(VideoProbe probe, long fileSize) {
        CompressPlanner.Mode m = mode();
        CustomPreset preset = m == CompressPlanner.Mode.CUSTOM ? activePreset() : null;
        return decorate(CompressPlanner.plan(probe, fileSize, m, percent(), targetMb(), preset), preset);
    }

    /** Prefix used in mode strings to point at one named preset, e.g.
     *  "PRESET:Reels 720p" - lets a single video or folder use its own preset. */
    public static final String PRESET_PREFIX = "PRESET:";

    /** The preset named by a mode string, or null when it is not a preset
     *  reference (or the preset has since been deleted). */
    public CustomPreset presetForMode(String modeString) {
        if (modeString == null || !modeString.startsWith(PRESET_PREFIX)) return null;
        String name = modeString.substring(PRESET_PREFIX.length());
        for (CustomPreset p : presets()) if (p.name.equals(name)) return p;
        return null;
    }

    /** Plan for a candidate, honoring (in priority order) a per-video override,
     *  then its folder's mode override, then the global mode. */
    public CompressPlanner.Plan planForCandidate(ScanEngine.Candidate cand) {
        CompressPlanner.Mode m = mode();
        CustomPreset preset = null;
        String chosen = cand != null ? candidateMode(cand.path, cand.size) : "";
        if (chosen == null || chosen.isEmpty()) {
            if (cand != null && cand.folderKey != null) {
                for (FolderEntry f : folders()) {
                    if (f.key().equals(cand.folderKey)) { chosen = f.mode; break; }
                }
            }
        }
        if (chosen != null && !chosen.isEmpty()) {
            CustomPreset named = presetForMode(chosen);
            if (named != null) {
                m = CompressPlanner.Mode.CUSTOM;
                preset = named;
            } else {
                try { m = CompressPlanner.Mode.valueOf(chosen); } catch (Exception ignored) {}
            }
        }
        if (preset == null && m == CompressPlanner.Mode.CUSTOM) preset = activePreset();
        return decorate(CompressPlanner.plan(cand != null ? cand.probe : null,
                cand != null ? cand.size : 0, m, percent(), targetMb(), preset), preset);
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
