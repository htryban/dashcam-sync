package com.trydent.dashcamsync;

import android.content.Context;
import android.util.Log;

import com.trydent.dashcamsync.core.FileLogger;

import java.io.File;

/** App-wide log: filesDir/sync.log (1 MB, rotated once) mirrored to logcat tag DashcamSync. */
final class AppLog extends FileLogger {
    static final String TAG = "DashcamSync";
    private static AppLog instance;

    private AppLog(File f) {
        super(f, 1_000_000);
    }

    static synchronized AppLog get(Context ctx) {
        if (instance == null) instance = new AppLog(new File(ctx.getApplicationContext().getFilesDir(), "sync.log"));
        return instance;
    }

    @Override
    protected void mirror(String line) {
        Log.i(TAG, line.length() > 3000 ? line.substring(0, 3000) + "..." : line);
    }
}
