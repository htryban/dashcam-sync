package com.trydent.dashcamsync;

import android.content.Context;
import android.content.SharedPreferences;

import com.trydent.dashcamsync.core.Config;

import java.util.Locale;

/** Settings and small run state in SharedPreferences. */
final class Prefs {
    static final String[][] SETTINGS = {
            // key, label, default
            {"triggers", "Bluetooth trigger names (comma separated)", "RS5"},
            {"cam_ble", "Camera BLE address (empty = scan for the camera service)", ""},
            {"ble_provision", "Provision Wi-Fi password over BLE first (true/false)", "true"},
            {"ssid", "Camera Wi-Fi SSID (fallback if BLE can't be read)", ""},
            {"password", "Wi-Fi password to set on the camera (empty = generate one)", ""},
            {"host", "Camera host (not 192.168.42.x = test mode: no BLE, no Wi-Fi request)", "192.168.42.1"},
            {"http_port", "HTTP port", "80"},
            {"days", "Days to sync", "7"},
            {"normal", "Download normal clips (true/false)", "true"},
            {"event_backfill", "One-time: also pull event clips of any age (after the recent clips); switches itself off after a complete run (true/false)", "true"},
            {"max_gb", "Max GB per run (0 = unlimited)", "0"},
            {"drive_smarter", "Run Drive Smarter's background service (live alerts to the radar detector) while the car's Bluetooth is connected: started after the camera BLE step, force-stopped on disconnect (needs root; true/false)", "false"},
            {"max_mbps", "Download speed cap in MB/s, to leave Wi-Fi airtime for Android Auto (0 = unlimited)", "0"},
            {"dest", "Destination folder", "/storage/emulated/0/Videos/Audi Escort M2"},
            {"delay", "Initial delay before BLE/Wi-Fi (s)", "15"},
            {"keepalive", "TCP 3333 keepalive (true/false)", "true"},
            {"min_free_gb", "Stop below this much free space (GB)", "2"},
            {"aa_safe", "Abort if joining would kick off Android Auto (true/false)", "true"},
            {"aa_ssid", "Android Auto Wi-Fi SSID", ""},
            {"link", "Link mode: iface (root: second Wi-Fi interface wlan1 in the chroot, works beside Android Auto), ap (WifiNetworkSpecifier; not while AA is connected) or station (camera joins our hotspot; camera firmware refuses)", "iface"},
            {"iface_name", "link=iface: name of the extra Wi-Fi interface to create", "wlan1"},
            {"iface_freq", "link=iface: scan_freq hint in MHz for the camera AP (empty = scan all)", "5180"},
            {"chroot", "link=iface: Debian chroot path on Android (holds iw, wpa_supplicant, ip)", "/data/local/debian"},
            {"lohs_su", "Fall back to su 'cmd wifi start-lohs' if the public hotspot API fails (true/false)", "true"},
            {"hs_ssid", "Hotspot SSID for su fallback (empty = M2Sync-xxxx generated once)", ""},
            {"hs_pass", "Hotspot passphrase for su fallback (empty = 16 random chars generated once)", ""},
            {"sta_seq", "Station switch sequence: 0 plain, 1 DriveSmarter-style pauses, 2 Wi-Fi off first, 3 both", "1"},
            {"restore_ap", "Set the camera back to AP 5 GHz over BLE afterwards (true/false)", "true"},
            {"scan_subnet", "Test override: scan this /24 prefix (e.g. 127.0.0) instead of the hotspot subnet", ""},
    };
    static final long DEBOUNCE_MS = 5 * 60_000L;

    private Prefs() {}

    static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static boolean isKey(String key) {
        for (String[] s : SETTINGS) if (s[0].equals(key)) return true;
        return false;
    }

    static String get(Context c, String key) {
        for (String[] s : SETTINGS) if (s[0].equals(key)) return sp(c).getString(key, s[2]);
        return null;
    }

    static void set(Context c, String key, String value) {
        sp(c).edit().putString(key, value).apply();
    }

    private static int intOf(Context c, String key, int def) {
        try {
            return Integer.parseInt(get(c, key).trim());
        } catch (RuntimeException e) {
            return def;
        }
    }

    static boolean flag(Context c, String key) {
        return !"false".equalsIgnoreCase(get(c, key).trim());
    }

    /** The Wi-Fi password we set on the camera: the setting, or a random 10-char one generated once. */
    static synchronized String password(Context c) {
        String p = get(c, "password").trim();
        if (p.isEmpty()) {
            String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
            java.security.SecureRandom r = new java.security.SecureRandom();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 10; i++) b.append(chars.charAt(r.nextInt(chars.length())));
            p = b.toString();
            set(c, "password", p);
        }
        return p;
    }

    private static String random(int n) {
        String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        java.security.SecureRandom r = new java.security.SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(chars.charAt(r.nextInt(chars.length())));
        return b.toString();
    }

    /** Hotspot SSID for the su path: the setting, or "M2Sync-" + 4 random chars generated once. */
    static synchronized String hotspotSsid(Context c) {
        String v = get(c, "hs_ssid").trim();
        if (v.isEmpty()) {
            v = "M2Sync-" + random(4);
            set(c, "hs_ssid", v);
        }
        return v;
    }

    /** Hotspot passphrase for the su path: the setting, or 16 random alphanumerics generated once. */
    static synchronized String hotspotPass(Context c) {
        String v = get(c, "hs_pass").trim();
        if (v.length() < 8) {
            v = random(16);
            set(c, "hs_pass", v);
        }
        return v;
    }

    /** "iface" (default, also for unknown values), "ap" or "station". */
    static String linkMode(Context c) {
        String v = get(c, "link").trim().toLowerCase(Locale.ROOT);
        return v.equals("ap") || v.equals("station") ? v : "iface";
    }

    static Config config(Context c) {
        Config cfg = new Config();
        cfg.host = get(c, "host").trim();
        cfg.httpPort = intOf(c, "http_port", 80);
        cfg.days = intOf(c, "days", 7);
        cfg.destRoot = get(c, "dest").trim();
        cfg.keepAlive = flag(c, "keepalive");
        cfg.normalClips = flag(c, "normal");
        cfg.eventBackfill = flag(c, "event_backfill");
        try {
            cfg.maxBytes = (long) (Double.parseDouble(get(c, "max_gb").trim()) * 1073741824.0);
            try { cfg.maxRateBytesPerSec = (long) (Double.parseDouble(get(c, "max_mbps").trim()) * 1048576.0); } catch (RuntimeException e) { cfg.maxRateBytesPerSec = 0; }
        } catch (RuntimeException e) {
            cfg.maxBytes = 0;
        }
        cfg.scanSubnet = get(c, "scan_subnet").trim();
        cfg.minFreeBytes = (long) (intOf(c, "min_free_gb", 2) * 1073741824.0);
        return cfg;
    }

    static boolean testMode(Config cfg) {
        return !cfg.host.startsWith("192.168.42.");
    }

    static boolean matchesTrigger(Context c, String deviceName) {
        if (deviceName == null) return false;
        for (String t : get(c, "triggers").split(",")) {
            t = t.trim();
            if (!t.isEmpty() && t.toLowerCase(Locale.ROOT).equals(deviceName.trim().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    static long lastSuccess(Context c) {
        return sp(c).getLong("last_success", 0);
    }

    static void saveLastRun(Context c, String summary, boolean success) {
        SharedPreferences.Editor e = sp(c).edit().putString("last_run", summary);
        if (success) e.putLong("last_success", System.currentTimeMillis());
        e.apply();
    }

    static String lastRun(Context c) {
        return sp(c).getString("last_run", "(no run yet)");
    }
}
