package com.trydent.dashcamsync;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;

import com.trydent.dashcamsync.core.Logger;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Joins the camera's Wi-Fi with WifiNetworkSpecifier (local-only, no internet) and keeps the request alive. */
final class WifiJoiner {
    private final ConnectivityManager cm;
    private final Logger log;
    private ConnectivityManager.NetworkCallback callback;
    private volatile Network network;
    private final Context ctx;
    /** Interface the camera network got (e.g. wlan0 = primary STA, wlan1 = secondary). */
    volatile String iface;
    private final Runnable onLost;
    /** Set when join() gives up for a reason worth reporting. */
    volatile String failReason;
    private volatile long unavailAt;

    WifiJoiner(Context ctx, Logger log, Runnable onLost) {
        this.ctx = ctx;
        this.cm = ctx.getSystemService(ConnectivityManager.class);
        this.log = log;
        this.onLost = onLost;
    }

    /** Retries 30 s requests until totalMs has passed. Returns null if never joined or cancelled. */
    Network join(String ssid, String pass, long totalMs, BooleanSupplier cancelled) {
        long start = System.currentTimeMillis();
        int attempt = 0, instant = 0;
        failReason = null;
        while (!cancelled.getAsBoolean() && System.currentTimeMillis() - start < totalMs) {
            attempt++;
            final long reqAt = System.currentTimeMillis();
            unavailAt = 0;
            log.log("Wi-Fi request #" + attempt + " for \"" + ssid + "\" (timeout 30 s)");
            final CountDownLatch latch = new CountDownLatch(1);
            WifiNetworkSpecifier.Builder sb = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (pass != null && !pass.isEmpty()) sb.setWpa2Passphrase(pass);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(sb.build())
                    .build();
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network n) {
                    log.log("Wi-Fi onAvailable " + n);
                    network = n;
                    latch.countDown();
                }

                @Override
                public void onUnavailable() {
                    unavailAt = System.currentTimeMillis();
                    log.log("Wi-Fi onUnavailable (request timed out, rejected or user declined)");
                    latch.countDown();
                }

                @Override
                public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                    if (caps.getTransportInfo() instanceof WifiInfo) {
                        WifiInfo wi = (WifiInfo) caps.getTransportInfo();
                        log.log("Wi-Fi link: " + wi.getFrequency() + " MHz, tx " + wi.getLinkSpeed() + " Mbps, rx " + wi.getRxLinkSpeedMbps()
                                + " Mbps, rssi " + wi.getRssi());
                    }
                }

                @Override
                public void onLinkPropertiesChanged(Network n, LinkProperties lp) {
                    iface = lp.getInterfaceName();
                    log.log("Wi-Fi interface " + iface + " addrs " + lp.getLinkAddresses());
                }

                @Override
                public void onLost(Network n) {
                    log.log("Wi-Fi onLost " + n);
                    if (n.equals(network)) onLost.run();
                }
            };
            callback = cb;
            try {
                cm.requestNetwork(req, cb, 30_000);
            } catch (RuntimeException e) {
                log.log("requestNetwork threw " + e);
                callback = null;
                return null;
            }
            try {
                long end = System.currentTimeMillis() + 32_000;
                while (!cancelled.getAsBoolean() && System.currentTimeMillis() < end) {
                    if (latch.await(1, TimeUnit.SECONDS)) break;
                }
            } catch (InterruptedException e) {
                release();
                return null;
            }
            if (network != null) {
                if (iface == null) {
                    LinkProperties lp = cm.getLinkProperties(network);
                    if (lp != null) iface = lp.getInterfaceName();
                }
                log.log("camera network on interface " + iface);
                return network;
            }
            release();
            long ua = unavailAt;
            if (ua != 0 && ua - reqAt < 2000) {
                if (++instant >= 3) {
                    failReason = "Wi-Fi request rejected (another app holds the Wi-Fi connection, e.g. Android Auto)";
                    log.log(failReason);
                    return null;
                }
            } else {
                instant = 0;
            }
            // backoff: at least 10 s between request starts
            long wait = 10_000 - (System.currentTimeMillis() - reqAt);
            while (wait > 0 && !cancelled.getAsBoolean()) {
                try {
                    Thread.sleep(Math.min(wait, 500));
                } catch (InterruptedException e) {
                    return null;
                }
                wait = 10_000 - (System.currentTimeMillis() - reqAt);
            }
        }
        return null;
    }

    /**
     * Interfaces that Android Auto's Wi-Fi is on right now: every Wi-Fi network lacking INTERNET, plus (when the
     * primary Wi-Fi SSID equals aaSsid) all Wi-Fi networks. Take this BEFORE requesting the camera network.
     */
    @SuppressWarnings("deprecation")
    static Set<String> aaInterfaces(Context ctx, Logger log, String aaSsid) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        boolean aaPrimary = false;
        try {
            String cur = ctx.getSystemService(WifiManager.class).getConnectionInfo().getSSID();
            log.log("primary Wi-Fi SSID: " + cur);
            aaPrimary = cur != null && cur.replace("\"", "").equals(aaSsid);
        } catch (RuntimeException e) {
            log.log("could not read primary SSID: " + e);
        }
        Set<String> out = new HashSet<>();
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (c == null || lp == null || !c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            boolean noInet = !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            log.log("existing Wi-Fi network " + n + " iface " + lp.getInterfaceName() + " internet=" + !noInet);
            if (aaPrimary || noInet) out.add(lp.getInterfaceName());
        }
        return out;
    }

    /** Logs the primary Wi-Fi SSID / frequency / BSSID (to confirm wlan0 stayed on the car). */
    @SuppressWarnings("deprecation")
    static void logPrimary(Context ctx, Logger log, String when) {
        try {
            WifiInfo wi = ctx.getSystemService(WifiManager.class).getConnectionInfo();
            log.log("primary Wi-Fi (" + when + "): SSID " + wi.getSSID() + ", " + wi.getFrequency() + " MHz, BSSID " + wi.getBSSID()
                    + ", rssi " + wi.getRssi());
        } catch (RuntimeException e) {
            log.log("primary Wi-Fi (" + when + "): unreadable: " + e);
        }
    }

    void release() {
        ConnectivityManager.NetworkCallback cb = callback;
        callback = null;
        network = null;
        if (cb != null) {
            try {
                cm.unregisterNetworkCallback(cb);
            } catch (RuntimeException ignored) {
            }
        }
    }
}
