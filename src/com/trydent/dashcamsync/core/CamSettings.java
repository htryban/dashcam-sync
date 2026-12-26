package com.trydent.dashcamsync.core;

import java.util.Locale;

/**
 * Camera settings over BLE, from the SmartSight 4.13 decompile (BtPreference, o21.i, aqd.b): frames go to
 * characteristic b5e22df7 (CEDAR_DASH_CAMERA_TX) in service c46b558b, answers come as notifications on b5e22df8 (RX).
 * Frame: AA 55, payload length (2 bytes LE), payload, sum of the payload bytes (2 bytes LE), BB 66.
 * Payload: 08 &lt;type&gt; 00 to read a setting, 0A &lt;type&gt; 00 &lt;value&gt; 00 to set one.
 * Types: 05 automatic time (GPS), 06 daylight saving, 24 time zone.
 */
public final class CamSettings {
    public static final String TX = "b5e22df7-31ee-42ab-be6a-9be0837aa344";
    public static final String RX = "b5e22df8-31ee-42ab-be6a-9be0837aa344";
    public static final int AUTO_TIME = 0x05, DST = 0x06, TIME_ZONE = 0x24;
    private static final int READ = 0x08, SET = 0x0A;

    private CamSettings() {}

    public static byte[] frame(int... payload) {
        byte[] b = new byte[payload.length + 8];
        b[0] = (byte) 0xAA;
        b[1] = 0x55;
        b[2] = (byte) payload.length;
        b[3] = (byte) (payload.length >> 8);
        int sum = 0;
        for (int i = 0; i < payload.length; i++) {
            b[4 + i] = (byte) payload[i];
            sum += payload[i] & 0xFF;
        }
        b[4 + payload.length] = (byte) sum;
        b[5 + payload.length] = (byte) (sum >> 8);
        b[6 + payload.length] = (byte) 0xBB;
        b[7 + payload.length] = 0x66;
        return b;
    }

    public static byte[] read(int type) {
        return frame(READ, type, 0);
    }

    public static byte[] set(int type, int value) {
        return frame(SET, type, 0, value, 0);
    }

    /** SmartSight aqd.b: GMT offset (standard time, minutes) to the camera's zone code, or -1 if it has none. */
    public static int zoneCode(int offsetMinutes) {
        int[][] t = {{-720, 0x00}, {-600, 0x02}, {-540, 0x03}, {-480, 0x04}, {-420, 0x05}, {-360, 0x06}, {-300, 0x07}, {-240, 0x08},
                {-210, 0x09}, {-180, 0x0A}, {-60, 0x0C}, {0, 0x0D}, {60, 0x0E}, {120, 0x0F}, {180, 0x10}, {210, 0x11}, {240, 0x12},
                {270, 0x13}, {300, 0x14}, {330, 0x15}, {360, 0x16}, {420, 0x17}, {480, 0x18}, {540, 0x19}, {570, 0x1A}, {600, 0x1B},
                {630, 0x1C}, {660, 0x1D}, {720, 0x1E}};
        for (int[] r : t) if (r[0] == offsetMinutes) return r[1];
        return -1;
    }

    public static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02X", x));
        return s.toString();
    }
}
