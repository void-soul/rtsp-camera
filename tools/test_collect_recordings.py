"""Offline collector tests using HTTPResponse over in-memory byte streams."""

import hashlib
import http.client
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import collect_recordings as cr


IP = "192.168.1.2"
OTHER = "169.254.5.6"
DATA = b"abcdefghi"
FILE = {"id": "d59c0643-209d-4c26-bc19-d78505414bf1", "part": 1, "takeID": "match-1",
        "name": "../untrusted.mp4", "bytes": len(DATA), "durationMs": 2000,
        "sha256": hashlib.sha256(DATA).hexdigest()}


def response(body, status=200, **headers):
    if isinstance(body, dict):
        body = json.dumps(body).encode()
    headers.setdefault("Content-Length", len(body))
    lines = "".join(f"{k}: {v}\r\n" for k, v in headers.items())
    sock = Mock()
    sock.makefile.return_value = io.BytesIO(f"HTTP/1.1 {status} OK\r\n{lines}\r\n".encode() + body)
    result = http.client.HTTPResponse(sock)
    result.begin()
    return result


def status(camera="CAM-A", **options):
    state = dict(cameraID=camera, takeID="match-1", recording=False, starting=False, stopping=False)
    return response({**state, **options})


def catalog(*files, camera="CAM-A"):
    return response({"cameraID": camera, "files": list(files)})


class CollectorTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.out = Path(directory.name)
        self.root = self.out / "match-1"
        self.target = self.root / "CAM-A" / "0001.mp4"
        self.replies = []
        connection = patch.object(http.client, "HTTPConnection")
        self.factory = connection.start()
        self.addCleanup(connection.stop)
        self.request = self.factory.return_value.request
        self.factory.return_value.getresponse.side_effect = lambda: self.replies.pop(0)

    def run_once(self, *replies, **options):
        self.replies.extend(replies)
        return cr.collect([IP], "match-1", self.out, **options)

    @patch.object(cr.time, "sleep")
    def test_watch_collects_ready_cameras_and_sorts_segments(self, sleep):
        second = dict(FILE, part=2, id="83DC5210-30AE-4959-918D-3FFBC57A424A")
        self.replies.extend([
            status(stopping=True),
            status("CAM-B"), catalog(FILE, camera="CAM-B"), response(DATA),
            status(), catalog(dict(FILE, sha256="")),
            status(part=2), catalog(FILE),
            status(), catalog(second, dict(FILE, takeID="other"), FILE), response(DATA), response(DATA),
        ])
        path = cr.collect([IP, OTHER], "match-1", self.out, watch=True)
        self.assertEqual(sleep.call_count, 3)
        self.assertEqual(path, self.root / "session.json")
        cameras = json.loads(path.read_bytes())["cameras"]
        self.assertEqual(list(cameras), ["CAM-A", "CAM-B"])
        self.assertEqual([p["path"] for p in cameras["CAM-A"]], ["CAM-A/0001.mp4", "CAM-A/0002.mp4"])
        self.assertEqual((self.root / "CAM-B/0001.mp4").read_bytes(), DATA)
        self.assertFalse((self.root / "untrusted.mp4").exists())
        self.assertTrue(all(call.args[0] == "GET" for call in self.request.call_args_list))
        self.assertTrue(all(call.args[1] == 9124 for call in self.factory.call_args_list))

    def interrupt(self):
        with self.assertRaises(cr.Pending):
            self.run_once(status(), catalog(FILE), response(DATA[:3], **{"Content-Length": len(DATA)}))
        self.assertFalse(self.target.exists())
        self.assertFalse((self.root / "session.json").exists())

    def test_resume_and_repeat(self):
        self.interrupt()
        self.run_once(status(), catalog(FILE), response(DATA[3:], 206, **{"Content-Range": "bytes 3-8/9"}))
        self.request.assert_called_with("GET", "/v1/files/" + FILE["id"], headers={"Range": "bytes=3-"})
        self.assertEqual(self.target.read_bytes(), DATA)
        calls = self.request.call_count
        self.run_once(status(), catalog(FILE))
        self.assertEqual(self.request.call_count, calls + 2)

    def test_incorrect_resume_headers_do_not_modify_partial(self):
        self.interrupt()
        for reply in (response(DATA), response(DATA[3:], 206, **{"Content-Range": "bytes 2-7/9"})):
            with self.assertRaises(ValueError):
                self.run_once(status(), catalog(FILE), reply)
            self.assertEqual(next(self.target.parent.glob("*.part")).read_bytes(), DATA[:3])

    def test_checksum_failure_can_retry_and_never_replaces_local_files(self):
        with self.assertRaisesRegex(ValueError, "SHA256"):
            self.run_once(status(), catalog(FILE), response(b"x" * len(DATA)))
        self.assertFalse(self.target.exists())
        manifest = self.run_once(status(), catalog(FILE), response(DATA))
        manifest.write_bytes(b"existing")
        with self.assertRaisesRegex(ValueError, "manifest"):
            self.run_once(status(), catalog(FILE))
        self.assertEqual(manifest.read_bytes(), b"existing")
        self.target.write_bytes(b"unrelated")
        with self.assertRaises(ValueError):
            self.run_once(status(), catalog(FILE))
        self.assertEqual(self.target.read_bytes(), b"unrelated")

    def test_no_remote_hosts_or_redirects(self):
        for ip in ("127.0.0.1", "localhost", "8.8.8.8", "10.0.0.1:123", "172.32.0.1", "::1"):
            with self.assertRaises(ValueError):
                cr.collect([IP, ip], "match-1", self.out)
        self.factory.assert_not_called()
        with self.assertRaises(ValueError):
            self.run_once(response(b"", 302, Location="http://example.com/"))
        self.assertEqual(self.request.call_count, 1)

    def test_unsafe_paths_and_ambiguous_files(self):
        for name in ("../outside", "NUL", "camera:stream", "A\\B"):
            with self.assertRaises(ValueError):
                self.run_once(status(name))
        for files in ([dict(FILE, id="../../evil")], [FILE, FILE], [dict(FILE, part=2)]):
            with self.assertRaises(ValueError):
                self.run_once(status(), catalog(*files))
        with self.assertRaises(ValueError):
            self.run_once(status(), catalog(FILE, camera="CAM-B"))
        self.assertEqual(list(self.root.iterdir()), [])


if __name__ == "__main__":
    unittest.main()
