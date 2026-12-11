#!/usr/bin/env python3
"""Mock Escort M2 (Novatek / hfs) for offline tests. Stdlib only, binds 127.0.0.1 by default.

  mock_camera.py SD_DIR [--http-port 8080] [--ka-port 3333] [--ka-drop-after N]
                 [--list-limit N] [--truncate-event] [--http-404]

SD_DIR holds Normal/ Event/ Favorites/ Photo/ (clips + lowercase .map sidecars). Dates in listings come from file
mtimes (may be in the future). The API mirrors the car capture: GET /?custom=1&msg_id=1|9|10, files by path with
Range/206, "Connection: close", and a keepalive on TCP that answers each {'msg_id':0, 'type':'connect'} with 5 bytes.
"""
import argparse, http.server, json, os, socketserver, sys, threading, time
from urllib.parse import urlparse, parse_qs, unquote

A = None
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
            if mid == "1":
                return self.send_json(json.dumps({"msg_id": 1, "rval": 0, "brand": "D162", "model": "NT D162 COBRA", "chip": "NT96672",
                                                  "fw_ver": "Escort M2 V1.14", "sn": "MOCK0001", "file_server_port": 80,
                                                  "rtsp_url": "rtsp://192.168.42.1/xxx.mov"}))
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
                if not p or not os.path.isfile(p):
                    return self.notfound()
                st = os.stat(p)
                head = "jpg|%s|%d|1920x1080|%s|30|180000," % (unquote(q["param1"][0]), st.st_size, fmt(st.st_mtime, "%Y-%m-%d %H:%M:%S"))
                return self.send_json(head.encode() + b"\xff\xd8\xff\xe0" + b"\x00" * 200 + b"\xff\xd9")
            return self.notfound()
        p = real(unquote(u.path))
        if not p or not os.path.isfile(p):
            return self.notfound()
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
    ap.add_argument("--http-404", action="store_true", help="every file GET returns 404")
    A = ap.parse_args()
    threading.Thread(target=TS((A.host, A.ka_port), KeepAlive).serve_forever, daemon=True).start()
    threading.Thread(target=HS((A.host, A.http_port), Http).serve_forever, daemon=True).start()
    sys.stderr.write("mock camera ready\n")
    sys.stderr.flush()
    while True:
        time.sleep(3600)


if __name__ == "__main__":
    main()
