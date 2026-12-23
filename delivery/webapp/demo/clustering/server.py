#!/usr/bin/env python3
"""Tiny static server for the clustering before/after playback demo.

Serves the page from this directory and demo data/audio from IW_DEMO_DATA
(default /tmp/iw-demo). Bind: 0.0.0.0:8081.
"""
from __future__ import annotations

import os
import posixpath
import urllib.parse
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

SITE_DIR = os.path.dirname(os.path.abspath(__file__))
DATA_DIR = os.environ.get("IW_DEMO_DATA", "/tmp/iw-demo")


class DemoHandler(SimpleHTTPRequestHandler):
    server_version: str = "IWDemo/1.0"

    def translate_path(self, path: str) -> str:
        raw = path.split("?", 1)[0].split("#", 1)[0]
        if raw.startswith("/data/"):
            base = DATA_DIR
            rel = raw[len("/data/"):]
        elif raw.startswith("/audio/"):
            base = os.path.join(DATA_DIR, "audio")
            rel = raw[len("/audio/"):]
        else:
            base = SITE_DIR
            rel = raw.lstrip("/")
        rel = posixpath.normpath(urllib.parse.unquote(rel))
        if rel in (".", "") or rel.startswith("..") or rel.startswith("/"):
            return os.path.join(base, "index.html") if rel in (".", "") else os.path.join(base, "__forbidden__")
        return os.path.join(base, rel)

    def guess_type(self, path: str | os.PathLike[str]) -> str:
        p = os.fspath(path)
        if p.startswith(os.path.join(DATA_DIR, "audio") + os.sep):
            return "audio/mpeg"
        if p.endswith(".js"):
            return "text/javascript; charset=utf-8"
        if p.endswith(".json"):
            return "application/json; charset=utf-8"
        return super().guess_type(path)

    def end_headers(self) -> None:
        self.send_header("Cache-Control", "no-store")
        super().end_headers()

    def log_message(self, format: str, *args: object) -> None:
        # Keep the service log compact for normal asset fetches.
        print("%s - %s" % (self.address_string(), format % args), flush=True)


class DemoServer(ThreadingHTTPServer):
    allow_reuse_address: bool = True
    daemon_threads: bool = True


def main() -> None:
    host = os.environ.get("IW_DEMO_HOST", "0.0.0.0")
    port = int(os.environ.get("IW_DEMO_PORT", "8081"))
    server = DemoServer((host, port), DemoHandler)
    print(f"Infinite Worship clustering demo: http://{host}:{port}/", flush=True)
    print(f"  site: {SITE_DIR}", flush=True)
    print(f"  data: {DATA_DIR}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
