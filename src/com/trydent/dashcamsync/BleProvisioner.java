package com.trydent.dashcamsync;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.ParcelUuid;

import com.trydent.dashcamsync.core.CamSettings;
import com.trydent.dashcamsync.core.Logger;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Sets the camera's Wi-Fi password over BLE the way SmartSight does (uk2.W0 / a0 / i1 / C1, t1 for the order):
 * read ACCESS_POINT_SSID, read WIFI_MODE (write AP mode only if the camera is in STA/OFF), write ACCESS_POINT_PASSWORD.
 * Every characteristic value read or written is logged.
 */
final class BleProvisioner {
    static final UUID SVC_CAMERA = UUID.fromString("c46b558b-8dbb-46a8-a991-d0b6ea0ddd60");
    static final UUID SVC_WIFI = UUID.fromString("8e6ed51a-eadb-4809-8b87-a972f8f58359");
    static final UUID CH_AP_STATUS = UUID.fromString("b5e22df3-31ee-42ab-be6a-9be0837aa344");
    static final UUID CH_AP_SSID = UUID.fromString("b5e22df4-31ee-42ab-be6a-9be0837aa344");
    static final UUID CH_AP_PASSWORD = UUID.fromString("b5e22df5-31ee-42ab-be6a-9be0837aa344");
    static final UUID CH_STA_STATUS = UUID.fromString("b5e22ded-31ee-42ab-be6a-9be0837aa344");
    static final UUID CH_STA_SSID = UUID.fromString("b5e22dee-31ee-42ab-be6a-9be0837aa344");
    static final UUID CH_STA_PASSWORD = UUID.fromString("b5e22def-31ee-42ab-be6a-9be0837aa344");
    static final UUID CH_WIFI_MODE = UUID.fromString("b5e22df6-31ee-42ab-be6a-9be0837aa344");

    static final class Result {
        String ssid;
        boolean passwordWritten;
        /** Clock setting now on the camera ("06/std"), when this session wrote or confirmed it. */
        String clockApplied;
        /** WIFI_MODE read back after this session's check/write (1 = AP 5 GHz, 2 = AP 2.4 GHz), or -1 if unread. */
        int mode = -1;
    }

    /** Wanted camera clock: zone code (CamSettings.zoneCode), daylight saving, and what was applied last time. */
    static final class Clock {
        int zone;
        boolean dst;
        String applied;
        String key() { return String.format(Locale.ROOT, "%02X/%s", zone, dst ? "dst" : "std"); }
    }

    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private final java.util.List<byte[]> notes = new java.util.ArrayList<>();

    private final Context ctx;
    private final Logger log;
    private final Object lk = new Object();
    private int connState = -1, connStatus;
    private boolean servicesDone;
    private int servicesStatus;
    private boolean opDone;
    private int opStatus;
    private byte[] opValue;

    private final int staSeq;

    BleProvisioner(Context ctx, Logger log) {
        this(ctx, log, 0);
    }

    BleProvisioner(Context ctx, Logger log, int staSeq) {
        this.ctx = ctx;
        this.log = log;
        this.staSeq = staSeq;
    }

    /** First 20-byte chunk of ib5.j(20, pw): UTF-8 bytes, plus a trailing 0x00 when the password is shorter than 20. */
    static byte[] encodePassword(String pw) {
        String first = pw.length() > 20 ? pw.substring(0, 20) : pw;
        byte[] b = first.getBytes(StandardCharsets.UTF_8);
        if (pw.length() >= 20) return b;
        byte[] o = java.util.Arrays.copyOf(b, b.length + 1);
        o[b.length] = 0;
        return o;
    }

    /** SmartSight strips everything except [A-Za-z0-9-. ] after trimming (m71.ACCEPTABLE_CHARS, ib5.I). */
    static String cleanSsid(byte[] b) {
        if (b == null) return "";
        return new String(b, StandardCharsets.UTF_8).trim().replaceAll("[^A-Za-z0-9-. ]", "");
    }

