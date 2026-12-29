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
    /**
     * A phone file of the same name is the same clip only if its time is this close to the camera's (the app sets it to
     * the listed time to the second; a copy off the card keeps it). Wider risks taking a post-wipe clip for an old one.
     */
    static final long SAME_CLIP_MS = 10 * 60_000L;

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
        if (!cfg.backlog) return selectRecent(all, cfg, now, log);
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

    /**
     * Backlog off (default in the app): only clips recorded within cfg.lookbackMs before the newest clip on the camera,
     * newest first. The window is relative to the camera's own newest clip, so its clock offset doesn't matter.
     * Clips dated more than a day past the phone clock (a wrong camera clock) don't count as the newest.
     */
    static List<Entry> selectRecent(List<Entry> all, Config cfg, long now, Logger log) {
        long newest = -1;
        for (Entry e : all) if (e.time >= 0 && e.time <= now + DAY && e.time > newest) newest = e.time;
        List<Entry> out = new ArrayList<>();
        if (newest < 0) {
            if (log != null) log.log("  backlog off: no dated clips, nothing selected");
            return out;
        }
        long from = newest - cfg.lookbackMs;
        long floor = newest - Math.max(cfg.lookbackMs, cfg.catchupMaxMs);
        // Car test 2026-12-15 17:36: the camera loses power about a minute before the car's Bluetooth drops, so the
        // last clip or two of a drive are left behind. Also take everything after the newest clip already on the phone,
        // and any half-finished download, back to catchupMaxMs, so the tail of last night's drive comes first today.
        long newestLocal = -1;
        for (Entry e : all) {
            if (e.time < 0 || e.time > now + DAY || !e.isVideo()) continue;
            File d = new File(new File(cfg.destRoot, e.category), e.name);
            // Same name and about the same time: the same clip (after a card wipe the names repeat with other times).
            if (d.length() > 0 && Math.abs(d.lastModified() - e.time) < SAME_CLIP_MS && e.time > newestLocal) newestLocal = e.time;
        }
        long after = newestLocal >= 0 ? Math.max(newestLocal, floor) : Long.MAX_VALUE;
        Set<String> seen = new HashSet<>();
        int tail = 0, parts = 0;
        for (Entry e : all) {
            if (!seen.add(e.path)) continue;
            if (e.category.equals("Normal") && !cfg.normalClips) continue;
            if (e.time < 0 || e.time > now + DAY) continue;
            String why = null;
            if (e.time >= from) why = "recent";
            else if (e.time > after) { why = "after the newest on the phone"; tail++; }
            else if (e.time >= floor && new File(new File(new File(cfg.destRoot, e.category), e.name).getPath() + ".part").exists()) { why = "unfinished download"; parts++; }
            if (why == null) continue;
            out.add(e);
            if (log != null) log.log("  TAKE " + e.path + " (" + why + ")");
        }
        // Half-finished downloads first, oldest first (they are the closest to the catchupMaxMs cut-off and already
        // mostly on the phone), then the rest newest first. Clips closing during the session still jump the queue.
        Set<String> partial = new HashSet<>();
        for (Entry e : out)
            if (new File(new File(new File(cfg.destRoot, e.category), e.name).getPath() + ".part").exists()) partial.add(e.path);
        Collections.sort(out, (a, b) -> {
            boolean pa = partial.contains(a.path), pb = partial.contains(b.path);
            if (pa != pb) return pa ? -1 : 1;
            if (pa) return a.time != b.time ? Long.compare(a.time, b.time) : a.name.compareTo(b.name);
            return a.time != b.time ? Long.compare(b.time, a.time) : b.name.compareTo(a.name);
        });
        if (log != null && !partial.isEmpty()) log.log("  " + partial.size() + " half-finished download(s) queued first, oldest first");
        if (log != null) log.log(String.format(Locale.US, "  backlog off: %d clip(s): the %.0f h before the newest (%s), +%d after the newest on the phone (%s), +%d unfinished; older ones stay on the camera",
                out.size(), cfg.lookbackMs / 3600000.0, fmt(newest), tail, newestLocal < 0 ? "none" : fmt(newestLocal), parts));
        return out;
    }

    private static String fmt(long t) {
        return t > 0 ? new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(t)) : "(no date)";
    }

    public Summary run(boolean probeOnly) {
        Summary sum = new Summary();
        sum.probe = probeOnly;
        long t0 = System.nanoTime();
        if (!probeOnly) tidyParts(cfg, System.currentTimeMillis(), log);
        try {
            if (cfg.keepAlive) {
                keepAlive = new KeepAlive(net, log, cfg.host, cfg.keepAlivePort, cfg.keepAliveMs);
                keepAlive.start();
            }
            NovatekClient nc = new NovatekClient(cfg, net, log);
            ncRef = nc;
            dl = new Downloader(cfg, net, log);
            if (nc.info() == null) {
                // retry once: the camera may still be booting its HTTP server
                Thread.sleep(2000);
                if (nc.info() == null) throw new IOException("camera did not answer msg_id=1");
            }
            log.log(String.format(Locale.US, "camera reachable after %.1fs", (System.nanoTime() - t0) / 1e9));

            List<Entry> probed = null;
            if (!probeOnly && cfg.probeStart && cfg.recordGuard && !cfg.backlog && !cfg.cleanup && !cfg.eventBackfill) {
                probed = discover(sum);
                if (probed == null && stopped()) return finish(sum);
            }
            if (probed != null) {
                probedStart = true;
                sum.wanted = probed.size();
                // The camera never stopped (no listing): no msg_id=13, no verify checkpoint; growth checks prove it records.
                resumedAt = System.currentTimeMillis();
                lastProof = resumedAt;
                verified = true;
                sum.recording = "unverified";
                if (!stopped()) download(nc, probed, sum);
                return finish(sum);
            }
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
            if (cfg.cleanup) cleanup(nc, all, sel, now, sum, probeOnly);
            for (Entry e : all) if (e.category.equals("Normal")) {
                knownNames.add(e.name);
                if (e.isVideo() && (lastClosed == null || e.name.compareTo(lastClosed) > 0)) lastClosed = e.name;
            }
            long newestNormal = -1;
            for (Entry e : all) if (e.category.equals("Normal") && e.time >= 0 && e.time <= now + DAY && e.time > newestNormal) newestNormal = e.time;
            if (newestNormal > 0) camOffset = newestNormal - now;  // that clip started before now: rough, refined at verify
            if (cfg.recordGuard) {
                resumeRec(nc);
                sum.recording = "unverified";
            }
            if (probeOnly) {
                log.log("probe only: nothing downloaded");
                return sum;
            }
            if (!stopped()) download(nc, sel, sum);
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
        return finish(sum);
    }

    private Summary finish(Summary sum) {
        if (stopReason != null) sum.stopReason = stopReason;
        log.log("RUN SUMMARY: " + sum);
        return sum;
    }

    private static final java.util.regex.Pattern CLIP = java.util.regex.Pattern.compile("^(\\d{8})_(\\d{4})_CAM\\.MP4$");

    /**
     * probe_start: builds the queue without a listing. Walks forward from the newest clip on the phone through the
     * predicted names (same date +1/+2, then each following date's _0001 up to tomorrow by the phone clock); the last
     * clip found is the one being written and is left to the tracker. Also takes back half-finished downloads and holes
     * (names between two clips of the same date on the phone that the phone lacks), within catchupMaxMs. Order like
     * selectRecent: partials oldest first, then the rest newest first. With no recent clip on the phone it starts from
     * the first clip of each recent day. Returns null to fall back to a listing.
     */
    private List<Entry> discover(Summary sum) throws IOException {
        long now = cfg.now();
        File dir = new File(cfg.destRoot, "Normal");
        String[] files = dir.list();
        Set<String> have = new HashSet<>(), parts = new HashSet<>();
        String seed = null;
        boolean anyClip = false;
        for (String f : files == null ? new String[0] : files) {
            boolean part = f.endsWith(".part");
            String n = part ? f.substring(0, f.length() - 5) : f;
            if (!CLIP.matcher(n).matches()) continue;
            anyClip = true;
            long d = Listing.parseNameDate(n);
            if (d < 0 || d > now + DAY || now - d > cfg.catchupMaxMs + DAY) continue;
            if (part) parts.add(n);
            else if (new File(dir, f).length() > 0) have.add(n);
            else continue;
            if (seed == null || n.compareTo(seed) > 0) seed = n;
        }
        // Nothing recent on the phone (car parked for days, or a first run). The camera numbers clips from _0001 every
        // day, so start before the first clip of the oldest day still wanted instead of listing, which stops recording.
        boolean byDate = seed == null;
        if (byDate) {
            long back = anyClip ? Math.max(cfg.lookbackMs, cfg.catchupMaxMs) : cfg.lookbackMs;
            seed = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date(now - back)) + "_0000_CAM.MP4";
            log.log("probe start: no recent clip on the phone; trying the first clip of each day from " + seed.substring(0, 8));
        }
        long tp = System.nanoTime();
        int probes = 0;
        List<Found> found = new ArrayList<>();
        String cur = seed;
        for (int step = 0; step < 300 && !stopped(); step++) {
            Found hit = null;
            for (String n : candidates(cur, now)) {
                probes++;
                Found f = probeClip(n);
                if (f == OFF) throw new IOException("camera stopped answering during probe start");
                if (f != null) { hit = f; cur = n; break; }
            }
            if (hit == null) break;
            found.add(hit);
        }
        if (found.isEmpty()) {
            log.log("probe start: nothing on the camera after " + seed + " (card wiped or clock changed?); listing instead");
            return null;
        }
        Found open = found.remove(found.size() - 1);
        String openName = open.category.equals("Event") ? cur : open.name;
        // Without a clip of ours to follow, the last one found must be from now (an hour of clock error allowed), or it
        // is an old clip and the camera is writing somewhere else.
        if (byDate && Listing.parseNameDate(openName) + DAY < now - 3_600_000L) {
            log.log("probe start: the newest clip found is " + open.path + ", not from today (camera clock wrong?); listing instead");
            return null;
        }
        // lastClosed must be a Normal-style name for nextNames(); an event copy's key is the predicted Normal name.
        lastClosed = found.isEmpty() ? seed : keyOf(found.get(found.size() - 1));
        noteStart(openName, open, System.currentTimeMillis());
        seenSize.put(open.path, open.size);  // not in knownNames: the tracker queues it when it closes
        knownNames.addAll(have);
        knownNames.addAll(parts);
        log.log("probe start: from " + seed + (byDate ? " (by date): " : " (newest on the phone): ") + found.size() + " new closed clip(s), " + open.path + " being written ("
                + open.size + " B)");
        List<Entry> fresh = new ArrayList<>(), back = new ArrayList<>();
        for (Found f : found) if (knownNames.add(f.name)) fresh.add(probedEntry(f, keyOf(f)));
        // Holes: a clip between two of the same date that the phone has neither whole nor in part (e.g. never reached).
        java.util.Map<String, int[]> span = new java.util.TreeMap<>();
        for (String n : have) {
            java.util.regex.Matcher m = CLIP.matcher(n);
            if (!m.matches()) continue;
            int i = Integer.parseInt(m.group(2));
            int[] r = span.computeIfAbsent(m.group(1), k -> new int[]{i, i});
            r[0] = Math.min(r[0], i);
            r[1] = Math.max(r[1], i);
        }
        int holes = 0;
        for (java.util.Map.Entry<String, int[]> e : span.entrySet()) {
            for (int i = e.getValue()[0] + 1; i < e.getValue()[1] && holes < 120 && !stopped(); i++) {
                String n = String.format(Locale.US, "%s_%04d_CAM.MP4", e.getKey(), i);
                if (have.contains(n) || parts.contains(n) || knownNames.contains(n)) continue;
                holes++;
                probes++;
                Found f = probeClip(n);
                if (f == OFF) throw new IOException("camera stopped answering during probe start");
                if (f == null) continue;
                knownNames.add(f.name);
                Entry h = probedEntry(f, n);
                h.timeEstimated = true;
                fresh.add(h);
                log.log("  hole: " + f.path + " is on the camera but not on the phone");
            }
        }
        for (String n : parts) {
            probes++;
            Found f = probeClip(n);
            if (f == OFF) throw new IOException("camera stopped answering during probe start");
            if (f == null) {
                log.log("  partial " + n + " is no longer on the camera");
                continue;
            }
            back.add(probedEntry(f, n));
        }
        Collections.sort(back, (a, b) -> a.name.compareTo(b.name));     // partials: oldest first
        Collections.sort(fresh, (a, b) -> b.name.compareTo(a.name));    // the rest: newest first
        List<Entry> out = new ArrayList<>(back);
        out.addAll(fresh);
        for (Entry e : out) log.log("  TAKE " + e.path + (back.contains(e) ? " (unfinished download)" : ""));
        log.log(String.format(Locale.US, "probe start: %d clip(s) queued (%d unfinished first), %d probes in %.1f s, no listing (camera keeps recording)",
                out.size(), back.size(), probes, (System.nanoTime() - tp) / 1e9));
        return out;
    }

    /** Names to try after name: nextNames(name), then _0001 of every later date up to tomorrow (phone clock). */
    private static List<String> candidates(String name, long now) {
        List<String> out = nextNames(name);
        java.util.regex.Matcher m = CLIP.matcher(name);
        if (!m.matches()) return out;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.US);
            f.setLenient(false);
            long d = f.parse(m.group(1)).getTime() + 2 * DAY + 3_600_000L;
            for (int k = 0; k < 7 && d <= now + DAY + 3_600_000L; k++, d += DAY) out.add(f.format(new Date(d)) + "_0001_CAM.MP4");
        } catch (java.text.ParseException ignored) {
        }
        return out;
    }

    /** The predicted Normal name a found clip stands for (an event copy NAME_EVNT.MP4 -> NAME.MP4). */
    private static String keyOf(Found f) {
        return f.category.equals("Event") ? f.name.replace("_EVNT.MP4", ".MP4") : f.name;
    }

    private Entry probedEntry(Found f, String key) {
        Entry e = new Entry();
        e.name = f.name;
        e.path = f.path;
        e.category = f.category;
        Long st = startEst.get(key);
        e.time = st != null ? st + cfg.clipMs : Listing.parseNameDate(f.name);  // corrected from the .map sidecar
        e.timeEstimated = true;
        e.size = f.size;
        e.index = -1;
        return e;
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

    /*
     * Recording guard (v4). Car tests 2026-12-14: msg_id=13 makes the camera record again ~1.5 s later; a msg_id=9
     * listing stops and closes the clip; in recording mode msg_id=10 always answers 404 (HTTP GETs still work, 1.7
     * MB/s while recording at 18:54). Plan:
     *  - after the first listing send msg_id=13 and verify once with a listing checkpoint at cfg.recordVerifyMs: the
     *    durations of the clips that appeared since msg_id=13 must cover the elapsed time; then msg_id=13 again.
     *  - after that, no listings: every cfg.recordTickMs probe the predicted clip names with 1-byte range GETs (see
     *    track): the clip being written must grow; it is finished once the next one exists and is then queued first.
     *  - if there is no proof (growth or a finished clip) for cfg.recordLivenessMs, fall back to a listing checkpoint (GAP ends the session; a pass
     *    re-learns the names and sends msg_id=13).
     * Ticks run on the download thread: a due tick pauses the running download, which resumes from its .part.
     */

    /** probe_start was used: no listing at the start, so the camera was never stopped by us. */
    private boolean probedStart;
    /** probe_start: one msg_id=13 is tried before giving up when the clip being written stops growing. */
    private boolean resumeTried;
    private NovatekClient ncRef;

    /** Normal clip names already accounted for (listed or queued). */
    private final Set<String> knownNames = new HashSet<>();
    /** Phone time of the last msg_id=13. */
    private long resumedAt;
    private int checkpointNo;
    private volatile boolean tickDue;
    private boolean verified;
    /** Newest clip known to be closed; the next names are predicted from it. */
    private String lastClosed;
    /** Phone time of the last proof of recording (a full clip closing, or a passed checkpoint). */
    private long lastProof;
    /** Size seen for a predicted in-progress name at the previous tick (if the camera shows it while writing). */
    private final java.util.Map<String, Long> seenSize = new java.util.HashMap<>();
    /**
     * Estimated start of clips seen being written, in camera-clock ms (what listed clips' times use). Live clips skip
     * msg_id=10, so without this their file time would be midnight of the date in the name.
     */
    private final java.util.Map<String, Long> startEst = new java.util.HashMap<>();
    /** Camera clock minus phone clock, ms. Rough from the first listing, exact after the verify checkpoint. */
    private long camOffset;
    private boolean camOffsetExact;

    /** key: the predicted Normal name (an event copy is keyed by the Normal name it came from). */
    private void noteStart(String key, Found f, long phoneNow) {
        if (f == null || f == OFF || startEst.containsKey(key)) return;
        long st = phoneNow - f.size * 1000L / Math.max(1, cfg.recBytesPerSec) + camOffset;
        startEst.put(key, st / 1000 * 1000);
    }

    /** Clips found during the session, waiting to go to the front of the queue (newest first). */
    private final List<Entry> liveQueue = new ArrayList<>();

    /** Sends msg_id=13 and starts the clock. */
    private void resumeRec(NovatekClient nc) {
        nc.resumeRecording();
        resumedAt = System.currentTimeMillis();
        lastProof = resumedAt;
        seenSize.clear();
    }

    private static boolean recordingMode(Config cfg, long resumedAt) {
        return cfg.recordGuard && resumedAt > 0;
    }

    /** A predicted clip found on the camera: path and size. */
    private static final class Found {
        final String name, path, category;
        final long size;
        Found(String name, String path, String category, long size) { this.name = name; this.path = path; this.category = category; this.size = size; }
    }

    /**
     * Looks for the clip a predicted name stands for: /Normal/NAME, or the event copy /Event/NAME_EVNT.MP4 in case the
     * camera moves the clip being written into the Event folder after a G-sensor event (unverified on the M2).
     */
    private Found probeClip(String name) {
        long z = dl.probeSize("/Normal/" + name);
        if (z >= 0) return new Found(name, "/Normal/" + name, "Normal", z);
        if (z == Downloader.UNREACHABLE) return OFF;
        if (name.toUpperCase(Locale.ROOT).endsWith(".MP4")) {
            String ev = name.substring(0, name.length() - 4) + "_EVNT.MP4";
            z = dl.probeSize("/Event/" + ev);
            if (z >= 0) return new Found(ev, "/Event/" + ev, "Event", z);
            if (z == Downloader.UNREACHABLE) return OFF;
        }
        return null;
    }

    /** probeClip: the camera did not answer. */
    private static final Found OFF = new Found("", "", "", -1);

    /** Stop reason when the camera stops answering (car test 2026-12-15: it powers off ~1 min before the car's BT drops). */
    public static final String CAMERA_OFF = "camera off: stopped answering";

    private boolean cameraOff(Summary sum) {
        log.log("REC TRACK: camera stopped answering (powered off?); ending the session");
        stop(CAMERA_OFF);
        return false;
    }

    private Entry liveEntry(Found f, String key) {
        Entry e = new Entry();
        String name = f.name;
        e.name = name;
        e.path = f.path;
        e.category = f.category;
        long size = -1;  // re-probed at download time
        Long st = startEst.get(key);
        // Like the listing, the file time is when the clip ended (car 2026-12-15: 0028 .map starts 18:19:33, 29 s long,
        // listed 18:20:02). A clip queued here finished because the next one started, so it is full length.
        e.time = st != null ? st + cfg.clipMs : Listing.parseNameDate(name);
        e.timeEstimated = true;
        e.size = size;
        e.index = -1;
        return e;
    }

    /**
     * Lists normal clips (this stops recording), sums the durations of the new ones and compares them with the time
     * since msg_id=13. Queues the new clips for download. Returns true if recording covered it. Does not resume.
     */
    private boolean checkpoint(NovatekClient nc, Summary sum, String when) throws IOException {
        long elapsed = System.currentTimeMillis() - resumedAt;
        Listing.Result r = nc.list("normal", "Normal");
        long listedAt = System.currentTimeMillis();
        if (r == null) throw new IOException("checkpoint listing failed");
        List<Entry> fresh = new ArrayList<>();
        for (Entry e : r.entries) if (e.isVideo() && !knownNames.contains(e.name)) fresh.add(e);
        Collections.sort(fresh, (x, y) -> y.name.compareTo(x.name));  // newest first
        long covered = 0;
        boolean endsNow = true;  // still at the newest clip, not counting empty ones that had only just started
        StringBuilder b = new StringBuilder();
        for (Entry e : fresh) {
            NovatekClient.FileInfo fi = nc.fileInfo(e.path);
            String[] p = fi == null || fi.raw == null ? new String[0] : fi.raw.split("\\|");
            long dur = p.length >= 7 ? Json.lng(p[6].trim(), -1) : -1;
            if (dur > 0) covered += dur;
            if (fi != null) e.size = fi.size;
            if (dur > 0 && e.time > 0 && !camOffsetExact && endsNow) {
                // The listing just closed this clip, so it ended about now (camera time e.time + dur).
                camOffset = e.time + dur - listedAt;
                camOffsetExact = true;
                log.log(String.format(Locale.US, "camera clock is %+.0f s from the phone", camOffset / 1000.0));
            }
            if (dur != 0) endsNow = false;
            b.append(' ').append(e.name).append('=').append(dur < 0 ? "?" : (dur / 1000) + "s")
                    .append('/').append(fi == null ? -1 : fi.size >> 20).append("MB");
            knownNames.add(e.name);
            liveQueue.add(e);
        }
        for (Entry e : r.entries) if (e.isVideo() && (lastClosed == null || e.name.compareTo(lastClosed) > 0)) lastClosed = e.name;
        checkpointNo++;
        boolean ok = !fresh.isEmpty() && covered >= elapsed - cfg.recordSlackMs;
        log.log(String.format(Locale.US, "REC CHECKPOINT %d %s: %.1f s since msg_id=13, new clips:%s -> covered %.1f s => %s",
                checkpointNo, when, elapsed / 1000.0, b.length() == 0 ? " none" : b.toString(), covered / 1000.0,
                ok ? "RECORDED THROUGHOUT" : "GAP"));
        sum.recordingChecks++;
        if (ok) {
            sum.recordedMs += covered;
            if (!isGap(sum)) sum.recording = "recorded throughout (" + proofs(sum) + ")";
        } else if (!isGap(sum)) {
            sum.recording = "GAP at checkpoint " + checkpointNo + " (" + when + ")";
        }
        return ok;
    }

    private static boolean isGap(Summary sum) {
        return sum.recording != null && (sum.recording.startsWith("GAP") || sum.recording.startsWith("STOPPED"));
    }

    private static String proofs(Summary sum) {
        return sum.recordingChecks + " checkpoint" + (sum.recordingChecks == 1 ? "" : "s") + ", " + sum.liveTicks + " growth check" + (sum.liveTicks == 1 ? "" : "s")
                + ", " + sum.liveClips + " clip" + (sum.liveClips == 1 ? "" : "s") + " finished";
    }

    /** Timer: marks a tick due every cfg.recordTickMs (the first at cfg.recordVerifyMs) and pauses the download. */
    private Thread startTickTimer() {
        Thread t = new Thread(() -> {
            try {
                long next = resumedAt + cfg.recordVerifyMs;
                while (!stopped()) {
                    while (!stopped() && System.currentTimeMillis() < next) Thread.sleep(100);
                    if (stopped()) return;
                    tickDue = true;
                    Downloader d = dl;
                    if (d != null) d.pause();
                    while (tickDue && !stopped()) Thread.sleep(50);
                    next = verified ? System.currentTimeMillis() + cfg.recordTickMs : resumedAt + cfg.recordVerifyMs;
                }
            } catch (InterruptedException ignored) {
            }
        }, "rec-tick");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** One tracker step (download thread). Returns false if the session must end. */
    private boolean tick(NovatekClient nc, Summary sum) {
        try {
            if (!verified || System.currentTimeMillis() - lastProof > cfg.recordLivenessMs) {
                String when = !verified ? "verify" : String.format(Locale.US, "liveness: no proof of recording for %d s", (System.currentTimeMillis() - lastProof) / 1000);
                boolean ok = checkpoint(nc, sum, when);
                // probe start: the coverage sum only counts clips not seen before; the listing is just a re-sync here.
                if (!ok && !(verified && probedStart)) return gap(sum, "recording did not cover the time since msg_id=13");
                verified = true;
                resumeRec(nc);
                return true;
            }
            return track(sum);
        } catch (IOException x) {
            stop("recording check failed: " + x.getMessage());
            return false;
        } finally {
            tickDue = false;
        }
    }

    private boolean gap(Summary sum, String why) {
        log.log("REC GUARD: " + why + "; ending the session so the camera records");
        stop("camera did not record during downloads: disconnected so it records");
        return false;
    }

    /** Names the next clip after name could have: same date index+1, index+2, and the next date's 0001. */
    public static List<String> nextNames(String name) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d{8})_(\\d{4})(_.*)$").matcher(name == null ? "" : name);
        if (!m.matches()) return out;
        int idx = Integer.parseInt(m.group(2));
        out.add(String.format(Locale.US, "%s_%04d%s", m.group(1), idx + 1, m.group(3)));
        out.add(String.format(Locale.US, "%s_%04d%s", m.group(1), idx + 2, m.group(3)));
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.US);
            f.setLenient(false);
            Date d = f.parse(m.group(1));
            out.add(f.format(new Date(d.getTime() + DAY + 3_600_000L)) + "_0001" + m.group(3));
        } catch (java.text.ParseException ignored) {
        }
        return out;
    }

    /**
     * Follows the clip being written. Car test 2026-12-15 01:03: a clip being written IS visible to a range GET and
     * its size grows, and clips never exceed 3 minutes. So: the clip after lastClosed is the one being written; if it
     * grew since the last tick, the camera is recording; it is finished only once the clip after it exists (never by
     * size, which once marked a clip at 190.9 MB done while still being written). A finished clip is queued first.
     * If the current clip stops growing with nothing after it, recording stopped: end the session.
     */
    private boolean track(Summary sum) {
        for (int guard = 0; guard < 4; guard++) {  // several clips may have finished since the last tick
            String cur = null;
            Found cf = null;
            for (String n : nextNames(lastClosed)) {
                Found f = probeClip(n);
                if (f == OFF) return cameraOff(sum);
                if (f != null) { cur = n; cf = f; break; }
            }
            if (cur == null) {
                log.log("REC TRACK: nothing after " + lastClosed + " yet (" + (System.currentTimeMillis() - lastProof) / 1000 + " s since the last proof)");
                return true;  // liveness fallback (listing checkpoint) catches a real stop
            }
            String next = null;
            for (String n : nextNames(cur)) {
                Found f = probeClip(n);
                if (f == OFF) return cameraOff(sum);
                if (f != null) { next = n; break; }
            }
            long size = cf.size;
            if (next != null) {
                // cur is finished: the camera rolled over to next. If it was never seen being written, it started
                // right after the previous one (clips are back to back, 3 min each).
                Long ps = startEst.get(lastClosed);
                if (!startEst.containsKey(cur) && ps != null) startEst.put(cur, ps + cfg.clipMs);
                else noteStart(cur, cf, System.currentTimeMillis());
                lastClosed = cur;
                lastProof = System.currentTimeMillis();
                seenSize.remove(cf.path);
                sum.liveClips++;
                if (!isGap(sum)) sum.recording = "recorded throughout (" + proofs(sum) + ")";
                log.log("REC TRACK: " + cf.path + " finished (" + size + " B, " + next + " started): queued first");
                if (knownNames.add(cf.name)) liveQueue.add(0, liveEntry(cf, cur));
                continue;
            }
            noteStart(cur, cf, System.currentTimeMillis());
            Long prev = seenSize.put(cf.path, size);
            if (prev == null || size > prev) {
                lastProof = System.currentTimeMillis();
                sum.liveTicks++;
                if (!isGap(sum)) sum.recording = "recorded throughout (" + proofs(sum) + ")";
                log.log("REC TRACK: " + cf.path + (prev == null ? " being written, " + size + " B" : " growing " + prev + " -> " + size + " B") + " (recording)");
                return true;
            }
            if (probedStart && !resumeTried && ncRef != null) {
                // Without a listing nothing of ours stopped it; something else did (another app?). Ask once.
                resumeTried = true;
                log.log("REC TRACK: " + cf.path + " stopped growing at " + size + " B; sending msg_id=13 once");
                resumeRec(ncRef);
                return true;
            }
            sum.recording = "STOPPED: " + cf.path + " stopped growing at " + (size >> 20) + " MB";
            return gap(sum, cf.path + " stopped growing at " + size + " B with no clip after it");
        }
        return true;
    }

    private static String folderFor(String category) {
        for (String[] f : FOLDERS) if (f[1].equals(category)) return f[0];
        return null;
    }

    /**
     * camera_cleanup: deletes from the camera every file dated more than a day ahead (old footage from a wrong camera
     * clock, which loop recording never overwrites because it looks newest) or more than cfg.cleanupDays old, in all
     * folders, whether or not the phone has a copy. Undated files are kept. Each clip's .map goes with it. Deleted
     * files are dropped from all and sel. Re-lists the affected folders to count what is really left (sum.futureLeft).
     */
    private void cleanup(NovatekClient nc, List<Entry> all, List<Entry> sel, long now, Summary sum, boolean probeOnly) throws IOException {
        long ahead = now + DAY, old = now - cfg.cleanupDays * DAY;
        List<Entry> doomed = new ArrayList<>();
        for (Entry e : all) if (e.time >= 0 && (e.time > ahead || e.time < old) && folderFor(e.category) != null) doomed.add(e);
        log.log("camera_cleanup: " + doomed.size() + " file(s) dated after " + fmt(ahead) + " or before " + fmt(old));
        if (probeOnly) {
            for (Entry e : doomed) log.log("camera_cleanup: would delete " + e.path + " (" + fmt(e.time) + ")");
            sum.futureLeft = doomed.size();
            return;
        }
        for (Entry e : doomed) {
            if (stopped()) return;
            String folder = folderFor(e.category);
            nc.delete(folder, e.path);
            if (e.isVideo()) {
                try {
                    nc.delete(folder, e.mapPath());
                } catch (IOException x) {
                    log.log("camera_cleanup: .map delete failed (ignored): " + x.getMessage());
                }
            }
        }
        // Trust the camera's listing, not the reply format, for what is gone.
        Set<String> cats = new HashSet<>();
        for (Entry e : doomed) cats.add(e.category);
        Set<String> still = new HashSet<>();
        for (String cat : cats) {
            Listing.Result r = nc.list(folderFor(cat), cat);
            if (r == null) throw new IOException("re-list of " + cat + " failed");
            for (Entry x : r.entries) still.add(x.path);
        }
        int deleted = 0, left = 0;
        for (Entry e : doomed) {
            if (still.contains(e.path)) {
                left++;
                log.log("camera_cleanup: " + e.path + " is still listed after the delete");
            } else {
                deleted++;
                all.remove(e);
                sel.remove(e);
            }
        }
        sum.deletedFuture += deleted;
        sum.futureLeft = left;
        log.log("camera_cleanup: deleted " + deleted + ", " + left + " left");
    }

    /**
     * Deletes .part files that will never be resumed: the full clip is already next to it (a clash downloads to
     * NAME_2.MP4.part, never NAME.MP4.part), or it is older than catchupMaxMs (the selection no longer reaches it).
     */
    public static int tidyParts(Config cfg, long now, Logger log) {
        int n = 0;
        File[] cats = new File(cfg.destRoot).listFiles(File::isDirectory);
        for (File cat : cats == null ? new File[0] : cats) {
            File[] parts = cat.listFiles((d, nm) -> nm.endsWith(".part"));
            for (File p : parts == null ? new File[0] : parts) {
                File full = new File(cat, p.getName().substring(0, p.getName().length() - 5));
                String why = full.isFile() && full.length() > 0 ? "full copy present"
                        : now - p.lastModified() > cfg.catchupMaxMs ? "older than " + cfg.catchupMaxMs / 3_600_000L + " h" : null;
                if (why == null) continue;
                long len = p.length();
                if (p.delete()) {
                    n++;
                    if (log != null) log.log("tidy: deleted " + cat.getName() + "/" + p.getName() + " (" + (len >> 20) + " MB, " + why + ")");
                }
            }
        }
        return n;
    }

    /**
     * End time of a clip from its .map sidecar: lines like "A,151226,182907,3855.7754,N,...;" (fix, DDMMYY, HHMMSS in
     * camera time, then position, speed, G-sensor), one per second. The last line + 1 s, or -1.
     */
    public static long mapEnd(File map) {
        try {
            String txt = new String(java.nio.file.Files.readAllBytes(map.toPath()), java.nio.charset.StandardCharsets.US_ASCII);
            String[] lines = txt.split("[;\\r\\n]+");
            for (int k = lines.length - 1; k >= 0; k--) {
                String[] f = lines[k].trim().split(",");
                if (f.length < 3 || !f[1].matches("\\d{6}") || !f[2].matches("\\d{6}")) continue;
                SimpleDateFormat df = new SimpleDateFormat("ddMMyyHHmmss", Locale.US);
                df.setLenient(false);
                try {
                    return df.parse(f[1] + f[2]).getTime() + 1000;
                } catch (java.text.ParseException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return -1;
    }

    private File destFor(Entry e, String name) {
        return new File(new File(cfg.destRoot, e.category), name);
    }

    private void download(NovatekClient nc, List<Entry> sel, Summary sum) {
        final long[] moved = {0};      // bytes transferred this run
        final long[] cur = {0};        // bytes of the current file present (incl. resumed)
        final long[] completed = {0};  // bytes of files finished this run
        final long[] curSize = {cfg.estClipBytes};
        final int[] idx = {0};
        final int[] total = {sel.size()};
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
                long totalBytes = completed[0] + Math.max(curSize[0], cur[0]) + (long) (total[0] - idx[0]) * avg;
                double bps = moved[0] / Math.max(0.001, (now - start) / 1e9);
                progress.update(idx[0], total[0], completed[0] + cur[0], totalBytes, bps, name[0]);
            }
        };
        int consecutive = 0;
        int attempted = 0;
        boolean live = cfg.recordGuard;
        Thread timer = live ? startTickTimer() : null;
        long caughtUpAt = 0;  // first time the queue ran out; liveFollowMs counts from here
        int i = 0;
        int pausedAt = -1;  // index of the download paused for a recording check, resumed before new clips
        while (!stopped()) {
            if (tickDue && !tick(nc, sum)) break;
            if (!liveQueue.isEmpty()) {
                // Real time first: clips closed during the session go ahead of the remaining backlog, newest first.
                // A download paused for a check finishes first: car run 2026-12-18 ran at ~0.93 MB/s (car AA Wi-Fi on
                // another channel), slower than one 191 MB clip per 182 s, so each new clip cut off the one before and
                // whole drives ended as .part files.
                int at = pausedAt == i && i < sel.size() ? i + 1 : i;
                sel.addAll(at, liveQueue);
                log.log("queued " + liveQueue.size() + " new clip(s) first: " + liveQueue);
                liveQueue.clear();
                total[0] = sel.size();
            }
            if (i >= sel.size()) {
                if (!live) break;
                if (caughtUpAt == 0) {
                    caughtUpAt = System.currentTimeMillis();
                    sum.caughtUp = true;
                    log.log("caught up: staying connected for new clips" + (cfg.liveFollowMs < Long.MAX_VALUE ? " for " + cfg.liveFollowMs / 1000 + " s" : " until stopped"));
                }
                if (System.currentTimeMillis() - caughtUpAt >= cfg.liveFollowMs) break;
                try { Thread.sleep(200); } catch (InterruptedException x) { stopReason = "interrupted"; break; }
                continue;
            }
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
            long size = e.size;
            if (size < 0 && !recordingMode(cfg, resumedAt)) {
                NovatekClient.FileInfo fi = nc.fileInfo(e.path);
                if (fi != null) {
                    size = fi.size;
                    if (e.time < 0 && fi.time > 0) e.time = fi.time;
                    log.log("msg_id=10 " + fi.raw);
                }
            }
            if (size < 0) size = dl.probeSize(e.path);  // recording mode: msg_id=10 is 404 there
            e.size = size;
            File dest = destFor(e, e.name);
            if (dest.exists() && size >= 0 && dest.length() == size) {
                sum.skipped++;
                log.log("skip (already have, " + size + " B): " + dest);
                i++;
                continue;
            }
            if (dest.exists() && e.time > 0 && Math.abs(dest.lastModified() - e.time) < SAME_CLIP_MS) {
                // Same name, same time, wrong size: a broken copy of this clip. Replace it.
                log.log("replacing " + dest.getName() + " (" + dest.length() + " B, camera has " + size + " B)");
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            if (dest.exists()) {
                // A different clip of the same name is on the phone (the camera restarts at _0001 after the card is
                // cleared): keep both. NAME_2.MP4, NAME_3.MP4, ...
                File alt = null;
                boolean have = false;
                String base = e.name.substring(0, e.name.length() - 4), ext = e.name.substring(e.name.length() - 4);
                for (int k = 2; k < 100 && alt == null; k++) {
                    File c = destFor(e, base + "_" + k + ext);
                    if (!c.exists()) alt = c;
                    else if (size >= 0 && c.length() == size) { have = true; alt = c; }
                }
                if (have) {
                    sum.skipped++;
                    log.log("skip (already have, " + size + " B): " + alt);
                    i++;
                    continue;
                }
                if (alt == null) {
                    log.log("FILE FAILED " + e.name + ": too many clips of this name on the phone");
                    sum.failed++;
                    i++;
                    continue;
                }
                log.log("name clash: " + dest.getName() + " on the phone is a different clip (" + dest.length() + " B vs " + size + " B); saving as " + alt.getName());
                dest = alt;
            }
            e.localName = dest.getName();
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
                log.log(String.format(Locale.US, "FILE %d/%d %s method=http bytes=%d secs=%.1f %.2f MB/s", i + 1, total[0], e.name, b, secs, b / 1048576.0 / Math.max(0.001, secs)));
                sum.downloaded++;
                completed[0] += dest.length();
                consecutive = 0;
                if (listener != null) listener.fileDone(dest);
                if (e.isVideo() && !e.category.equals("Photo")) fetchMap(e, dest);
                i++;
            } catch (Downloader.PausedException x) {
                log.log("paused " + e.name + " for a recording check");
                attempted--;  // resume the same file from its .part after the check
                pausedAt = i;
            } catch (IOException x) {
                if (stopped()) break;
                sum.failed++;
                consecutive++;
                log.log("FILE FAILED " + e.name + ": " + x.getMessage() + " (consecutive " + consecutive + ")");
                if (live && dl.probeSize(e.path) == Downloader.UNREACHABLE) {
                    log.log("camera stopped answering (powered off?); ending the session, " + e.name + " resumes next time");
                    stop(CAMERA_OFF);
                    break;
                }
                if (consecutive >= 3) stopReason = "3 consecutive failures";
                i++;
            }
        }
        if (timer != null) timer.interrupt();
        sum.wanted = attempted;
        sum.bytes = moved[0];
        sum.seconds = (System.nanoTime() - start) / 1e9;
        // A handful of clips (or one short clip still being recorded) is no basis for an average.
        long avg = sum.downloaded >= 3 ? completed[0] / sum.downloaded : cfg.estClipBytes;
        sum.remainingBytes = stopped() ? (long) Math.max(0, sel.size() - i) * avg : 0;
    }

    private void fetchMap(Entry e, File clip) {
        File d = new File(clip.getParentFile(), clip.getName().substring(0, clip.getName().length() - 4) + ".map");
        if (d.exists() && d.length() > 0) return;
        Downloader.Counter none = new Downloader.Counter() {
            public void resumed(long n) {}
            public void add(long n) {}
        };
        try {
            try {
                dl.fetch(e.mapPath(), d, -1, e.time, none);
            } catch (Downloader.PausedException p) {
                dl.fetch(e.mapPath(), d, -1, e.time, none);  // tiny file: finish it, the checkpoint runs next
            }
            log.log("sidecar " + d.getName() + " ok");
            if (e.timeEstimated) {
                long end = mapEnd(d);
                if (end > 0) {
                    log.log(String.format(Locale.US, "time from %s: %s (estimate was %+d s)", d.getName(), fmt(end), (e.time - end) / 1000));
                    //noinspection ResultOfMethodCallIgnored
                    clip.setLastModified(end);
                    e.time = end;
                }
                if (e.time > 0) //noinspection ResultOfMethodCallIgnored
                    d.setLastModified(e.time);
            }
            if (listener != null) listener.fileDone(d);
        } catch (IOException x) {
            log.log("sidecar failed (ignored) " + d.getName() + ": " + x.getMessage());
        }
    }
}
