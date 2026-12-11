package com.trydent.dashcamsync.core;

/** Run settings for the sync engine (plain data). */
public class Config {
    public String host = "192.168.42.1";
    public int httpPort = 80;
    public int keepAlivePort = 3333;
    public int keepAliveMs = 3000;
    public int days = 7;
    public String destRoot = "/storage/emulated/0/Videos/Audi Escort M2";
    public boolean keepAlive = true;
    public boolean normalClips = true;
    /** One-time backfill: take event clips of any age (queued after everything else). */
    public boolean eventBackfill = false;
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
