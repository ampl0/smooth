package app.smooth;

/**
 * Phone-care decision logic (pure Java, host-testable): given a snapshot
 * of battery/thermal/memory state, decide whether compression should
 * PAUSE (never cancel - the job resumes by itself when the phone is
 * back in a safe state).
 *
 * Pause rules (first match wins, in this order):
 *  1. Thermal throttling at/above the threshold (SEVERE normally,
 *     MODERATE in Gentle mode) - the hardware is already protecting
 *     itself, so we stop adding heat.
 *  2. Battery temperature at/above 42.0 C - hot batteries age fast
 *     and charge acceptance drops.
 *  3. Battery below the user's pause threshold while unplugged -
 *     deep discharge is what actually wears a battery out.
 *
 * Unknown readings (sentinel values, e.g. thermal API unavailable)
 * never trigger a pause by themselves.
 */
public final class PhoneGuard {

    public static final int TEMP_PAUSE_X10 = 420; // 42.0 C

    // Thermal status levels (mirror PowerManager.THERMAL_STATUS_*)
    public static final int THERMAL_NONE = 0;
    public static final int THERMAL_LIGHT = 1;
    public static final int THERMAL_MODERATE = 2;
    public static final int THERMAL_SEVERE = 3;
    public static final int THERMAL_CRITICAL = 4;

    /** One phone-state reading. -1/MinValue = unknown. */
    public static final class Snapshot {
        public int batteryPct = -1;
        public boolean charging = false;
        public boolean plugged = false;
        public int tempX10 = Integer.MIN_VALUE; // tenths of a degree C
        public int health = -1;                 // BatteryManager.EXTRA_HEALTH_*
        public int capacityPct = -1;            // BatteryManager property, -1 unknown
        public int thermal = -1;                // -1 unknown (API < 29 / unavailable)
        public long availMemBytes = -1;
        public long totalMemBytes = -1;
        public boolean lowMemory = false;
        public int processPssKb = -1;           // Smooth's own PSS, -1 unknown
        public long cpuTimeMs = -1;             // Process.getElapsedCpuTime()
        public long wallMs = -1;                // SystemClock.elapsedRealtime()
    }

    private PhoneGuard() {}

    /** Pause reason, or null when compression may proceed. */
    public static String pauseReason(Snapshot s, boolean guardOn, boolean gentle, int batteryPausePct) {
        if (!guardOn || s == null) return null;
        int thermalLimit = gentle ? THERMAL_MODERATE : THERMAL_SEVERE;
        if (s.thermal >= thermalLimit) {
            return "phone thermal throttling (" + thermalLabel(s.thermal) + ")";
        }
        if (s.tempX10 != Integer.MIN_VALUE && s.tempX10 >= TEMP_PAUSE_X10) {
            return "battery hot (" + tempLabel(s.tempX10) + ")";
        }
        if (batteryPausePct > 0 && s.batteryPct >= 0 && !s.plugged && s.batteryPct < batteryPausePct) {
            return "battery low (" + s.batteryPct + "% unplugged)";
        }
        return null;
    }

    /** CPU percentage between two snapshots of the same process. -1 when
     *  the inputs cannot support a measurement. Values can exceed 100
     *  for multi-threaded work and are returned as measured. */
    public static int cpuPercentBetween(Snapshot a, Snapshot b) {
        if (a == null || b == null) return -1;
        if (a.cpuTimeMs < 0 || b.cpuTimeMs < 0 || a.wallMs < 0 || b.wallMs < 0) return -1;
        long wallDelta = b.wallMs - a.wallMs;
        if (wallDelta <= 0) return -1;
        long cpuDelta = b.cpuTimeMs - a.cpuTimeMs;
        if (cpuDelta < 0) cpuDelta = 0;
        return (int) Math.round(cpuDelta * 100.0 / wallDelta);
    }

    public static String thermalLabel(int t) {
        switch (t) {
            case THERMAL_NONE: return "NONE";
            case THERMAL_LIGHT: return "LIGHT";
            case THERMAL_MODERATE: return "MODERATE";
            case THERMAL_SEVERE: return "SEVERE";
            case THERMAL_CRITICAL: return "CRITICAL";
            case 5: return "EMERGENCY";
            case 6: return "FATAL";
            default: return "unknown";
        }
    }

    public static String healthLabel(int h) {
        switch (h) {
            case 2: return "Good";
            case 3: return "Overheating";
            case 4: return "Dead";
            case 5: return "Over-voltage";
            case 6: return "Failure";
            case 7: return "Too cold";
            default: return "Unknown";
        }
    }

    public static String tempLabel(int tempX10) {
        if (tempX10 == Integer.MIN_VALUE) return "unknown";
        return String.format("%.1f°C", tempX10 / 10.0);
    }

    /** One-line phone summary for the internal log. cpuPct < 0 omits CPU%. */
    public static String summary(Snapshot s, int cpuPct) {
        if (s == null) return "phone unknown";
        StringBuilder sb = new StringBuilder("phone:");
        sb.append(" batt ").append(s.batteryPct < 0 ? "?" : s.batteryPct + "%");
        sb.append(s.charging ? " charging" : s.plugged ? " plugged" : " unplugged");
        sb.append(" temp ").append(tempLabel(s.tempX10));
        sb.append(" thermal ").append(thermalLabel(s.thermal));
        if (cpuPct >= 0) sb.append(" cpu ").append(cpuPct).append("%");
        if (s.processPssKb >= 0) sb.append(" smoothRAM ").append(CompressPlanner.Fmt.size(s.processPssKb * 1024L));
        if (s.availMemBytes >= 0 && s.totalMemBytes > 0) {
            sb.append(" freeRAM ").append(CompressPlanner.Fmt.size(s.availMemBytes))
                    .append("/").append(CompressPlanner.Fmt.size(s.totalMemBytes));
            if (s.lowMemory) sb.append(" LOW");
        }
        return sb.toString();
    }

    public static String summary(Snapshot s) { return summary(s, -1); }
}
