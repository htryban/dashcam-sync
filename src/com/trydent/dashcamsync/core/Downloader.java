package com.trydent.dashcamsync.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Plain HTTP GET with Range resume into a .part file, then rename. */
public final class Downloader {
    public interface Counter {
        /** Bytes already present from a previous attempt (.part). */
        void resumed(long n);

        void add(long n);
    }

    private static final Pattern CR = Pattern.compile("bytes\\s+(?:\\d+-\\d+|\\*)/(\\d+)");

    private final Config cfg;
    private final NetFactory net;
    private final Logger log;
    private volatile HttpURLConnection current;
    private volatile boolean aborted;
    /** Set by pause(): the running fetch throws PausedException once; the .part is kept for a resume. */
    private volatile boolean pauseReq;

    public static final class PausedException extends IOException {
        PausedException() { super("paused for a recording checkpoint"); }
    }

    /**
     * Size of a camera file from a 1-byte range request (works in recording mode, where msg_id=10 answers 404).
     * Returns -1 if the file isn't there (404) or the size can't be read.
     */
    /** probeSize result when the camera did not answer at all (vs -1: it answered, no such file). */
    public static final long UNREACHABLE = -2;

    /** Total size of path via a 1-byte range GET: -1 if the camera says it is not there, UNREACHABLE if it does not answer. */
    public long probeSize(String path) {
        try {
            URL url = new URL("http://" + cfg.host + ":" + cfg.httpPort + enc(path));
            HttpURLConnection c = net.openHttp(url);
            try {
                c.setConnectTimeout(Math.min(cfg.connectTimeoutMs, 5000));
                c.setReadTimeout(Math.min(cfg.readTimeoutMs, 8000));
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("Range", "bytes=0-0");
                int code = c.getResponseCode();
                long n = -1;
                if (code == 206) {
                    Matcher m = CR.matcher(String.valueOf(c.getHeaderField("Content-Range")));
                    if (m.find()) n = Long.parseLong(m.group(1));
                } else if (code == 200) {
                    n = c.getContentLengthLong();
                }
                log.log("size probe " + path + " -> " + code + (n >= 0 ? " " + n + " B" : ""));
                return n;
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            log.log("size probe " + path + " failed: " + e.getMessage());
            return UNREACHABLE;
        }
    }

    /** Interrupts the current fetch (if any) so it can be resumed later from its .part. */
    public void pause() {
        pauseReq = true;
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }
    private final byte[] buf = new byte[1 << 20];

    public Downloader(Config cfg, NetFactory net, Logger log) {
        this.cfg = cfg;
        this.net = net;
        this.log = log;
    }

    public void abort() {
        aborted = true;
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    static String enc(String path) throws IOException {
        StringBuilder b = new StringBuilder();
        for (String seg : path.split("/")) {
            if (seg.isEmpty()) continue;
            b.append('/').append(URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
        }
        return b.toString();
    }

    /**
     * Downloads path into dest. expected is the size from msg_id=10 (or -1). The .part is kept on failure.
     * Returns the final size.
     */
    public long fetch(String path, File dest, long expected, long time, Counter counter) throws IOException {
        pauseReq = false;
        try {
            return fetch0(path, dest, expected, time, counter);
        } catch (PausedException x) {
            throw x;
        } catch (IOException x) {
            if (pauseReq) { pauseReq = false; throw new PausedException(); }
            throw x;
        } catch (RuntimeException x) {
            // pause()/abort() disconnect from another thread; while the request is still opening, HttpURLConnection can
            // fail with an unchecked exception (seen: NullPointerException) instead of an IOException.
            if (pauseReq) { pauseReq = false; throw new PausedException(); }
            if (aborted) throw new IOException("aborted", x);
            throw x;
        }
    }

    private long fetch0(String path, File dest, long expected, long time, Counter counter) throws IOException {
        File part = new File(dest.getPath() + ".part");
        File dir = dest.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        long off = part.exists() ? part.length() : 0;
        if (expected >= 0 && off > expected) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            off = 0;
        }
        URL url = new URL("http://" + cfg.host + ":" + cfg.httpPort + enc(path));
        if (off > 0 && !samePrefix(url, part, off)) {
            // After the SD card is cleared the camera numbers clips from _0001 again: a .part left from an old clip of
            // the same name must not be resumed into the new one.
            log.log("stale .part (another clip of the same name): starting " + dest.getName() + " over");
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            off = 0;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection c = net.openHttp(url);
            current = c;
            try {
                c.setConnectTimeout(cfg.connectTimeoutMs);
                c.setReadTimeout(cfg.readTimeoutMs);
                c.setInstanceFollowRedirects(false);
                if (off > 0) c.setRequestProperty("Range", "bytes=" + off + "-");
                int code = c.getResponseCode();
                String cr = c.getHeaderField("Content-Range");
                log.log("HTTP GET " + url.getPath() + (off > 0 ? " Range " + off + "-" : "") + " -> " + code
                        + (cr != null ? " Content-Range " + cr : "") + " Content-Length " + c.getHeaderField("Content-Length"));
                long total = -1;
                boolean append = false;
                if (code == 416) {
                    Matcher m = cr == null ? null : CR.matcher(cr);
                    long n = m != null && m.find() ? Long.parseLong(m.group(1)) : -1;
                    if (n >= 0 && off == n) {
                        finish(part, dest, expected, n, time);
                        return n;
                    }
                    //noinspection ResultOfMethodCallIgnored
                    part.delete();
                    off = 0;
                    continue;
                } else if (code == 206) {
                    Matcher m = cr == null ? null : CR.matcher(cr);
                    if (m != null && m.find()) total = Long.parseLong(m.group(1));
                    append = off > 0;
                    if (append) log.log("resume from " + off);
                } else if (code == 200) {
                    total = c.getContentLengthLong();
                    off = 0;
                } else {
                    throw new IOException("HTTP " + code + " for " + path);
                }
                counter.resumed(off);
                try (InputStream in = c.getInputStream(); FileOutputStream fo = new FileOutputStream(part, append)) {
                    int n;
                    long rate = cfg.maxRateBytesPerSec, t0 = System.nanoTime(), got = 0;
                    while ((n = in.read(buf)) > 0) {
                        fo.write(buf, 0, n);
                        counter.add(n);
                        if (aborted) throw new IOException("aborted");
                        if (pauseReq) { pauseReq = false; throw new PausedException(); }
                        if (rate > 0) {
                            got += n;
                            long aheadMs = got * 1000L / rate - (System.nanoTime() - t0) / 1_000_000L;
                            if (aheadMs > 5) {
                                try { Thread.sleep(aheadMs); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                            }
                        }
                    }
                }
                finish(part, dest, expected, total, time);
                return dest.length();
            } finally {
                current = null;
                c.disconnect();
            }
        }
        throw new IOException("HTTP resume failed for " + path);
    }

    /** True if the last bytes of the .part match the camera's file at the same offset (video data, unique per clip). */
    private boolean samePrefix(URL url, File part, long off) {
        int n = (int) Math.min(off, 64 * 1024);
        try {
            HttpURLConnection c = net.openHttp(url);
            try {
                c.setConnectTimeout(Math.min(cfg.connectTimeoutMs, 5000));
                c.setReadTimeout(Math.min(cfg.readTimeoutMs, 8000));
                c.setRequestProperty("Range", "bytes=" + (off - n) + "-" + (off - 1));
                if (c.getResponseCode() != 206) return false;
                byte[] remote = new byte[n];
                try (InputStream in = c.getInputStream()) {
                    int got = 0, r;
                    while (got < n && (r = in.read(remote, got, n - got)) > 0) got += r;
                    if (got < n) return false;
                }
                byte[] local = new byte[n];
                try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(part, "r")) {
                    f.seek(off - n);
                    f.readFully(local);
                }
                return java.util.Arrays.equals(remote, local);
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            return true;  // can't tell (camera busy): resume as before; the size check at the end still applies
        }
    }

    private void finish(File part, File dest, long expected, long httpTotal, long time) throws IOException {
        long len = part.length();
        if (httpTotal >= 0 && len != httpTotal) throw new IOException("short download: " + len + " of " + httpTotal);
        if (expected >= 0 && len != expected) throw new IOException("size differs from msg_id=10: " + len + " vs " + expected);
        if (dest.exists()) throw new IOException("not overwriting " + dest);  // never replace footage already on the phone
        Files.move(part.toPath(), dest.toPath());
        if (time > 0) //noinspection ResultOfMethodCallIgnored
            dest.setLastModified(time);
    }
}
