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

    private void finish(File part, File dest, long expected, long httpTotal, long time) throws IOException {
        long len = part.length();
        if (httpTotal >= 0 && len != httpTotal) throw new IOException("short download: " + len + " of " + httpTotal);
        if (expected >= 0 && len != expected) throw new IOException("size differs from msg_id=10: " + len + " vs " + expected);
        Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        if (time > 0) //noinspection ResultOfMethodCallIgnored
            dest.setLastModified(time);
    }
}
