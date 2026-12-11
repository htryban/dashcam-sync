package com.trydent.dashcamsync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * adb test hook (shell holds DUMP):
 *   am broadcast -n com.trydent.dashcamsync/.DebugReceiver -a com.trydent.dashcamsync.SYNC
 *   ... -a com.trydent.dashcamsync.PROBE | .STOP | .LINKTEST (helper up -> msg_id=1 -> helper down, no BLE)
 *   ... -a com.trydent.dashcamsync.SET --es key host --es value 127.0.0.1
 */
public class DebugReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        AppLog log = AppLog.get(ctx);
        String a = intent.getAction() == null ? "" : intent.getAction();
        log.log("debug broadcast " + a);
        if (a.endsWith(".SYNC") || a.endsWith(".PROBE")) {
            if (SyncService.running) log.log("already running");
            else SyncService.start(ctx, a.endsWith(".PROBE"), "debug broadcast");
        } else if (a.endsWith(".LINKTEST")) {
            if (SyncService.running) log.log("already running");
            else SyncService.startLinkTest(ctx);
        } else if (a.endsWith(".STOP")) {
            SyncService.stopFromOutside(ctx, "debug stop");
        } else if (a.endsWith(".SET")) {
            String k = intent.getStringExtra("key"), v = intent.getStringExtra("value");
            if (k != null && v != null && Prefs.isKey(k)) {
                Prefs.set(ctx, k, v);
                log.log("set " + k + ((k.equals("password") || k.equals("hs_pass")) ? " (hidden)" : "=" + v));
            } else {
                log.log("SET rejected: key=" + k + " (valid: " + validKeys() + ")");
            }
        }
    }

    private static String validKeys() {
        StringBuilder b = new StringBuilder();
        for (String[] s : Prefs.SETTINGS) b.append(b.length() > 0 ? "," : "").append(s[0]);
        return b.toString();
    }
}
