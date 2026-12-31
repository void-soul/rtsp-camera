"""Collect one take from LAN cameras without changing their recordings."""

import argparse
from contextlib import contextmanager
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
import time
import uuid


class Pending(Exception):
    """The camera may be ready on a later poll."""


def lan_address(value):
    ip = ipaddress.IPv4Address(value)
    if not any(ip in ipaddress.IPv4Network(net) for net in
               ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16")):
        raise ValueError("Expected a private or link-local IPv4 address")
    return str(ip)


def safe_id(value):
    if (not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,40}", value)
            or re.fullmatch(r"CON|PRN|AUX|NUL|COM\d|LPT\d", value, re.I)):
        raise ValueError("Unsafe takeID or cameraID")
    return value


@contextmanager
def get(ip, path, offset=0):
    # HTTPConnection goes directly to a numeric address, ignoring proxy settings and redirects.
    conn = http.client.HTTPConnection(lan_address(ip), 9124, timeout=30)
    try:
        try:
            conn.request("GET", path, headers={"Range": f"bytes={offset}-"} if offset else {})
            response = conn.getresponse()
        except OSError as error:
            raise Pending(f"Cannot reach {ip} ({error})") from error
        with response:
            if response.status == 503:
                raise Pending("Camera busy")
            if response.status != (206 if offset else 200):
                raise ValueError(f"{path} returned HTTP {response.status}")
            yield response
    finally:
        conn.close()


def read_json(ip, path):
    with get(ip, path) as response:
        limit = 4 * 1024 * 1024
        data = response.read(limit + 1)
        if len(data) > limit:
            raise ValueError("Camera reply too large")
        if response.getheader("Content-Length") != str(len(data)):
            raise Pending("Incomplete camera reply")
        result = json.loads(data)
        if not isinstance(result, dict):
            raise ValueError("Expected a JSON object")
        return result


def list_parts(ip, take, identities):
    status = read_json(ip, "/v1/recording")
    camera = safe_id(status.get("cameraID"))
    if identities.setdefault(ip, camera) != camera:
        raise ValueError("Camera identity changed")
    if len(set(c.lower() for c in identities.values())) != len(identities):
        raise ValueError("Duplicate cameraID")
    flags = [status.get(key) for key in ("recording", "starting", "stopping")]
    if not all(isinstance(flag, bool) for flag in flags):
        raise ValueError("Missing recording state")
    if any(flags):
        raise Pending("Recording in progress")

    catalog = read_json(ip, "/v1/files")
    if catalog.get("cameraID") != camera or not isinstance(catalog.get("files"), list):
        raise ValueError("Unexpected file catalog")
    parts = []
    ids = set()
    for entry in catalog["files"]:
        if not isinstance(entry, dict):
            raise ValueError("Invalid file entry")
        if entry.get("takeID") != take:
            continue
        file_id = entry.get("id")
        if (not isinstance(file_id, str) or str(uuid.UUID(file_id)) != file_id.lower()
                or file_id.lower() in ids):
            raise ValueError("Invalid or duplicate file ID")
        ids.add(file_id.lower())
        for key, minimum in (("part", 1), ("bytes", 1), ("durationMs", 0)):
            if type(entry.get(key)) is not int or entry[key] < minimum:
                raise ValueError(f"Invalid {key}")
        digest = entry.get("sha256")
        if digest == "":
            raise Pending("Waiting for SHA256")
        if not isinstance(digest, str) or not re.fullmatch("[0-9a-f]{64}", digest):
            raise ValueError("Invalid SHA256")
        item = {key: entry[key] for key in ("id", "part", "bytes", "durationMs", "sha256")}
        item["path"] = f"{camera}/{item['part']:04d}.mp4"
        parts.append(item)
    if not parts:
        raise Pending("Take not found")
    parts.sort(key=lambda item: item["part"])
    if any(item["part"] != n for n, item in enumerate(parts, 1)):
        raise ValueError("Missing or duplicate part number")
    expected = status.get("part", 0)
    if type(expected) is not int or expected < 0:
        raise ValueError("Invalid part count")
    if status.get("takeID") == take and expected > len(parts):
        raise Pending("Waiting for the final part")
    return camera, parts


