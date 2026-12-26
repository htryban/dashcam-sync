package com.trydent.dashcamsync;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts a sync when the car's Bluetooth connects; stops it gracefully when it disconnects. */
public class BtReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        AppLog log = AppLog.get(ctx);
        BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        String name = null;
        try {
            if (d != null) name = d.getName();
        } catch (SecurityException e) {
            log.log("BT event ignored: BLUETOOTH_CONNECT not granted");
            return;
        }
        boolean match = Prefs.matchesTrigger(ctx, name);
        if (!match) {
            android.util.Log.i(AppLog.TAG, "BT " + intent.getAction() + " for \"" + name + "\": not a trigger");
            return;
        }
        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(intent.getAction())) {
            log.log("BT connected: " + name);
            if (SyncService.running) {
                log.log("trigger ignored: sync already running");
                return;
            }
            long since = System.currentTimeMillis() - Prefs.lastSuccess(ctx);
            // Backlog off, every drive is new footage: a quick stop and restart (car test 2026-12-15 15:44 -> 15:45) must
            // sync again. The debounce only made sense when each run worked through the backlog.
            if (Prefs.flag(ctx, "backlog") && since < Prefs.DEBOUNCE_MS) {
                log.log("trigger ignored: last successful sync finished " + since / 1000 + " s ago");
                // No sync this time, so nothing contends for the camera's BLE: start Drive Smarter now.
                if (DriveSmarter.enabled(ctx)) inBackground(() -> DriveSmarter.start(log));
                return;
            }
            SyncService.start(ctx, false, "bluetooth " + name);
        } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(intent.getAction())) {
            log.log("BT disconnected: " + name);
            SyncService.stopFromOutside(ctx, "bt disconnect");
            if (DriveSmarter.enabled(ctx)) inBackground(() -> DriveSmarter.stop(log));
        }
    }

    private void inBackground(Runnable r) {
        PendingResult pr = goAsync();
        new Thread(() -> { try { r.run(); } finally { pr.finish(); } }, "drivesmarter").start();
    }
}
