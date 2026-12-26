package com.trydent.dashcamsync.core;

/** Run settings for the sync engine (plain data). */
public class Config {
    public String host = "192.168.42.1";
    public int httpPort = 80;
    public int keepAlivePort = 3333;
    public int keepAliveMs = 3000;
    public int days = 7;
    /** Work through older clips (days window, event backfill, favorites/photos). Off in the app: recent + live only. */
    public boolean backlog = true;
    /** Backlog off: take clips recorded within this long before the camera's newest clip. */
    public long lookbackMs = 12 * 3_600_000L;
    /** Backlog off: furthest back to look for clips newer than the newest one on the phone, or unfinished ones. */
    public long catchupMaxMs = 48 * 3_600_000L;
    /** Camera recording rate (M2: a full 180 s clip is about 191.37 MB) and clip length; for live clips' start times. */
    public long recBytesPerSec = 191_370_000L / 180;
    public long clipMs = 180_000L;
    public String destRoot = "/storage/emulated/0/Videos/Audi Escort M2";
    public boolean keepAlive = true;
    public boolean normalClips = true;
    /** One-time backfill: take event clips of any age (queued after everything else). */
    public boolean eventBackfill = false;
    /** Temporary cleanup: delete files dated more than a day ahead or more than cleanupDays old from the camera. */
    public boolean cleanup = false;
    /**
     * Recording guard: the M2 stops recording while a client is connected. When on, send msg_id=13 after listing and
     * only download while the newest normal clip is confirmed to be growing; otherwise end the session at once.
     */
    public boolean recordGuard = false;
    /**
     * Find new clips by probing predicted names (1-byte range GETs) instead of a msg_id=9 listing, which stops the M2
     * recording (a ~1 s clip and a 3.5 s gap at each listing). Only with backlog, cleanup and event backfill off and the
     * recording guard on; falls back to a listing when the probes find nothing.
     */
    public boolean probeStart = false;
    /** How long to watch the newest clip for growth, per check. */
    /** Slack when comparing recorded clip time with elapsed time (start latency ~1.5 s, whole-second durations). */
    public long recordSlackMs = 6000;
    /** One listing checkpoint this long after the first msg_id=13 verifies that the camera records. */
    public long recordVerifyMs = 30_000;
    /** Tracker probe interval (predicted clip names, 1-byte range GETs, no listing). */
    public long recordTickMs = 45_000;
    /** Without proof of recording (growth or a finished clip) for this long, fall back to a listing checkpoint. */
    public long recordLivenessMs = 150_000;
    /** After the queue is empty, stay connected for new clips this long (Long.MAX_VALUE = until stopped). */
    public long liveFollowMs = Long.MAX_VALUE;
    public int cleanupDays = 30;
    /** 0 = unlimited. */
    public long maxBytes = 0;
    /** Download speed cap in bytes/s (0 = unlimited). */
    public long maxRateBytesPerSec = 0;
    public long minFreeBytes = 2L << 30;
    /** Used for progress and totals until a real size is known (3 min of 1080p30). */
    public long estClipBytes = 191_000_000L;
    /** 0 = use the real clock. */
    public long nowOverride = 0;
    public int connectTimeoutMs = 10000;
    public int readTimeoutMs = 20000;
    /** Station link mode test override: scan this /24 prefix (e.g. "127.0.0") instead of the hotspot subnet. */
    public String scanSubnet = "";

    public long now() {
        return nowOverride != 0 ? nowOverride : System.currentTimeMillis();
    }
}
