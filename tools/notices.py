#!/usr/bin/env python3
"""Rebuild the packaged notices from a release build and the local Go module cache."""

import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import textwrap
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ENGINE = ROOT / "engine"
ASSETS = ROOT / "app/src/main/assets"
METADATA = ROOT / "app/build/outputs/sdk-dependencies/release/sdkDependencies.txt"
TARGETS = {"arm64-v8a": "arm64", "x86_64": "amd64"}


def android_modules(metadata):
    entries = re.findall(r'groupId: "([^"]+)"\s+artifactId: "([^"]+)"\s+version: "([^"]+)"',
                         metadata.read_text(encoding="utf-8"))
    if not entries:
        raise ValueError("Missing release dependencies")
    for group, artifact, _ in entries:
        if not group.startswith("androidx.") and group not in {
            "com.google.guava", "org.jetbrains", "org.jetbrains.kotlin", "org.jetbrains.kotlinx", "org.jspecify"
        }:
            raise ValueError(f"Review the license for {group}:{artifact}")
    return "\n".join(":".join(row) for row in sorted(set(entries)))


def go(*args, **env):
    return subprocess.check_output(
        ["go", *args], cwd=ENGINE, text=True,
        env=dict(os.environ, GOPROXY="off", GOTOOLCHAIN="local", **env),
    ).strip()


def native_modules():
    modules = {}
    by_abi = {abi: set() for abi in TARGETS}
    tags = (ENGINE / "tags").read_text(encoding="utf-8").strip()
    template = "{{if .Module}}{{.Module.Path}}|{{.Module.Version}}|{{.Module.Dir}}|{{.Dir}}{{end}}"
    for abi, arch in TARGETS.items():
        packages = go("list", "-buildvcs=false", "-mod=readonly", "-tags", tags, "-deps",
                      "-f", template, ".", GOOS="android", GOARCH=arch, CGO_ENABLED="1")
        for entry in packages.splitlines():
            name, version, root, folder = entry.split("|")
            if name == "lunanet":
                continue
            if not version or not root:
                raise ValueError(f"Missing module source for {name}")
            by_abi[abi].add((name, version))
            modules.setdefault((name, version, Path(root)), set()).add(Path(folder))
    return sorted(modules.items()), by_abi


def comment(path, start, end):
    content = path.read_text(encoding="utf-8")
    body = content[content.index(start):]
    body = body[:body.index(end) + len(end)]
    return textwrap.dedent(re.sub(r"^// ?", "", body, flags=re.MULTILINE)).strip()


def native_notices(modules):
    inventory = []
    texts = {}
    goroot = Path(go("env", "GOROOT"))
    go_license = goroot if (goroot / "LICENSE").is_file() else Path("/usr/share/licenses/golang")

    def include(label, text):
        texts.setdefault(text.strip(), set()).add(label)

    def add_file(path, label):
        include(label, path.read_text(encoding="utf-8"))

    for name in ("LICENSE", "PATENTS"):
        add_file(go_license / name, f"Go runtime and standard library / {name}")
    for source in ("sqrt", "exp"):
        path = goroot / f"src/math/{source}.go"
        include(f"Go math / {source}.go", comment(path, "// Copyright (C)", "is preserved."))
    include("Go math / atan.go", comment(goroot / "src/math/atan.go", "// Cephes Math Library", "guarantee."))
    include("Go runtime / memmove_amd64.s", comment(goroot / "src/runtime/memmove_amd64.s",
            "//         Copyright © 1994-1999 Lucent", "// THE SOFTWARE."))
    fips = goroot / "src/crypto/internal/fips140"
    include("Go / edwards25519/scalar.go", comment(fips / "edwards25519/scalar.go",
            "//     Copyright (c) 2015-2020 The fiat-crypto Authors", "OF SUCH DAMAGE."))
    include("Go / nistec/p256_ordinv.go", comment(fips / "nistec/p256_ordinv.go",
            "//\t Copyright (c) 2015-2020 the fiat-crypto authors", "OF SUCH DAMAGE."))
    include("Unicode data / Go and golang.org/x packages",
            "Unicode License v3. See assets/licenses/Unicode-3.0.txt.\nhttps://www.unicode.org/license.txt")

    apache = None
    apache_users = []
    for (name, version, root), packages in modules:
        inventory.append(f"{name}@{version}")
        folders = {root}
        for package in packages:
            folders.add(package)
            folders.update(folder for folder in package.parents if root in folder.parents)
        if name in ("github.com/tailscale/wireguard-go", "golang.zx2c4.com/wireguard"):
            header = (root / "device/device.go").read_text(encoding="utf-8")
            include(f"{name} / device/device.go", re.search(r"Copyright .*WireGuard LLC.*", header).group())
        if name == "filippo.io/edwards25519":
            include(f"{name} / scalar.go", comment(root / "scalar.go",
                    "//     Copyright (c) 2015-2020 The fiat-crypto Authors", "OF SUCH DAMAGE."))
        if name == "golang.org/x/net" and root / "publicsuffix" in packages:
            table = (root / "publicsuffix/table.go").read_text(encoding="utf-8")
            revision = re.search(r"public_suffix_list\.dat, git revision ([0-9a-f]{40})\b", table)
            if not revision:
                raise ValueError("Missing Public Suffix List source revision")
            include("Public Suffix List / golang.org/x/net/publicsuffix",
                    "Go embeds lookup tables generated from the list. The source list is\n"
                    "available under the Mozilla Public License 2.0. See assets/licenses/MPL-2.0.txt.\n"
                    f"https://github.com/publicsuffix/list/blob/{revision[1]}/public_suffix_list.dat")

        found = False
        for folder in sorted(folders):
            for path in sorted(folder.iterdir()):
                if not path.is_file() or not re.fullmatch(
                    r"(LICENSE|COPYING|NOTICE|PATENTS)(\.(md|txt))?", path.name, re.IGNORECASE
                ):
                    continue
                found |= path.parent == root and path.stem.upper() in ("LICENSE", "COPYING")
                label = f"{name} / {path.relative_to(root)}"
                text = path.read_text(encoding="utf-8").strip()
                if name == "github.com/klauspost/compress" and path == root / "LICENSE":
                    # The remainder covers subdirectories. Include their local licenses for imported packages.
                    text = text.split("------------------", 1)[0].strip()
                if text.startswith("Apache License") and "Version 2.0, January 2004" in text[:100]:
                    primary, _, tail = text.partition("------------------")
                    if name == "github.com/google/btree":
                        apache = primary.strip()
                    apache_users.append(label)
                    if tail.strip():
                        include(label + " (additional terms)", tail)
                else:
                    include(label, text)
        if not found:
            raise ValueError(f"No module license for {name}")
    if not apache:
        raise ValueError("The shared Apache license text is missing")
    parts = ["GO MODULES", "\n".join(inventory), "APACHE LICENSE 2.0",
             "Android components listed above and\n" + "\n".join(apache_users), apache]
    for text, labels in texts.items():
        parts.extend(["\n".join(sorted(labels)), text])
    return "\n\n".join(parts)


