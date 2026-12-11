# Dashcam Sync (com.trydent.dashcamsync): spec (round 2, Novatek protocol)

When the car's Bluetooth ("RS5") connects, join the Escort M2 dashcam's Wi-Fi and download the recent clips that
aren't on the phone yet into `/storage/emulated/0/Videos/Audi Escort M2/<Event|Favorite|Normal|Photo>/`.
Protocol: ../dashcam-backup/PROTOCOL.md, section "Escort M2: REAL protocol" (from a car capture). The camera is
Novatek (hfs HTTP server), NOT Ambarella; the earlier Ambarella client was removed.

## Platform / build
Plain Java, no Gradle, no libraries, minSdk 33 / targetSdk 36. `./build.sh` -> `build/DashcamSync.apk`, signed with
`~/.android/dashcamsync.jks`. Protocol and download code is in `core/` (no android.*) and is tested on a plain JVM
against `tools/mock_camera.py` with `tools/run_harness.sh`.

## Components
1. **BtReceiver**: ACL_CONNECTED / ACL_DISCONNECTED for devices in the trigger setting (default "RS5").
   Connect starts SyncService unless a sync is running or the last successful sync ended < 5 min ago;
   disconnect stops it gracefully.
2. **SyncService** (foreground, dataSync): partial WakeLock + high-perf WifiLock, progress notification with Stop.
   Sequence: initial delay -> BLE provisioning -> link (see Link modes; `iface` default) -> sync -> release everything.
3. **BLE provisioning** (BleProvisioner; setting `ble_provision`, default on). GATT to `cam_ble`
   (<camera BLE address>), fallback scan for service c46b558b-8dbb-46a8-a991-d0b6ea0ddd60. In service
   8e6ed51a-eadb-4809-8b87-a972f8f58359: read ACCESS_POINT_SSID b5e22df4 (-> SSID), read ACCESS_POINT_STATUS
   b5e22df3 (logged), read WIFI_MODE b5e22df6 (write 0x01 only if the camera is in STA=0 or OFF=3), write our password
   to ACCESS_POINT_PASSWORD b5e22df5. Password = setting `password`, or a random 10-char alphanumeric stored on first
   use. Encoding (SmartSight ib5.j(20, pw), first chunk): UTF-8 bytes, plus a trailing 0x00 if shorter than 20;
   default write type. All values read/written are logged. If the camera refuses the BLE connection (SmartSight may
   hold it), log it and continue to the Wi-Fi join with the `ssid` setting.
4. **Wi-Fi join** (WifiJoiner): WifiNetworkSpecifier (exact SSID + WPA2 passphrase), TRANSPORT_WIFI, INTERNET removed,
   30 s requests retried for 4 min, never bindProcessToNetwork; all sockets/HTTP go through the Network. Logs the
   interface name, frequency and link speed. **aa_safe** (default on, `aa_ssid` default "<car AP SSID>"): before
   requesting, note the interfaces of Wi-Fi networks that lack INTERNET (or all Wi-Fi if the primary SSID is the
   AA SSID); if the camera network comes up on one of them, release it, log "would disrupt Android Auto" and stop.
   Host not 192.168.42.x = test mode: no BLE, no Wi-Fi request.
5. **Camera client** (NovatekClient, HTTP port 80 / setting `http_port`):
   - `/?custom=1&msg_id=1` info (logged);
   - `/?custom=1&msg_id=9&param1=<folder>` for normal, event, Favorites, photo (404 ignored). Reply:
     `{"total":N,"param":[{"path","date","time"}]}`, no sizes, no paging parameter exists in the vendor app, so
     `total` > entries is only logged. Truncated JSON is salvaged by regex;
   - `/?custom=1&msg_id=10&param1=<urlencoded path>`: text up to the first ',' is
     `jpg|path|size|WxH|yyyy-MM-dd HH:mm:ss|fps|ms` (size used to skip equal-size files and as the expected size).
   - Keepalive (KeepAlive): TCP host:3333, `{'msg_id':0, 'type':'connect'}` every 3 s, replies ignored,
     reconnect on drop; runs for the whole session (setting `keepalive`).
