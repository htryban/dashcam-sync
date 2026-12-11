package com.trydent.dashcamsync.core;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** One sync run against a reachable camera: info, listings, selection, download. No Android dependencies. */
public final class SyncEngine {
    public interface Progress {
        void update(int clipIdx, int clipTotal, long doneBytes, long totalBytes, double bytesPerSec, String name);
    }

    public interface Listener {
        void fileDone(File f);
    }

    /** {camera folder name, local category} as seen in the capture. */
    static final String[][] FOLDERS = {{"normal", "Normal"}, {"event", "Event"}, {"Favorites", "Favorite"}, {"photo", "Photo"}};
    private static final long DAY = 86400_000L;

    private final Config cfg;
    private final NetFactory net;
    private final Logger log;
    private final Progress progress;
    private final Listener listener;
    private volatile String stopReason;
    private volatile Downloader dl;
    private volatile KeepAlive keepAlive;

    public SyncEngine(Config cfg, NetFactory net, Logger log, Progress progress, Listener listener) {
        this.cfg = cfg;
        this.net = net;
        this.log = log;
        this.progress = progress;
        this.listener = listener;
    }

    public void stop(String reason) {
        if (stopReason == null) stopReason = reason;
        log.log("stop requested: " + reason);
        Downloader d = dl;
        if (d != null) d.abort();
    }

    public KeepAlive keepAlive() {
        return keepAlive;
    }

    private boolean stopped() {
        return stopReason != null;
    }

    private static boolean suspect(Entry e, long now) {
        return e.time < 0 || e.time > now + DAY;
    }

