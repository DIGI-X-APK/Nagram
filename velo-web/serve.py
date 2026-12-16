#!/usr/bin/env python3
"""
VeloGram local web UI.

Runs on YOUR laptop (or any machine on the same LAN as the phone) and talks
to the VeloGram API server on the phone (port 9010). The phone only serves
the API; all UI files live here, so the APK carries no web UI assets.

Usage:
    python3 velo-web/serve.py
    python3 velo-web/serve.py --phone http://192.168.1.10:9010
    python3 velo-web/serve.py --port 8090

Then open http://localhost:8090 and, on first run, enter the phone address
in the page (it is remembered in velo-web/.phone).

Standard library only. No install, no build.
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from http.server import ThreadingHTTPServer, SimpleHTTPRequestHandler

ROOT = os.path.dirname(os.path.abspath(__file__))
PHONE_FILE = os.path.join(ROOT, ".phone")

HOP_HEADERS = {
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailers", "transfer-encoding", "upgrade", "host",
}
PASS_HEADERS = (
    "Content-Type", "Content-Length", "Content-Range", "Accept-Ranges",
    "ETag", "Cache-Control", "Content-Disposition", "Retry-After",
    "Last-Modified",
)


def read_phone():
    try:
        with open(PHONE_FILE, "r", encoding="utf-8") as f:
            return f.read().strip().rstrip("/")
    except OSError:
        return ""


def write_phone(url):
    with open(PHONE_FILE, "w", encoding="utf-8") as f:
        f.write(url.rstrip("/") + "\n")


def check_phone(url, timeout=4):
    try:
        req = urllib.request.Request(url.rstrip("/") + "/api/health",
                                     headers={"Accept": "application/json"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status < 500
    except Exception:
        return False


class Handler(SimpleHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def __init__(self, *a, **kw):
        super().__init__(*a, directory=ROOT, **kw)

    # -- helpers -------------------------------------------------------
    def _json(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def _proxy(self, method):
        phone = read_phone()
        if not phone:
            self._json(428, {"ok": False,
                             "error": "no phone address yet: open the page and enter it"})
            return
        target = phone + self.path
        body = self._body() if method == "POST" else None
        headers = {}
        for k, v in self.headers.items():
            if k.lower() not in HOP_HEADERS:
                headers[k] = v
        headers["Accept-Encoding"] = "identity"
        timeout = 35 if "/changes" in self.path else (
            180 if "/media" in self.path or "/avatar" in self.path else 90)
        req = urllib.request.Request(target, data=body, headers=headers,
                                     method=method)
        try:
            resp = urllib.request.urlopen(req, timeout=timeout)
            status, rheaders, rstream = resp.status, resp.headers, resp
        except urllib.error.HTTPError as e:
            status, rheaders, rstream = e.code, e.headers, e
        except (urllib.error.URLError, OSError) as e:
            reason = getattr(e, "reason", e)
            self._json(502, {"ok": False,
                             "error": "phone unreachable at %s (%s)" % (phone, reason)})
            return
        try:
            self.send_response(status)
            for h in PASS_HEADERS:
                v = rheaders.get(h)
                if v is not None:
                    self.send_header(h, v)
            self.send_header("Connection", "close")
            self.end_headers()
            while True:
                chunk = rstream.read(64 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            rstream.close()
            self.close_connection = True

    # -- routes --------------------------------------------------------
    def do_GET(self):
        path = urllib.parse.urlparse(self.path).path
        if path == "/api/phone":
            url = read_phone()
            if not url:
                self._json(404, {"ok": False, "error": "not configured"})
            else:
                self._json(200, {"ok": True, "url": url})
            return
        if path.startswith("/api/"):
            self._proxy("GET")
            return
        if path == "/":
            self.path = "/app.html"
        super().do_GET()

    def do_POST(self):
        path = urllib.parse.urlparse(self.path).path
        if path == "/api/phone":
            try:
                data = json.loads(self._body() or b"{}")
            except ValueError:
                self._json(400, {"ok": False, "error": "bad json"})
                return
            url = (data.get("url") or "").strip().rstrip("/")
            if not (url.startswith("http://") or url.startswith("https://")):
                self._json(400, {"ok": False,
                                 "error": "address must start with http://"})
                return
            if not check_phone(url):
                self._json(502, {"ok": False,
                                 "error": "cannot reach %s (is the phone server on?)" % url})
                return
            write_phone(url)
            self._json(200, {"ok": True, "url": url})
            return
        if path.startswith("/api/"):
            self._proxy("POST")
            return
        self._json(404, {"ok": False, "error": "not found"})

    def log_message(self, fmt, *args):
        if "/api/tg/changes" not in (args[0] if args else ""):
            sys.stderr.write("%s %s\n" % (self.address_string(), fmt % args))


def main():
    ap = argparse.ArgumentParser(description="VeloGram local web UI")
    ap.add_argument("--phone", help="phone API address, e.g. http://192.168.1.10:9010")
    ap.add_argument("--port", type=int, default=8090)
    ap.add_argument("--host", default="127.0.0.1")
    args = ap.parse_args()
    if args.phone:
        write_phone(args.phone)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.daemon_threads = True
    phone = read_phone() or "(not set yet)"
    print("VeloGram web UI on http://%s:%d" % (args.host, args.port))
    print("Phone API: %s" % phone)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
