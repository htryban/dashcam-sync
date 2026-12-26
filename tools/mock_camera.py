#!/usr/bin/env python3
"""Mock Escort M2 (Novatek / hfs) for offline tests. Stdlib only, binds 127.0.0.1 by default.

  mock_camera.py SD_DIR [--http-port 8080] [--ka-port 3333] [--ka-drop-after N]
                 [--list-limit N] [--truncate-event] [--http-404]

SD_DIR holds Normal/ Event/ Favorites/ Photo/ (clips + lowercase .map sidecars). Dates in listings come from file
mtimes (may be in the future). The API mirrors the car capture: GET /?custom=1&msg_id=1|9|10|11 (11 = delete param2), files by path with
Range/206, "Connection: close", and a keepalive on TCP that answers each {'msg_id':0, 'type':'connect'} with 5 bytes.
"""
import argparse, http.server, json, os, socketserver, sys, threading, time
from urllib.parse import urlparse, parse_qs, unquote

A = None
REC = {"on": False, "path": None, "n": 9000, "start": {}}
DUR = {}  # recorded clip path -> seconds of footage
REC_LOCK = threading.Lock()


def next_clip():
    """Like the M2: next index after the newest clip name (YYYYMMDD_NNNN_CAM.MP4)."""
    d = os.path.join(A.sd, "Normal")
    names = sorted(f for f in os.listdir(d) if f.upper().endswith(".MP4") and f[:8].isdigit())
    last = names[-1] if names else "20261210_0000_CAM.MP4"
    return os.path.join(d, "%s_%04d_CAM.MP4" % (last[:8], int(last[9:13]) + 1))


def rec_start():
    """msg_id=13 under --rec-model: start a new growing clip."""
    with REC_LOCK:
        REC["path"] = next_clip()
        open(REC["path"], "wb").close()
        DUR[REC["path"]] = 0.0
        REC["start"][REC["path"]] = time.time() + A.rec_clock_offset
        REC["on"] = True
        REC["t13"] = time.time()
        REC.setdefault("t0", REC["t13"])
    sys.stderr.write("mock rec: START %s\n" % REC["path"])


def rec_stop(why):
    with REC_LOCK:
        if REC["on"]:
            sys.stderr.write("mock rec: STOP (%s)\n" % why)
        REC["on"] = False


def rec_stopper():
    while True:
        time.sleep(0.1)
        if A.die_after and REC.get("t0") and time.time() - REC["t0"] > A.die_after:
            sys.stderr.write("mock: --die-after: camera powers off\n")
            sys.stderr.flush()
            os._exit(0)
        if A.rec_stop_after and REC["on"] and REC.get("t13") and time.time() - REC["t13"] > A.rec_stop_after:
            rec_stop("--rec-stop-after")
            REC["t13"] = None


def rec_writer():
    t = time.mktime(time.strptime("2026-12-10 12:00:00", "%Y-%m-%d %H:%M:%S"))
    while True:
        time.sleep(0.2)
        with REC_LOCK:
            if REC["on"] and REC["path"]:
                with open(REC["path"], "ab") as f:
                    f.write(b"\0" * 65536)
                st = time.time() + A.rec_clock_offset if A.rec_real_time else t  # like the M2: listed time = last write
                os.utime(REC["path"], (st, st))
                DUR[REC["path"]] = DUR.get(REC["path"], 0) + 0.2
                if A.rec_roll_kb and os.path.getsize(REC["path"]) >= A.rec_roll_kb * 1024:
                    REC["path"] = next_clip()  # 3-minute rollover
                    open(REC["path"], "wb").close()
                    DUR[REC["path"]] = 0.0
                    REC["start"][REC["path"]] = time.time() + A.rec_clock_offset
                    sys.stderr.write("mock rec: ROLL %s\n" % REC["path"])
FOLDERS = {"normal": "Normal", "event": "Event", "favorites": "Favorites", "photo": "Photo"}


def real(path):
    p = os.path.normpath(os.path.join(A.sd, path.lstrip("/")))
    return p if p.startswith(os.path.normpath(A.sd) + os.sep) else None


