package com.trydent.dashcamsync.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Finds the camera on a /24 (the phone's hotspot subnet): parallel short TCP connects to the HTTP port, then
 * GET /?custom=1&msg_id=1 to confirm it is the Novatek camera. No Android dependencies.
 */
public final class SubnetScanner {
    private final Logger log;
    private final int threads;
    private final int connectMs;
    private final AtomicBoolean unreachableLogged = new AtomicBoolean();

    public SubnetScanner(Logger log, int threads, int connectMs) {
        this.log = log;
        this.threads = threads;
        this.connectMs = connectMs;
    }

    /** First three octets of an IPv4 address ("192.168.43"), or null. */
    public static String prefixOf(String ip) {
        int i = ip == null ? -1 : ip.lastIndexOf('.');
        return i < 0 ? null : ip.substring(0, i);
    }

    /** One pass over prefix.1 .. prefix.254. Returns the confirmed camera IP or null. */
    public String scanOnce(String prefix, int port, Collection<String> skip, BooleanSupplier cancelled) {
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        List<Future<String>> fs = new ArrayList<>();
        try {
            for (int i = 1; i <= 254; i++) {
                final String ip = prefix + "." + i;
                if (skip != null && skip.contains(ip)) continue;
                fs.add(ex.submit(() -> cancelled.getAsBoolean() ? null : probe(ip, port)));
            }
            String found = null;
            for (Future<String> f : fs) {
                try {
                    String r = f.get();
                    if (r != null && found == null) found = r;
                } catch (Exception ignored) {
                }
            }
            return found;
        } finally {
            ex.shutdownNow();
            try { ex.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        }
    }

    /** Repeats scanOnce every intervalMs for up to totalMs. */
    public String find(String prefix, int port, Collection<String> skip, long totalMs, long intervalMs, BooleanSupplier cancelled) {
        long start = System.currentTimeMillis();
        int pass = 0;
        while (!cancelled.getAsBoolean()) {
            pass++;
            long t = System.currentTimeMillis();
            String ip = scanOnce(prefix, port, skip, cancelled);
            log.log("subnet scan #" + pass + " of " + prefix + ".0/24 port " + port + ": " + (ip == null ? "no camera" : ip)
                    + " (" + (System.currentTimeMillis() - t) + " ms)");
            if (ip != null) return ip;
            long wait = intervalMs - (System.currentTimeMillis() - t);
            if (System.currentTimeMillis() - start + Math.max(wait, 0) >= totalMs) return null;
            try {
                if (wait > 0) Thread.sleep(wait);
            } catch (InterruptedException e) {
                return null;
            }
        }
        return null;
    }

    private String probe(String ip, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), connectMs);
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if ((m.contains("ENETUNREACH") || m.contains("unreachable")) && unreachableLogged.compareAndSet(false, true)) {
                log.log("subnet scan: connect to " + ip + ":" + port + " failed with ENETUNREACH (" + m + "): this process has no route to the hotspot subnet");
            }
            return null;
        }
        log.log("subnet scan: " + ip + ":" + port + " accepts TCP, checking /?custom=1&msg_id=1");
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://" + ip + ":" + port + "/?custom=1&msg_id=1").openConnection();
            try {
                c.setConnectTimeout(2000);
                c.setReadTimeout(3000);
                c.setInstanceFollowRedirects(false);
                if (c.getResponseCode() != 200) return null;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] b = new byte[4096];
                    int n;
                    while (out.size() < 16384 && (n = in.read(b)) > 0) out.write(b, 0, n);
                }
                String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
                boolean ok = body.contains("fw_ver") || body.contains("\"model\"") || body.contains("\"brand\"");
                log.log("subnet scan: " + ip + " info " + (ok ? "matches the camera: " : "does not look like the camera: ") + body.replaceAll("\\s+", " "));
                return ok ? ip : null;
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            log.log("subnet scan: " + ip + " HTTP check failed: " + e);
            return null;
        }
    }
}
