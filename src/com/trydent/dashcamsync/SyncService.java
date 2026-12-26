package com.trydent.dashcamsync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaScannerConnection;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.os.PowerManager;

import com.trydent.dashcamsync.core.Config;
import com.trydent.dashcamsync.core.M2Link;
import com.trydent.dashcamsync.core.NetFactory;
import com.trydent.dashcamsync.core.NovatekClient;
import com.trydent.dashcamsync.core.RootLink;
import com.trydent.dashcamsync.core.PlainNetFactory;
import com.trydent.dashcamsync.core.Summary;
import com.trydent.dashcamsync.core.SubnetScanner;
import com.trydent.dashcamsync.core.SyncEngine;

import java.util.Locale;

/** Foreground (dataSync) service: joins the camera Wi-Fi, runs one SyncEngine pass, tears everything down. */
public class SyncService extends Service {
    static final String ACTION_START = "com.trydent.dashcamsync.START";
    static final String ACTION_STOP = "com.trydent.dashcamsync.STOP";
    static final String EXTRA_PROBE = "probe";
    static final String EXTRA_WHY = "why";
    static final String EXTRA_LINKTEST = "linktest";
    private static final String CHANNEL = "sync";
    private static final int NOTIF_ID = 1;

    static volatile SyncService instance;
    static volatile boolean running;

    private volatile SyncEngine engine;
    private volatile String stopRequest;
    private volatile boolean linkTouched;

    /** Ends a LINKTEST run through the normal finally/summary path. */
    private static final class LinkTestDone extends Exception {
        LinkTestDone(String m) { super(m); }
    }
    private AppLog log;
    private NotificationManager nm;
    private long lastNotif;

