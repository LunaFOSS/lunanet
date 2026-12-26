#!/usr/bin/env python3
"""Validate the optimized APK and its matching R8 output before signing."""

import hashlib
from pathlib import Path
import re
import struct
import sys
import zipfile


def check_mapping(path, dex):
    with path.open("rb") as mapping:
        # R8 hashes the mapping body following its pg_map_hash header.
        for line in mapping:
            if line.startswith(b"# pg_map_hash: SHA-256 "):
                declared = line.split()[-1]
                break
            if not line.startswith(b"# "):
                raise SystemExit("Missing R8 mapping hash")
        else:
            raise SystemExit("Missing R8 mapping hash")
        actual = hashlib.sha256(mapping.read()).hexdigest().encode()
    if actual != declared or b'"pg-map-id":"' + actual + b'"' not in dex:
        raise SystemExit("The R8 mapping does not match the APK")


def check_library(name, data):
    # The NDK page-size setting covers our Go engine. Check transitive JNI
    # libraries too, as ZIP alignment alone does not check ELF load segments.
    if data[:6] != b"\x7fELF\x02\x01":
        raise SystemExit(f"Expected a little-endian 64-bit library in {name}")
    headers = struct.unpack_from("<Q", data, 32)[0]
    size, count = struct.unpack_from("<HH", data, 54)
    loads = []
    for i in range(count):
        header = headers + i * size
        if struct.unpack_from("<I", data, header)[0] == 1:
            loads.append(struct.unpack_from("<Q", data, header + 48)[0])
    if not loads or min(loads) < 16384:
        raise SystemExit(f"Missing 16 KiB load segment alignment in {name}")


def check_package(apk, mapping):
    with zipfile.ZipFile(apk) as archive:
        files = archive.namelist()
        if len(set(files)) != len(files):
            raise SystemExit("Duplicate APK entries")
        for abi in ("arm64-v8a", "x86_64"):
            if f"lib/{abi}/liblunanet.so" not in files:
                raise SystemExit(f"Missing Luna Net engine for {abi}")
        check_mapping(mapping, archive.read("classes.dex"))
        for name in files:
            if name.endswith(".so"):
                check_library(name, archive.read(name))
            if re.fullmatch(r"classes[0-9]*\.dex", name):
                dex = archive.read(name)
                if any(marker in dex for marker in (b"Lorg/robolectric/", b"Landroidx/compose/ui/test/",
                                                       b"Lorg/junit/", b"lunanet.previews")):
                    raise SystemExit(f"Test code found in {name}")


if __name__ == "__main__":
    check_package(Path(sys.argv[1]), Path(sys.argv[2]))
