import http.client
import json
import os
import tempfile
import threading
import unittest

from dashcam_server import ClipServer

TOKEN = "test-token-0123456789"


class ClipServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.start()

    def start(self, quota=0):
        self.server = ClipServer(("127.0.0.1", 0), self.tmp.name, TOKEN, quota)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()

    def request(self, method, path, body=None, headers=None, token=TOKEN):
        conn = http.client.HTTPConnection("127.0.0.1", self.server.server_address[1], timeout=5)
        h = dict(headers or {})
        if token:
            h["Authorization"] = "Bearer " + token
        conn.request(method, path, body=body, headers=h)
        resp = conn.getresponse()
        data = resp.read()
        conn.close()
        return resp, data

    def put(self, path, data, offset, total, **kw):
        return self.request("PUT", path, data, {"Upload-Offset": str(offset), "Upload-Length": str(total)}, **kw)[0]

    def stored(self, kind, name):
        with open(os.path.join(self.tmp.name, kind, name), "rb") as f:
            return f.read()

    def test_health_needs_no_token(self):
        resp, data = self.request("GET", "/healthz", token=None)
        self.assertEqual(200, resp.status)
        self.assertEqual(b"ok\n", data)

    def test_everything_else_needs_the_token(self):
        self.assertEqual(401, self.request("GET", "/clips", token=None)[0].status)
        self.assertEqual(401, self.request("HEAD", "/clips/loop/REAR_1.mp4", token="wrong")[0].status)
        self.assertEqual(401, self.put("/clips/loop/REAR_1.mp4", b"abc", 0, 3, token="wrong").status)
        self.assertEqual(401, self.request("POST", "/promote/REAR_1.mp4", token=None)[0].status)
        self.assertEqual([], os.listdir(os.path.join(self.tmp.name, "loop")))

    def test_chunked_upload_completes_on_the_last_chunk(self):
        path = "/clips/loop/REAR_20260101_000000.mp4"
        first = self.put(path, b"hello ", 0, 11)
        self.assertEqual(204, first.status)
        self.assertEqual("6", first.getheader("Upload-Offset"))
        head = self.request("HEAD", path)[0]
        self.assertEqual(404, head.status)
        self.assertEqual("6", head.getheader("Upload-Offset"))
        self.assertEqual(201, self.put(path, b"world", 6, 11).status)
        self.assertEqual(b"hello world", self.stored("loop", "REAR_20260101_000000.mp4"))
        head = self.request("HEAD", path)[0]
        self.assertEqual(200, head.status)
        self.assertEqual("11", head.getheader("Upload-Length"))

    def test_wrong_offset_reports_what_is_held(self):
        path = "/clips/locked/REAR_20260101_000000.mp4"
        self.put(path, b"abc", 0, 10)
        resp = self.put(path, b"xyz", 7, 10)
        self.assertEqual(409, resp.status)
        self.assertEqual("3", resp.getheader("Upload-Offset"))

    def test_offset_zero_replaces_a_finished_clip(self):
        path = "/clips/loop/REAR_20260101_000000.mp4"
        self.put(path, b"old", 0, 3)
        self.assertEqual(201, self.put(path, b"newer", 0, 5).status)
        self.assertEqual(b"newer", self.stored("loop", "REAR_20260101_000000.mp4"))

    def test_bad_names_and_ranges_are_refused(self):
        self.assertEqual(404, self.put("/clips/loop/..%2Fescape.mp4", b"x", 0, 1).status)
        self.assertEqual(404, self.put("/clips/loop/.hidden.mp4", b"x", 0, 1).status)
        self.assertEqual(404, self.put("/clips/other/REAR_1.mp4", b"x", 0, 1).status)
        self.assertEqual(404, self.put("/clips/loop/REAR_1.txt", b"x", 0, 1).status)
        self.assertEqual(400, self.put("/clips/loop/REAR_1.mp4", b"toolong", 0, 3).status)
        self.assertEqual(400, self.request("PUT", "/clips/loop/REAR_1.mp4", b"x")[0].status)

    def test_promote_moves_a_loop_clip_to_locked(self):
        name = "REAR_20260101_000000.mp4"
        self.put("/clips/loop/" + name, b"clip", 0, 4)
        self.assertEqual(200, self.request("POST", "/promote/" + name)[0].status)
        self.assertEqual(b"clip", self.stored("locked", name))
        self.assertFalse(os.path.exists(os.path.join(self.tmp.name, "loop", name)))
        self.assertEqual(200, self.request("POST", "/promote/" + name)[0].status)
        self.assertEqual(404, self.request("POST", "/promote/REAR_missing.mp4")[0].status)

    def test_listing_is_in_capture_order(self):
        self.put("/clips/loop/REAR_20260101_000200.mp4", b"bb", 0, 2)
        self.put("/clips/loop/FRONT_20260101_000100.mp4", b"a", 0, 1)
        listing = json.loads(self.request("GET", "/clips")[1])
        self.assertEqual(["FRONT_20260101_000100.mp4", "REAR_20260101_000200.mp4"],
                         [c["name"] for c in listing["loop"]])
        self.assertEqual([], listing["locked"])

    def test_loop_quota_drops_the_oldest_and_spares_locked(self):
        self.tearDown_server_only()
        self.start(quota=10)
        self.put("/clips/locked/REAR_20260101_000000.mp4", b"x" * 8, 0, 8)
        self.put("/clips/loop/REAR_20260101_000100.mp4", b"x" * 6, 0, 6)
        self.put("/clips/loop/REAR_20260101_000200.mp4", b"x" * 6, 0, 6)
        listing = json.loads(self.request("GET", "/clips")[1])
        self.assertEqual(["REAR_20260101_000200.mp4"], [c["name"] for c in listing["loop"]])
        self.assertEqual(1, len(listing["locked"]))

    def tearDown_server_only(self):
        self.server.shutdown()
        self.server.server_close()


if __name__ == "__main__":
    unittest.main()
