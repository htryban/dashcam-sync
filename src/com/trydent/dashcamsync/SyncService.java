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
                    ssid = prepareCamera(ssid);
                    if (!probe) launchDriveSmarter();
                    pw = Prefs.password(this);
                }
                linkIface = Prefs.get(this, "iface_name").trim();
                if (linkIface.isEmpty()) linkIface = "wlan1";
                rootLink = new RootLink(log, Prefs.get(this, "chroot"));
                WifiJoiner.logPrimary(this, log, "before link up");
                linkTouched = true; // finally{} always runs helper down from here on
                status("Bringing up " + linkIface + " (root)");
                bringUpIface(rootLink, cfg, ssid, pw, linkIface, Prefs.get(this, "iface_freq").trim());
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
            SyncEngine e = new SyncEngine(cfg, nf, log, this::progress, f ->
                    MediaScannerConnection.scanFile(this, new String[]{f.getPath()}, null, null));
            engine = e;
            if (stopRequest != null) e.stop(stopRequest);
            Summary s = e.run(probe);
            summary = new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new java.util.Date(t0)) + " " + s;
            success = !probe && "complete".equals(s.stopReason);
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
            if (!probe && !linkTest) launchDriveSmarter();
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

    /** Starts Drive Smarter's foreground service (not exported, so via su) once per run, if enabled. */
    private void launchDriveSmarter() {
        if (dsLaunched || !Prefs.flag(this, "drive_smarter")) return;
        dsLaunched = true;
        try {
            Process p = new ProcessBuilder("su", "-c",
                    "am start-foreground-service --user 0 -n " + DS_SERVICE + " -a ACTION_START")
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            String out = new String(p.getInputStream().readAllBytes()).trim().replace('\n', ' ');
            int rc = p.waitFor();
            log.log("Drive Smarter start: " + (rc == 0 && !out.contains("Error") ? "OK" : "FAILED (exit " + rc + ")") + (out.isEmpty() ? "" : " - " + out));
        } catch (Throwable t) {
            log.log("Drive Smarter start failed: " + t);
        }
    }

    static final String DS_SERVICE = "com.cedarelectronics.smartsight/.service.DSForegroundService";

    /** Initial delay, then BLE provisioning (camera AP password, WIFI_MODE -> AP 5 GHz). Returns the SSID to use. */
    private String prepareCamera(String ssid) throws InterruptedException {
        int delay = parseIntSafe(Prefs.get(this, "delay"));
        status("Waiting " + delay + " s for the camera to boot");
        log.log("waiting " + delay + " s before BLE/Wi-Fi");
        for (int i = 0; i < delay && stopRequest == null; i++) Thread.sleep(1000);
        if (stopRequest != null) throw new InterruptedException("stopped: " + stopRequest);
        if (Prefs.flag(this, "ble_provision")) {
            status("Setting camera Wi-Fi password over BLE");
            long tb = System.currentTimeMillis();
            BleProvisioner.Result br = new BleProvisioner(this, log).provision(Prefs.get(this, "cam_ble"), Prefs.password(this), () -> stopRequest != null);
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