6. **Selection**: favorites and photos always; event and normal clips if dated within the last N days (`days`, 7) or
   more than 1 day in the future (unreliable camera clock) or undated; normal clips can be turned off (`normal`).
   Date = listing date+time, else yyyyMMdd in the file name. Order: event, favorites, photos, normal; within a group
   trustworthy dates newest first, then future/undated in listing order. `max_gb` (0 = unlimited) stops before a
   clip that would exceed the cap. Skip when dest exists with the msg_id=10 size. Min free space 2 GB.
7. **Downloader**: GET http://host/<path> into `<name>.part` with Range resume (206/416 handled), size checked
   against Content-Length/Content-Range and msg_id=10, rename, set lastModified to the clip time, media-scan.
   The `.map` sidecar (same base name, lowercase) is fetched after each MP4; errors ignored. Stops on user Stop,
   BT disconnect, network lost, 3 consecutive failures, low storage, max GB. Never deletes on the camera.
8. **Logging**: filesDir/sync.log (1 MB, rotated once) + logcat tag DashcamSync: phases, every request, per-file
   bytes/seconds/MB/s, run summary, "last run" in shared prefs.
9. **MainActivity** (built in code): all settings, Sync now / Probe only / Stop, permission buttons (BLUETOOTH_CONNECT,
   BLUETOOTH_SCAN, POST_NOTIFICATIONS, NEARBY_WIFI_DEVICES, location, all-files access), last run + log tail.
10. **DebugReceiver** (DUMP-protected): `.SYNC`, `.PROBE`, `.STOP`, `.SET --es key K --es value V`, `.LINKTEST` (link=iface only: helper up -> msg_id=1 -> helper down, stored
    password, no BLE, no sync; logs primary Wi-Fi before/after).

