package com.trydent.dashcamsync.core;

import java.util.Locale;

/** Outcome of one run. */
public final class Summary {
    public int wanted, downloaded, skipped, failed;
    public long bytes, remainingBytes;
    public double seconds;
    public String stopReason = "complete";
    public boolean probe;
    /** camera_cleanup: files deleted from the camera; matching files still on it (-1 = cleanup didn't run to the end). */
    public int deletedFuture, futureLeft = -1;
    /** Recording guard outcome, e.g. "recording" or "NOT recording" (null = guard off). */
    public String recording;
    public int recordingChecks, liveClips, liveTicks;
    /** Downloads ran out and the session waited for new clips (stayed connected in real time). */
    public boolean caughtUp;
    public long recordedMs;

    public double mbps() {
        return seconds > 0 ? bytes / 1048576.0 / seconds : 0;
    }

    @Override
    public String toString() {
        String s = String.format(Locale.US, "%sdownloaded %d/%d, %d skipped, %d failed, %.3f GB, avg %.2f MB/s, stop: %s",
                probe ? "PROBE: " : "", downloaded, wanted, skipped, failed, bytes / 1073741824.0, mbps(), stopReason);
        if (recording != null) s += ", camera " + recording;
        if (deletedFuture > 0 || futureLeft > 0)
            s += String.format(Locale.US, ", camera cleanup: %d deleted, %d left", deletedFuture, Math.max(0, futureLeft));
        if (remainingBytes > 0 && mbps() > 0)
            s += String.format(Locale.US, ", remaining %.2f GB (~%d min)", remainingBytes / 1073741824.0,
                    (long) (remainingBytes / 1048576.0 / mbps() / 60 + 0.5));
        return s;
    }
}
