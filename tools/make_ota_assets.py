#!/usr/bin/env python3
"""Builds the BLE OTA release assets from the raw app images.

Usage:
  make_ota_assets.py --version 2.24.0 --receiver receiver.bin --sender sender.bin --out DIR
  make_ota_assets.py --selftest

Writes receiver.bin.z, sender.bin.z (zlib, level 9, wbits 15) and ota-manifest.json to DIR.
Python 3 standard library only.
"""
import argparse
import hashlib
import json
import os
import sys
import tempfile
import zlib

ROLES = ("receiver", "sender")


def compress(raw):
    c = zlib.compressobj(9, zlib.DEFLATED, 15)
    return c.compress(raw) + c.flush()


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def build(version, images, out_dir):
    """images: role -> path of the raw image. Returns the manifest dict."""
    os.makedirs(out_dir, exist_ok=True)
    manifest = {"version": version}
    for role in ROLES:
        with open(images[role], "rb") as f:
            raw = f.read()
        if not raw:
            raise SystemExit("%s image is empty" % role)
        z = compress(raw)
        name = role + ".bin.z"
        with open(os.path.join(out_dir, name), "wb") as f:
            f.write(z)
        manifest[role] = {
            "file": name,
            "wireSize": len(z),
            "imageSize": len(raw),
            "sha256": sha256(raw),
            "zsha256": sha256(z),
        }
    with open(os.path.join(out_dir, "ota-manifest.json"), "w") as f:
        f.write(json.dumps(manifest, separators=(",", ":")) + "\n")
    return manifest


def selftest():
    # Semi-compressible synthetic images of different sizes and content.
    imgs = {}
    for i, role in enumerate(ROLES):
        seed = bytes(range(256)) * 64
        body = b"".join(hashlib.sha256(b"%s%d" % (role.encode(), n)).digest() for n in range(900 + 100 * i))
        imgs[role] = seed + body + seed[: 1000 + i]
    with tempfile.TemporaryDirectory() as tmp:
        src = os.path.join(tmp, "in")
        out = os.path.join(tmp, "out")
        os.makedirs(src)
        paths = {}
        for role in ROLES:
            paths[role] = os.path.join(src, role + ".bin")
            with open(paths[role], "wb") as f:
                f.write(imgs[role])
        m = build("9.8.7", paths, out)
        with open(os.path.join(out, "ota-manifest.json")) as f:
            text = f.read()
        assert json.loads(text) == m
        assert text.startswith('{"version":"9.8.7","receiver":{"file":"receiver.bin.z","wireSize":'), text
        assert list(m["receiver"]) == ["file", "wireSize", "imageSize", "sha256", "zsha256"]
        assert m["receiver"]["sha256"] != m["sender"]["sha256"]
        for role in ROLES:
            e = m[role]
            with open(os.path.join(out, e["file"]), "rb") as f:
                z = f.read()
            assert e["file"] == role + ".bin.z"
            assert len(z) == e["wireSize"] < e["imageSize"]
            assert sha256(z) == e["zsha256"]
            assert z[0] == 0x78 and z[1] == 0xDA, "zlib header for level 9, 32 KB window"
            d = zlib.decompressobj(15)
            raw = d.decompress(z) + d.flush()
            assert d.eof and not d.unused_data
            assert len(raw) == e["imageSize"] and raw == imgs[role]
            assert sha256(raw) == e["sha256"]
    print("selftest ok")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--version")
    ap.add_argument("--receiver")
    ap.add_argument("--sender")
    ap.add_argument("--out")
    a = ap.parse_args()
    if a.selftest:
        selftest()
        return 0
    if not (a.version and a.receiver and a.sender and a.out):
        ap.error("--version, --receiver, --sender and --out are required")
    m = build(a.version, {"receiver": a.receiver, "sender": a.sender}, a.out)
    for role in ROLES:
        e = m[role]
        print("%s: %d -> %d bytes (%.1f %%)" % (e["file"], e["imageSize"], e["wireSize"], 100.0 * e["wireSize"] / e["imageSize"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
