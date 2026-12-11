package com.trydent.dashcamsync;

import android.content.Context;
import com.trydent.dashcamsync.core.Logger;

/** Starts / stops Escort Drive Smarter's background service through su (its service is not exported). */
final class DriveSmarter {
    static final String PKG = "com.cedarelectronics.smartsight";
    static final String SERVICE = PKG + "/.service.DSForegroundService";

    private DriveSmarter() {}

    static boolean enabled(Context ctx) { return Prefs.flag(ctx, "drive_smarter"); }

    /** Blocking; call off the main thread. */
    static void start(Logger log) {
        su(log, "start", "am start-foreground-service --user 0 -n " + SERVICE + " -a ACTION_START");
    }

    /** Blocking; force-stops the whole app so its location and Bluetooth work end too. */
    static void stop(Logger log) {
        su(log, "stop", "am force-stop --user 0 " + PKG);
    }

    /**
     * True if Drive Smarter's device database still mentions the camera's BLE address. Drive Smarter then
     * connects to the camera itself, which shuts off the camera's HTTP server mid-sync. A false positive
     * (stale bytes of a deleted row) only delays the launch until the sync is done.
     */
    static boolean knowsCamera(Logger log, String camBle) {
        if (camBle == null || camBle.trim().isEmpty()) return false;
        String db = "/data/user/0/" + PKG + "/databases/smart_sight_database";
        try {
            Process p = new ProcessBuilder("su", "-c", "grep -l -F -i '" + camBle.trim().replace("'", "") + "' " + db + " " + db + "-wal 2>/dev/null")
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            return !out.isEmpty();
        } catch (Throwable t) {
            log.log("Drive Smarter camera check failed: " + t);
            return false;
        }
    }

    private static void su(Logger log, String what, String cmd) {
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            String out = new String(p.getInputStream().readAllBytes()).trim().replace('\n', ' ');
            int rc = p.waitFor();
            log.log("Drive Smarter " + what + ": " + (rc == 0 && !out.contains("Error") ? "OK" : "FAILED (exit " + rc + ")")
                    + (out.isEmpty() ? "" : " - " + out));
        } catch (Throwable t) {
            log.log("Drive Smarter " + what + " failed: " + t);
        }
    }
}
