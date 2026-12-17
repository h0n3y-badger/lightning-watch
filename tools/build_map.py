#!/usr/bin/env python3
"""Build the app's offline map from Natural Earth (public domain).

Usage:
    python3 tools/build_map.py <natural-earth-geojson-dir>

The input directory holds the 1:10m GeoJSON files from
https://github.com/nvkelso/natural-earth-vector/tree/master/geojson
(ne_10m_admin_0_countries, ne_10m_admin_1_states_provinces_lines,
ne_10m_admin_2_counties, ne_10m_lakes, ne_10m_rivers_lake_centerlines,
ne_10m_roads, ne_10m_populated_places_simple).

Writes app/src/main/assets/map.bin (read by MapData.kt) and places.tsv, clipped
to North America and the Caribbean. Needs shapely.

map.bin: "LWM1", then sections until the end of the file. A section is one
layer at one level of detail: layer, first and last tile level it is for, and
its shapes. A shape is a number of rings or lines, each a point count and the
points, in Web Mercator scaled to 0..2^22. All numbers are varints; points are
zigzag differences from the point before, across the whole section.

Big shapes are cut into small pieces so the app only touches what is near the
tile it is drawing.
"""
import json
import math
import os
import sys

from shapely.geometry import box, shape
from shapely.ops import linemerge, unary_union

BBOX = box(-170, 14, -50, 72)
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets")

# Layer numbers are shared with MapData.kt.
LAND, LAKES, COAST, RIVERS, STATES, COUNTIES, ROADS_MINOR, ROADS_MAJOR = range(8)
NAMES = ["land", "lakes", "coast", "rivers", "states", "counties", "minor roads", "major roads"]

# (first tile level, last tile level, extra simplification in degrees, size of the pieces in degrees).
# A tile is 512 px and level n has 2^n of them around the world.
DETAIL = [(0, 4, 0.03, 20), (5, 6, 0.012, 8), (7, 20, 0, 2)]
UNITS = 1 << 22
POINTS_PER_LINE = 48


def load(src, name):
    with open(os.path.join(src, name + ".geojson"), encoding="utf-8") as f:
        return json.load(f)["features"]


def clip(features, tol, keep=lambda p: True):
    out = []
    for f in features:
        if f["geometry"] is None or not keep(f["properties"]):
            continue
        g = shape(f["geometry"])
        if not g.is_valid:
            g = g.buffer(0)
        if not g.intersects(BBOX):
            continue
        g = g.intersection(BBOX).simplify(tol, preserve_topology=True)
        if not g.is_empty:
            out.append(g)
    return out


def parts(g, kind):
    if g.geom_type == kind:
        return [g]
    return [p for x in getattr(g, "geoms", []) for p in parts(x, kind)]


def project(x, y):
    s = math.sin(math.radians(y))
    return (round((x + 180) / 360 * UNITS),
            round((0.5 - math.log((1 + s) / (1 - s)) / (4 * math.pi)) * UNITS))


def polygons(geoms, tol, cell):
    """Cut along a grid. Pieces overlap a little so no seams show between them."""
    merged = unary_union(geoms)
    if tol:
        merged = merged.simplify(tol, preserve_topology=True)
    small = (2 * tol) ** 2
    out = []
    for poly in parts(merged, "Polygon"):
        if poly.area < small:
            continue
        x0, y0, x1, y1 = poly.bounds
        for i in range(math.floor(x0 / cell), math.floor(x1 / cell) + 1):
            for j in range(math.floor(y0 / cell), math.floor(y1 / cell) + 1):
                e = cell * 0.004
                piece = poly.intersection(box(i * cell - e, j * cell - e, (i + 1) * cell + e, (j + 1) * cell + e))
                for p in parts(piece, "Polygon"):
                    out.append([list(p.exterior.coords)] + [list(r.coords) for r in p.interiors])
    return out


