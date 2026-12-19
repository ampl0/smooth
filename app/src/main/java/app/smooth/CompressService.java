package app.smooth;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.StatFs;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground service that keeps long compressions alive in the background
 * with throttled progress notifications and a completion notification.
 *
 * UI coordination: the Activity owns a ticker that reads the static state
 * below (running / label / fraction). The service never holds Activity refs.
 * Every notification call is guarded - binder-less headless guests NPE
 * inside getNotificationChannel (CleanVoice v1.2 lesson).
 */
public final class CompressService extends Service {
    private static final String TAG = "CompressService";
    private static final int NOTIF_ID = 4201;
    private static final String CHANNEL = "smooth_jobs";

    public static volatile boolean running = false;
    public static volatile double progress = 0;
    public static volatile String progressLabel = "";
    public static volatile boolean cancelRequested = false;

    /** Queue handed over by the Activity before starting the service. */
    public static List<ScanEngine.Candidate> pendingQueue = new ArrayList<>();

    private static final AtomicBoolean CANCEL = new AtomicBoolean(false);
    /** Phone-guard pause (v1.5.0): set by the monitor thread while the
     *  phone is hot/low; the transcoder holds its work (never cancels). */
    private static final AtomicBoolean PAUSE = new AtomicBoolean(false);

    public static void cancel() {
        cancelRequested = true;
        CANCEL.set(true);
        PAUSE.set(false);
    }

    private volatile String currentFileName = "";

    private NotificationManager nm;
    private long lastNotifyMs = 0;
    private String lastNotifyText = "";

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        try { AppLog.init(new File(getFilesDir(), "smooth-log.txt")); } catch (Exception ignored) {}
        AppLog.i(TAG, "service created");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        final List<ScanEngine.Candidate> queue = ScanEngine.dedupeCandidates(pendingQueue);
        pendingQueue.clear();
        if (queue.isEmpty()) { stopSelf(); return START_NOT_STICKY; }

