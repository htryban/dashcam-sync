package com.trydent.dashcamsync.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs the m2link.sh helper as root inside the Debian chroot via su. No Android dependencies. */
public final class RootLink {
    public static final String SU_DENIED = "root not granted: allow com.trydent.dashcamsync in KernelSU Manager";
    public static final int TABLE = 4242, PREF = 9000;

    public static final class Result {
        public int exit = -1;
        public boolean suFailed;
        public boolean timedOut;
        public final List<String> lines = new ArrayList<>();
        /** Last OK / FAIL / DOWN status line, if any. */
        public M2Link.Status last;

        public boolean ok() {
            return !suFailed && !timedOut && last != null && last.kind == M2Link.Kind.OK;
        }

        public String failure() {
            if (suFailed) return SU_DENIED;
            if (timedOut) return "helper timed out";
            if (last != null && last.kind == M2Link.Kind.FAIL) return last.reason + (last.detail.isEmpty() ? "" : ": " + last.detail);
            return "helper exited " + exit + " without a status line";
        }
    }

    private final Logger log;
    private final String chroot;
    /** Command prefix; the shell command is appended as the last argument. Tests override this. */
    public String[] suPrefix = {"su", "-c"};

    public RootLink(Logger log, String chroot) {
        this.log = log;
        this.chroot = chroot.trim().isEmpty() ? "/data/local/debian" : chroot.trim();
    }

    private String dirOnHost() {
        return chroot + M2Link.DIR_IN_CHROOT;
    }

    /** Writes the script into the chroot (mode 700, root only). */
    public Result install() {
        String d = M2Link.shellQuote(dirOnHost()), f = M2Link.shellQuote(dirOnHost() + "/" + M2Link.SCRIPT_NAME);
        String cmd = "mkdir -p " + d + " && chmod 700 " + d + " && cat > " + f + " && chmod 700 " + f;
        return run(cmd, M2Link.SCRIPT, 15_000, false);
    }

    /** Password goes over stdin, never on a command line. */
    public Result up(String ssid, String password, String iface, String freq, long timeoutMs) {
        return helper("up " + M2Link.shellQuote(ssid) + " " + M2Link.shellQuote(iface) + " " + M2Link.shellQuote(freq)
                + " auto " + TABLE + " " + PREF, password + "\n", timeoutMs);
    }

    public Result down(String iface) {
        return helper("down " + M2Link.shellQuote(iface) + " " + TABLE + " " + PREF, "", 20_000);
    }

    private Result helper(String args, String stdin, long timeoutMs) {
        return run(commandFor(args), stdin, timeoutMs, true);
    }

    /**
     * Mounts /proc, /sys, /dev and /dev/pts inside the chroot when they are missing (after a reboot nothing mounts
     * them until the Debian chroot is first entered). Same idempotent steps as the debian-chroot module's mount_all;
     * stays quiet and never fails the command, so m2link.sh's own check still reports a real problem.
     */
    String mountPrefix() {
        String d = M2Link.shellQuote(chroot);
        return "D=" + d + "; m() { grep -q \" $D/$1 \" /proc/mounts || mount $2 \"$D/$1\" 2>/dev/null; }; "
                + "m proc '-t proc proc'; m sys '-t sysfs sysfs'; m dev '-o bind /dev'; m dev/pts '-o bind /dev/pts'; ";
    }

    /** The exact argument that goes after "su -c" for the given helper command (for logging/tests). */
    public String commandFor(String args) {
        return mountPrefix() + "chroot " + M2Link.shellQuote(chroot) + " /bin/sh " + M2Link.DIR_IN_CHROOT + "/" + M2Link.SCRIPT_NAME + " " + args;
    }

    private Result run(String cmd, String stdin, long timeoutMs, boolean helper) {
        final Result r = new Result();
        Process p;
        try {
            p = new ProcessBuilder(suPrefix[0], suPrefix[1], cmd).redirectErrorStream(true).start();
        } catch (IOException e) {
            r.suFailed = true;
            log.log("su could not be started (" + e.getMessage() + "): " + SU_DENIED);
            return r;
        }
        final Process proc = p;
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (r) { r.lines.add(line); }
                    M2Link.Status s = M2Link.parse(line);
                    if (s != null && (s.kind == M2Link.Kind.OK || s.kind == M2Link.Kind.FAIL || s.kind == M2Link.Kind.DOWN)) r.last = s;
                    log.log("m2link: " + line);
                }
            } catch (IOException ignored) {
            }
        }, "m2link-out");
        reader.start();
        try {
            try (OutputStream os = proc.getOutputStream()) {
                os.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            // process may have exited already; the exit code / output tell the story
        }
        try {
            if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                r.timedOut = true;
                log.log("m2link: timed out after " + timeoutMs / 1000 + " s, killing su");
                proc.destroyForcibly();
                proc.waitFor(2, TimeUnit.SECONDS);
            }
            reader.join(2000);
        } catch (InterruptedException e) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        r.exit = proc.isAlive() ? -1 : proc.exitValue();
        if (!r.timedOut && r.exit != 0 && r.last == null) {
            String all;
            synchronized (r) { all = String.join("\n", r.lines).toLowerCase(java.util.Locale.ROOT); }
            if (r.lines.isEmpty() || all.contains("denied") || all.contains("not allowed") || all.contains("not granted") || all.contains("su:")) {
                r.suFailed = true;
                log.log(SU_DENIED + " (su exit " + r.exit + ")");
            }
        }
        if (!helper && r.exit != 0 && !r.suFailed) log.log("m2link: script install failed, exit " + r.exit);
        return r;
    }
}
