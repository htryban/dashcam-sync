package com.trydent.dashcamsync;

import android.content.Context;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import com.trydent.dashcamsync.core.Logger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Local-only hotspot: public API first, then `su -c cmd wifi start-lohs` with fixed credentials. */
final class Hotspot {
    String ssid, pass, iface, ip, how;

    private final Context ctx;
    private final Logger log;
    private WifiManager.LocalOnlyHotspotReservation reservation;
    private Process suProc;
    private boolean suStarted;
    private Set<String> before = new HashSet<>();

    Hotspot(Context ctx, Logger log) {
        this.ctx = ctx;
        this.log = log;
    }

    private static Set<String> v4Addrs() {
        Set<String> out = new HashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) out.add(ni.getName() + "/" + a.getHostAddress());
                }
            }
        } catch (Exception e) {
            // ignore
        }
        return out;
    }

    /** Starts the hotspot and finds its interface. Throws IllegalStateException on failure. */
    void start(boolean allowSu, BooleanSupplier cancelled) throws InterruptedException {
        before = v4Addrs();
        log.log("hotspot: IPv4 interfaces before start: " + before);
        if (!startApi()) {
            if (!allowSu) throw new IllegalStateException("local-only hotspot API failed and lohs_su is off");
            if (!startSu()) throw new IllegalStateException("could not start a local-only hotspot (API and su both failed)");
        }
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end && !cancelled.getAsBoolean()) {
            if (findIface()) {
                log.log("hotspot: " + how + " up, SSID \"" + ssid + "\" interface " + iface + " ip " + ip);
                return;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("hotspot started but no new IPv4 interface appeared; now: " + v4Addrs());
    }

    private boolean findIface() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String n = ni.getName();
                if (!ni.isUp() || ni.isLoopback() || n.equals("wlan0") || n.startsWith("rmnet") || n.startsWith("ccmni")
                        || n.startsWith("tun") || n.startsWith("dummy") || n.startsWith("v4-")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !before.contains(n + "/" + a.getHostAddress())) {
                        iface = n;
                        ip = a.getHostAddress();
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            log.log("hotspot: interface scan error " + e);
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private boolean startApi() {
        WifiManager wm = ctx.getSystemService(WifiManager.class);
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] err = {null};
        final WifiManager.LocalOnlyHotspotReservation[] res = {null};
        try {
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                    res[0] = r;
                    latch.countDown();
                }

                @Override
                public void onStopped() {
                    log.log("hotspot API: onStopped");
                }

                @Override
                public void onFailed(int reason) {
                    err[0] = "onFailed reason=" + reason + (reason == ERROR_INCOMPATIBLE_MODE ? " (ERROR_INCOMPATIBLE_MODE)"
                            : reason == ERROR_NO_CHANNEL ? " (ERROR_NO_CHANNEL)" : reason == ERROR_TETHERING_DISALLOWED
                            ? " (ERROR_TETHERING_DISALLOWED)" : reason == ERROR_GENERIC ? " (ERROR_GENERIC)" : "");
                    latch.countDown();
                }
            }, new Handler(Looper.getMainLooper()));
            if (!latch.await(15, TimeUnit.SECONDS)) err[0] = "no callback within 15 s";
        } catch (SecurityException e) {
            err[0] = "SecurityException: " + e.getMessage();
        } catch (InterruptedException e) {
            err[0] = "interrupted";
        } catch (RuntimeException e) {
            err[0] = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        if (res[0] == null) {
            log.log("hotspot API startLocalOnlyHotspot failed: " + err[0]);
            return false;
        }
        reservation = res[0];
        SoftApConfiguration c = reservation.getSoftApConfiguration();
        ssid = c.getSsid();
        pass = c.getPassphrase();
        how = "API";
        log.log("hotspot API started: SSID \"" + ssid + "\" security " + c.getSecurityType());
        if (ssid == null || pass == null) {
            log.log("hotspot API: missing ssid/passphrase");
            stop();
            return false;
        }
        return true;
    }

    private boolean startSu() {
        ssid = Prefs.hotspotSsid(ctx);
        pass = Prefs.hotspotPass(ctx);
        how = "su";
        String cmd = "cmd wifi start-lohs " + ssid + " wpa2 " + pass + " -b 5";
        log.log("hotspot su: running: su -c \"cmd wifi start-lohs " + ssid + " wpa2 (hidden) -b 5\"");
        try {
            final Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            suProc = p;
            final CountDownLatch seen = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String l;
                    while ((l = r.readLine()) != null) {
                        log.log("hotspot su out: " + l);
                        if (l.contains("Lohs onStarted") || l.contains("SAP is enabled")) seen.countDown();
                    }
                } catch (Exception ignored) {
                }
            }, "lohs-out");
            t.setDaemon(true);
            t.start();
            Thread te = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
                    String l;
                    while ((l = r.readLine()) != null) log.log("hotspot su err: " + l);
                } catch (Exception ignored) {
                }
            }, "lohs-err");
            te.setDaemon(true);
            te.start();
            boolean ok = seen.await(15, TimeUnit.SECONDS);
            boolean alive = p.isAlive();
            log.log("hotspot su: marker " + (ok ? "seen" : "NOT seen") + ", process " + (alive ? "still running (left running)" : "exited rc=" + p.exitValue()));
            // In testing the command exits rc=0 by itself and the hotspot stays up; the interface check decides.
            suStarted = true;
            return ok || !alive && p.exitValue() == 0;
        } catch (Exception e) {
            log.log("hotspot su failed: " + e);
            return false;
        }
    }

    void stop() {
        if (reservation != null) {
            try {
                reservation.close();
                log.log("hotspot: API reservation closed");
            } catch (RuntimeException e) {
                log.log("hotspot: reservation close error " + e);
            }
            reservation = null;
        }
        if (suStarted || suProc != null) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "cmd wifi stop-lohs"});
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String l;
                while ((l = r.readLine()) != null) log.log("hotspot stop out: " + l);
                p.waitFor(10, TimeUnit.SECONDS);
                log.log("hotspot: stop-lohs done");
            } catch (Exception e) {
                log.log("hotspot: stop-lohs failed " + e);
            }
            if (suProc != null && suProc.isAlive()) suProc.destroy();
            suProc = null;
            suStarted = false;
        }
    }
}
