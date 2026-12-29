<img src="docs/icon.png" width="128" alt="Dashcam Sync icon">

# Dashcam Sync

When the car's Bluetooth connects, Dashcam Sync sets the Escort M2's Wi-Fi password over BLE, joins its Wi-Fi
and downloads recent clips that aren't on the phone yet into
`/storage/emulated/0/Videos/Audi Escort M2/{Event,Favorite,Normal,Photo}/`. Nothing is deleted on the camera
unless you turn on `camera_cleanup`.

The camera speaks a Novatek HTTP API on port 80 (listing `msg_id=9`, file info `msg_id=10`, files by path with
Range) plus a TCP keepalive on port 3333; see `SPEC.md` and `../dashcam-backup/PROTOCOL.md`. Every request is
logged to `sync.log` in the app's files directory (1 MB, rotated once) and to logcat (tag `DashcamSync`).

Finding new clips (`probe_start`, on by default): asking the camera for its clip list stops it recording for a few
seconds and leaves a 1 s and a 30 s clip, so the app probes the predicted clip names instead, starting from the newest
clip on the phone. If the phone has no recent clip (car parked for days, first run), it starts from the first clip of
each recent day. It asks for the list only when that finds nothing current, such as with a wrong camera clock.

Selection: favorites and photos always; event and normal clips from the last N days, plus any clip dated in the
future (the camera clock is unreliable). Order: event, favorites, photos, normal newest first.

## Settings (in the app)

Trigger Bluetooth names (`RS5`), camera BLE address, BLE provisioning on/off, fallback SSID
(`M2-<serial>`), Wi-Fi password to set (empty = random, stored), host (`192.168.42.1`), HTTP port, days (7),
normal clips on/off, max GB per run (0 = unlimited), destination, initial delay (15 s), keepalive, minimum free
space (2 GB), download speed cap (`max_mbps`, 0 = unlimited; a cap such as 1.5 leaves more Wi-Fi airtime for Android Auto and still outpaces recording at about 1.06 MB/s), backlog (`backlog`, off by default: only clips recorded in the `lookback_hours` (12) before the camera's newest clip, plus everything newer than the newest clip already on the phone and any half-finished download (back to 48 h, so the end of last night's drive, cut off when the camera loses power about a minute before the car's Bluetooth drops, comes first the next morning), plus each clip that finishes while driving, newest first; a Bluetooth reconnect right after a sync starts a new one (the 5-minute debounce applies only with the backlog on); when the camera stops answering the run ends at once; live clips get their file time (the clip's end, like the camera's listing) from when they appeared, adjusted for the camera clock, then corrected from the last line of their .map sidecar; after the SD card is cleared the camera numbers clips from _0001 again, so a phone file of the same name counts as the same clip only if its time is within 10 minutes; otherwise the new clip is saved as NAME_2.MP4 and nothing on the phone is overwritten, and a leftover .part is resumed only if its last 64 KB match the camera's file; older footage stays on the camera for a manual card pull; on: the `days` window, event backfill and favorites/photos as before), recording guard (`record_guard`, on by default: the M2 stops recording while a client is connected; msg_id=13 makes it record again, a msg_id=9 listing stops it, and in recording mode msg_id=10 answers 404 while HTTP GETs keep working. The app sends msg_id=13 after the first listing, verifies once 30 s later with a listing checkpoint (the clips recorded since must cover the elapsed time), then tracks recording without listings: every 45 s it probes the predicted next clip names with 1-byte range requests; a clip closing at full length proves recording continued and is queued ahead of the backlog; a clip closing short ends the session; if nothing closes for 270 s it falls back to a listing checkpoint. Once the backlog is done it stays connected and pulls each new clip as it closes, until the car's Bluetooth disconnects), camera clock (`camera_tz`, default `phone`: during the BLE step the app sets the camera's time zone and daylight saving to match the phone's, over the camera's settings characteristic b5e22df7 with SmartSight's AA55…BB66 frames; it writes only when the wanted zone/DST changes, such as at a daylight-saving switch, and logs the camera's answers; `off` leaves the camera alone, or give an offset such as `-6:00`), leftover `.part` files are deleted at the start of each run once a full copy sits next to them or they are older than 48 h, temporary camera cleanup (`camera_cleanup`, off by default, with `cleanup_days`, default 30: deletes from the camera, without downloading, every file dated more than a day in the future (old footage from a wrong camera clock, which loop recording never overwrites) or older than `cleanup_days`, in all folders, using msg_id=11; it re-lists to confirm, and switches itself off once nothing matches), one-time event backfill (`event_backfill`, on by default: the first complete run also pulls event clips of any age, queued after the recent clips, then switches itself off), Drive Smarter launch (`drive_smarter`, off by default: runs Escort's Drive Smarter background service, which feeds live alerts to the radar detector, while the car's Bluetooth is connected: started through root right after the camera BLE step so the two apps don't contend for the camera, or straight away when no sync runs, and force-stopped when the car's Bluetooth disconnects), Android Auto safety (`aa_safe`, `aa_ssid`), link mode (`link` = `iface` default, `ap` or `station`), `iface_name` (`wlan1`), `iface_freq` (`5180`), `chroot` (`/data/local/debian`), `lohs_su`, `hs_ssid`, `hs_pass`, `restore_ap`, `scan_subnet`. In `iface` mode (needs root: allow the app in KernelSU Manager, and the Debian chroot must be running with iw, wpa_supplicant and iproute2) a root helper creates a second Wi-Fi interface in the chroot and joins the camera AP on it, so wlan0 stays on the car's Android Auto network; it is torn down after every run. `LINKTEST` (below) tests just that. In `station` mode (the camera firmware ignores it) the camera is told over BLE to join a phone local-only hotspot (works alongside wireless Android Auto) and found by scanning the hotspot /24; `ap` joins the camera's own AP with WifiNetworkSpecifier (not possible while Android Auto holds the Wi-Fi request). If the host isn't `192.168.42.x`, BLE and the Wi-Fi
request are skipped so the app can be tested against `tools/mock_camera.py`.

