#!/usr/bin/env python3
"""Receives dash cam clips over HTTP in resumable chunks.

Speaks plain HTTP and is meant to sit behind a TLS-terminating reverse proxy.
Standard library only.

  GET  /healthz                 liveness, no auth
  GET  /clips                   JSON list of stored clips
  HEAD /clips/<kind>/<name>     200 + Upload-Length when complete, else 404;
                                Upload-Offset says how many bytes are held
  PUT  /clips/<kind>/<name>     one chunk; Upload-Offset and Upload-Length headers.
                                204 while incomplete, 201 on the last chunk,
                                409 + Upload-Offset when the offset is wrong
  POST /promote/<name>          move an already uploaded loop clip to locked

kind is "loop" or "locked". Everything but /healthz needs "Authorization: Bearer <token>".
"""
import hmac
import json
import os
import re
import shutil
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,120}\.mp4$")
CLIP_PATH = re.compile(r"^/clips/(loop|locked)/([^/]+)$")
PROMOTE_PATH = re.compile(r"^/promote/([^/]+)$")
MIN_FREE_BYTES = 256 << 20
# A rejected chunk is read and dropped so the client sees the reply, up to this size.
MAX_DRAIN_BYTES = 64 << 20
MIN_TOKEN_CHARS = 16


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "dashcam"
    # Drops connections that stall mid-chunk.
    timeout = 120

    def do_GET(self):
        path = self._path()
        if path == "/healthz":
            return self._reply(200, body=b"ok\n")
        if not self._authed():
            return self._reply(401)
        if path == "/clips":
            body = json.dumps({kind: self.server.list_clips(kind) for kind in ("loop", "locked")}).encode()
            return self._reply(200, {"Content-Type": "application/json"}, body)
        self._reply(404)

    def do_HEAD(self):
        m = CLIP_PATH.match(self._path())
        if not self._authed():
            return self._reply(401)
        if not m or not NAME.match(m.group(2)):
            return self._reply(404)
        kind, name = m.groups()
        with self.server.lock_for(name):
            final = self.server.final_path(kind, name)
            if os.path.isfile(final):
                size = os.path.getsize(final)
                return self._reply(200, {"Upload-Length": size, "Upload-Offset": size})
            self._reply(404, {"Upload-Offset": size_of(self.server.part_path(kind, name))})

    def do_POST(self):
        self._drain()
        m = PROMOTE_PATH.match(self._path())
        if not self._authed():
            return self._reply(401)
        if not m or not NAME.match(m.group(1)):
            return self._reply(404)
        name = m.group(1)
        with self.server.lock_for(name):
            locked = self.server.final_path("locked", name)
            loop = self.server.final_path("loop", name)
            if not os.path.isfile(locked):
                if not os.path.isfile(loop):
                    return self._reply(404)
                os.replace(loop, locked)
        self._reply(200)

    def do_PUT(self):
        try:
            length = int(self.headers.get("Content-Length", ""))
            offset = int(self.headers.get("Upload-Offset", ""))
            total = int(self.headers.get("Upload-Length", ""))
        except ValueError:
            return self._reject(400)
        m = CLIP_PATH.match(self._path())
        if not self._authed():
            return self._reject(401)
        if not m or not NAME.match(m.group(2)):
            return self._reject(404)
        if length <= 0 or offset < 0 or offset + length > total:
            return self._reject(400)
        if shutil.disk_usage(self.server.data).free < length + MIN_FREE_BYTES:
            return self._reject(507)
        kind, name = m.groups()
        with self.server.lock_for(name):
            part = self.server.part_path(kind, name)
            # Offset 0 always starts the clip over, which is how a client replaces a clip.
            if offset != 0 and offset != size_of(part):
                return self._reject(409, {"Upload-Offset": size_of(part)})
            received = 0
            with open(part, "wb" if offset == 0 else "ab") as f:
                while received < length:
                    data = self.rfile.read(min(1 << 16, length - received))
                    if not data:
                        break
                    f.write(data)
                    received += len(data)
                f.flush()
                os.fsync(f.fileno())
            if received < length:
                # The client went away; what arrived stays in the part file for a resume.
                self.close_connection = True
                return
            if offset + length < total:
                return self._reply(204, {"Upload-Offset": offset + length})
            os.replace(part, self.server.final_path(kind, name))
        self.server.prune_loop()
        self._reply(201, {"Upload-Offset": total})

    def _path(self):
        return self.path.split("?", 1)[0]

    def _authed(self):
        given = self.headers.get("Authorization", "").encode()
        return hmac.compare_digest(given, b"Bearer " + self.server.token.encode())

    def _drain(self):
        try:
            left = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            left = -1
        if left < 0 or left > MAX_DRAIN_BYTES:
            self.close_connection = True
            return
        while left > 0:
            data = self.rfile.read(min(1 << 16, left))
            if not data:
                self.close_connection = True
                return
            left -= len(data)

    def _reject(self, code, headers=None):
        self._drain()
        self._reply(code, headers)

    def _reply(self, code, headers=None, body=b""):
        self.send_response(code)
        for key, value in (headers or {}).items():
            self.send_header(key, str(value))
        self.send_header("Content-Length", str(len(body)))
        if self.close_connection:
            self.send_header("Connection", "close")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)


class ClipServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, data, token, loop_quota_bytes=0):
        self.data = data
        self.token = token
        self.loop_quota_bytes = loop_quota_bytes
        self._locks = {}
        self._locks_guard = threading.Lock()
        for kind in ("loop", "locked"):
            os.makedirs(os.path.join(data, kind), exist_ok=True)
            os.makedirs(os.path.join(data, ".partial", kind), exist_ok=True)
        super().__init__(address, Handler)

    def lock_for(self, name):
        with self._locks_guard:
            return self._locks.setdefault(name, threading.Lock())

    def final_path(self, kind, name):
        return os.path.join(self.data, kind, name)

    def part_path(self, kind, name):
        return os.path.join(self.data, ".partial", kind, name + ".part")

    def list_clips(self, kind):
        with os.scandir(os.path.join(self.data, kind)) as entries:
            clips = [{"name": e.name, "size": e.stat().st_size} for e in entries if e.is_file()]
        return sorted(clips, key=lambda c: capture_key(c["name"]))

    def prune_loop(self):
        """Deletes the oldest loop clips while they exceed the quota. Locked clips are kept."""
        if self.loop_quota_bytes <= 0:
            return
        with self._locks_guard:
            clips = self.list_clips("loop")
            total = sum(c["size"] for c in clips)
            for clip in clips:
                if total <= self.loop_quota_bytes:
                    break
                try:
                    os.remove(self.final_path("loop", clip["name"]))
                    total -= clip["size"]
                except OSError:
                    pass


def capture_key(name):
    """Clips are named ROLE_yyyyMMdd_HHmmss.mp4, so the part after the role sorts by capture time."""
    return name.split("_", 1)[-1]


def size_of(path):
    try:
        return os.path.getsize(path)
    except OSError:
        return 0


def main():
    token = os.environ.get("DASHCAM_TOKEN", "")
    if len(token) < MIN_TOKEN_CHARS:
        sys.exit(f"DASHCAM_TOKEN must be set to at least {MIN_TOKEN_CHARS} characters")
    data = os.environ.get("DASHCAM_DATA", "/data")
    port = int(os.environ.get("DASHCAM_PORT", "8080"))
    quota = int(float(os.environ.get("DASHCAM_LOOP_QUOTA_GB", "0")) * (1 << 30))
    server = ClipServer(("0.0.0.0", port), data, token, quota)
    print(f"dashcam server on :{port}, data in {data}, loop quota {quota or 'none'}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