def fmt(t, f):
    return time.strftime(f, time.localtime(t))


class Http(http.server.BaseHTTPRequestHandler):
    server_version = "hfs/1.00.000"
    sys_version = ""
    protocol_version = "HTTP/1.0"  # one request per connection, like hfs "Connection: close"

    def log_message(self, fmt_, *a):
        sys.stderr.write("mock http: " + fmt_ % a + " range=%s\n" % self.headers.get("Range"))

    def send_json(self, body, code=200):
        b = body if isinstance(body, bytes) else body.encode()
        self.send_response(code)
        self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
        self.send_header("Pragma", "no-cache")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Type", "text/json")
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(b)

    def notfound(self):
        self.send_json(b"", 404)

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if A.http_404 and "custom" not in q:
            return self.notfound()
        if "custom" in q:
            mid = q.get("msg_id", [""])[0]
            if mid == "1" and A.rec_model and A.rec_at_boot:
                if not REC.get("split"):
                    REC["split"] = True
                    rec_start()  # like the M2 2026-12-19: connecting closes the clip and starts a new one; still recording
            elif mid == "1" and A.rec_model:
                rec_stop("client connected")
            if mid == "13":
                if A.rec_model and not A.no_resume:
                    rec_start()
                return self.send_json(json.dumps({"msg_id": 13, "rval": 0}))
            if mid == "1":
                return self.send_json(json.dumps({"msg_id": 1, "rval": 0, "brand": "D162", "model": "NT D162 COBRA", "chip": "NT96672",
                                                  "fw_ver": "Escort M2 V1.14", "sn": "MOCK0001", "file_server_port": 80,
                                                  "rtsp_url": "rtsp://192.168.42.1/xxx.mov"}))
            if mid == "9" and A.rec_model:
                rec_stop("listing")  # seen on the real M2: msg_id=9 ends recording
            if mid == "9":
                folder = FOLDERS.get(q.get("param1", [""])[0].lower())
                if not folder:
                    return self.notfound()  # VideoCam1/2/3
                d = os.path.join(A.sd, folder)
                files = []
                if os.path.isdir(d):
                    files = [f for f in os.listdir(d) if not f.lower().endswith(".map") and not f.endswith(".part")]
                files.sort(key=lambda f: os.stat(os.path.join(d, f)).st_mtime, reverse=True)
                total = len(files)
                if A.list_limit:
                    files = files[:A.list_limit]
                param = []
                for f in files:
                    t = os.stat(os.path.join(d, f)).st_mtime
                    param.append({"path": "/%s/%s" % (folder, f), "date": fmt(t, "%Y-%m-%d"), "time": fmt(t, "%H:%M:%S")})
                body = json.dumps({"msg_id": 9, "rval": 0, "type": q["param1"][0], "total": total, "param": param}, separators=(",", ":"))
                if A.truncate_event and folder == "Event":
                    body = body[:len(body) * 2 // 3]  # chopped mid-entry like the capture
                return self.send_json(body)
            if mid == "10":
                p = real(unquote(q.get("param1", [""])[0]))
                if not p or not os.path.isfile(p) or (REC["on"] and p == REC["path"]):
                    return self.notfound()  # the M2 can't see a clip while it is being written
                st = os.stat(p)
                dur = int(DUR[p] * 1000) if p in DUR else 180000
                head = "jpg|%s|%d|1920x1080|%s|30|%d," % (unquote(q["param1"][0]), st.st_size, fmt(st.st_mtime, "%Y-%m-%d %H:%M:%S"), dur)
                return self.send_json(head.encode() + b"\xff\xd8\xff\xe0" + b"\x00" * 200 + b"\xff\xd9")
            if mid == "11":
                p = real(unquote(q.get("param2", [""])[0]))
                if not FOLDERS.get(q.get("param1", [""])[0].lower()) or not p or not os.path.isfile(p):
                    return self.send_json(json.dumps({"msg_id": 11, "rval": -1}))
                if not A.no_delete:
                    os.remove(p)
                return self.send_json(json.dumps({"msg_id": 11, "rval": 0}))
            return self.notfound()
        p = real(unquote(u.path))
        if not p or not os.path.isfile(p):
            return self.notfound()
        if A.rec_model and A.stop_on_download and p.upper().endswith(".MP4"):
            rec_stop("file download")
        size = os.path.getsize(p)
        rng = self.headers.get("Range")
        start, code = 0, 200
        if rng and rng.startswith("bytes="):
            start = int(rng[6:].split("-")[0])
            if start >= size:
                self.send_response(416)
                self.send_header("Content-Range", "bytes */%d" % size)
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()
                return
            code = 206
        self.send_response(code)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(size - start))
        if code == 206:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, size - 1, size))
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        with open(p, "rb") as f:
            f.seek(start)
            while True:
                b = f.read(65536)
                if not b:
                    break
                try:
                    self.wfile.write(b)
                except OSError:
                    return