Permissions to grant: Bluetooth (nearby devices, scan and connect), notifications, Nearby Wi-Fi devices, location,
and all-files access (the app has a button for each).

## Build

On the phone, no Gradle: `./build.sh` produces `build/DashcamSync.apk`, signed with `~/.android/dashcamsync.jks`
(generated on the first build; keep it, updates must use the same key).

Offline test of the protocol and download code against the mock camera on a plain JVM:
`tools/run_harness.sh [scratch dir]`.

## Debug broadcasts

The receiver needs the shell's DUMP permission:

    am broadcast -n com.trydent.dashcamsync/.DebugReceiver -a com.trydent.dashcamsync.SYNC
    am broadcast -n com.trydent.dashcamsync/.DebugReceiver -a com.trydent.dashcamsync.PROBE
    am broadcast -n com.trydent.dashcamsync/.DebugReceiver -a com.trydent.dashcamsync.STOP
    am broadcast -n com.trydent.dashcamsync/.DebugReceiver -a com.trydent.dashcamsync.LINKTEST
    am broadcast -n com.trydent.dashcamsync/.DebugReceiver -a com.trydent.dashcamsync.SET --es key host --es value 127.0.0.1

`PROBE` connects, lists everything, logs the selection and downloads nothing. `LINKTEST` (link=iface) runs helper up, GET msg_id=1, helper down with the stored password (no BLE) and logs the primary Wi-Fi before and after. `SET` keys: triggers, cam_ble,
ble_provision, cam_band, probe_start, ssid, password, host, http_port, backlog, lookback_hours, days, normal, record_guard, camera_cleanup, cleanup_days, max_gb, max_mbps, drive_smarter, event_backfill, dest, delay, keepalive, min_free_gb, aa_safe,
aa_ssid, link, iface_name, iface_freq, chroot, lohs_su, hs_ssid, hs_pass, restore_ap, scan_subnet.

## License

Copyright (C) 2026 Henry Tryban

Dashcam Sync is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE). Anyone who shares this app or a version of it
must share its full source under the same license.

### Name and icon

The license covers the code, not the Dashcam Sync name or icon. If you publish a modified version, give it a
different name, icon and application ID so it isn't mistaken for this app.