## Link modes (setting `link`: `iface` default, `ap`, `station`)
`iface` (default, needs root): a second Wi-Fi interface next to wlan0, so wlan0 stays on the car (Android Auto). Verified by
hand: Android's WifiNetworkFactory serves one WifiNetworkSpecifier connection at a time and wireless AA holds it (`ap` can't
work), and the camera firmware ignores WIFI_MODE=0 (`station` can't work), but a root-created interface works.
Flow in SyncService: delay -> BLE provisioning (camera AP password; WIFI_MODE forced to AP 5 GHz if it was STA/OFF) ->
log primary Wi-Fi SSID/MHz -> `RootLink.install()` writes core/M2Link.SCRIPT to `<chroot>/var/lib/dashcamsync/m2link.sh`
(mode 700) -> helper `up` -> wait up to 30 s total (association + GET msg_id=1) -> normal engine against 192.168.42.1 with
PlainNetFactory (plain sockets, no Network binding; keepalive :3333 as usual) -> finally helper `down` (always, idempotent,
even after a failed `up`) and log the primary Wi-Fi again.
Exact su calls (password goes on stdin of `up`, never on a command line):
`su -c "chroot /data/local/debian /bin/sh /var/lib/dashcamsync/m2link.sh up '<ssid>' '<iface_name>' '<iface_freq>' auto 4242 9000"`
`su -c "chroot /data/local/debian /bin/sh /var/lib/dashcamsync/m2link.sh down '<iface_name>' 4242 9000"`
Helper `up` (inside the chroot, Debian iw/ip/wpa_supplicant/wpa_cli): checks /proc, /sys, /dev are mounted (else
`M2LINK FAIL chroot_not_mounted`; it never mounts anything) and that the binaries exist; refuses if the interface name
already exists or ip rule pref 9000 is taken (not ours); finds the phy of wlan0 (`iw dev wlan0 info`); `iw phy <phy>
interface add <iface> type managed`; `ip link set up`; wpa_supplicant -B -D nl80211 with a mode 600 conf
(`ctrl_interface=<dir>`, network {ssid, psk, scan_freq=<iface_freq> unless empty}); polls `wpa_cli status` for COMPLETED
(20 s); `ip addr add 192.168.42.2/24`; `ip route add 192.168.42.0/24 dev <iface> table 4242`; `ip rule add to
192.168.42.0/24 lookup 4242 pref 9000` (without it app UIDs hit "32000: from all unreachable"). `down` removes only what
our markers say we added (rule pref 9000, table 4242, our wpa_supplicant by pidfile, the interface we created) and deletes
the conf; markers from before a reboot are ignored. It never touches wlan0 or Android's Wi-Fi service. Output lines are
`M2LINK OK iface=.. freq=.. ip=..`, `M2LINK FAIL <reason> <detail>`, `M2LINK DOWN OK`, `M2LINK INFO|LOG ..`; every line is
copied to sync.log as `m2link: ...` (core/M2Link.parse). If su fails: "root not granted: allow com.trydent.dashcamsync in
KernelSU Manager". Settings: `iface_name` (wlan1), `iface_freq` (5180, empty = scan all), `chroot` (/data/local/debian).
Measured by hand: wpa_state=COMPLETED in ~8 s, 50 MB at 2.2 MB/s from an ordinary app UID.

`ap`: the original path (BLE sets the camera's AP password, WifiNetworkSpecifier join). WifiJoiner now backs off: at
least 10 s between requests, and after 3 consecutive onUnavailable arriving < 2 s after the request it stops with
"Wi-Fi request rejected (another app holds the Wi-Fi connection, e.g. Android Auto)". Wireless Android Auto holds the only
specifier connection, so `ap` cannot work while AA is connected.

`station`: the camera joins a phone local-only hotspot, which coexists with AA.
1. Hotspot (Hotspot.java): WifiManager.startLocalOnlyHotspot (API 30+ getSoftApConfiguration -> SSID/passphrase; failure
   logged exactly, e.g. ERROR_INCOMPATIBLE_MODE / SecurityException). Fallback if `lohs_su`: `su -c "cmd wifi start-lohs
   <hs_ssid> wpa2 <hs_pass> -b 5"` (hs_ssid default "M2Sync-"+4 random, hs_pass 16 random, generated once and stored);
   waits up to 15 s for "Lohs onStarted" / "SAP is enabled", leaves the process alone (it exits rc=0 by itself while the
   hotspot stays up). Stop: reservation.close() or `su -c "cmd wifi stop-lohs"`, always in a finally.
2. Interface: java.net.NetworkInterface, up, not wlan0/rmnet/tun/..., IPv4 address that was not there before start.
3. BLE (BleProvisioner.provisionStation), same GATT session: write STATION_MODE_SSID (b5e22dee) chunks, then
   STATION_MODE_PASSWORD (b5e22def) chunks, then WIFI_MODE (b5e22df6) = 0; poll STATION_MODE_STATUS (b5e22ded) up to
   40 s (raw values logged; stops early on 01).
   SmartSight (uk2.u1(ssid, pw), uk2src ~2251-2380): `ib5.j(mtu, s)` for both strings, then all SSID chunks, then all
   password chunks, each written via M() = characteristic.setValue + writeCharacteristic (default write type, waits for the
   response). ib5.j: chunk by characters, UTF-8, 0x00 appended to the last chunk (or a lone 00 chunk if the string is
   empty or a multiple of the chunk size). We use 20-char chunks. SmartSight only calls u1 from ch9 with the placeholders
   "NotConfigured"/"********" (to clear stored station credentials when the read SSID is configured); I found no code path
   in the decompile that writes real station credentials, and no WIFI_MODE write adjacent to it (Y(mode) writes one byte
   alone; t1 order for AP is a0, i1, C1). So the SSID -> password -> WIFI_MODE=0 order is our inference. STATION_MODE_STATUS
   notifications are enabled at connect (uk2 ~988) and a 1-byte value 1 means connected (uk2 ~2531).
4. Discovery (core/SubnetScanner): scan the hotspot /24 (skip own IP), 32 threads, 300 ms connect to the HTTP port, confirm
   with GET /?custom=1&msg_id=1; repeat every 5 s up to 60 s. Engine then runs with PlainNetFactory against that IP;
   ENETUNREACH is logged clearly. `scan_subnet` overrides the scanned /24 prefix (tests).
5. Finally: if `restore_ap` (default true) reconnect BLE and write WIFI_MODE=1, then stop the hotspot.
PROBE runs the same path and stops after listing. Settings added: link (iface default), iface_name, iface_freq, chroot, lohs_su, hs_ssid, hs_pass, restore_ap, scan_subnet.