class KeepAlive(socketserver.BaseRequestHandler):
    conns = 0

    def handle(self):
        KeepAlive.conns += 1
        n = KeepAlive.conns
        sys.stderr.write("mock keepalive connection #%d\n" % n)
        got = 0
        try:
            while True:
                b = self.request.recv(1024)
                if not b:
                    break
                for _ in range(b.count(b"'msg_id':0")):
                    got += 1
                    sys.stderr.write("mock keepalive msg %d on connection #%d\n" % (got, n))
                    self.request.sendall(b"\x01\x02\x03\x04\x05")
                    if A.ka_drop_after and got >= A.ka_drop_after:
                        return  # closes the socket: client must reconnect
        except OSError:
            pass


class TS(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


class HS(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    global A
    ap = argparse.ArgumentParser()
    ap.add_argument("sd")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--http-port", type=int, default=8080)
    ap.add_argument("--ka-port", type=int, default=3333)
    ap.add_argument("--ka-drop-after", type=int, default=0, help="close the keepalive connection after N messages")
    ap.add_argument("--list-limit", type=int, default=0, help="return only N entries but the real total")
    ap.add_argument("--truncate-event", action="store_true", help="cut the event listing JSON short")
    ap.add_argument("--rec-model", action="store_true", help="msg_id=1 stops recording, msg_id=13 starts a growing clip")
    ap.add_argument("--no-resume", action="store_true", help="with --rec-model: msg_id=13 answers rval 0 but does not record")
    ap.add_argument("--rec-roll-kb", type=int, default=0, help="with --rec-model: start the next clip at this size")
    ap.add_argument("--rec-stop-after", type=float, default=0, help="with --rec-model: stop recording N s after msg_id=13 (closes the clip short)")
    ap.add_argument("--stop-on-download", action="store_true", help="with --rec-model: any clip GET stops recording")
    ap.add_argument("--rec-real-time", action="store_true", help="with --rec-model: a recorded clip's time is its last write (camera clock), like the M2")
    ap.add_argument("--rec-clock-offset", type=float, default=3600, help="with --rec-real-time: camera clock minus real time, s")
    ap.add_argument("--die-after", type=float, default=0, help="exit (camera powers off) N s after the first msg_id=13")
    ap.add_argument("--no-delete", action="store_true", help="msg_id=11 answers rval 0 but keeps the file")
    ap.add_argument("--rec-at-boot", action="store_true", help="with --rec-model: recording from start-up; msg_id=1 splits the clip (no stop)")
    ap.add_argument("--http-404", action="store_true", help="every file GET returns 404")
    A = ap.parse_args()
    if A.rec_model and A.rec_at_boot:
        rec_start()
    threading.Thread(target=rec_writer, daemon=True).start()
    threading.Thread(target=rec_stopper, daemon=True).start()
    threading.Thread(target=TS((A.host, A.ka_port), KeepAlive).serve_forever, daemon=True).start()
    threading.Thread(target=HS((A.host, A.http_port), Http).serve_forever, daemon=True).start()
    sys.stderr.write("mock camera ready\n")
    sys.stderr.flush()
    while True:
        time.sleep(3600)


if __name__ == "__main__":
    main()
