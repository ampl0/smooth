package app.smooth;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Debug;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;

import java.util.List;

/**
 * Reads one PhoneGuard.Snapshot from framework services. Every field is
 * guarded independently: binder-less/headless environments (the guest)
 * yield "unknown" sentinels instead of crashing, and PhoneGuard treats
 * unknown readings as non-blocking.
 */
public final class PhoneMonitor {

    private PhoneMonitor() {}

    public static PhoneGuard.Snapshot snapshot(Context ctx) {
        PhoneGuard.Snapshot s = new PhoneGuard.Snapshot();
        s.wallMs = SystemClock.elapsedRealtime();
        try { s.cpuTimeMs = Process.getElapsedCpuTime(); } catch (Exception ignored) {}

        // Battery: sticky broadcast carries level/health/temperature.
        try {
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent b = ctx.registerReceiver(null, ifilter);
            if (b != null) {
                int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) s.batteryPct = Math.round(level * 100f / scale);
                int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                s.charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                s.plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
                s.tempX10 = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                s.health = b.getIntExtra(BatteryManager.EXTRA_HEALTH, -1);
            }
        } catch (Exception ignored) {}
        try {
            BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (cap >= 0 && cap <= 100) s.capacityPct = cap;
            }
        } catch (Exception ignored) {}

        // Thermal status (API 29+).
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) s.thermal = pm.getCurrentThermalStatus();
            } catch (Exception ignored) {}
        }

        // RAM: device free/total + Smooth's own PSS.
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                s.availMemBytes = mi.availMem;
                s.totalMemBytes = mi.totalMem;
                s.lowMemory = mi.lowMemory;
                try {
                    List<ActivityManager.RunningAppProcessInfo> apps = am.getRunningAppProcesses();
                    int pid = Process.myPid();
                    boolean ours = false;
                    if (apps != null) {
                        for (ActivityManager.RunningAppProcessInfo ai : apps) {
                            if (ai.pid == pid) { ours = true; break; }
                        }
                    }
                    if (ours || apps == null) {
                        Debug.MemoryInfo[] infos = am.getProcessMemoryInfo(new int[]{pid});
                        if (infos != null && infos.length > 0) s.processPssKb = infos[0].getTotalPss();
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return s;
    }
}
