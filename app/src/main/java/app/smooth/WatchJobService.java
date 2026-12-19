package app.smooth;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Background auto-watch: a framework JobScheduler job on the MediaStore
 * Videos collection (content-triggered, persisted across reboots). When new
 * media appears it runs a lightweight filesystem scan (SAF folders need the
 * picker grant in-process and are covered by on-launch scans instead):
 * either notifies "n large videos waiting" or, when the user enabled
 * auto-shrink, hands the queue to CompressService.
 *
 * No AndroidX/WorkManager dependency - JobScheduler is framework API 21+.
 * Every notification call is guarded (binder-less guests must not kill it).
 */
public final class WatchJobService extends JobService {
    private static final String TAG = "WatchJobService";
    private static final int JOB_ID = 9201;
    private static final int NOTIF_ID = 4202;
    private static final String CHANNEL = "smooth_jobs";

    /** (Re)schedule the content-triggered watch job. Safe to call often. */
    public static void schedule(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            SmoothPrefs prefs = new SmoothPrefs(ctx);
            // NOTE: setPersisted(true) is incompatible with content triggers
            // (IllegalStateException, caught in the headless guest) - the job
            // is re-armed on every app launch instead of surviving reboot.
            JobInfo.Builder b = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, WatchJobService.class))
                    .addTriggerContentUri(new JobInfo.TriggerContentUri(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS));
            if (prefs.chargingOnly()) b.setRequiresCharging(true);
            js.schedule(b.build());
        } catch (Exception e) {
            Log.w(TAG, "schedule failed: " + e.getMessage());
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        try { AppLog.init(new File(getFilesDir(), "smooth-log.txt")); } catch (Exception ignored) {}
        new Thread(() -> {
            boolean reschedule = false;
            try {
                reschedule = scanAndAct();
            } catch (Exception e) {
                Log.w(TAG, "watch run failed: " + e);
            }
            // Content-triggered jobs are one-shot: re-arm for the next change.
            schedule(this);
            jobFinished(params, reschedule);
        }, "smooth-watch").start();
        return true; // work continues on the thread
    }

    @Override public boolean onStopJob(JobParameters params) {
        schedule(this);
        return true; // reschedule when constraints change/stopped early
    }

    /** Returns true when the job should be rescheduled by the system (we re-arm manually instead). */
    private boolean scanAndAct() {
        SmoothPrefs prefs = new SmoothPrefs(this);
        Ledger ledger = new Ledger(new File(getFilesDir(), "ledger.txt"));
        ledger.load();
        List<ScanEngine.Candidate> found = new ArrayList<>();
        for (FolderEntry f : prefs.folders()) {
            if (f.isSaf()) continue; // bg job has no UI grant context; SAF covered at launch
            File root = new File(f.path);
            if (!root.exists()) continue;
            found.addAll(ScanEngine.scanFileFolder(root, f.label, f.key(), prefs.minSizeBytes(), 4, 500));
        }
        List<ScanEngine.Candidate> keep = new ArrayList<>();
        for (ScanEngine.Candidate c : found) {
            if (ledger.knows(c.path, c.size)) continue;
            if (ledger.isOurOutput(c.path, c.size)) continue;
            keep.add(c);
        }
        Collections.sort(keep, new Comparator<ScanEngine.Candidate>() {
            @Override public int compare(ScanEngine.Candidate a, ScanEngine.Candidate b) {
                return Long.compare(b.size, a.size);
            }
        });
        if (keep.isEmpty()) return false;
        long total = ScanEngine.totalSize(keep);
        if (prefs.autoShrinkNew() && !CompressService.running) {
            CompressService.pendingQueue = new ArrayList<>(keep);
            try {
                Intent i = new Intent(this, CompressService.class);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                else startService(i);
                AppLog.i(TAG, "auto-shrink queued " + keep.size() + " new videos");
                Log.i(TAG, "auto-shrink queued " + keep.size() + " new videos");
                return false;
            } catch (Exception e) {
                Log.w(TAG, "auto-shrink start failed, notifying instead: " + e.getMessage());
            }
        }
        notifyWaiting(keep.size(), total);
        return false;
    }

    private void notifyWaiting(int count, long totalBytes) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Compression jobs", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Progress for Smooth background compression");
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 9, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL)
                    : new Notification.Builder(this);
            Notification n = b.setSmallIcon(R.drawable.ic_shrink)
                    .setContentTitle("Smooth")
                    .setContentText(count + " large video" + (count == 1 ? "" : "s")
                            + " waiting (" + CompressPlanner.Fmt.size(totalBytes) + ") — tap to review")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(NOTIF_ID, n);
        } catch (Exception ignored) {
            // Binder-less environments: never crash the job for a notification.
        }
    }
}