def lines(geoms, tol):
    merged = unary_union(geoms)  # also drops borders that two areas share
    if merged.geom_type != "LineString":
        merged = linemerge(merged)
    out = []
    for line in parts(merged, "LineString"):
        if tol:
            if line.length < 2 * tol:
                continue
            line = line.simplify(tol)
        c = list(line.coords)
        for i in range(0, len(c) - 1, POINTS_PER_LINE - 1):
            out.append([c[i:i + POINTS_PER_LINE]])
    return out


def varint(out, n):
    while n > 127:
        out.append(n & 127 | 128)
        n >>= 7
    out.append(n)


def section(out, layer, first, last, shapes):
    body, px, py, points, kept = bytearray(), 0, 0, 0, 0
    need = 4 if layer in (LAND, LAKES) else 2
    for rings in shapes:
        packed = []
        for ring in rings:
            pts = []
            for x, y, *_ in ring:
                p = project(x, y)
                if not pts or p != pts[-1]:
                    pts.append(p)
            if len(pts) >= need:
                packed.append(pts)
        if not packed:
            continue
        kept += 1
        varint(body, len(packed))
        for pts in packed:
            varint(body, len(pts))
            points += len(pts)
            for x, y in pts:
                for d in (x - px, y - py):
                    varint(body, d << 1 if d >= 0 else (-d << 1) - 1)
                px, py = x, y
    for n in (layer, first, last, kept):
        varint(out, n)
    out += body
    print(f"{NAMES[layer]:12s} levels {first:2d}-{last:2d} {kept:6d} shapes {points:7d} points {len(body) / 1024:6.0f} KB")


def main(src):
    countries = clip(load(src, "ne_10m_admin_0_countries"), 0.01)
    roads = load(src, "ne_10m_roads")

    def road(kind):
        return clip(roads, 0.005, lambda p: p.get("type") == kind and p.get("continent") == "North America")

    frame = BBOX.exterior.buffer(1e-6)
    layers = {
        LAND: countries,
        LAKES: clip(load(src, "ne_10m_lakes"), 0.005, lambda p: (p.get("scalerank") or 0) <= 8),
        COAST: [c.boundary.difference(frame) for c in countries],
        RIVERS: clip(load(src, "ne_10m_rivers_lake_centerlines"), 0.005, lambda p: (p.get("scalerank") or 0) <= 8),
        STATES: clip(load(src, "ne_10m_admin_1_states_provinces_lines"), 0.005,
                     lambda p: p.get("ADM0_A3") in ("USA", "CAN", "MEX")),
        COUNTIES: [c.boundary for c in clip(load(src, "ne_10m_admin_2_counties"), 0.004)],
        ROADS_MINOR: road("Secondary Highway"),
        ROADS_MAJOR: road("Major Highway"),
    }
    out = bytearray(b"LWM1")
    for first, last, tol, cell in DETAIL:
        for layer, geoms in layers.items():
            if layer == COUNTIES and last < 7 or layer in (ROADS_MINOR, ROADS_MAJOR) and last < 6:
                continue  # not drawn that far out
            section(out, layer, first, last,
                    polygons(geoms, tol, cell) if layer in (LAND, LAKES) else lines(geoms, tol))
    with open(os.path.join(OUT, "map.bin"), "wb") as f:
        f.write(out)
    print(f"map.bin {len(out) / 1024:.0f} KB")

    rows = []
    for f in load(src, "ne_10m_populated_places_simple"):
        p = f["properties"]
        if not BBOX.contains(shape(f["geometry"])):
            continue
        name = (p.get("nameascii") or p.get("name") or "").strip()
        if not name:
            continue
        # Last: the map zoom to label this place from (bigger towns earlier), then people.
        rows.append(f"{name}\t{p.get('adm1name') or ''}\t{p['latitude']:.4f}\t{p['longitude']:.4f}"
                    f"\t{int(p.get('min_zoom') or 6)}\t{max(0, int(p.get('pop_max') or 0))}")
    with open(os.path.join(OUT, "places.tsv"), "w", encoding="utf-8") as f:
        f.write("\n".join(rows) + "\n")
    print(f"places.tsv {len(rows)} rows")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(sys.argv[1])
