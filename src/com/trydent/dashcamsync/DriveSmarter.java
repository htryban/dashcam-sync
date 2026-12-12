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
     * True if Drive Smarter's dash_camera table still lists the camera's BLE address. Drive Smarter then
     * connects to the camera itself, which shuts off the camera's HTTP server mid-sync. Queried with the
     * chroot's sqlite3 on a copy of the database (deleted rows leave the address in the raw file bytes, so a
     * plain grep can't tell). Falls back to that grep if sqlite3 isn't there; an error just delays the launch.
     */
    static boolean knowsCamera(Logger log, String camBle, String chroot) {
        if (camBle == null) return false;
        String addr = camBle.trim().replaceAll("[^0-9A-Fa-f:]", "");
        if (addr.isEmpty()) return false;
        String db = "/data/user/0/" + PKG + "/databases/smart_sight_database";
        String root = (chroot == null || chroot.trim().isEmpty()) ? "/data/local/debian" : chroot.trim();
        String tmp = root + "/tmp/dashcamsync-dscheck";
        String cmd = "rm -rf " + tmp + "; mkdir -p " + tmp + " && cp " + db + " " + tmp + "/db && "
                + "{ cp " + db + "-wal " + tmp + "/db-wal 2>/dev/null; true; } && "
                + "if [ -x " + root + "/usr/bin/sqlite3 ]; then "
                + "chroot " + root + " /usr/bin/sqlite3 /tmp/dashcamsync-dscheck/db \"select 'n=' || count(*) from dash_camera where upper(deviceAddress)=upper('" + addr + "');\"; "
                + "else grep -q -F -i '" + addr + "' " + tmp + "/db " + tmp + "/db-wal 2>/dev/null && echo n=1 || echo n=0; fi; rm -rf " + tmp;
        try {
            Process p = new ProcessBuilder("su", "-M", "-c", cmd) /* -M: global mount namespace; the app's own hides other apps' data */.redirectErrorStream(true).start();
            p.getOutputStream().close();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("n=(\\d+)").matcher(out);
            if (!m.find()) {
                log.log("Drive Smarter camera check inconclusive (" + out.replace('\n', ' ') + "): treating as registered");
                return true;
            }
            return !m.group(1).equals("0");
        } catch (Throwable t) {
            log.log("Drive Smarter camera check failed: " + t);
            return true;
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