        running = true;
        progress = 0;
        progressLabel = "Preparing…";
        cancelRequested = false;
        CANCEL.set(false);
        PAUSE.set(false);
        currentFileName = "";
        AppLog.i(TAG, "batch start: " + queue.size() + " video(s)");

        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        ensureChannel();
        Notification fg = buildNotification("Starting…", 0, true);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, fg, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, fg);
            }
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed: " + e);
            try { startForeground(NOTIF_ID, fg); } catch (Exception ignored) {}
        }

        new Thread(() -> runQueue(queue), "smooth-worker").start();
        return START_NOT_STICKY;
    }

    private void runQueue(List<ScanEngine.Candidate> queue) {
        SmoothPrefs prefs = new SmoothPrefs(this);
        Ledger ledger = new Ledger(new File(getFilesDir(), "ledger.txt"));
        ledger.load();

        if (prefs.chargingOnly() && !isCharging()) {
            finish("Waiting for charger — nothing compressed.", false);
            return;
        }
        // Gentle + guard OFF keeps the old finish-early behaviour; with the
        // guard ON, waitForPhone()/the monitor pause instead of ending.
        if (prefs.gentle() && !prefs.batteryGuard() && !isCharging() && batteryPercent() < 15) {
            finish("Paused — battery under 15% (Gentle mode). Videos stay queued.", true);
            return;
        }

        PhoneGuard.Snapshot batchStart = PhoneMonitor.snapshot(this);
        AppLog.i(TAG, "phone at batch start: " + PhoneGuard.summary(batchStart));
        AtomicBoolean monitorStop = new AtomicBoolean(false);
        Thread monitor = startPhoneMonitor(prefs, monitorStop);

        int done = 0, failed = 0;
        long totalSaved = 0;
        for (ScanEngine.Candidate cand : queue) {
            if (CANCEL.get()) break;
            currentFileName = cand.name;
            waitForPhone(prefs);
            if (CANCEL.get()) break;
            progressLabel = "Compressing " + cand.name + "…";
            progress = 0;
            notifyProgress(progressLabel, 0);
            try {
                long saved = processOne(cand, prefs, ledger);
                done++;
                totalSaved += saved;
            } catch (Transcoder.Cancelled c) {
                break;
            } catch (Exception e) {
                failed++;
                AppLog.w(TAG, "job failed for " + cand.name + ": " + e);
                Log.w(TAG, "job failed for " + cand.name + ": " + e);
                ledger.add(failedEntry(cand, prefs, e));
            }
            progressLabel = "";
        }
        monitorStop.set(true);
        PAUSE.set(false);
        currentFileName = "";
        PhoneGuard.Snapshot batchEnd = PhoneMonitor.snapshot(this);
        int batchCpu = PhoneGuard.cpuPercentBetween(batchStart, batchEnd);
        AppLog.i(TAG, "phone at batch end: " + PhoneGuard.summary(batchEnd, batchCpu)
                + (batchStart.batteryPct >= 0 && batchEnd.batteryPct >= 0
                        ? " batteryDelta=" + (batchEnd.batteryPct - batchStart.batteryPct) + "%" : ""));
        String msg;
        if (cancelRequested) msg = "Compression cancelled.";
        else if (done == 0 && failed > 0) msg = "Couldn't compress " + failed + " video" + (failed == 1 ? "" : "s") + ". See History.";
        else if (failed > 0) msg = "Compressed " + done + ", failed " + failed + ". Saved " + CompressPlanner.Fmt.size(totalSaved) + ".";
        else msg = "Done — saved " + CompressPlanner.Fmt.size(totalSaved) + " across " + done + " video" + (done == 1 ? "" : "s") + ".";
        finish(msg, true);
    }

    /** Returns bytes saved (ledger entry already written on success). */
    private long processOne(final ScanEngine.Candidate cand, SmoothPrefs prefs, Ledger ledger) throws Exception {
        File workDir = new File(getExternalFilesDir(null), "work");
        workDir.mkdirs();
        File srcFile;
        File tmpSrc = null;
        FolderEntry folder = findFolder(prefs, cand.folderKey);

        // Low-storage guard: temp output (+ temp source copy for SAF) must fit
        // before we start, or the job dies mid-write. Estimate from the plan.
        CompressPlanner.Plan guardPlan = prefs.planForCandidate(cand);
        long estOut = guardPlan.estOutBytes > 0 ? guardPlan.estOutBytes : cand.size / 2;
        long needed = estOut + (SafFolders.isSafPath(cand.path) ? cand.size : 0);
        long freeBytes = -1;
        try { freeBytes = new StatFs(workDir.getAbsolutePath()).getAvailableBytes(); } catch (Exception ignored) {}
        if (freeBytes >= 0 && freeBytes < needed * 12 / 10 + 10L * 1024 * 1024) {
            throw new java.io.IOException("Not enough free space (need ~"
                    + CompressPlanner.Fmt.size(needed) + ", have "
                    + CompressPlanner.Fmt.size(freeBytes) + ")");
        }

        if (SafFolders.isSafPath(cand.path)) {
            tmpSrc = new File(workDir, "src_" + System.currentTimeMillis() + "_" + safeName(cand.name));
            long n = SafFolders.copyToFile(this, cand.path, tmpSrc);
            if (n <= 0) throw new java.io.IOException("could not read picked folder file");
            srcFile = tmpSrc;
            if (cand.probe == null) cand.probe = VideoProbe.probe(srcFile);
        } else {
            srcFile = new File(cand.path);
            if (!srcFile.isFile()) throw new java.io.IOException("file not found");
            if (cand.probe == null) cand.probe = VideoProbe.probe(srcFile);
        }

        CompressPlanner.Plan plan = prefs.planForCandidate(cand);
        File tmpOut = new File(workDir, "out_" + System.currentTimeMillis() + ".mp4");
        long jobStart = System.currentTimeMillis();
        Transcoder transcoder = new Transcoder(CANCEL, PAUSE, new Transcoder.Listener() {
            @Override public void onProgress(double fraction, long ptsUs, long durationUs) {
                progress = fraction;
                long elapsed = System.currentTimeMillis() - jobStart;
                double doneSec = fraction * (durationUs / 1_000_000.0);
                double speed = elapsed > 0 ? doneSec / (elapsed / 1000.0) : 0;
                long remainSec = (speed > 0 && fraction > 0.01 && durationUs > 0)
                        ? Math.round((durationUs / 1_000_000.0 - doneSec) / speed) : -1;
                String eta = remainSec >= 0 ? " · ~" + remainSec + "s left" : "";
                String sp = speed > 0 ? String.format("%.1f× RT", speed) : "";
                progressLabel = "Compressing " + cand.name + "… " + Math.round(fraction * 100) + "%"
                        + (sp.isEmpty() ? "" : " · " + sp) + eta;
                if (System.currentTimeMillis() - lastNotifyMs > 1500) notifyProgress(progressLabel, (int) (fraction * 100));
            }
            @Override public void onLog(String msg) { Log.i(TAG, msg); }
            @Override public void onStatus(String msg) {
                progressLabel = "Compressing " + cand.name + " · " + msg + "…";
                notifyProgress(progressLabel, (int) Math.round(progress * 100));
            }
        });
        Transcoder.Result res;
        try {
            res = transcoder.transcode(srcFile, tmpOut, plan);
        } finally {
            if (tmpSrc != null && tmpSrc.exists()) tmpSrc.delete();
        }
        if (res.outBytes <= 0) throw new java.io.IOException("compression produced an empty file");
        if (res.attemptKey != null && !res.attemptKey.isEmpty()) {
            // Remember which encoder configuration works on this device so
            // the next file starts there instead of re-trying silent ones.
            prefs.setPreferredAttemptFor(plan.outputMime, res.attemptKey);
            AppLog.i(TAG, "learned encoder config for " + plan.outputMime + ": " + res.attemptKey);
        }

        String newPath;
        boolean replacedOriginal = false;
        if (SafFolders.isSafPath(cand.path)) {
            if (folder == null) throw new java.io.IOException("picked folder no longer available");
            String outName = prefs.keepOriginal() ? smoothName(cand.name) : cand.name;
            String written = SafFolders.writeIntoTree(this, folder, outName, tmpOut);
            if (written == null) throw new java.io.IOException("could not write compressed file back");
            newPath = written;
            if (!prefs.keepOriginal()) {
                // Same display name via createDocument may have auto-renamed; delete old after write.
                SafFolders.deleteDocument(this, cand.path);
                replacedOriginal = true;
            }
        } else {
            File original = new File(cand.path);
            if (prefs.keepOriginal()) {
                File dest = new File(original.getParentFile(), smoothName(cand.name));
                copyFile(tmpOut, dest);
                newPath = dest.getAbsolutePath();
            } else {
                // Replace in place: staged temp in same folder, atomic rename over original.
                File staged = new File(original.getParentFile(), ".smooth_" + original.getName() + ".tmp.mp4");
                copyFile(tmpOut, staged);
                if (!staged.renameTo(original)) {
                    copyFile(staged, original);
                    staged.delete();
                }
                newPath = original.getAbsolutePath();
                replacedOriginal = true;
            }
        }
        tmpOut.delete();
        long newSize = res.outBytes;

        Ledger.Entry e = new Ledger.Entry();
        e.status = Ledger.Status.COMPRESSED;
        e.createdAt = System.currentTimeMillis();
        e.origSize = cand.size;
        e.newSize = newSize;
        e.durationMs = cand.probe != null ? cand.probe.durationMs : 0;
        e.origPath = cand.path;
        e.newPath = newPath;
        e.name = cand.name;
        e.plan = plan.summary + (res.audioReencoded ? " · audio re-encoded" : "")
                + (replacedOriginal ? " · replaced" : " · original kept");
        ledger.add(e);
        return Math.max(0, cand.size - newSize);
    }

    private Ledger.Entry failedEntry(ScanEngine.Candidate cand, SmoothPrefs prefs, Exception cause) {
        Ledger.Entry e = new Ledger.Entry();
        e.status = Ledger.Status.FAILED;
        e.createdAt = System.currentTimeMillis();
        e.origSize = cand.size;
        e.newSize = 0;
        e.durationMs = cand.probe != null ? cand.probe.durationMs : 0;
        e.origPath = cand.path;
        e.newPath = "";
        e.name = cand.name;
        try { e.plan = prefs.planForCandidate(cand).summary; } catch (Exception ignored) {}
        String m = cause.getMessage() == null ? cause.toString() : cause.getMessage();
        // Keep the full encoder diagnostic (600 chars): the old 160-char
        // truncation cut the fed=/out=/attempt= fields that make the next
        // bug report conclusive.
        e.error = m.length() > 600 ? m.substring(0, 600) : m;
        return e;
    }

    private FolderEntry findFolder(SmoothPrefs prefs, String key) {
        for (FolderEntry f : prefs.folders()) if (f.key().equals(key)) return f;
        return null;
    }

    /**
     * Before each file: wait (without cancelling anything) while the phone
     * guard says pause - battery low unplugged, battery hot, or thermal
     * throttling. Re-samples every 5 s and logs the phone state, so the
     * Logs tab shows exactly why a batch is waiting. Cancel breaks out.
     * The monitor thread maintains the same PAUSE flag during encodes.
     */
    private void waitForPhone(SmoothPrefs prefs) {
        while (!CANCEL.get()) {
            PhoneGuard.Snapshot s = PhoneMonitor.snapshot(this);
            String reason = PhoneGuard.pauseReason(s,
                    prefs.batteryGuard(), prefs.gentle(), prefs.batteryPausePct());
            PAUSE.set(reason != null);
            if (reason == null) return;
            progressLabel = "Paused — " + reason + (currentFileName.isEmpty() ? "" : " · " + currentFileName);
            notifyProgress(progressLabel, 0);
            AppLog.w(TAG, "phone guard waiting: " + reason + " | " + PhoneGuard.summary(s));
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Background phone monitor for the whole batch (v1.5.0): samples
     * battery/temperature/thermal/RAM/CPU every 15 s, logs a one-line
     * summary, and drives the PAUSE flag the transcoder holds on.
     * Transitions (pause/resume) are logged at warning/info level and
     * shown in the progress notification.
     */
    private Thread startPhoneMonitor(final SmoothPrefs prefs, final AtomicBoolean stop) {
        Thread t = new Thread(() -> {
            PhoneGuard.Snapshot prev = null;
            while (!stop.get() && running) {
                PhoneGuard.Snapshot s = PhoneMonitor.snapshot(CompressService.this);
                int cpu = prev != null ? PhoneGuard.cpuPercentBetween(prev, s) : -1;
                prev = s;
                String reason = PhoneGuard.pauseReason(s,
                        prefs.batteryGuard(), prefs.gentle(), prefs.batteryPausePct());
                boolean paused = reason != null;
                if (paused != PAUSE.get()) {
                    PAUSE.set(paused);
                    if (paused) {
                        AppLog.w(TAG, "phone guard PAUSE: " + reason + " | " + PhoneGuard.summary(s, cpu));
                        progressLabel = "Paused — " + reason
                                + (currentFileName.isEmpty() ? "" : " · " + currentFileName);
                        notifyProgress(progressLabel, (int) Math.round(progress * 100));
                    } else {
                        AppLog.i(TAG, "phone guard RESUME | " + PhoneGuard.summary(s, cpu));
                    }
                } else if (paused) {
                    // Keep the reason visible while held (onProgress is
                    // not firing because the transcoder is waiting).
                    progressLabel = "Paused — " + reason
                            + (currentFileName.isEmpty() ? "" : " · " + currentFileName);
                }
                AppLog.d(TAG, PhoneGuard.summary(s, cpu));
                try {
                    Thread.sleep(15000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "smooth-phone-monitor");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private int batteryPercent() {
        try {
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent battery = registerReceiver(null, ifilter);
            if (battery == null) return 100;
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level < 0 || scale <= 0) return 100;
            return level * 100 / scale;
        } catch (Exception e) {
            return 100;
        }
    }

    private boolean isCharging() {
        try {
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent battery = registerReceiver(null, ifilter);
            if (battery == null) return true;
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            return status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
        } catch (Exception e) {
            return true;
        }
    }

    private synchronized void finish(String msg, boolean notify) {
        AppLog.i(TAG, "batch finish: " + msg);
        PAUSE.set(false);
        running = false;
        progress = 0;
        progressLabel = "";
        try { stopForeground(true); } catch (Exception ignored) {}
        if (notify) {
            try {
                nm = nm != null ? nm : (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                ensureChannel();
                nm.notify(NOTIF_ID, buildNotification(msg, 100, false));
            } catch (Exception ignored) {}
        }
        // Auto-remove the completion notification after a few seconds.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { if (nm != null) nm.cancel(NOTIF_ID); } catch (Exception ignored) {}
        }, 6000);
        stopSelf();
    }

    private void ensureChannel() {
        try {
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (nm.getNotificationChannel(CHANNEL) == null) {
                    NotificationChannel ch = new NotificationChannel(CHANNEL, "Compression jobs", NotificationManager.IMPORTANCE_LOW);
                    ch.setDescription("Progress for Smooth background compression");
                    nm.createNotificationChannel(ch);
                }
            }
        } catch (Exception ignored) {
            // Binder-less guests: never let notifications kill the job.
        }
    }

    private Notification buildNotification(String text, int percent, boolean ongoing) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 7, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent hist = new Intent(this, MainActivity.class);
        hist.putExtra("tab", "history");
        hist.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent hpi = PendingIntent.getActivity(this, 8, hist,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_shrink)
                .setContentTitle("Smooth")
                .setContentText(text)
                .setOngoing(ongoing)
                .setContentIntent(pi)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_history), "History", hpi).build());
        if (ongoing) b.setProgress(100, percent, percent <= 0);
        return b.build();
    }

    private synchronized void notifyProgress(String text, int percent) {
        long now = System.currentTimeMillis();
        if (text.equals(lastNotifyText) && now - lastNotifyMs < 3000) return;
        lastNotifyMs = now;
        lastNotifyText = text;
        try {
            if (nm == null) return;
            ensureChannel();
            nm.notify(NOTIF_ID, buildNotification(text, percent, true));
        } catch (Exception ignored) {}
    }

    // ---- file helpers --------------------------------------------------------

    static String smoothName(String name) {
        int d = name.lastIndexOf('.');
        if (d > 0) return name.substring(0, d) + "_smooth" + name.substring(d);
        return name + "_smooth";
    }

    private static String safeName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static void copyFile(File src, File dst) throws java.io.IOException {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    /** Used by the Activity share-import path (kept here for reuse/testing). */
    public static long copyStream(InputStream in, File out) throws java.io.IOException {
        try (OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) { os.write(buf, 0, n); total += n; }
            return total;
        }
    }

    public static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
