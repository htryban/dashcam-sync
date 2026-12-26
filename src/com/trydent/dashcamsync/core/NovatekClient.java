package com.trydent.dashcamsync.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Novatek/hfs HTTP API on port 80: msg_id 1 (info), 9 (listing), 10 (file info), 11 (delete), 13 (back to recording). No Android dependencies. */
public final class NovatekClient {
    private final Config cfg;
    private final NetFactory net;
    private final Logger log;

    public NovatekClient(Config cfg, NetFactory net, Logger log) {
        this.cfg = cfg;
        this.net = net;
        this.log = log;
    }

    public static final class FileInfo {
        public long size = -1;
        public long time = -1;
        public String raw;
    }

    /** GETs path+query, returns up to maxBytes of body, or null on 404. */
    private byte[] get(String pathAndQuery, int maxBytes) throws IOException {
        URL url = new URL("http://" + cfg.host + ":" + cfg.httpPort + pathAndQuery);
        HttpURLConnection c = net.openHttp(url);
        try {
            c.setConnectTimeout(cfg.connectTimeoutMs);
            c.setReadTimeout(cfg.readTimeoutMs);
            c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            if (code == 404) {
                log.log("GET " + pathAndQuery + " -> 404");
                return null;
            }
            if (code != 200) throw new IOException("HTTP " + code + " for " + pathAndQuery);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while (out.size() < maxBytes && (n = in.read(b)) > 0) out.write(b, 0, n);
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /** msg_id=1. Logs the reply; returns it (or null). */
    public String info() {
        try {
            byte[] b = get("/?custom=1&msg_id=1", 65536);
            String s = b == null ? null : new String(b, StandardCharsets.UTF_8);
            log.log("msg_id=1 info: " + s);
            return s;
        } catch (IOException e) {
            log.log("msg_id=1 failed: " + e.getMessage());
            return null;
        }
    }

    /** msg_id=9 for one folder (normal, event, Favorites, photo). Null on 404. */
    public Listing.Result list(String folder, String category) throws IOException {
        byte[] b = get("/?custom=1&msg_id=9&param1=" + URLEncoder.encode(folder, "UTF-8"), 16 << 20);
        if (b == null) return null;
        String body = new String(b, StandardCharsets.UTF_8);
        log.log("msg_id=9 " + folder + ": " + body.length() + " chars" + (body.length() < 600 ? " " + body : ""));
        Listing.Result r = Listing.parse(body, category, log);
        log.log("listing " + folder + ": total=" + r.total + " entries=" + r.entries.size()
                + (r.salvaged ? " (salvaged from truncated JSON)" : "")
                + (r.total > r.entries.size() ? " MISMATCH: camera reports more clips than it listed" : ""));
        return r;
    }

    /**
     * msg_id=10: "jpg|path|size|WxH|yyyy-MM-dd HH:mm:ss|fps|durationMs," followed by JPEG bytes.
     * Only the text before the first ',' is parsed. Returns null if unavailable.
     */
    public FileInfo fileInfo(String path) {
        try {
            byte[] b = get("/?custom=1&msg_id=10&param1=" + URLEncoder.encode(path, "UTF-8"), 600);
            if (b == null) return null;
            int comma = -1;
            for (int i = 0; i < b.length; i++) if (b[i] == ',') { comma = i; break; }
            if (comma < 0) {
                log.log("msg_id=10 " + path + ": no ',' in reply");
                return null;
            }
            FileInfo f = new FileInfo();
            f.raw = new String(b, 0, comma, StandardCharsets.ISO_8859_1);
            String[] p = f.raw.split("\\|");
            if (p.length >= 3) f.size = Json.lng(p[2], -1);
            if (p.length >= 5) f.time = Listing.parseDateTime(p[4].substring(0, Math.min(10, p[4].length())), p[4].length() > 11 ? p[4].substring(11) : null);
            return f;
        } catch (IOException e) {
            log.log("msg_id=10 " + path + " failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * msg_id=11: delete one file. param1 = listing folder (normal, event, Favorites, photo), param2 = camera path,
     * as SmartSight's gallery sends it (s45.B -> g00.c -> ef1.f). Returns the reply body; null on 404.
     */
    public String delete(String folder, String path) throws IOException {
        byte[] b = get("/?custom=1&msg_id=11&param1=" + URLEncoder.encode(folder, "UTF-8") + "&param2=" + URLEncoder.encode(path, "UTF-8"), 4096);
        String s = b == null ? null : new String(b, StandardCharsets.UTF_8).trim();
        log.log("msg_id=11 delete " + path + " -> " + s);
        return s;
    }

    /**
     * msg_id=13, no params: what SmartSight sends when the user leaves its Files tab for Live view
     * (zz4.m: CameraMode FILES -> live view, vz4 -> s45.h0 -> g00.d). Believed to put the camera back into recording.
     * Returns the reply body (null on 404); never throws.
     */
    public String resumeRecording() {
        try {
            byte[] b = get("/?custom=1&msg_id=13", 4096);
            String s = b == null ? null : new String(b, StandardCharsets.UTF_8).trim();
            log.log("msg_id=13 (resume recording) -> " + s);
            return s;
        } catch (IOException e) {
            log.log("msg_id=13 failed: " + e.getMessage());
            return null;
        }
    }
}