def check_apk(apk, assets, catalog, by_abi):
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as temp:
        for path, expected in assets.items():
            member = path.relative_to(ASSETS.parent)
            # Android expands gzip assets and removes their .gz extension.
            if member.suffix == ".gz":
                member = member.with_suffix("")
                expected = gzip.decompress(expected)
            try:
                actual = archive.read(member.as_posix())
            except KeyError:
                raise SystemExit(f"Missing from {apk.name}: {member}") from None
            if actual != expected:
                raise SystemExit(f"Out of date in {apk.name}: {member}")
        binary = Path(temp) / "liblunanet.so"
        for abi, expected_modules in by_abi.items():
            data = archive.read(f"lib/{abi}/liblunanet.so")
            if catalog not in data:
                raise SystemExit(f"Missing offline domain directory for {abi}")
            binary.write_bytes(data)
            info = json.loads(go("version", "-m", "-json", str(binary)))
            settings = {item["Key"]: item["Value"] for item in info["Settings"]}
            if settings.get("GOOS") != "android" or settings.get("GOARCH") != TARGETS[abi]:
                raise SystemExit(f"Unexpected Go build target for {abi}")
            packaged = {(dep["Path"], dep["Version"]) for dep in info["Deps"]}
            if packaged != expected_modules:
                raise SystemExit(f"Go modules differ for {abi}: {sorted(packaged ^ expected_modules)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, default=METADATA, help="AGP release sdkDependencies.txt")
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--apk", type=Path, help="Also check this APK's notices, offline data and Go dependencies")
    args = parser.parse_args()
    if args.apk and not args.check:
        parser.error("--apk requires --check")
    assets = {}
    for kind, digest in {
        "asn": "40a9148609ed5ac359333ef25ded3c15d96ec81f5a54379e2b656c35f56fb83f",
        "country": "377db6bea7629904eace4bfc84291d1bf9008bc05c71a1b24af2ffa37b10c521",
    }.items():
        asset = ASSETS / "ip" / f"{kind}-2026-12.mmdb.gz"
        assets[asset] = asset.read_bytes()
        if hashlib.sha256(assets[asset]).hexdigest() != digest:
            raise SystemExit(f"Unexpected DB-IP asset: {asset.name}")
    world = ASSETS / "world.bin"
    assets[world] = world.read_bytes()
    if hashlib.sha256(assets[world]).hexdigest() != "ed9f821b83291914398a8020d3e18a36e345651e20807c9301e36083a29bcc15":
        raise SystemExit("Unexpected offline map")
    for name, digest in {
        "companiesdb.txt": "187442db4df3afd21f2f0525739fd4beac28a62daaba3ee8d3533f60e7c33ec7",
        "MPL-2.0.txt": "3f3d9e0024b1921b067d6f7f88deb4a60cbe7a78e76c64e3f1d7fc3b779b9d04",
        "Unicode-3.0.txt": "e7a93b009565cfce55919a381437ac4db883e9da2126fa28b91d12732bc53d96",
    }.items():
        terms = ASSETS / "licenses" / name
        assets[terms] = terms.read_bytes()
        if hashlib.sha256(assets[terms]).hexdigest() != digest:
            raise SystemExit(f"Unexpected license: {name}")
    catalog = (ENGINE / "domain_catalog.tsv").read_bytes()
    if hashlib.sha256(catalog).hexdigest() != "383962a8126bd543419dd7dbfe629945d57d261571ca29d50dc20fa5fd542b0b":
        raise SystemExit("Unexpected CompaniesDB index")
    android = android_modules(args.sdk)
    with tempfile.TemporaryDirectory() as cache:
        os.environ["GOCACHE"] = cache
        modules, by_abi = native_modules()
        native = native_notices(modules)
    notices = f"""Luna Net — third-party licenses and notices

Luna Net is licensed under the GNU General Public License, version 3 only.
The APK includes assets/licenses/luna-license.txt. Dependencies retain their
own terms. The Android inventory includes release platform metadata. The Go
inventory covers packages selected for the two Android architectures.
Optimization and linking may remove unused code.

OFFLINE IP DATABASES

IP geolocation and network data by DB-IP.com (https://db-ip.com/).
DB-IP Country Lite and ASN Lite, December 2026. Original files unchanged.
Creative Commons Attribution 4.0 International (CC BY 4.0)
https://creativecommons.org/licenses/by/4.0/
https://download.db-ip.com/free/dbip-country-lite-2026-12.mmdb.gz
https://download.db-ip.com/free/dbip-asn-lite-2026-12.mmdb.gz

OFFLINE WORLD MAP

Made with Natural Earth (https://www.naturalearthdata.com/). Public domain.
The 1:10m Admin 0 map units, version 5.1.2, were simplified for Luna Net
by tools/traffic_map.py.
https://github.com/nvkelso/natural-earth-vector/tree/v5.1.2

OFFLINE DOMAIN DIRECTORY

AdGuard CompaniesDB, December 21, 2026. Includes data from WhoTracks.Me.
https://github.com/AdguardTeam/companiesdb/tree/72a4aef9f035fe9edf17b1dc310aa439a6f202f6
https://www.ghostery.com/whotracksme/
Luna Net combines the domain, service, category and company fields into a
tab-separated index, normalizes labels, omits unused fields and marks
links verified against the public WhoTracks.Me sitemap. Both the
source and adapted data use Creative Commons Attribution-ShareAlike 4.0
International (CC BY-SA 4.0). See assets/licenses/companiesdb.txt.
https://creativecommons.org/licenses/by-sa/4.0/

OPTIONAL DOWNLOADS

DB-IP Country, ASN and City Lite use CC BY 4.0 as above.
Luna Net also offers two optional datasets under CC BY-NC-SA 4.0.
Neither tracker dataset is included in the APK. Luna Net indexes
Ghostery's domain and organization fields and DuckDuckGo's domain
metrics for the regional samples you select.
Ghostery TrackerDB         https://github.com/ghostery/trackerdb
DuckDuckGo Tracker Radar   https://github.com/duckduckgo/tracker-radar
https://creativecommons.org/licenses/by-nc-sa/4.0/

MAC vendors is an optional download from the IEEE Registration Authority.
Luna Net indexes organization names and address prefixes from the MA-L,
MA-M, MA-S and IAB lists on the device. No IEEE lists ship in the APK.
https://standards.ieee.org/products-programs/regauth/

PORT REFERENCE

Selected TCP and UDP assignments from IANA's Service Name and Transport
Protocol Port Number Registry (CC0). Luna Net adds short descriptions
and marks common conventions separately.
https://www.iana.org/assignments/service-names-port-numbers
https://www.iana.org/help/licensing-terms
https://tailscale.com/docs/reference/faq/firewall-ports
https://www.wireguard.com/quickstart/

ANDROID COMPONENTS UNDER APACHE LICENSE 2.0

{android}

SOURCES

Google Maven       https://dl.google.com/dl/android/maven2/
Maven Central      https://repo.maven.apache.org/maven2/
Go toolchain       https://go.dev/dl/
Go modules         https://pkg.go.dev/ followed by module@version

{native}
"""
    for path, data in [
        (ASSETS / "licenses/luna-license.txt", (ROOT / "LICENSE").read_bytes()),
        (ASSETS / "third-party-notices.txt", notices.encode("utf-8")),
    ]:
        assets[path] = data
        if args.check:
            if not path.exists() or path.read_bytes() != data:
                raise SystemExit(f"Out of date: {path.relative_to(ROOT)}")
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
    if args.apk:
        check_apk(args.apk, assets, catalog, by_abi)


if __name__ == "__main__":
    main()