def checked(path, directory=False):
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None
    if (getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
            or not (stat.S_ISDIR(info.st_mode) if directory else stat.S_ISREG(info.st_mode))):
        raise ValueError(f"Unsafe path {path}")
    return info


def publish(temp, target):
    # Both operations fail if another collector has already published the target.
    if os.name == "nt":
        os.rename(temp, target)
    else:
        os.link(temp, target)
        temp.unlink()


def download(ip, root, item):
    target = root / item["path"]
    size, digest = item["bytes"], item["sha256"]
    temp = target.with_suffix(f".{digest}.part")
    existing = checked(target)
    source = target if existing else temp
    info = existing or checked(temp)
    offset = info.st_size if info else 0
    if existing and offset != size:
        raise ValueError(f"Conflicting file {target}")
    if not existing and info and (info.st_nlink != 1 or offset > size):
        raise ValueError(f"Unsafe partial file {temp}")
    if offset < size:
        with get(ip, "/v1/files/" + item["id"], offset) as response:
            if (response.getheader("Content-Length") != str(size - offset)
                    or response.getheader("Transfer-Encoding") is not None
                    or (offset and response.getheader("Content-Range") != f"bytes {offset}-{size-1}/{size}")):
                raise ValueError("Unexpected response length or range")
            with temp.open("ab" if info else "xb") as output:
                while offset < size:
                    chunk = response.read(min(size - offset, 1024 * 1024))
                    if not chunk:
                        raise Pending("Download interrupted")
                    output.write(chunk)
                    offset += len(chunk)
    sha = hashlib.sha256()
    with source.open("rb") as saved:
        for chunk in iter(lambda: saved.read(1024 * 1024), b""):
            sha.update(chunk)
    if sha.hexdigest() != digest:
        if not existing:
            publish(temp, temp.with_suffix(f".{uuid.uuid4()}.bad"))
        raise ValueError(f"SHA256 mismatch for {source}")
    if not existing:
        publish(temp, target)


def collect(addresses, take, out, watch=False, interval=3):
    pending = list(map(lan_address, addresses))
    if not pending or len(pending) != len(set(pending)) or interval <= 0:
        raise ValueError("Use distinct cameras and a positive poll interval")
    root = Path(out) / safe_id(take)
    root.parent.mkdir(parents=True, exist_ok=True)
    checked(root.parent, directory=True)
    root.mkdir(exist_ok=True)
    checked(root, directory=True)
    identities, completed = {}, {}
    while pending:
        for ip in pending.copy():
            try:
                camera, parts = list_parts(ip, take, identities)
                folder = root / camera
                folder.mkdir(exist_ok=True)
                checked(folder, directory=True)
                for item in parts:
                    download(ip, root, item)
                completed[camera] = parts
                pending.remove(ip)
            except (Pending, ConnectionError, TimeoutError, http.client.HTTPException) as error:
                if not watch:
                    raise
                print(f"{ip} {error}", file=sys.stderr, flush=True)
        if pending:
            time.sleep(interval)

    manifest = root / "session.json"
    session = {"takeID": take, "cameras": completed}
    data = (json.dumps(session, sort_keys=True, indent=2) + "\n").encode()
    if checked(manifest):
        if manifest.read_bytes() != data:
            raise ValueError(f"Conflicting manifest {manifest}")
    else:
        with tempfile.NamedTemporaryFile(dir=root, delete=False) as temp:
            temp.write(data)
        publish(Path(temp.name), manifest)
    return manifest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cameras", nargs="+", type=lan_address, metavar="IP")
    parser.add_argument("--take", required=True, type=safe_id, help="takeID to collect")
    parser.add_argument("--out", default="recordings", help="output directory")
    parser.add_argument("--watch", action="store_true", help="poll until every camera is ready")
    parser.add_argument("--interval", type=int, default=3, help="seconds between polls")
    args = parser.parse_args()
    try:
        print(collect(args.cameras, args.take, args.out, args.watch, args.interval))
    except (Pending, ValueError, OSError, http.client.HTTPException) as error:
        parser.exit(1, f"{error}\n")
