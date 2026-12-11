package com.trydent.dashcamsync.core;

/** One remote file from a listing. */
public final class Entry {
    /** Absolute camera path, e.g. /Normal/20261210_0017_CAM.MP4. */
    public String path;
    public String name;
    /** Event, Favorite, Normal or Photo (the local sub-folder). */
    public String category = "Normal";
    /** Epoch millis in the phone's time zone, or -1 if neither listing nor filename has a date. */
    public long time = -1;
    /** Position in the camera's listing (kept for ordering when dates are suspect). */
    public int index;
    public long size = -1;

    public boolean isVideo() {
        return name.toUpperCase(java.util.Locale.ROOT).endsWith(".MP4");
    }

    /** Sidecar GPS path (same base name, lowercase .map as seen in the capture). */
    public String mapPath() {
        return path.substring(0, path.length() - 4) + ".map";
    }

    @Override
    public String toString() {
        return path + " [" + category + "]";
    }
}