    /** Starts a run from any context; logs (rather than throws) if the OS refuses the foreground start. */
    static void start(Context ctx, boolean probe, String why) {
        AppLog log = AppLog.get(ctx);
        Intent i = new Intent(ctx, SyncService.class).setAction(ACTION_START).putExtra(EXTRA_PROBE, probe).putExtra(EXTRA_WHY, why);
        try {
            ctx.startForegroundService(i);
        } catch (RuntimeException e) {
            log.log("startForegroundService refused: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** Debug: helper up -> msg_id=1 -> helper down with the stored password; no BLE, no sync. */
    static void startLinkTest(Context ctx) {
        AppLog log = AppLog.get(ctx);
        Intent i = new Intent(ctx, SyncService.class).setAction(ACTION_START).putExtra(EXTRA_PROBE, true)
                .putExtra(EXTRA_WHY, "LINKTEST").putExtra(EXTRA_LINKTEST, true);
        try {
            ctx.startForegroundService(i);
        } catch (RuntimeException e) {
            log.log("startForegroundService refused: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    static void stopFromOutside(Context ctx, String reason) {
        SyncService s = instance;
        if (s == null) {
            AppLog.get(ctx).log("stop ignored: no sync running (" + reason + ")");
            return;
        }
        s.requestStop(reason);
    }

    void requestStop(String reason) {
        if (stopRequest == null) stopRequest = reason;
        SyncEngine e = engine;
        if (e != null) e.stop(reason);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        log = AppLog.get(this);
        nm = getSystemService(NotificationManager.class);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            if (running) requestStop("user stop");
            else stopSelf();
            return START_NOT_STICKY;
        }
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Dashcam sync", NotificationManager.IMPORTANCE_LOW));
        try {
            startForeground(NOTIF_ID, notif("Starting...", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } catch (RuntimeException e) {
            log.log("startForeground failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) {
            log.log("start ignored: sync already running");
            return START_NOT_STICKY;
        }
        running = true;
        instance = this;
        stopRequest = null;
        final boolean probe = intent != null && intent.getBooleanExtra(EXTRA_PROBE, false);
        final String why = intent != null ? intent.getStringExtra(EXTRA_WHY) : null;
        final boolean linkTest = intent != null && intent.getBooleanExtra(EXTRA_LINKTEST, false);
        Thread t = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            work(probe, why, linkTest);
        }, "dashcam-sync");
        t.start();
        return START_NOT_STICKY;
    }

    private Notification notif(String text, String sub) {
        Intent stop = new Intent(this, SyncService.class).setAction(ACTION_STOP);
        Notification.Action stopAction = new Notification.Action.Builder(null, "Stop",
                PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build();
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Dashcam sync")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(stopAction)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
        if (sub != null) b.setStyle(new Notification.BigTextStyle().bigText(text + "\n" + sub));
        return b.build();
    }

    private void status(String text) {
        nm.notify(NOTIF_ID, notif(text, null));
    }

    private void work(boolean probe, String why, boolean linkTest) {
        long t0 = System.currentTimeMillis();
        dsLaunched = false;
        log.log("=== " + (linkTest ? "LINKTEST" : probe ? "PROBE" : "SYNC") + " triggered by " + why + " at " + new java.util.Date(t0));
        PowerManager.WakeLock wl = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dashcamsync:run");
        WifiManager.WifiLock wfl = getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dashcamsync:wifi");
        wl.acquire(6 * 3600_000L);
        wfl.acquire();
        WifiJoiner joiner = null;
        Hotspot hs = null;
        boolean stationSwitched = false;
        RootLink rootLink = null;
        String linkIface = null;
        String summary;
        boolean success = false;
        boolean linkTestOk = false;
        try {
            Config cfg = Prefs.config(this);
            MediaHide.apply(this);
            final boolean scanClips = !MediaHide.enabled(this);
            NetFactory nf;
            if (Prefs.testMode(cfg)) {
                log.log("test mode (host " + cfg.host + "): skipping Wi-Fi request, using the default network");
                nf = new PlainNetFactory();
            } else if (linkTest || "iface".equals(Prefs.linkMode(this))) {
                String ssid = Prefs.get(this, "ssid").trim();
                String pw;
                if (linkTest) {
                    pw = Prefs.get(this, "password").trim();
                    if (pw.isEmpty()) throw new IllegalStateException("LINKTEST needs the stored password setting (run a normal sync once or SET password)");
                } else {
                    band24 = "2.4".equals(Prefs.get(this, "cam_band").trim());
                    ssid = prepareCamera(ssid);
                    if (!probe && stopRequest == null) {
                        if (DriveSmarter.enabled(this) && DriveSmarter.knowsCamera(log, Prefs.get(this, "cam_ble"), Prefs.get(this, "chroot")))
                            log.log("Drive Smarter still has this camera registered (it would connect to it and stop the camera's file server): starting it after the sync instead");
                        else launchDriveSmarter();
                    }
                    pw = Prefs.password(this);
                }
                linkIface = Prefs.get(this, "iface_name").trim();
                if (linkIface.isEmpty()) linkIface = "wlan1";
                rootLink = new RootLink(log, Prefs.get(this, "chroot"));
                WifiJoiner.logPrimary(this, log, "before link up");
                linkTouched = true; // finally{} always runs helper down from here on
                status("Bringing up " + linkIface + " (root)");
                try {
                    bringUpIface(rootLink, cfg, ssid, pw, linkIface, linkFreq());
                } catch (IllegalStateException e) {
                    if (!band24 || linkTest || stopRequest != null || RootLink.SU_DENIED.equals(e.getMessage())) throw e;
                    // 2.4 GHz didn't work: put the camera back on 5 GHz and carry on, so the drive still syncs.
                    log.log("cam_band=2.4 link failed (" + e.getMessage() + "); falling back to 5 GHz for this run");
                    try { rootLink.down(linkIface); } catch (RuntimeException ignored) {}
                    band24 = false;
                    BleProvisioner.Result br = new BleProvisioner(this, log).provision(Prefs.get(this, "cam_ble"), pw, null, 1, () -> stopRequest != null);
                    if (br != null) camMode = br.mode;
                    if (stopRequest != null) throw new InterruptedException("stopped: " + stopRequest);
                    bringUpIface(rootLink, cfg, ssid, pw, linkIface, linkFreq());
                }
                nf = new PlainNetFactory();
                if (linkTest) {
                    log.log("LINKTEST: camera reachable via " + linkIface + " OK");
                    linkTestOk = true;
                }
            } else if ("station".equals(Prefs.linkMode(this))) {
                int delay = 15;
                try { delay = Integer.parseInt(Prefs.get(this, "delay").trim()); } catch (RuntimeException ignored) {}
                status("Waiting " + delay + " s for the camera to boot");
                log.log("link=station; waiting " + delay + " s before hotspot/BLE");
                for (int i = 0; i < delay && stopRequest == null; i++) Thread.sleep(1000);
                if (stopRequest != null) throw new InterruptedException("stopped: " + stopRequest);
                status("Starting hotspot");
                hs = new Hotspot(this, log);
                hs.start(Prefs.flag(this, "lohs_su"), () -> stopRequest != null);
                if (stopRequest != null) throw new InterruptedException("stopped: " + stopRequest);
                status("Telling the camera to join the hotspot");
                stationSwitched = true; // restore AP mode afterwards even if this fails half way
                long tb = System.currentTimeMillis();
                boolean ok = new BleProvisioner(this, log, parseIntSafe(Prefs.get(this, "sta_seq"))).provisionStation(Prefs.get(this, "cam_ble"), hs.ssid, hs.pass, 40_000,
                        () -> stopRequest != null);
                log.log(String.format(Locale.US, "BLE station provisioning %s after %.1f s", ok ? "OK" : "FAILED", (System.currentTimeMillis() - tb) / 1000.0));
                if (!ok) throw new IllegalStateException("could not set the camera to station mode over BLE");
                String prefix = cfg.scanSubnet.isEmpty() ? SubnetScanner.prefixOf(hs.ip) : cfg.scanSubnet;
                log.log("scanning " + prefix + ".0/24 (own IP " + hs.ip + " on " + hs.iface + ")");
                status("Looking for the camera on " + prefix + ".x");
                String found = new SubnetScanner(log, 32, 300).find(prefix, cfg.httpPort, java.util.Collections.singleton(hs.ip), 60_000, 5_000, () -> stopRequest != null);
                if (found == null) throw new IllegalStateException(stopRequest != null ? "stopped: " + stopRequest : "camera not found on the hotspot subnet");
                log.log("camera found at " + found);
                cfg.host = found;
                nf = new PlainNetFactory();
            } else {
                String ssid = prepareCamera(Prefs.get(this, "ssid").trim());
                java.util.Set<String> aaIfaces = Prefs.flag(this, "aa_safe")
                        ? WifiJoiner.aaInterfaces(this, log, Prefs.get(this, "aa_ssid").trim()) : java.util.Collections.<String>emptySet();
                status("Joining " + ssid);
                joiner = new WifiJoiner(this, log, () -> requestStop("network lost"));
                long tw = System.currentTimeMillis();
                Network net = joiner.join(ssid, Prefs.password(this), 4 * 60_000L, () -> stopRequest != null);
                if (net == null) throw new IllegalStateException(stopRequest != null ? "stopped: " + stopRequest : joiner.failReason != null ? joiner.failReason : "camera Wi-Fi not available after 4 min");
                log.log(String.format(Locale.US, "Wi-Fi available after %.1f s", (System.currentTimeMillis() - tw) / 1000.0));
                if (!aaIfaces.isEmpty() && aaIfaces.contains(joiner.iface)) {
                    joiner.release();
                    log.log("would disrupt Android Auto: camera network came up on " + joiner.iface + ", the same interface as Android Auto's Wi-Fi " + aaIfaces + ". Released the request.");
                    throw new IllegalStateException("would disrupt Android Auto (camera on " + joiner.iface + ")");
                }
                nf = new NetworkNetFactory(net);
            }
            if (linkTest) {
                summary = "LINKTEST " + (linkTestOk ? "OK" : "FAILED");
                success = false;
                throw new LinkTestDone(summary);
            }
            status(probe ? "Probing camera" : "Connecting to camera");
            SyncEngine e = new SyncEngine(cfg, nf, log, this::progress, f -> {
                if (scanClips) MediaScannerConnection.scanFile(this, new String[]{f.getPath()}, null, null);
            });
            engine = e;
            if (stopRequest != null) e.stop(stopRequest);
            Summary s = e.run(probe);
            summary = new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new java.util.Date(t0)) + " " + s;
            success = !probe && ("complete".equals(s.stopReason) || (s.caughtUp && (s.stopReason.startsWith("bt disconnect") || s.stopReason.equals(com.trydent.dashcamsync.core.SyncEngine.CAMERA_OFF))));
            if (success && s.failed == 0 && cfg.eventBackfill) {
                Prefs.set(this, "event_backfill", "false");
                log.log("event backfill complete: from now on events follow the " + cfg.days + "-day window");
            }
            if (!probe && cfg.cleanup && s.futureLeft == 0) {
                Prefs.set(this, "camera_cleanup", "false");
                log.log("camera_cleanup done: nothing future-dated or older than " + cfg.cleanupDays + " days left on the camera; switched off");
            }
        } catch (LinkTestDone e) {
            summary = e.getMessage();
        } catch (InterruptedException e) {
            summary = "stopped before connecting: " + e.getMessage();
        } catch (Throwable e) {
            log.log("sync aborted: " + e);
            summary = new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new java.util.Date(t0)) + " failed: " + e.getMessage();
        } finally {
            if (rootLink != null && linkTouched) {
                try {
                    status("Tearing down " + linkIface);
                    RootLink.Result dr = rootLink.down(linkIface);
                    log.log("link down: " + (dr.last != null && dr.last.kind == M2Link.Kind.DOWN ? "OK" : "FAILED (" + dr.failure() + ")"));
                } catch (Throwable t) {
                    log.log("link down failed: " + t);
                }
                linkTouched = false;
                WifiJoiner.logPrimary(this, log, "after link down");
            }
            if (joiner != null) joiner.release();
            if (stationSwitched && Prefs.flag(this, "restore_ap")) {
                try {
                    status("Restoring camera AP mode");
                    boolean r = new BleProvisioner(this, log).setWifiMode(Prefs.get(this, "cam_ble"), 1, () -> false);
                    log.log("restore camera to AP 5 GHz over BLE: " + (r ? "OK" : "FAILED"));
                } catch (Throwable t) {
                    log.log("restore AP failed: " + t);
                }
            }
            if (hs != null) {
                try { hs.stop(); } catch (Throwable t) { log.log("hotspot stop failed: " + t); }
            }
            if (!probe && !linkTest && stopRequest == null) launchDriveSmarter(); // not after a BT-disconnect stop
            if (wfl.isHeld()) wfl.release();
            if (wl.isHeld()) wl.release();
        }
        log.log("=== finished in " + (System.currentTimeMillis() - t0) / 1000 + " s: " + summary);
        Prefs.saveLastRun(this, summary, success);
        engine = null;
        running = false;
        instance = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private boolean dsLaunched;

    /** Starts Drive Smarter's background service once per run, if enabled. */
    private void launchDriveSmarter() {
        if (dsLaunched || !DriveSmarter.enabled(this)) return;
        dsLaunched = true;
        DriveSmarter.start(log);
    }

    /** Initial delay, then BLE provisioning (camera AP password, WIFI_MODE -> AP 5 GHz). Returns the SSID to use. */
    /** camera_tz: phone (the phone's zone and current DST), off, or a GMT offset such as -6:00 (DST then follows the phone). */
    private BleProvisioner.Clock wantedClock() {
        String v = Prefs.get(this, "camera_tz").trim();
        if (v.isEmpty() || v.equalsIgnoreCase("off") || v.equalsIgnoreCase("false")) return null;
        java.util.TimeZone tz = java.util.TimeZone.getDefault();
        int mins = tz.getRawOffset() / 60_000;
        if (!v.equalsIgnoreCase("phone")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([+-]?)(\\d{1,2})(?::(\\d{2}))?$").matcher(v);
            if (!m.matches()) {
                log.log("camera_tz \"" + v + "\" not understood (phone, off or e.g. -6:00); camera clock left as is");
                return null;
            }
            mins = (Integer.parseInt(m.group(2)) * 60 + (m.group(3) == null ? 0 : Integer.parseInt(m.group(3)))) * ("-".equals(m.group(1)) ? -1 : 1);
        }
        int code = com.trydent.dashcamsync.core.CamSettings.zoneCode(mins);
        if (code < 0) {
            log.log("camera_tz: the camera has no zone for GMT" + mins / 60.0 + " h; camera clock left as is");
            return null;
        }
        BleProvisioner.Clock c = new BleProvisioner.Clock();
        c.zone = code;
        c.dst = tz.inDaylightTime(new java.util.Date());
        c.applied = Prefs.sp(this).getString("camera_clock_applied", "");
        log.log(String.format(Locale.US, "camera clock wanted: GMT%+.1f h (zone %02X), daylight saving %s (phone %s)", mins / 60.0, code, c.dst ? "on" : "off", tz.getID()));
        return c;
    }

    /** cam_band=2.4 for this run (cleared for the rest of the run after a fallback to 5 GHz). */
    private boolean band24;
    /** WIFI_MODE the camera reported over BLE this run (-1 unknown). */
    private int camMode = -1;

    /** scan_freq hint: iface_freq on 5 GHz, any channel on 2.4 GHz (the camera picks its own 2.4 GHz channel). */
    private String linkFreq() {
        return band24 ? "" : Prefs.get(this, "iface_freq").trim();
    }

    /** Logs the camera link and Android Auto frequencies so slow runs can be matched to channel clashes. */
    @SuppressWarnings("deprecation")
    private void logBands(RootLink.Result ur) {
        int cam = -1, aa = -1;
        try { cam = Integer.parseInt(ur.last.kv.get("freq")); } catch (RuntimeException ignored) {}
        try { aa = getSystemService(android.net.wifi.WifiManager.class).getConnectionInfo().getFrequency(); } catch (RuntimeException ignored) {}
        String how;
        if (cam <= 0 || aa <= 0) how = "unknown";
        else if (cam == aa) how = "same channel";
        else if ((cam < 3000) != (aa < 3000)) how = "different bands: separate radios (DBS)";
        else how = "different channels on one band: the radio time-shares, expect about half speed";
        log.log("BANDS: camera " + cam + " MHz, Android Auto " + aa + " MHz -> " + how);
        if (band24 && cam >= 5000) log.log("BANDS: cam_band=2.4 but the camera is on " + cam + " MHz (WIFI_MODE " + camMode + "): firmware ignored the 2.4 GHz mode");
    }

    private String prepareCamera(String ssid) throws InterruptedException {
        int delay = parseIntSafe(Prefs.get(this, "delay"));
        status("Waiting " + delay + " s for the camera to boot");
        log.log("waiting " + delay + " s before BLE/Wi-Fi");
        for (int i = 0; i < delay && stopRequest == null; i++) Thread.sleep(1000);
        if (stopRequest != null) throw new InterruptedException("stopped: " + stopRequest);
        if (Prefs.flag(this, "ble_provision")) {
            status("Setting camera Wi-Fi password over BLE");
            long tb = System.currentTimeMillis();
            BleProvisioner.Clock clock = wantedClock();
            int want = band24 ? 2 : 1;
            log.log("camera band wanted: " + (band24 ? "2.4 GHz (WIFI_MODE 2)" : "5 GHz (WIFI_MODE 1)"));
            BleProvisioner.Result br = new BleProvisioner(this, log).provision(Prefs.get(this, "cam_ble"), Prefs.password(this), clock, want, () -> stopRequest != null);
            if (br != null) camMode = br.mode;
            if (br != null && br.clockApplied != null) Prefs.sp(this).edit().putString("camera_clock_applied", br.clockApplied).apply();
            log.log(String.format(Locale.US, "BLE provisioning %s after %.1f s", br != null && br.passwordWritten ? "OK" : "did not complete; continuing to the Wi-Fi join anyway",
                    (System.currentTimeMillis() - tb) / 1000.0));
            if (br != null && br.ssid != null) ssid = br.ssid;
        }
        if (stopRequest != null) throw new InterruptedException("stopped: " + stopRequest);
        return ssid;
    }

    /** link=iface: install + run the root helper, then wait (30 s total) for msg_id=1 over the new interface. */
    private void bringUpIface(RootLink rl, Config cfg, String ssid, String pw, String iface, String freq) throws InterruptedException {
        long t0 = System.currentTimeMillis();
        log.log("link=iface: su -c \"" + rl.commandFor("up '" + ssid + "' '" + iface + "' '" + freq + "' auto " + RootLink.TABLE + " " + RootLink.PREF)
                + "\" (password on stdin)");
        RootLink.Result ir = rl.install();
        if (ir.suFailed || ir.exit != 0) throw new IllegalStateException(ir.suFailed ? RootLink.SU_DENIED : "could not install the helper script (su exit " + ir.exit + ")");
        RootLink.Result ur = rl.up(ssid, pw, iface, freq, 45_000);
        if (!ur.ok()) throw new IllegalStateException("link up failed: " + ur.failure());
        log.log(String.format(Locale.US, "helper up OK after %.1f s: %s", (System.currentTimeMillis() - t0) / 1000.0, ur.last));
        logBands(ur);
        Config probe = new Config();
        probe.host = cfg.host;
        probe.httpPort = cfg.httpPort;
        probe.connectTimeoutMs = 3000;
        probe.readTimeoutMs = 5000;
        NovatekClient nc = new NovatekClient(probe, new PlainNetFactory(), log);
        long deadline = Math.max(System.currentTimeMillis() + 8000, t0 + 30_000);
        while (stopRequest == null) {
            if (nc.info() != null) {
                log.log(String.format(Locale.US, "camera reachable (msg_id=1) %.1f s after link start", (System.currentTimeMillis() - t0) / 1000.0));
                return;
            }
            if (System.currentTimeMillis() >= deadline) break;
            Thread.sleep(1000);
        }
        if (stopRequest != null) throw new InterruptedException("stopped: " + stopRequest);
        throw new IllegalStateException("camera did not answer msg_id=1 on " + cfg.host + " via " + iface + " within 30 s");
    }

    private void progress(int idx, int total, long done, long totalBytes, double bps, String name) {
        long now = System.currentTimeMillis();
        if (now - lastNotif < 900) return;
        lastNotif = now;
        String line = String.format(Locale.US, "Clip %d/%d · %.1f/%.1f GB · %.1f MB/s", idx, total,
                done / 1073741824.0, totalBytes / 1073741824.0, bps / 1048576.0);
        nm.notify(NOTIF_ID, notif(line, name));
    }

    @Override
    public void onDestroy() {
        if (running) requestStop("service destroyed");
    }

    private static int parseIntSafe(String v) {
        try { return Integer.parseInt(v.trim()); } catch (RuntimeException e) { return 0; }
    }
}