    /**
     * Selection rule: favorites and photos always; event and normal clips when dated within the last N days
     * or dated more than a day in the future (the camera clock is unreliable); normal clips only if enabled.
     * Undated clips are included. Order: event, favorites, photos, normal; within a group, trustworthy dates
     * newest first, then suspect (future/undated) ones in listing order.
     */
    public static List<Entry> select(List<Entry> all, Config cfg, long now, Logger log) {
        long cutoff = now - cfg.days * DAY;
        List<Entry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Entry e : all) {
            if (!seen.add(e.path)) continue;
            boolean take;
            String why;
            if (e.category.equals("Favorite") || e.category.equals("Photo")) {
                take = true;
                why = "always";
            } else if (e.category.equals("Normal") && !cfg.normalClips) {
                take = false;
                why = "normal clips disabled";
            } else if (e.time < 0) {
                take = true;
                why = "no date";
            } else if (e.time > now + DAY) {
                take = true;
                why = "future date";
            } else if (e.time < cutoff && cfg.eventBackfill && e.category.equals("Event")) {
                take = true;
                why = "event backfill";
            } else {
                take = e.time >= cutoff;
                why = take ? "in window" : "older than window";
            }
            if (take) out.add(e);
            if (log != null && (take || !e.category.equals("Normal"))) log.log("  " + (take ? "TAKE " : "skip ") + e.path + " (" + why + ")");
        }
        final long n = now;
        final long cut = cutoff;
        final boolean bf = cfg.eventBackfill;
        class B { boolean is(Entry e) { return bf && e.category.equals("Event") && e.time >= 0 && e.time < cut; } }
        final B bk = new B();
        Collections.sort(out, new Comparator<Entry>() {
            public int compare(Entry a, Entry b) {
                // Backfill (old events) goes last: recent normal clips can be overwritten by loop recording, protected events can't.
                boolean ba = bk.is(a), bb = bk.is(b);
                if (ba != bb) return ba ? 1 : -1;
                int c = Listing.catRank(a.category) - Listing.catRank(b.category);
                if (c != 0) return c;
                boolean sa = suspect(a, n), sb = suspect(b, n);
                if (sa != sb) return sa ? 1 : -1;
                if (!sa && a.time != b.time) return Long.compare(b.time, a.time);
                return Integer.compare(a.index, b.index);
            }
        });
        return out;
    }

    private static String fmt(long t) {
        return t > 0 ? new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(t)) : "(no date)";
    }

    public Summary run(boolean probeOnly) {
        Summary sum = new Summary();
        sum.probe = probeOnly;
        long t0 = System.nanoTime();
        try {
            if (cfg.keepAlive) {
                keepAlive = new KeepAlive(net, log, cfg.host, cfg.keepAlivePort, cfg.keepAliveMs);
                keepAlive.start();
            }
            NovatekClient nc = new NovatekClient(cfg, net, log);
            dl = new Downloader(cfg, net, log);
            if (nc.info() == null) {
                // retry once: the camera may still be booting its HTTP server
                Thread.sleep(2000);
                if (nc.info() == null) throw new IOException("camera did not answer msg_id=1");
            }
            log.log(String.format(Locale.US, "camera reachable after %.1fs", (System.nanoTime() - t0) / 1e9));

            long tl = System.nanoTime();
            List<Entry> all = new ArrayList<>();
            for (String[] f : FOLDERS) {
                if (stopped()) break;
                Listing.Result r = nc.list(f[0], f[1]);
                if (r != null) all.addAll(r.entries);
            }
            long now = cfg.now();
            log.log(String.format(Locale.US, "listing took %.1fs; %d entries; window %d days; phone clock %s", (System.nanoTime() - tl) / 1e9, all.size(), cfg.days, fmt(now)));
            List<Entry> sel = select(all, cfg, now, log);
            report(all, sel, now);
            sum.wanted = sel.size();
            if (probeOnly) {
                log.log("probe only: nothing downloaded");
                return sum;
            }
            download(nc, sel, sum);
        } catch (IOException e) {
            if (!stopped()) {
                log.log("run failed: " + e.getMessage());
                stopReason = "error: " + e.getMessage();
            }
        } catch (InterruptedException e) {
            stopReason = "interrupted";
        } catch (RuntimeException e) {
            log.log("run crashed: " + e);
            stopReason = "error: " + e;
        } finally {
            KeepAlive k = keepAlive;
            if (k != null) k.close();
        }
        if (stopReason != null) sum.stopReason = stopReason;
        log.log("RUN SUMMARY: " + sum);
        return sum;
    }

    private void report(List<Entry> all, List<Entry> sel, long now) {
        for (String cat : Listing.CATS) {
            int n = 0, w = 0, future = 0, undated = 0;
            for (Entry e : all) if (e.category.equals(cat)) {
                n++;
                if (e.time < 0) undated++;
                else if (e.time > now + DAY) future++;
            }
            for (Entry e : sel) if (e.category.equals(cat)) w++;
            log.log(String.format(Locale.US, "  %-8s listed %d (%d future-dated, %d undated) | selected %d (~%.1f GB at %d MB each)",
                    cat, n, future, undated, w, w * cfg.estClipBytes / 1073741824.0, cfg.estClipBytes / 1000000));
        }
    }

    private File destFor(Entry e, String name) {
        return new File(new File(cfg.destRoot, e.category), name);
    }

    private void download(NovatekClient nc, List<Entry> sel, Summary sum) {
        final int total = sel.size();
        final long[] moved = {0};      // bytes transferred this run
        final long[] cur = {0};        // bytes of the current file present (incl. resumed)
        final long[] completed = {0};  // bytes of files finished this run
        final long[] curSize = {cfg.estClipBytes};
        final int[] idx = {0};
        final String[] name = {""};
        final long[] lastReport = {0};
        final long start = System.nanoTime();
        Downloader.Counter counter = new Downloader.Counter() {
            public void resumed(long n) { cur[0] += n; }
            public void add(long n) {
                cur[0] += n;
                moved[0] += n;
                emit(false);
            }
            void emit(boolean force) {
                long now = System.nanoTime();
                if (progress == null || (!force && now - lastReport[0] < 1_000_000_000L)) return;
                lastReport[0] = now;
                long avg = sum.downloaded > 0 ? completed[0] / sum.downloaded : cfg.estClipBytes;
                long totalBytes = completed[0] + Math.max(curSize[0], cur[0]) + (long) (total - idx[0]) * avg;
                double bps = moved[0] / Math.max(0.001, (now - start) / 1e9);
                progress.update(idx[0], total, completed[0] + cur[0], totalBytes, bps, name[0]);
            }
        };
        int consecutive = 0;
        int attempted = 0;
        for (int i = 0; i < total && !stopped(); i++) {
            Entry e = sel.get(i);
            idx[0] = i + 1;
            name[0] = e.name;
            cur[0] = 0;
            File root = new File(cfg.destRoot);
            File probe = root;
            while (probe != null && !probe.exists()) probe = probe.getParentFile();
            long free = probe != null ? probe.getUsableSpace() : Long.MAX_VALUE;
            if (free < cfg.minFreeBytes) {
                stopReason = String.format(Locale.US, "low storage: %.2f GB free, need at least %.2f GB", free / 1073741824.0, cfg.minFreeBytes / 1073741824.0);
                break;
            }
            NovatekClient.FileInfo fi = nc.fileInfo(e.path);
            long size = fi != null ? fi.size : -1;
            if (fi != null) {
                e.size = size;
                if (e.time < 0 && fi.time > 0) e.time = fi.time;
                log.log("msg_id=10 " + fi.raw);
            }
            File dest = destFor(e, e.name);
            if (dest.exists() && size >= 0 && dest.length() == size) {
                sum.skipped++;
                log.log("skip (already have, " + size + " B): " + dest);
                continue;
            }
            File part = new File(dest.getPath() + ".part");
            long have = part.exists() ? part.length() : 0;
            long need = (size >= 0 ? size : cfg.estClipBytes) - have;
            if (cfg.maxBytes > 0 && moved[0] + need > cfg.maxBytes) {
                stopReason = String.format(Locale.US, "max GB per run reached (%d MB moved, next clip needs %d MB, cap %d MB)",
                        moved[0] >> 20, need >> 20, cfg.maxBytes >> 20);
                break;
            }
            curSize[0] = size >= 0 ? size : cfg.estClipBytes;
            attempted++;
            long before = moved[0];
            long ts = System.nanoTime();
            try {
                dl.fetch(e.path, dest, size, e.time, counter);
                double secs = (System.nanoTime() - ts) / 1e9;
                long b = moved[0] - before;
                log.log(String.format(Locale.US, "FILE %d/%d %s method=http bytes=%d secs=%.1f %.2f MB/s", i + 1, total, e.name, b, secs, b / 1048576.0 / Math.max(0.001, secs)));
                sum.downloaded++;
                completed[0] += dest.length();
                consecutive = 0;
                if (listener != null) listener.fileDone(dest);
                if (e.isVideo() && !e.category.equals("Photo")) fetchMap(e);
            } catch (IOException x) {
                if (stopped()) break;
                sum.failed++;
                consecutive++;
                log.log("FILE FAILED " + e.name + ": " + x.getMessage() + " (consecutive " + consecutive + ")");
                if (consecutive >= 3) stopReason = "3 consecutive failures";
            }
        }
        sum.wanted = attempted;
        sum.bytes = moved[0];
        sum.seconds = (System.nanoTime() - start) / 1e9;
        // A handful of clips (or one short clip still being recorded) is no basis for an average.
        long avg = sum.downloaded >= 3 ? completed[0] / sum.downloaded : cfg.estClipBytes;
        sum.remainingBytes = stopped() ? (long) Math.max(0, total - sum.downloaded - sum.skipped - sum.failed) * avg : 0;
    }

    private void fetchMap(Entry e) {
        File d = destFor(e, e.name.substring(0, e.name.length() - 4) + ".map");
        if (d.exists() && d.length() > 0) return;
        try {
            dl.fetch(e.mapPath(), d, -1, e.time, new Downloader.Counter() {
                public void resumed(long n) {}
                public void add(long n) {}
            });
            log.log("sidecar " + d.getName() + " ok");
            if (listener != null) listener.fileDone(d);
        } catch (IOException x) {
            log.log("sidecar failed (ignored) " + d.getName() + ": " + x.getMessage());
        }
    }
}