    private static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x));
        return s.toString();
    }

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            synchronized (lk) {
                connState = newState;
                connStatus = status;
                lk.notifyAll();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            synchronized (lk) {
                servicesDone = true;
                servicesStatus = status;
                lk.notifyAll();
            }
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
            synchronized (lk) {
                opValue = value;
                opStatus = status;
                opDone = true;
                lk.notifyAll();
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            synchronized (lk) {
                notes.add(value);
                lk.notifyAll();
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            synchronized (lk) {
                opStatus = status;
                opDone = true;
                lk.notifyAll();
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            synchronized (lk) {
                opStatus = status;
                opDone = true;
                lk.notifyAll();
            }
        }
    };

    private boolean await(BooleanSupplier cond, long ms, BooleanSupplier cancelled) {
        long end = System.currentTimeMillis() + ms;
        synchronized (lk) {
            while (!cond.getAsBoolean()) {
                if (cancelled.getAsBoolean()) return false;
                long rem = end - System.currentTimeMillis();
                if (rem <= 0) return false;
                try {
                    lk.wait(Math.min(rem, 500));
                } catch (InterruptedException e) {
                    return false;
                }
            }
            return true;
        }
    }

    private BluetoothGatt connect(BluetoothAdapter ad, String addr, BooleanSupplier cancelled) {
        BluetoothDevice dev;
        try {
            dev = ad.getRemoteDevice(addr);
        } catch (IllegalArgumentException e) {
            log.log("BLE: bad address \"" + addr + "\"");
            return null;
        }
        synchronized (lk) { connState = -1; servicesDone = false; }
        log.log("BLE: connecting GATT to " + addr);
        BluetoothGatt g = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE);
        if (g == null) return null;
        if (!await(() -> connState == BluetoothProfile.STATE_CONNECTED, 15000, cancelled)) {
            log.log("BLE: no connection to " + addr + " (state " + connState + ", status " + connStatus
                    + "). The camera probably only accepts one BLE central and SmartSight (or the phone's other app) holds it.");
            g.disconnect();
            g.close();
            return null;
        }
        log.log("BLE: connected");
        return g;
    }

    private String scan(BluetoothAdapter ad, BooleanSupplier cancelled) {
        BluetoothLeScanner sc = ad.getBluetoothLeScanner();
        if (sc == null) return null;
        final String[] found = {null};
        ScanCallback scb = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult r) {
                synchronized (lk) {
                    found[0] = r.getDevice().getAddress();
                    lk.notifyAll();
                }
            }
        };
        log.log("BLE: scanning for service " + SVC_CAMERA);
        sc.startScan(Collections.singletonList(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SVC_CAMERA)).build()),
                new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scb);
        await(() -> found[0] != null, 10000, cancelled);
        sc.stopScan(scb);
        log.log("BLE: scan result " + found[0]);
        return found[0];
    }

    private byte[] read(BluetoothGatt g, BluetoothGattCharacteristic c, String what, BooleanSupplier cancelled) {
        synchronized (lk) { opDone = false; opValue = null; }
        if (!g.readCharacteristic(c)) {
            log.log("BLE: read " + what + " not started");
            return null;
        }
        if (!await(() -> opDone, 5000, cancelled)) {
            log.log("BLE: read " + what + " timed out");
            return null;
        }
        log.log("BLE: read " + what + " status=" + opStatus + " value=" + hex(opValue) + " \"" + (opValue == null ? "" : new String(opValue, StandardCharsets.UTF_8).replaceAll("\\p{C}", ".")) + "\"");
        return opStatus == 0 ? opValue : null;
    }

    private boolean write(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v, String what, boolean secret, BooleanSupplier cancelled) {
        synchronized (lk) { opDone = false; }
        boolean noResp = (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0
                && (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        int rc = g.writeCharacteristic(c, v, noResp ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        if (rc != 0) {
            log.log("BLE: write " + what + " not started rc=" + rc);
            return false;
        }
        if (!await(() -> opDone, 5000, cancelled)) {
            log.log("BLE: write " + what + " timed out");
            return false;
        }
        log.log("BLE: wrote " + what + " status=" + opStatus + " value=" + (secret ? "(" + v.length + " bytes, hidden)" : hex(v)));
        return opStatus == 0;
    }

    /**
     * SmartSight ib5.j(i, s): split into i-char chunks, UTF-8 each, 0x00 appended to the last chunk, or a lone
     * {0x00} chunk when the string is empty or its last chunk is exactly i chars long.
     */
    static java.util.List<byte[]> chunks(String s, int size) {
        java.util.List<byte[]> out = new java.util.ArrayList<>();
        for (int i = 0; i < s.length(); i += size) out.add(s.substring(i, Math.min(s.length(), i + size)).getBytes(StandardCharsets.UTF_8));
        if (out.isEmpty() || s.length() % size == 0) {
            out.add(new byte[]{0});
        } else {
            byte[] last = out.get(out.size() - 1);
            byte[] n = java.util.Arrays.copyOf(last, last.length + 1);
            out.set(out.size() - 1, n);
        }
        return out;
    }

    private BluetoothGatt openGatt(String addr, BooleanSupplier cancelled) {
        BluetoothAdapter ad = ctx.getSystemService(BluetoothManager.class).getAdapter();
        if (ad == null || !ad.isEnabled()) {
            log.log("BLE: Bluetooth is off");
            return null;
        }
        BluetoothGatt g = addr == null || addr.trim().isEmpty() ? null : connect(ad, addr.trim(), cancelled);
        if (g == null && !cancelled.getAsBoolean()) {
            String found = scan(ad, cancelled);
            if (found != null && !found.equalsIgnoreCase(addr)) g = connect(ad, found, cancelled);
        }
        if (g == null) return null;
        g.discoverServices();
        if (!await(() -> servicesDone, 10000, cancelled) || servicesStatus != 0) {
            log.log("BLE: service discovery failed (status " + servicesStatus + ")");
            g.disconnect();
            g.close();
            return null;
        }
        return g;
    }

    /** Looks in the Wi-Fi account service first, then in every service (SmartSight looks the characteristic up globally). */
    private BluetoothGattCharacteristic findChar(BluetoothGatt g, UUID u) {
        BluetoothGattService svc = g.getService(SVC_WIFI);
        BluetoothGattCharacteristic c = svc == null ? null : svc.getCharacteristic(u);
        if (c != null) return c;
        for (BluetoothGattService s : g.getServices()) {
            c = s.getCharacteristic(u);
            if (c != null) {
                log.log("BLE: " + u + " found in service " + s.getUuid() + " (not in the Wi-Fi account service)");
                return c;
            }
        }
        return null;
    }

    private boolean writeChunks(BluetoothGatt g, BluetoothGattCharacteristic c, String value, String what, boolean secret, BooleanSupplier cancelled) {
        int n = 0;
        for (byte[] ch : chunks(value, 20)) {
            if (!write(g, c, ch, what + " chunk " + (++n), secret, cancelled)) return false;
        }
        return true;
    }

    /**
     * Station mode, like SmartSight's uk2.u1(ssid, pw): all SSID chunks to STATION_MODE_SSID, then all password
     * chunks to STATION_MODE_PASSWORD, then WIFI_MODE=0 (STA). Polls STATION_MODE_STATUS for up to pollMs
     * (stops early when it reads 01). Returns true when every write succeeded.
     */
    boolean provisionStation(String addr, String ssid, String pass, long pollMs, BooleanSupplier cancelled) {
        BluetoothGatt g = null;
        try {
            g = openGatt(addr, cancelled);
            if (g == null) return false;
            BluetoothGattCharacteristic ssidC = findChar(g, CH_STA_SSID), pwC = findChar(g, CH_STA_PASSWORD);
            BluetoothGattCharacteristic stC = findChar(g, CH_STA_STATUS), modeC = findChar(g, CH_WIFI_MODE);
            if (ssidC == null || pwC == null || modeC == null) {
                log.log("BLE: station characteristics missing (ssid=" + (ssidC != null) + " pw=" + (pwC != null) + " mode=" + (modeC != null) + ")");
                return false;
            }
            if (stC != null) read(g, stC, "STATION_MODE_STATUS (before)", cancelled);
            read(g, ssidC, "STATION_MODE_SSID (before)", cancelled);
            read(g, modeC, "WIFI_MODE (before)", cancelled);
            boolean pauses = (staSeq & 1) != 0, offFirst = (staSeq & 2) != 0;
            log.log("BLE: station sequence " + staSeq + " (pauses=" + pauses + " wifiOffFirst=" + offFirst + ")");
            boolean ok = writeChunks(g, ssidC, ssid, "STATION_MODE_SSID", false, cancelled);
            if (ok && pauses) await(() -> false, 2000, cancelled);
            ok = ok && writeChunks(g, pwC, pass, "STATION_MODE_PASSWORD", true, cancelled);
            if (ok && pauses) await(() -> false, 2000, cancelled);
            if (ok && offFirst) {
                ok = write(g, modeC, new byte[]{3}, "WIFI_MODE=3 (OFF)", false, cancelled);
                for (int i = 0; i < 8 && !cancelled.getAsBoolean(); i++) {
                    await(() -> false, 1000, cancelled);
                    byte[] m = read(g, modeC, "WIFI_MODE (after OFF)", cancelled);
                    if (m != null && m.length > 0 && m[0] == 3) break;
                }
            }
            ok = ok && write(g, modeC, new byte[]{0}, "WIFI_MODE=0 (STA)", false, cancelled);
            read(g, ssidC, "STATION_MODE_SSID (verify)", cancelled);
            read(g, modeC, "WIFI_MODE (verify)", cancelled);
            if (!ok) return false;
            if (stC != null) {
                long end = System.currentTimeMillis() + pollMs;
                String last = null, lastMode = null;
                while (System.currentTimeMillis() < end && !cancelled.getAsBoolean()) {
                    byte[] v = read(g, stC, "STATION_MODE_STATUS", cancelled);
                    String h = hex(v);
                    if (!h.equals(last)) log.log("BLE: station status changed to " + h);
                    byte[] mv = read(g, modeC, "WIFI_MODE (poll)", cancelled);
                    String mh = hex(mv);
                    if (!mh.equals(lastMode)) log.log("BLE: WIFI_MODE now " + mh);
                    lastMode = mh;
                    last = h;
                    if (v != null && v.length == 1 && v[0] == 1) {
                        log.log("BLE: station status 01 (camera reports connected)");
                        break;
                    }
                    await(() -> false, 1000, cancelled);
                }
            }
            return true;
        } catch (RuntimeException e) {
            log.log("BLE station provisioning error: " + e);
            return false;
        } finally {
            if (g != null) {
                g.disconnect();
                g.close();
                log.log("BLE: GATT closed");
            }
        }
    }

    /** Reconnects and writes WIFI_MODE (1 = AP 5 GHz) so SmartSight finds the camera as usual. */
    boolean setWifiMode(String addr, int mode, BooleanSupplier cancelled) {
        BluetoothGatt g = null;
        try {
            g = openGatt(addr, cancelled);
            if (g == null) return false;
            BluetoothGattCharacteristic modeC = findChar(g, CH_WIFI_MODE);
            if (modeC == null) return false;
            read(g, modeC, "WIFI_MODE (before restore)", cancelled);
            boolean ok = write(g, modeC, new byte[]{(byte) mode}, "WIFI_MODE=" + mode, false, cancelled);
            read(g, modeC, "WIFI_MODE (verify)", cancelled);
            return ok;
        } catch (RuntimeException e) {
            log.log("BLE setWifiMode error: " + e);
            return false;
        } finally {
            if (g != null) {
                g.disconnect();
                g.close();
                log.log("BLE: GATT closed");
            }
        }
    }

    /** Returns null if the camera could not be reached over BLE (the caller carries on to the Wi-Fi join). */
    /** Sends one settings frame and logs what the camera answers on RX within 2.5 s. */
    private boolean send(BluetoothGatt g, BluetoothGattCharacteristic tx, byte[] frame, String what, BooleanSupplier cancelled) {
        synchronized (lk) { notes.clear(); }
        boolean ok = write(g, tx, frame, what, false, cancelled);
        await(() -> !notes.isEmpty(), 2500, cancelled);
        await(() -> false, 300, cancelled);  // an answer may come in several notifications
        StringBuilder sb = new StringBuilder();
        synchronized (lk) { for (byte[] n : notes) sb.append(sb.length() == 0 ? "" : " | ").append(CamSettings.hex(n)); }
        log.log("BLE clock: " + what + " -> " + (sb.length() == 0 ? "no answer" : sb));
        return ok;
    }

    /**
     * Reads (and logs) automatic time, daylight saving and time zone, then sets zone and DST if they differ from what
     * this app applied last time. Packets from SmartSight (CamSettings); first use on the M2 2026-12-15.
     */
    private String clockSync(BluetoothGatt g, Clock want, BooleanSupplier cancelled) {
        if (want.key().equals(want.applied)) return want.key();  // nothing to do: no BLE traffic, no delay
        BluetoothGattCharacteristic tx = findChar(g, UUID.fromString(CamSettings.TX)), rx = findChar(g, UUID.fromString(CamSettings.RX));
        if (tx == null) {
            log.log("BLE clock: settings characteristic missing; camera clock left as is");
            return null;
        }
        if (rx != null) {
            g.setCharacteristicNotification(rx, true);
            BluetoothGattDescriptor d = rx.getDescriptor(CCCD);
            if (d != null) {
                synchronized (lk) { opDone = false; }
                int rc = g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                boolean done = rc == 0 && await(() -> opDone, 3000, cancelled);
                log.log("BLE clock: notifications on RX " + (done ? "status=" + opStatus : "not confirmed rc=" + rc));
            }
        }
        send(g, tx, CamSettings.read(CamSettings.AUTO_TIME), "read automatic time", cancelled);
        send(g, tx, CamSettings.read(CamSettings.DST), "read daylight saving", cancelled);
        send(g, tx, CamSettings.read(CamSettings.TIME_ZONE), "read time zone", cancelled);
        boolean ok = send(g, tx, CamSettings.set(CamSettings.TIME_ZONE, want.zone), String.format(Locale.ROOT, "set time zone %02X", want.zone), cancelled);
        ok &= send(g, tx, CamSettings.set(CamSettings.DST, want.dst ? 1 : 0), "set daylight saving " + (want.dst ? "on" : "off"), cancelled);
        send(g, tx, CamSettings.read(CamSettings.DST), "read daylight saving (verify)", cancelled);
        send(g, tx, CamSettings.read(CamSettings.TIME_ZONE), "read time zone (verify)", cancelled);
        log.log("BLE clock: " + (ok ? "wrote zone/DST " + want.key() : "write failed; will retry next time"));
        return ok ? want.key() : null;
    }

    Result provision(String addr, String password, BooleanSupplier cancelled) {
        return provision(addr, password, null, cancelled);
    }

    Result provision(String addr, String password, Clock clock, BooleanSupplier cancelled) {
        return provision(addr, password, clock, 1, cancelled);
    }

    /** wantMode: AP band to leave the camera in, 1 = 5 GHz, 2 = 2.4 GHz (WIFI_MODE values). */
    Result provision(String addr, String password, Clock clock, int wantMode, BooleanSupplier cancelled) {
        BluetoothGatt g = null;
        try {
            BluetoothAdapter ad = ctx.getSystemService(BluetoothManager.class).getAdapter();
            if (ad == null || !ad.isEnabled()) {
                log.log("BLE: Bluetooth is off");
                return null;
            }
            g = addr == null || addr.trim().isEmpty() ? null : connect(ad, addr.trim(), cancelled);
            if (g == null && !cancelled.getAsBoolean()) {
                String found = scan(ad, cancelled);
                if (found != null && !found.equalsIgnoreCase(addr)) g = connect(ad, found, cancelled);
            }
            if (g == null) return null;
            g.discoverServices();
            if (!await(() -> servicesDone, 10000, cancelled) || servicesStatus != 0) {
                log.log("BLE: service discovery failed (status " + servicesStatus + ")");
                return null;
            }
            BluetoothGattService svc = g.getService(SVC_WIFI);
            if (svc == null) {
                StringBuilder sb = new StringBuilder();
                for (BluetoothGattService s : g.getServices()) sb.append(s.getUuid()).append(' ');
                log.log("BLE: Wi-Fi account service missing; services: " + sb);
                return null;
            }
            Result r = new Result();
            BluetoothGattCharacteristic ssidC = svc.getCharacteristic(CH_AP_SSID);
            BluetoothGattCharacteristic pwC = svc.getCharacteristic(CH_AP_PASSWORD);
            BluetoothGattCharacteristic modeC = svc.getCharacteristic(CH_WIFI_MODE);
            BluetoothGattCharacteristic statC = svc.getCharacteristic(CH_AP_STATUS);
            if (ssidC != null) {
                String s = cleanSsid(read(g, ssidC, "ACCESS_POINT_SSID", cancelled));
                if (!s.isEmpty()) r.ssid = s;
                log.log("BLE: camera SSID = " + (r.ssid != null ? r.ssid : "(unreadable, using the ssid setting)"));
            }
            if (statC != null) read(g, statC, "ACCESS_POINT_STATUS", cancelled);
            if (modeC != null) {
                byte[] m = read(g, modeC, "WIFI_MODE", cancelled);
                if (m != null && m.length > 0) r.mode = m[0];
                if (m != null && m.length > 0 && m[0] != wantMode) {
                    log.log("BLE: camera Wi-Fi mode " + m[0] + ", switching to " + (wantMode == 2 ? "AP 2.4 GHz (2)" : "AP 5 GHz (1)"));
                    write(g, modeC, new byte[]{(byte) wantMode}, "WIFI_MODE=" + wantMode, false, cancelled);
                    await(() -> false, 3000, cancelled);  // the AP restarts on the new band
                    byte[] v = read(g, modeC, "WIFI_MODE (verify)", cancelled);
                    if (v != null && v.length > 0) r.mode = v[0];
                    log.log("BLE: camera Wi-Fi mode now " + r.mode + (r.mode == wantMode ? "" : " (the camera did not take " + wantMode + ")"));
                }
            }
            if (pwC == null) {
                log.log("BLE: ACCESS_POINT_PASSWORD characteristic missing");
                return r;
            }
            if (password.length() > 19) log.log("BLE: password longer than 19 chars: only the first 20-byte chunk is written, the camera may reject it");
            if (clock != null) {
                try {
                    r.clockApplied = clockSync(g, clock, cancelled);
                } catch (RuntimeException e) {
                    log.log("BLE clock error (ignored): " + e);
                }
            }
            r.passwordWritten = write(g, pwC, encodePassword(password), "ACCESS_POINT_PASSWORD", true, cancelled);
            if (r.passwordWritten) {
                await(() -> false, 1500, cancelled); // let the camera apply it
            }
            return r;
        } catch (RuntimeException e) {
            log.log("BLE provisioning error: " + e);
            return null;
        } finally {
            if (g != null) {
                g.disconnect();
                g.close();
                log.log("BLE: GATT closed");
            }
        }
    }
}
