import com.trydent.dashcamsync.core.*;

import java.io.*;
import java.net.Socket;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;

/** JVM harness: runs the core engine against tools/mock_camera.py. Usage: HarnessTest <mock_camera.py> <scratch dir> */
public class HarnessTest {
    static int pass, fail;
    static File scratch, sd;
    static String mockPy;
    static int portBase = Integer.getInteger("ports", 17000);

    static long ts(String s) {
        return LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + name + (ok ? "" : "  -> " + detail));
        if (ok) pass++; else fail++;
    }

    static void mk(String rel, int kb, String when) throws IOException {
        File f = new File(sd, rel);
        f.getParentFile().mkdirs();
        byte[] b = new byte[kb * 1024];
        new Random(rel.hashCode()).nextBytes(b);
        Files.write(f.toPath(), b);
        f.setLastModified(ts(when));
    }

    static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) {
            to.mkdirs();
            for (String n : from.list()) copyTree(new File(from, n), new File(to, n));
        } else {
            Files.copy(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            to.setLastModified(from.lastModified());
        }
    }

    static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File c : k) deleteTree(c);
        f.delete();
    }

    static void makeSd() throws IOException {
        deleteTree(sd);
        mk("Normal/20261210_0017_CAM.MP4", 3000, "2026-12-10T08:01:02");
        mk("Normal/20261210_0017_CAM.map", 20, "2026-12-10T08:01:02");
        mk("Normal/20261209_0003_CAM.MP4", 2500, "2026-12-09T17:30:00");   // no .map: 404 must be ignored
        mk("Normal/20261204_0002_CAM.MP4", 2200, "2026-12-04T12:00:00");   // 6 days: in window
        mk("Normal/20261204_0002_CAM.map", 10, "2026-12-04T12:00:00");
        mk("Normal/20261202_0001_CAM.MP4", 2000, "2026-12-02T10:00:00");   // 8 days: out
        mk("Normal/20251231_0001_CAM.MP4", 2000, "2025-12-31T19:20:18");   // old: out
        mk("Normal/20261231_0006_CAM.MP4", 1900, "2026-12-31T19:35:16");   // future: take
        mk("Normal/20261231_0006_CAM.map", 5, "2026-12-31T19:35:16");
        mk("Normal/20261231_0005_CAM.MP4", 1800, "2026-12-31T19:32:16");   // future: take
        mk("Event/20261209_0004_CAM_EVNT.MP4", 1800, "2026-12-09T18:15:00");
        mk("Event/20241210_0001_CAM_EVNT.MP4", 1800, "2024-12-10T09:00:00"); // 2024 event: out
        mk("Favorites/20240101_0001_CAM_FAV.MP4", 1500, "2024-01-01T07:00:00"); // favorite: always
        mk("Photo/20260202_0005_CAM_IMG.JPG", 300, "2026-02-02T01:13:42");      // photo: always
    }

    /** dest path (category/name) -> source path under sd. */
    static final String[][] EXPECT = {
            {"Normal/20261210_0017_CAM.MP4", "Normal/20261210_0017_CAM.MP4"}, {"Normal/20261210_0017_CAM.map", "Normal/20261210_0017_CAM.map"},
            {"Normal/20261209_0003_CAM.MP4", "Normal/20261209_0003_CAM.MP4"},
            {"Normal/20261204_0002_CAM.MP4", "Normal/20261204_0002_CAM.MP4"}, {"Normal/20261204_0002_CAM.map", "Normal/20261204_0002_CAM.map"},
            {"Normal/20261231_0006_CAM.MP4", "Normal/20261231_0006_CAM.MP4"}, {"Normal/20261231_0006_CAM.map", "Normal/20261231_0006_CAM.map"},
            {"Normal/20261231_0005_CAM.MP4", "Normal/20261231_0005_CAM.MP4"},
            {"Event/20261209_0004_CAM_EVNT.MP4", "Event/20261209_0004_CAM_EVNT.MP4"},
            {"Favorite/20240101_0001_CAM_FAV.MP4", "Favorites/20240101_0001_CAM_FAV.MP4"},
            {"Photo/20260202_0005_CAM_IMG.JPG", "Photo/20260202_0005_CAM_IMG.JPG"}};
    static final String[] ABSENT = {"Normal/20261202_0001_CAM.MP4", "Normal/20251231_0001_CAM.MP4", "Event/20241210_0001_CAM_EVNT.MP4",
            "Normal/20261209_0003_CAM.map", "Event/20261209_0004_CAM_EVNT.map"};

    static class Result { Summary sum; String log, mockLog; File out; KeepAlive ka; }

    static Process startMock(File logf, int base, String... extra) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", "-I", mockPy, sd.getPath(), "--http-port", "" + base, "--ka-port", "" + (base + 1)));
        cmd.addAll(Arrays.asList(extra));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(logf).start();
        for (int i = 0; i < 100; i++) {
            try (Socket s = new Socket("127.0.0.1", base)) { return p; } catch (IOException e) { Thread.sleep(100); }
        }
        throw new IOException("mock did not start");
    }

    static Config cfgFor(int base, File out) {
        Config cfg = new Config();
        cfg.host = "127.0.0.1";
        cfg.httpPort = base;
        cfg.keepAlivePort = base + 1;
        cfg.keepAliveMs = 100;
        cfg.destRoot = out.getPath();
        cfg.minFreeBytes = 0;
        cfg.nowOverride = ts("2026-12-10T12:00:00");
        return cfg;
    }

    static Result runCase(String name, boolean probe, File preseedOut, Consumer<Config> tweak, String... mockArgs) throws Exception {
        File dir = new File(scratch, "case-" + name);
        dir.mkdirs();
        File out = preseedOut != null ? preseedOut : new File(dir, "out");
        int base = portBase;
        portBase += 10;
        File mlog = new File(dir, "mock.log");
        Process mock = startMock(mlog, base, mockArgs);
        try {
            Config cfg = cfgFor(base, out);
            if (tweak != null) tweak.accept(cfg);
            File logf = new File(dir, "sync.log");
            logf.delete();
            Result r = new Result();
            r.out = out;
            FileLogger lg = new FileLogger(logf, 5_000_000);
            SyncEngine eng = new SyncEngine(cfg, new PlainNetFactory(), lg, null, f -> {});
            r.sum = eng.run(probe);
            r.ka = eng.keepAlive();
            r.log = String.join("\n", lg.tail(100000));
            Thread.sleep(200);
            r.mockLog = new String(Files.readAllBytes(mlog.toPath()));
            System.out.println("  summary: " + r.sum);
            return r;
        } finally {
            mock.destroy();
            mock.waitFor();
        }
    }

    static void checkFiles(Result r) throws IOException {
        for (String[] e : EXPECT) {
            File f = new File(r.out, e[0]);
            File s = new File(sd, e[1]);
            boolean ok = f.isFile() && Arrays.equals(Files.readAllBytes(f.toPath()), Files.readAllBytes(s.toPath()));
            check("content identical: " + e[0], ok, f + " missing or differs");
            if (e[0].endsWith(".MP4"))
                check("mtime = listing time: " + e[0], Math.abs(f.lastModified() - s.lastModified()) < 2000, f.lastModified() + " vs " + s.lastModified());
        }
        for (String a : ABSENT) check("absent: " + a, !new File(r.out, a).exists(), "exists");
        String[] parts = r.out.list();
        check("no stray .part files", !hasPart(r.out), "found .part");
    }

    static void checkFilesSubset(Result r, String... rels) throws IOException {
        for (String rel : rels) {
            File f = new File(r.out, rel), src = new File(sd, rel);
            check("content identical after pause/resume: " + rel, f.isFile() && Arrays.equals(Files.readAllBytes(f.toPath()), Files.readAllBytes(src.toPath())), "differs");
        }
    }

    static boolean hasPart(File d) {
        File[] k = d.listFiles();
        if (k == null) return false;
        for (File f : k) if (f.getName().endsWith(".part") || hasPart(f)) return true;
        return false;
    }

    static List<String> fileOrder(String log) {
        List<String> o = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("FILE \\d+/\\d+ (\\S+) method=http").matcher(log);
        while (m.find()) o.add(m.group(1));
        return o;
    }

    public static void main(String[] a) throws Exception {
        mockPy = a[0];
        scratch = new File(a[1]);
        sd = new File(scratch, "sd");
        makeSd();
        // Parts run side by side in separate JVMs (own scratch dir and ports); "all" runs everything in one.
        String part = a.length > 2 ? a[2] : "all";
        if (!part.equals("all") && !part.equals("main")) {
            switch (part) {
                case "guard": portBase += 1000; guardTests(); break;
                case "guard2": portBase += 2000; guardTests2(); break;
                case "probe": portBase += 3000; probeTests(); break;
                default: throw new IllegalArgumentException("unknown part " + part);
            }
            System.out.println("\nRESULT: " + pass + " passed, " + fail + " failed");
            System.exit(fail == 0 ? 0 : 1);
        }
        pauseRaceTests();

        System.out.println("== Listing parser (capture-style bodies)");
        {
            Logger nul = m -> {};
            String full = "{\"msg_id\":9,\"rval\":0,\"type\":\"normal\",\"total\":995,\"param\":[{\"path\":\"/Normal/20261231_0006_CAM.MP4\",\"date\":\"2026-12-31\",\"time\":\"19:35:16\"},{\"path\":\"/Normal/20261210_0017_CAM.MP4\",\"date\":\"2026-12-10\",\"time\":\"16:31:22\"}]}";
            Listing.Result r = Listing.parse(full, "Normal", nul);
            check("parses entries and total (total 995 > 2 entries)", r.entries.size() == 2 && r.total == 995 && !r.salvaged, r.entries + " " + r.total);
            Listing.Result t = Listing.parse(full.substring(0, full.length() - 40), "Event", nul);
            check("truncated JSON salvaged", t.salvaged && t.entries.size() == 1 && t.total == 995 && t.entries.get(0).category.equals("Event"), t.entries + "");
            Listing.Result e = Listing.parse("{\"msg_id\":9,\"rval\":0,\"type\":\"Favorites\",\"total\":0,\"param\":[]}", "Favorite", nul);
            check("empty Favorites listing", e.entries.isEmpty() && e.total == 0, "" + e.entries);
            {
                Config bc = new Config();
                bc.nowOverride = ts("2026-12-10T12:00:00");
                List<Entry> in = new ArrayList<>();
                Listing.Result lr = Listing.parse("{\"msg_id\":9,\"rval\":0,\"type\":\"event\",\"total\":2,\"param\":[{\"path\":\"/Event/20241210_0001_CAM_EVNT.MP4\",\"date\":\"2024-12-10\",\"time\":\"09:00:00\"},{\"path\":\"/Event/20261209_0004_CAM_EVNT.MP4\",\"date\":\"2026-12-09\",\"time\":\"18:15:00\"}]}", "Event", nul);
                Listing.Result ln = Listing.parse("{\"msg_id\":9,\"rval\":0,\"type\":\"normal\",\"total\":1,\"param\":[{\"path\":\"/Normal/20261208_0001_CAM.MP4\",\"date\":\"2026-12-08\",\"time\":\"10:00:00\"}]}", "Normal", nul);
                in.addAll(lr.entries); in.addAll(ln.entries);
                List<Entry> off = SyncEngine.select(in, bc, bc.now(), null);
                check("old event skipped without backfill", off.size() == 2 && off.stream().noneMatch(x -> x.name.startsWith("2024")), "" + off);
                bc.eventBackfill = true;
                List<Entry> on = SyncEngine.select(in, bc, bc.now(), null);
                check("backfill takes old event, queued last", on.size() == 3 && on.get(2).name.startsWith("20241210")
                        && on.get(0).name.startsWith("20261209") && on.get(1).category.equals("Normal"), "" + on);
            }
            check("filename date fallback", Listing.parseNameDate("20261210_0017_CAM.MP4") == ts("2026-12-10T00:00:00"), "");
        }

        System.out.println("== A: full sync (window, future dates, events, favorites, photo, maps, order, keepalive)");
        Result r = runCase("A", false, null, null);
        check("downloaded 8/8 clips, none failed", r.sum.downloaded == 8 && r.sum.wanted == 8 && r.sum.failed == 0, r.sum.toString());
        check("stop reason complete", r.sum.stopReason.equals("complete"), r.sum.stopReason);
        checkFiles(r);
        check("msg_id=1 and 10 used; VideoCam not queried, 404 map ignored", r.log.contains("msg_id=1 info") && r.log.contains("msg_id=10 jpg|") && r.log.contains("sidecar failed (ignored)"), "log");
        check("keepalive ran (message reached the mock)", r.ka != null && r.ka.sends >= 1 && r.mockLog.contains("mock keepalive msg 1"), r.ka == null ? "null" : r.ka.sends + "/" + r.ka.replyBytes);
        List<String> order = fileOrder(r.log);
        List<String> want = List.of("20261209_0004_CAM_EVNT.MP4", "20240101_0001_CAM_FAV.MP4", "20260202_0005_CAM_IMG.JPG",
                "20261210_0017_CAM.MP4", "20261209_0003_CAM.MP4", "20261204_0002_CAM.MP4", "20261231_0006_CAM.MP4", "20261231_0005_CAM.MP4");
        check("order: event, favorite, photo, normal newest-first, future last", order.equals(want), order.toString());
        Result r2 = runCase("A2", false, r.out, null);
        check("rerun skips all 8 (equal size via msg_id=10), no clip GETs", r2.sum.downloaded == 0 && r2.sum.skipped == 8 && !r2.mockLog.contains("\"GET /Normal/"), r2.sum.toString());

        System.out.println("== B: total > entries (--list-limit 3) and truncated event JSON");
        r = runCase("B", false, null, null, "--list-limit", "3", "--truncate-event");
        check("mismatch logged", r.log.contains("MISMATCH"), "no mismatch log");
        check("truncated event listing salvaged", r.log.contains("salvaged"), "no salvage log");
        check("downloads what was listed, no failures", r.sum.downloaded >= 4 && r.sum.failed == 0, r.sum.toString());

        System.out.println("== C: resume from .part (HTTP 206)");
        File outC = new File(scratch, "case-Cseed/out");
        deleteTree(new File(scratch, "case-Cseed"));
        seedPart(outC, "Normal/20261210_0017_CAM.MP4", 1572864);
        r = runCase("C", false, outC, null);
        check("resume from 1572864 logged, server saw Range, 206", r.log.contains("resume from 1572864") && r.log.contains("-> 206") && r.mockLog.contains("range=bytes=1572864-"), "log");
        check("downloaded 8/8", r.sum.downloaded == 8 && r.sum.failed == 0, r.sum.toString());
        checkFiles(r);

        System.out.println("== C2: .part already complete (416 handling)");
        File outC2 = new File(scratch, "case-C2seed/out");
        deleteTree(new File(scratch, "case-C2seed"));
        seedPart(outC2, "Normal/20261204_0002_CAM.MP4", 2200 * 1024);
        r = runCase("C2", false, outC2, null);
        check("416 on full .part finishes the file", r.log.contains("-> 416") && r.sum.failed == 0 && r.sum.downloaded == 8, r.sum.toString());
        checkFiles(r);

        System.out.println("== D: skip-equal-size and replace wrong-size file");
        File outD = new File(scratch, "case-Dseed/out");
        deleteTree(new File(scratch, "case-Dseed"));
        new File(outD, "Event").mkdirs();
        Files.copy(new File(sd, "Event/20261209_0004_CAM_EVNT.MP4").toPath(), new File(outD, "Event/20261209_0004_CAM_EVNT.MP4").toPath());
        new File(outD, "Event/20261209_0004_CAM_EVNT.MP4").setLastModified(new File(sd, "Event/20261209_0004_CAM_EVNT.MP4").lastModified());
        new File(outD, "Photo").mkdirs();
        Files.write(new File(outD, "Photo/20260202_0005_CAM_IMG.JPG").toPath(), new byte[1234]);
        new File(outD, "Photo/20260202_0005_CAM_IMG.JPG").setLastModified(new File(sd, "Photo/20260202_0005_CAM_IMG.JPG").lastModified());  // same clip, broken copy
        r = runCase("D", false, outD, null);
        check("equal-size event skipped", r.sum.skipped == 1 && r.log.contains("skip (already have"), r.sum.toString());
        check("wrong-size photo re-downloaded", Arrays.equals(Files.readAllBytes(new File(outD, "Photo/20260202_0005_CAM_IMG.JPG").toPath()),
                Files.readAllBytes(new File(sd, "Photo/20260202_0005_CAM_IMG.JPG").toPath())), "photo differs");
        checkFiles(r);

        System.out.println("== E: max GB per run cap (5 MB)");
        r = runCase("E", false, null, c -> c.maxBytes = 5L << 20);
        check("stops before the clip that would exceed the cap", r.sum.stopReason.startsWith("max GB") && r.sum.downloaded == 3, r.sum.toString());
        check("event, favorite, photo came first", new File(r.out, "Event/20261209_0004_CAM_EVNT.MP4").isFile() && new File(r.out, "Favorite/20240101_0001_CAM_FAV.MP4").isFile()
                && !new File(r.out, "Normal/20261210_0017_CAM.MP4").exists(), "files");

        System.out.println("== F: normal clips off");
        r = runCase("F", false, null, c -> c.normalClips = false);
        check("only event + favorite + photo", r.sum.downloaded == 3 && !new File(r.out, "Normal").exists(), r.sum.toString());

        System.out.println("== G: probe only");
        r = runCase("G", true, null, null);
        check("nothing downloaded, selection logged", r.sum.downloaded == 0 && !new File(r.out, "Normal").exists() && r.log.contains("TAKE /Normal/20261231_0006_CAM.MP4 (future date)"), r.sum.toString());

        System.out.println("== H: file GETs 404 -> 3 consecutive failures stop the run");
        r = runCase("H", false, null, null, "--http-404");
        check("stop reason 3 consecutive failures", r.sum.stopReason.equals("3 consecutive failures") && r.sum.failed == 3 && r.sum.downloaded == 0, r.sum.toString());

        System.out.println("== L: camera_cleanup (camera SD is a copy)");
        {
            File realSd = sd;
            File sdL = new File(scratch, "case-Lsd");
            deleteTree(sdL);
            copyTree(realSd, sdL);
            sd = sdL;
            String[] gone = {"Normal/20261231_0006_CAM.MP4", "Normal/20261231_0006_CAM.map", "Normal/20261231_0005_CAM.MP4",
                    "Normal/20251231_0001_CAM.MP4", "Event/20241210_0001_CAM_EVNT.MP4", "Favorites/20240101_0001_CAM_FAV.MP4",
                    "Photo/20260202_0005_CAM_IMG.JPG"};
            String[] kept = {"Normal/20261210_0017_CAM.MP4", "Normal/20261210_0017_CAM.map", "Normal/20261209_0003_CAM.MP4",
                    "Normal/20261204_0002_CAM.MP4", "Normal/20261202_0001_CAM.MP4", "Event/20261209_0004_CAM_EVNT.MP4"};
            try {
                Result p = runCase("L0", true, null, c -> c.cleanup = true);
                check("probe: nothing deleted, 6 would-deletes logged", new File(sdL, gone[0]).isFile() && !p.mockLog.contains("msg_id=11")
                        && p.log.split("would delete", -1).length - 1 == 6 && p.sum.futureLeft == 6, p.sum.toString());
                Result j = runCase("L", false, null, c -> { c.cleanup = true; c.eventBackfill = true; });
                boolean ok = true;
                for (String g : gone) ok &= !new File(sdL, g).exists();
                check("future + older-than-30-day files gone from camera, none downloaded", ok
                        && !new File(j.out, "Normal/20261231_0006_CAM.MP4").exists() && !new File(j.out, "Event/20241210_0001_CAM_EVNT.MP4").exists()
                        && !new File(j.out, "Photo").exists() && !new File(j.out, "Favorite").exists(), "camera or phone has a deleted file");
                ok = true;
                for (String k : kept) ok &= new File(sdL, k).isFile();
                check("files dated within the last 30 days untouched", ok, "deleted too much");
                check("summary: 6 deleted, 0 left, 4 downloaded, no failures", j.sum.deletedFuture == 6 && j.sum.futureLeft == 0
                        && j.sum.downloaded == 4 && j.sum.failed == 0 && j.sum.stopReason.equals("complete"), j.sum.toString());
                Result k = runCase("L2", false, j.out, c -> c.cleanup = true);
                check("rerun: nothing left to delete", k.sum.futureLeft == 0 && k.sum.deletedFuture == 0 && !k.mockLog.contains("msg_id=11"), k.sum.toString());
                copyTree(realSd, sdL);
                Result n = runCase("L3", false, null, c -> c.cleanup = true, "--no-delete");
                check("camera ignores delete -> 6 left, 0 deleted", n.sum.futureLeft == 6 && n.sum.deletedFuture == 0, n.sum.toString());
            } finally {
                sd = realSd;
            }
        }

        if (part.equals("all")) { guardTests(); guardTests2(); }

        if (part.equals("all")) probeTests();

        System.out.println("== I: keepalive reconnects after the camera drops the connection");
        {
            int base = portBase; portBase += 10;
            File mlog = new File(scratch, "case-I.mock.log");
            Process mock = startMock(mlog, base, "--ka-drop-after", "3");
            try {
                KeepAlive ka = new KeepAlive(new PlainNetFactory(), m -> {}, "127.0.0.1", base + 1, 100);
                ka.start();
                Thread.sleep(2000);
                ka.close();
                String ml = new String(Files.readAllBytes(mlog.toPath()));
                check("reconnected at least twice (>=3 connections)", ka.connects >= 3 && ml.contains("connection #3"), "connects=" + ka.connects);
                check("sent many messages and drained replies", ka.sends >= 8 && ka.replyBytes >= 15, "sends=" + ka.sends + " reply=" + ka.replyBytes);
            } finally { mock.destroy(); mock.waitFor(); }
        }

        System.out.println("== J: low-storage guard");
        r = runCase("J", false, null, c -> c.minFreeBytes = Long.MAX_VALUE);
        check("stops with low-storage reason", r.sum.stopReason.startsWith("low storage") && r.sum.downloaded == 0, r.sum.toString());

        System.out.println("== K: subnet scan finds the mock camera on 127.0.0.0/24");
        {
            int base = portBase; portBase += 10;
            File mlog = new File(scratch, "case-K.mock.log");
            Process mock = startMock(mlog, base);
            try {
                List<String> lines = new ArrayList<>();
                SubnetScanner sc = new SubnetScanner(lines::add, 32, 300);
                String ip = sc.find("127.0.0", base, Collections.<String>emptyList(), 15000, 1000, () -> false);
                check("finds 127.0.0.1", "127.0.0.1".equals(ip), "" + ip + " " + lines);
                String none = sc.scanOnce("127.0.0", base, List.of("127.0.0.1"), () -> false);
                check("skips our own IP", none == null, "" + none);
                String wrong = sc.scanOnce("127.0.0", base + 5, null, () -> false);
                check("nothing on a closed port", wrong == null, "" + wrong);
                check("prefixOf", "192.168.43".equals(SubnetScanner.prefixOf("192.168.43.1")), "");
            } finally { mock.destroy(); mock.waitFor(); }
        }


        System.out.println("\n== Root helper (link=iface): status parsing, script syntax, installer");
        {
            M2Link.Status ok = M2Link.parse("M2LINK OK iface=wlan1 phy=phy1 freq=5180 ip=192.168.42.2 assoc_s=7");
            check("parse OK + key=values", ok != null && ok.kind == M2Link.Kind.OK && "5180".equals(ok.kv.get("freq")) && "wlan1".equals(ok.kv.get("iface")), "" + ok);
            M2Link.Status f = M2Link.parse("M2LINK FAIL assoc_timeout wpa_state=SCANNING after 20s");
            check("parse FAIL reason/detail", f != null && f.kind == M2Link.Kind.FAIL && f.reason.equals("assoc_timeout") && f.detail.startsWith("wpa_state=SCANNING"), "" + f);
            M2Link.Status f2 = M2Link.parse("  M2LINK FAIL chroot_not_mounted");
            check("parse FAIL without detail", f2 != null && f2.reason.equals("chroot_not_mounted") && f2.detail.isEmpty(), "" + f2);
            check("parse DOWN / INFO / LOG", M2Link.parse("M2LINK DOWN OK").kind == M2Link.Kind.DOWN && M2Link.parse("M2LINK INFO rule pref 9000 removed").kind == M2Link.Kind.INFO
                    && M2Link.parse("M2LINK LOG wlan1: CTRL-EVENT").kind == M2Link.Kind.LOG, "");
            check("non-M2LINK lines ignored", M2Link.parse("su: permission denied") == null && M2Link.parse(null) == null && M2Link.parse("XM2LINK OK") == null, "");
            check("shellQuote", M2Link.shellQuote("a'b c").equals("'a'\\''b c'"), M2Link.shellQuote("a'b c"));
            File sh = new File(scratch, "m2link.sh");
            Files.write(sh.toPath(), M2Link.SCRIPT.getBytes("UTF-8"));
            Process p = new ProcessBuilder("sh", "-n", sh.getPath()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            check("script passes sh -n", p.waitFor() == 0, out);
            File fakeChroot = new File(scratch, "fakechroot");
            deleteTree(fakeChroot);
            RootLink rl = new RootLink(m -> System.out.println("    log: " + m), fakeChroot.getPath());
            rl.suPrefix = new String[]{"sh", "-c"};
            RootLink.Result ir = rl.install();
            File inst = new File(fakeChroot, "var/lib/dashcamsync/m2link.sh");
            check("install writes the script (exit 0)", ir.exit == 0 && !ir.suFailed && inst.isFile() && new String(Files.readAllBytes(inst.toPath()), "UTF-8").equals(M2Link.SCRIPT), "exit " + ir.exit);
            check("script mode 700", Files.getPosixFilePermissions(inst.toPath()).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")), "");
            RootLink missing = new RootLink(m -> {}, fakeChroot.getPath());
            missing.suPrefix = new String[]{"/nonexistent/su", "-c"};
            check("missing su -> suFailed", missing.install().suFailed, "");
            File fakeSu = new File(scratch, "fakesu.sh");
            Files.write(fakeSu.toPath(), "#!/bin/sh\necho 'su: Permission denied' >&2\nexit 1\n".getBytes());
            fakeSu.setExecutable(true);
            RootLink denied = new RootLink(m -> {}, fakeChroot.getPath());
            denied.suPrefix = new String[]{fakeSu.getPath(), "-c"};
            RootLink.Result dr = denied.install();
            check("denied su -> suFailed + clear message", dr.suFailed && dr.failure().equals(RootLink.SU_DENIED), dr.failure());
            File fakeHelper = new File(scratch, "fakehelper.sh");
            Files.write(fakeHelper.toPath(), "#!/bin/sh\ncat >/dev/null\necho 'M2LINK INFO hello'\necho 'M2LINK FAIL assoc_timeout wpa_state=SCANNING'\nexit 1\n".getBytes());
            fakeHelper.setExecutable(true);
            RootLink fh = new RootLink(m -> {}, fakeChroot.getPath());
            fh.suPrefix = new String[]{fakeHelper.getPath(), "-c"};
            RootLink.Result ur = fh.up("M2-X", "secretpw1", "wlan1", "5180", 5000);
            check("helper FAIL surfaces reason", !ur.ok() && !ur.suFailed && ur.failure().startsWith("assoc_timeout"), ur.failure());
        }

        System.out.println("\nRESULT: " + pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static void guardTests() throws Exception {
        System.out.println("== M: recording guard (msg_id=13; camera SD is a copy)");
        {
            File realSd = sd;
            File sdM = new File(scratch, "case-Msd");
            try {
                deleteTree(sdM); copyTree(realSd, sdM); sd = sdM;
                // Mock records 320 KB/s; --rec-roll-kb 256 closes a "full" clip every ~0.8 s; estClipBytes = 256 KB.
                java.util.function.Consumer<Config> g = c -> { c.recordGuard = true; c.recordSlackMs = 600; c.recordVerifyMs = 1500;
                    c.recordTickMs = 700; c.recordLivenessMs = 4000; c.liveFollowMs = 3000; c.estClipBytes = 256 * 1024; c.maxRateBytesPerSec = 1L << 20; };
                Result m = runCase("M", false, null, g, "--rec-model", "--rec-roll-kb", "256");
                check("verify checkpoint passes, then the live clip tracked by name (no more listings)", m.sum.recording != null && m.sum.recording.startsWith("recorded throughout")
                        && m.sum.recordingChecks == 1 && m.sum.liveClips >= 3 && m.log.contains(" started): queued first") && m.sum.failed == 0, m.sum + " | " + m.sum.recording);
                check("only the first listing + 1 verify listing of normal", m.mockLog.split("msg_id=9&param1=normal", -1).length - 1 == 2, "" + (m.mockLog.split("msg_id=9&param1=normal", -1).length - 1));
                check("backlog downloaded and new clips queued first and downloaded", m.sum.downloaded >= 8 + m.sum.liveClips - 1 && m.log.contains("new clip(s) first")
                        && m.sum.caughtUp && m.sum.stopReason.equals("complete"), m.sum.toString());
                checkFilesSubset(m, "Normal/20261210_0017_CAM.MP4", "Normal/20261204_0002_CAM.MP4", "Event/20261209_0004_CAM_EVNT.MP4");
                File lc = new File(m.out, "Normal/20261231_0008_CAM.MP4");
                check("finished live clip downloaded whole (never while being written)", lc.isFile() && Arrays.equals(Files.readAllBytes(lc.toPath()),
                        Files.readAllBytes(new File(sdM, "Normal/20261231_0008_CAM.MP4").toPath())), lc.length() + " B");

                deleteTree(sdM); copyTree(realSd, sdM);
                Result n = runCase("M2", false, null, g, "--rec-model", "--no-resume");
                check("msg_id=13 ignored: GAP at the verify checkpoint, session ends", n.sum.stopReason.startsWith("camera did not record")
                        && n.sum.recording.startsWith("GAP at checkpoint 1") && n.log.contains("new clips: none"), n.sum + " | " + n.sum.recording);

                deleteTree(sdM); copyTree(realSd, sdM);
                Result d = runCase("M3", false, null, g, "--rec-model", "--stop-on-download");
                check("download stops recording: GAP at the verify checkpoint", d.sum.stopReason.startsWith("camera did not record")
                        && d.sum.recording.startsWith("GAP at checkpoint 1"), d.sum + " | " + d.sum.recording);

                deleteTree(sdM); copyTree(realSd, sdM);
                Result st = runCase("M3c", false, null, c -> { g.accept(c); c.recordVerifyMs = 500; c.estClipBytes = 512 * 1024; }, "--rec-model", "--rec-stop-after", "3", "--rec-roll-kb", "512");
                check("recording stops after verification: tracker sees the stall and ends the session", st.sum.stopReason.startsWith("camera did not record")
                        && st.sum.recording != null && st.sum.recording.startsWith("STOPPED"), st.sum + " | " + st.sum.recording);

                deleteTree(sdM); copyTree(realSd, sdM);
                Result lv = runCase("M3d", false, null, c -> { g.accept(c); c.recordLivenessMs = 2000; }, "--rec-model");
                check("no rollover: growth of the live clip keeps proving recording (no extra listings)", lv.sum.recordingChecks == 1 && lv.sum.liveTicks >= 2 && lv.log.contains("growing")
                        && lv.sum.recording.startsWith("recorded throughout"), lv.sum + " | " + lv.sum.recording);

                // Existing files skipped in recording mode via the range-probe size.
                Result sk = runCase("M3e", false, m.out, g, "--rec-model", "--rec-roll-kb", "256");
                check("rerun in recording mode skips what the phone has (size via 1-byte range GET)", sk.sum.skipped >= 8 && sk.log.contains("size probe"), sk.sum.toString());
            } finally {
                sd = realSd;
            }
        }
    }

    static void guardTests2() throws Exception {
        System.out.println("== M, second half: recording guard (msg_id=13; camera SD is a copy)");
        {
            File realSd = sd;
            File sdM = new File(scratch, "case-M6sd");
            try {
                deleteTree(sdM); copyTree(realSd, sdM); sd = sdM;
                // Mock records 320 KB/s; --rec-roll-kb 256 closes a "full" clip every ~0.8 s; estClipBytes = 256 KB.
                java.util.function.Consumer<Config> g = c -> { c.recordGuard = true; c.recordSlackMs = 600; c.recordVerifyMs = 1500;
                    c.recordTickMs = 700; c.recordLivenessMs = 4000; c.liveFollowMs = 3000; c.estClipBytes = 256 * 1024; c.maxRateBytesPerSec = 1L << 20; };
                deleteTree(sdM); copyTree(realSd, sdM);
                Result bo = runCase("M6", false, null, c -> { g.accept(c); c.backlog = false; }, "--rec-model", "--rec-roll-kb", "256");
                check("backlog off: only the recent clip (12 h before the newest) + live clips; older ones left", new File(bo.out, "Normal/20261210_0017_CAM.MP4").isFile()
                        && !new File(bo.out, "Normal/20261209_0003_CAM.MP4").exists() && !new File(bo.out, "Normal/20261204_0002_CAM.MP4").exists()
                        && !new File(bo.out, "Event").exists() && !new File(bo.out, "Favorite").exists() && !new File(bo.out, "Photo").exists()
                        && bo.sum.liveClips >= 2 && bo.sum.downloaded >= 1 + bo.sum.liveClips - 1 && bo.log.contains("backlog off: 1 clip(s)"), bo.sum + " | " + bo.sum.recording);
                {
                    Config bc = new Config();
                    bc.backlog = false;
                    long now = ts("2026-12-10T12:00:00");
                    List<Entry> in = new ArrayList<>();
                    in.addAll(Listing.parse("{\"msg_id\":9,\"rval\":0,\"type\":\"normal\",\"total\":3,\"param\":[{\"path\":\"/Normal/20261210_0009_CAM.MP4\",\"date\":\"2026-12-10\",\"time\":\"12:58:00\"},{\"path\":\"/Normal/20261209_0003_CAM.MP4\",\"date\":\"2026-12-09\",\"time\":\"10:00:00\"},{\"path\":\"/Normal/20991231_0001_CAM.MP4\",\"date\":\"2099-12-31\",\"time\":\"10:00:00\"}]}", "Normal", m2 -> {}).entries);
                    List<Entry> rs = SyncEngine.select(in, bc, now, null);
                    check("backlog off: camera clock 1 h ahead still counts; far-future clip ignored", rs.size() == 1 && rs.get(0).name.equals("20261210_0009_CAM.MP4"), "" + rs);
                }

                // Live clips skip msg_id=10: their file time is worked out from when they appeared (camera clock 1 h ahead).
                deleteTree(sdM); copyTree(realSd, sdM);
                Result tm = runCase("M7", false, null, c -> { g.accept(c); c.backlog = false; c.recBytesPerSec = 327680; c.clipMs = 800; },
                        "--rec-model", "--rec-roll-kb", "256", "--rec-real-time");
                {
                    int n7 = 0, bad7 = 0;
                    StringBuilder why = new StringBuilder();
                    File[] got = new File(tm.out, "Normal").listFiles();
                    for (File f : got == null ? new File[0] : got) {
                        File src = new File(sdM, "Normal/" + f.getName());
                        if (!f.getName().endsWith(".MP4") || src.lastModified() < System.currentTimeMillis()) continue;  // only clips recorded this run
                        n7++;
                        long err = Math.abs(f.lastModified() - src.lastModified());
                        if (err > 3000) { bad7++; why.append(' ').append(f.getName()).append(" off by ").append(err).append(" ms"); }
                    }
                    check("live clips get their recording time (camera clock), not midnight", n7 >= 2 && bad7 == 0 && tm.log.matches("(?s).*camera clock is \\+3(59\\d|60\\d) s.*"), n7 + " clips;" + why);
                }

                // The camera powers off before the car's Bluetooth drops: end at once, keep the .part, count as a normal end.
                deleteTree(sdM); copyTree(realSd, sdM);
                long t8 = System.nanoTime();
                Result off = runCase("M8", false, null, c -> { g.accept(c); c.backlog = false; c.liveFollowMs = Long.MAX_VALUE; },
                        "--rec-model", "--rec-roll-kb", "256", "--die-after", "4");
                double s8 = (System.nanoTime() - t8) / 1e9;
                check("camera powers off mid-download: session ends promptly with 'camera off', no retry loop", off.sum.stopReason.equals(SyncEngine.CAMERA_OFF)
                        && s8 < 20 && off.sum.failed <= 1, off.sum + " in " + s8 + " s");

                deleteTree(sdM); copyTree(realSd, sdM);
                Result off2 = runCase("M8b", false, null, c -> { g.accept(c); c.backlog = false; c.liveFollowMs = Long.MAX_VALUE; c.maxRateBytesPerSec = 4L << 20; },
                        "--rec-model", "--rec-roll-kb", "256", "--die-after", "9");
                check("camera powers off while following live clips: 'camera off' after catching up (a normal end)", off2.sum.stopReason.equals(SyncEngine.CAMERA_OFF)
                        && off2.sum.caughtUp && off2.log.contains("camera stopped answering"), off2.sum.toString());

                // Clean slate: SD card wiped, so the camera names clips from _0001 again, clashing with old clips on the phone.
                {
                    File sdE = new File(scratch, "case-M10sd");
                    deleteTree(sdE);
                    new File(sdE, "Normal").mkdirs();
                    File o10 = new File(scratch, "case-M10/out");
                    deleteTree(o10);
                    new File(o10, "Normal").mkdirs();
                    File old1 = new File(o10, "Normal/20261210_0001_CAM.MP4");
                    Files.write(old1.toPath(), "old clip from before the wipe".getBytes());
                    old1.setLastModified(System.currentTimeMillis() - 3 * 3_600_000L);  // recorded hours before the wipe
                    byte[] junk = new byte[300 * 1024];
                    new java.util.Random(7).nextBytes(junk);
                    Files.write(new File(o10, "Normal/20261210_0003_CAM.MP4.part").toPath(), junk);
                    sd = sdE;
                    Result cs = runCase("M10", false, o10, c -> { g.accept(c); c.backlog = false; c.liveFollowMs = 7000; }, "--rec-model", "--rec-roll-kb", "512", "--rec-real-time");
                    sd = sdM;
                    File new1 = new File(o10, "Normal/20261210_0001_CAM_2.MP4"), new2 = new File(o10, "Normal/20261210_0003_CAM.MP4");
                    check("empty card: verify listing finds the first clip, tracking follows on", cs.sum.recording != null && cs.sum.recording.startsWith("recorded throughout")
                            && cs.sum.liveClips >= 1, cs.sum + " | " + cs.sum.recording);
                    check("name clash: old phone clip untouched, new one saved as _2", "old clip from before the wipe".equals(new String(Files.readAllBytes(old1.toPath())))
                            && new1.isFile() && Arrays.equals(Files.readAllBytes(new1.toPath()), Files.readAllBytes(new File(sdE, "Normal/20261210_0001_CAM.MP4").toPath()))
                            && cs.log.contains("name clash"), new1 + " " + new1.length());
                    check("stale .part of an old clip not resumed into the new one", new2.isFile() && cs.log.contains("stale .part")
                            && Arrays.equals(Files.readAllBytes(new2.toPath()), Files.readAllBytes(new File(sdE, "Normal/20261210_0003_CAM.MP4").toPath())), new2.length() + " B");
                    File mp = new File(scratch, "case-M10/x.map");
                    Files.write(mp.toPath(), "A,151226,182608,3855.6536,N,9437.5010,W,48.41,-0.01,0.05,1.54;\nA,151226,182907,3855.7754,N,9437.0078,W,9.33,0.07,0.08,1.86;\n".getBytes());
                    check(".map end time = last line + 1 s", SyncEngine.mapEnd(mp) == ts("2026-12-15T18:29:08"), "" + SyncEngine.mapEnd(mp));
                }

                // Leftover .part files: deleted once a full copy exists or past 48 h; a recent unfinished one is kept.
                {
                    File o11 = new File(scratch, "case-M11/out");
                    deleteTree(o11.getParentFile());
                    new File(o11, "Normal").mkdirs();
                    Files.write(new File(o11, "Normal/A_CAM.MP4").toPath(), new byte[20]);
                    Files.write(new File(o11, "Normal/A_CAM.MP4.part").toPath(), new byte[10]);
                    Files.write(new File(o11, "Normal/B_CAM.MP4.part").toPath(), new byte[10]);
                    new File(o11, "Normal/B_CAM.MP4.part").setLastModified(System.currentTimeMillis() - 72 * 3_600_000L);
                    Files.write(new File(o11, "Normal/C_CAM.MP4.part").toPath(), new byte[10]);
                    Config tc = new Config();
                    tc.destRoot = o11.getPath();
                    int nt = SyncEngine.tidyParts(tc, System.currentTimeMillis(), null);
                    check("tidy: .part next to a full copy and one past 48 h deleted, recent unfinished kept", nt == 2 && new File(o11, "Normal/A_CAM.MP4").isFile()
                            && !new File(o11, "Normal/A_CAM.MP4.part").exists() && !new File(o11, "Normal/B_CAM.MP4.part").exists() && new File(o11, "Normal/C_CAM.MP4.part").exists(), "" + nt);
                }
                check("BLE settings frames match SmartSight's", CamSettings.hex(CamSettings.read(CamSettings.TIME_ZONE)).equals("AA5503000824002C00BB66")
                        && CamSettings.hex(CamSettings.set(CamSettings.DST, 1)).equals("AA5505000A060001001100BB66")
                        && CamSettings.hex(CamSettings.set(CamSettings.DST, 0)).equals("AA5505000A060000001000BB66")
                        && CamSettings.hex(CamSettings.set(CamSettings.AUTO_TIME, 0)).equals("AA5505000A050000000F00BB66")
                        && CamSettings.hex(CamSettings.set(0x16, 3)).equals("AA5505000A160003002300BB66"), CamSettings.hex(CamSettings.read(CamSettings.TIME_ZONE)));
                check("zone codes: CST 06, EST 07, GMT 0D, +5:30 15", CamSettings.zoneCode(-360) == 6 && CamSettings.zoneCode(-300) == 7 && CamSettings.zoneCode(0) == 0x0D
                        && CamSettings.zoneCode(330) == 0x15 && CamSettings.zoneCode(-120) == -1, "");

                // Backlog off: the tail of the previous drive (after the newest clip on the phone) and unfinished downloads.
                {
                    File o9 = new File(scratch, "case-M9/out");
                    deleteTree(o9.getParentFile());
                    new File(o9, "Normal").mkdirs();
                    Files.write(new File(o9, "Normal/20261210_0005_CAM.MP4").toPath(), new byte[10]);   // newest complete on the phone
                    new File(o9, "Normal/20261210_0005_CAM.MP4").setLastModified(ts("2026-12-10T18:30:00"));
                    Files.write(new File(o9, "Normal/20261210_0003_CAM.MP4.part").toPath(), new byte[10]);  // older, unfinished
                    Files.write(new File(o9, "Normal/20261207_0001_CAM.MP4.part").toPath(), new byte[10]);  // unfinished but past 48 h
                    Config bc = new Config();
                    bc.backlog = false;
                    bc.destRoot = o9.getPath();
                    String[][] cam = {{"20261211_0001", "2026-12-11", "09:00:00"}, {"20261210_0007", "2026-12-10", "18:36:00"}, {"20261210_0006", "2026-12-10", "18:33:00"},
                            {"20261210_0005", "2026-12-10", "18:30:00"}, {"20261210_0004", "2026-12-10", "18:27:00"}, {"20261210_0003", "2026-12-10", "08:00:00"},
                            {"20261210_0002", "2026-12-10", "07:57:00"}, {"20261207_0001", "2026-12-07", "08:00:00"}};
                    StringBuilder js = new StringBuilder("{\"msg_id\":9,\"rval\":0,\"type\":\"normal\",\"total\":8,\"param\":[");
                    for (int q = 0; q < cam.length; q++) js.append(q == 0 ? "" : ",").append("{\"path\":\"/Normal/").append(cam[q][0]).append("_CAM.MP4\",\"date\":\"")
                            .append(cam[q][1]).append("\",\"time\":\"").append(cam[q][2]).append("\"}");
                    js.append("]}");
                    List<Entry> rs = SyncEngine.select(Listing.parse(js.toString(), "Normal", m2 -> {}).entries, bc, ts("2026-12-11T08:05:00"), null);
                    List<String> names = new ArrayList<>();
                    for (Entry e : rs) names.add(e.name.substring(0, 13));
                    check("backlog off, next morning: today + last night's tail after the newest on the phone + unfinished (not past 48 h)",
                            names.equals(List.of("20261210_0003", "20261211_0001", "20261210_0007", "20261210_0006")), "" + names);  // partials first
                }

                deleteTree(sdM); copyTree(realSd, sdM);
                Result o = runCase("M5", false, null, null, "--rec-model");
                check("guard off: no msg_id=13, ends when the queue is done", !o.mockLog.contains("msg_id=13") && o.sum.recording == null && !o.sum.caughtUp, o.sum.toString());
                check("nextNames", SyncEngine.nextNames("20261214_0010_CAM.MP4").equals(List.of("20261214_0011_CAM.MP4", "20261214_0012_CAM.MP4", "20261215_0001_CAM.MP4")), "" + SyncEngine.nextNames("20261214_0010_CAM.MP4"));
            } finally {
                sd = realSd;
            }
        }
    }

    static void probeTests() throws Exception {
        System.out.println("== P: probe start (no listing; the camera keeps recording)");
        {
            File realSd = sd;
            String day = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(new java.util.Date());
            File sdP = new File(scratch, "case-Psd");
            deleteTree(sdP);
            new File(sdP, "Normal").mkdirs();
            java.util.Random rnd = new java.util.Random(11);
            byte[][] clip = new byte[6][];
            for (int i = 1; i <= 5; i++) {
                clip[i] = new byte[200 * 1024];
                rnd.nextBytes(clip[i]);
                Files.write(new File(sdP, String.format("Normal/%s_%04d_CAM.MP4", day, i)).toPath(), clip[i]);
            }
            File oP = new File(scratch, "case-P/out");
            deleteTree(oP);
            new File(oP, "Normal").mkdirs();
            Files.write(new File(oP, "Normal/" + day + "_0001_CAM.MP4").toPath(), clip[1]);
            Files.write(new File(oP, "Normal/" + day + "_0003_CAM.MP4").toPath(), clip[3]);          // 0002 is a hole
            Files.write(new File(oP, "Normal/" + day + "_0004_CAM.MP4.part").toPath(), Arrays.copyOf(clip[4], 90 * 1024));
            sd = sdP;
            try {
                java.util.function.Consumer<Config> g = c -> { c.recordGuard = true; c.backlog = false; c.probeStart = true; c.nowOverride = 0; c.recordSlackMs = 600;
                    c.recordVerifyMs = 1500; c.recordTickMs = 700; c.recordLivenessMs = 4000; c.liveFollowMs = 3000; c.estClipBytes = 256 * 1024;
                    c.maxRateBytesPerSec = 1L << 20; };
                Result p = runCase("P", false, oP, g, "--rec-model", "--rec-at-boot", "--rec-roll-kb", "256");
                int lists = p.mockLog.split("msg_id=9", -1).length - 1;
                check("probe start: no listing at all, camera recorded throughout", lists == 0 && p.sum.recording != null
                        && p.sum.recording.startsWith("recorded throughout") && p.log.contains("probe start: from " + day + "_0004"), lists + " listings | " + p.sum + " | " + p.sum.recording);
                check("probe start: no msg_id=13 needed", !p.mockLog.contains("msg_id=13"), "");
                boolean same = true;
                for (int i = 2; i <= 5; i++) {
                    File f = new File(oP, String.format("Normal/%s_%04d_CAM.MP4", day, i));
                    same &= f.isFile() && Arrays.equals(Files.readAllBytes(f.toPath()), clip[i]);
                }
                check("hole 0002, partial 0004 (resumed) and new 0005 downloaded whole", same && p.log.contains("resume from 92160")
                        && p.log.contains("hole: /Normal/" + day + "_0002"), p.sum.toString());
                check("partial queued first", p.log.indexOf("FILE 1/") >= 0 && p.log.substring(p.log.indexOf("FILE 1/")).startsWith("FILE 1/" ) && p.log.matches("(?s).*FILE 1/\\d+ " + day + "_0004.*"), "");
                check("live clips after the boot clip tracked and downloaded", p.sum.liveClips >= 2 && p.log.contains(" started): queued first") && p.sum.failed == 0, p.sum.toString());

                // Empty phone folder: starts from the first clip of the day, still without a listing.
                File sdQ = new File(scratch, "case-P2sd");  // fresh card: case P's was cut off mid-recording
                deleteTree(sdQ);
                new File(sdQ, "Normal").mkdirs();
                for (int i = 1; i <= 5; i++) Files.write(new File(sdQ, String.format("Normal/%s_%04d_CAM.MP4", day, i)).toPath(), clip[i]);
                sd = sdQ;
                File oQ = new File(scratch, "case-P2/out");
                deleteTree(oQ);
                Result q = runCase("P2", false, oQ, g, "--rec-model", "--rec-at-boot", "--rec-roll-kb", "256");
                check("empty phone folder: starts by date, no listing, no msg_id=13", q.log.contains("(by date): ") && !q.mockLog.contains("msg_id=9")
                        && !q.mockLog.contains("msg_id=13") && q.sum.recording != null && q.sum.recording.startsWith("recorded throughout"), q.sum + " | " + q.sum.recording);
                check("empty phone folder: today's clips downloaded whole", sameClips(oQ, day, clip, 1, 5) && q.sum.failed == 0, q.sum.toString());

                // Parked for days: only an old clip on the phone, and the camera has old clips and today's.
                String old = dayBefore(5), two = dayBefore(2);
                File sdR = new File(scratch, "case-P3sd");
                deleteTree(sdR);
                new File(sdR, "Normal").mkdirs();
                Files.write(new File(sdR, "Normal/" + old + "_0001_CAM.MP4").toPath(), clip[4]);
                Files.write(new File(sdR, "Normal/" + old + "_0002_CAM.MP4").toPath(), clip[5]);
                for (int i = 1; i <= 2; i++) Files.write(new File(sdR, String.format("Normal/%s_%04d_CAM.MP4", day, i)).toPath(), clip[i]);
                File oR = new File(scratch, "case-P3/out");
                deleteTree(oR);
                new File(oR, "Normal").mkdirs();
                Files.write(new File(oR, "Normal/" + old + "_0001_CAM.MP4").toPath(), clip[4]);
                sd = sdR;
                Result t = runCase("P3", false, oR, g, "--rec-model", "--rec-at-boot", "--rec-roll-kb", "256");
                check("parked for days: no listing, no msg_id=13, recorded throughout", t.log.contains("(by date): ") && !t.mockLog.contains("msg_id=9")
                        && !t.mockLog.contains("msg_id=13") && t.sum.recording != null && t.sum.recording.startsWith("recorded throughout"), t.sum + " | " + t.sum.recording);
                check("parked for days: today's clips and live clips downloaded, old ones left", sameClips(oR, day, clip, 1, 2) && t.sum.liveClips >= 2
                        && t.sum.failed == 0 && !new File(oR, "Normal/" + old + "_0002_CAM.MP4").exists(), t.sum.toString());

                // Camera clock wrong: nothing dated recently, or the newest clip found by date isn't from today -> listing.
                for (String stale : new String[]{dayBefore(30), two}) {
                    boolean far = !stale.equals(two);
                    File sdS = new File(scratch, "case-P4sd");
                    deleteTree(sdS);
                    new File(sdS, "Normal").mkdirs();
                    Files.write(new File(sdS, "Normal/" + stale + "_0001_CAM.MP4").toPath(), clip[1]);
                    sd = sdS;
                    File oS = new File(scratch, "case-P4" + (far ? "a" : "b") + "/out");
                    deleteTree(oS);
                    new File(oS, "Normal").mkdirs();
                    Files.write(new File(oS, "Normal/" + dayBefore(40) + "_0001_CAM.MP4").toPath(), clip[4]);
                    Result u = runCase(far ? "P4a" : "P4b", false, oS, g, "--rec-model", "--rec-at-boot", "--rec-roll-kb", "256");
                    check("camera dated " + (far ? "30" : "2") + " days back falls back to a listing", u.mockLog.contains("msg_id=9")
                            && u.log.contains(far ? "nothing on the camera after" : "not from today"), u.sum.toString());
                }
            } finally {
                sd = realSd;
            }
        }
    }

    /** pause()/abort() while the request is still opening: HttpURLConnection then throws an unchecked exception. */
    static void pauseRaceTests() throws Exception {
        System.out.println("== Pause or abort while a download is opening");
        for (boolean abort : new boolean[]{false, true}) {
            java.util.concurrent.CountDownLatch opening = new java.util.concurrent.CountDownLatch(1), cut = new java.util.concurrent.CountDownLatch(1);
            NetFactory nf = new NetFactory() {
                public Socket openSocket(String h, int p, int t) throws IOException { throw new IOException("unused"); }
                public java.net.HttpURLConnection openHttp(java.net.URL u) {
                    return new java.net.HttpURLConnection(u) {
                        public void connect() {}
                        public boolean usingProxy() { return false; }
                        public void disconnect() { cut.countDown(); }
                        public int getResponseCode() {
                            opening.countDown();
                            try { cut.await(); } catch (InterruptedException ignored) {}
                            throw new NullPointerException("this.http is null");
                        }
                    };
                }
            };
            Config c = cfgFor(1, scratch);
            Downloader d = new Downloader(c, nf, m -> {});
            Thread t = new Thread(() -> {
                try { opening.await(); } catch (InterruptedException ignored) {}
                if (abort) d.abort(); else d.pause();
            });
            t.start();
            Throwable got = null;
            try {
                d.fetch("/Normal/X_CAM.MP4", new File(scratch, "race/X_CAM.MP4"), -1, 0, new Downloader.Counter() {
                    public void resumed(long n) {}
                    public void add(long n) {}
                });
            } catch (Throwable x) { got = x; }
            t.join();
            check(abort ? "abort while opening -> IOException" : "pause while opening -> PausedException (resumes later)",
                    abort ? got instanceof IOException && !(got instanceof Downloader.PausedException) : got instanceof Downloader.PausedException, "" + got);
        }
    }

    static String dayBefore(int n) {
        return java.time.LocalDate.now().minusDays(n).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
    }

    static boolean sameClips(File out, String day, byte[][] clip, int from, int to) throws IOException {
        for (int i = from; i <= to; i++) {
            File f = new File(out, String.format("Normal/%s_%04d_CAM.MP4", day, i));
            if (!f.isFile() || !Arrays.equals(Files.readAllBytes(f.toPath()), clip[i])) return false;
        }
        return true;
    }

    static void seedPart(File out, String rel, int bytes) throws IOException {
        File part = new File(out, rel + ".part");
        part.getParentFile().mkdirs();
        byte[] all = Files.readAllBytes(new File(sd, rel).toPath());
        Files.write(part.toPath(), Arrays.copyOf(all, bytes));
    }
}
