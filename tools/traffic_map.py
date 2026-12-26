#!/usr/bin/env python3
"""Build the offline map from Natural Earth 1:10m Admin 0 map units (public domain).

https://raw.githubusercontent.com/nvkelso/natural-earth-vector/v5.1.2/geojson/ne_10m_admin_0_map_units.geojson
"""

import argparse
import hashlib
import json
import math
import struct
from collections import Counter, defaultdict
from pathlib import Path

ASSET = Path(__file__).resolve().parents[1] / "app/src/main/assets/world.bin"
SHA256 = "57da82be755f4afccd8f3b14251bb2752f5df1395f47d2d86f817470c4a48862"


def project(lon, lat):
    # Kavrayskiy VII in hundredths of a degree on a 32000 × 18000 canvas.
    x = lon * math.sqrt(.75 - (lat / 120) ** 2)
    return round(16000 + x * 100), round(9000 - lat * 100)


def area(ring):
    return abs(sum(x * v - y * u for (x, y), (u, v) in zip(ring, ring[1:]))) / 2


def marker(label, rings):
    # Some archipelago labels sit over open water. Snap those to a visible island.
    x, y = label
    crossings = sum(1 for ring in rings for (a, b), (c, d) in zip(ring, ring[1:] + ring[:1])
                    if (b > y) != (d > y) and x < a + (c - a) * (y - b) / (d - b))
    if crossings % 2:
        return label
    return min((p for ring in rings for p in ring), key=lambda p: math.dist(p, label))


def simplify(points, first, last, output):
    # Douglas–Peucker with the same tie breaker in either direction along a border.
    x, y = points[first]
    dx, dy = points[last][0] - x, points[last][1] - y
    length = dx * dx + dy * dy
    farthest, split = 14 ** 2, None
    for i in range(first + 1, last):
        px, py = points[i][0] - x, points[i][1] - y
        t = min(length, max(0, px * dx + py * dy)) / (length or 1)
        distance = (px - t * dx) ** 2 + (py - t * dy) ** 2
        if distance > farthest or (distance == farthest and split is not None and points[i] > points[split]):
            farthest, split = distance, i
    if split is None:
        output.append(points[first])
    else:
        simplify(points, first, split, output)
        simplify(points, split, last, output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("geojson", type=Path)
    source = parser.parse_args().geojson.read_bytes()
    if hashlib.sha256(source).hexdigest() != SHA256:
        raise ValueError("Expected ne_10m_admin_0_map_units.geojson from Natural Earth v5.1.2")
    countries = defaultdict(list)
    counts = Counter()
    junctions = set()
    for feature in json.loads(source)["features"]:
        props = feature["properties"]
        code = "UM" if props["ADM0_A3"] == "UMI" else props["ISO_A2_EH"]
        if code in ("-99", "XD"):
            code = "--"  # Draw areas without an ISO code as unshaded land.
        label = project(props["LABEL_X"], props["LABEL_Y"])
        geometry = feature["geometry"]
        polygons = geometry["coordinates"]
        for polygon in polygons if geometry["type"] == "MultiPolygon" else [polygons]:
            for ring in polygon:
                points = [tuple(point) for point in ring]
                counts.update(points[:-1])
                junctions.add(points[0])
                countries[code].append((points, label))

    # Keep junctions where a shared border meets the coast or another country.
    for regions in countries.values():
        for points, _ in regions:
            for a, b in zip(points, points[1:]):
                if counts[a] != counts[b]:
                    junctions.add(a if counts[a] > counts[b] else b)

    data = bytearray(struct.pack(">H", len(countries)))
    for code, regions in sorted(countries.items()):
        rings = []
        largest = -1
        for points, label in regions:
            coords = [project(*p) for p in points]
            size = area(coords)
            if size > largest:
                largest, anchor, main_ring = size, label, coords[:-1]
            outline = []
            start = 0
            for end in range(1, len(points)):
                if points[end] in junctions:
                    simplify(coords, start, end, outline)
                    start = end
            if len(outline) >= 3:
                rings.append(outline)
        if not rings:
            rings.append(main_ring)
        data.extend(struct.pack(">2sHHfH", code.encode(), *marker(anchor, rings), largest, len(rings)))
        for ring in rings:
            data.extend(struct.pack(">H", len(ring)))
            for point in ring:
                data.extend(struct.pack(">HH", *point))
    ASSET.write_bytes(data)


if __name__ == "__main__":
    main()
