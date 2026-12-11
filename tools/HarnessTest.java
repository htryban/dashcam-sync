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
    static int portBase = 17000;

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

    static void seedPart(File out, String rel, int bytes) throws IOException {
        File part = new File(out, rel + ".part");
        part.getParentFile().mkdirs();
        byte[] all = Files.readAllBytes(new File(sd, rel).toPath());
        Files.write(part.toPath(), Arrays.copyOf(all, bytes));
    }
}
