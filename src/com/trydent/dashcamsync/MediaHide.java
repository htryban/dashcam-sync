package com.trydent.dashcamsync;

import android.content.Context;
import android.media.MediaScannerConnection;

import java.io.File;

/**
 * Keeps dashcam clips out of the photo picker, gallery apps and "recent" lists by placing a
 * .nomedia file in the destination folder. MediaProvider then indexes the files as non-media,
 * so they stay browsable in file managers. On a change the folder is rescanned, which
 * reclassifies clips that were already indexed (or restores them when the setting is switched off).
 */
final class MediaHide {
    private MediaHide() {}

    static boolean enabled(Context c) {
        return Prefs.flag(c, "hide_media");
    }

    /** Creates or removes dest/.nomedia to match the setting; rescans the folder if that changed. Does file IO. */
    static void apply(Context c) {
        AppLog log = AppLog.get(c);
        String dest = Prefs.get(c, "dest").trim();
        if (dest.isEmpty()) return;
        File root = new File(dest);
        File marker = new File(root, ".nomedia");
        boolean hide = enabled(c);
        boolean changed = false;
        try {
            if (hide && !marker.exists()) {
                if (!root.isDirectory() && !root.mkdirs()) return;
                changed = marker.createNewFile();
                if (changed) log.log("hide_media: created " + marker + " (clips hidden from galleries, pickers and recents)");
            } else if (!hide && marker.exists()) {
                changed = marker.delete();
                if (changed) log.log("hide_media: removed " + marker + " (clips visible to galleries again)");
            }
        } catch (Exception e) {
            log.log("hide_media: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return;
        }
        if (changed) {
            // Scanning the folder walks it recursively and updates every clip's media type.
            MediaScannerConnection.scanFile(c.getApplicationContext(), new String[]{root.getPath()}, null,
                    (path, uri) -> log.log("hide_media: rescanned " + path));
        }
    }

    static void applyAsync(Context c) {
        Context app = c.getApplicationContext();
        new Thread(() -> apply(app), "hide-media").start();
    }
}
