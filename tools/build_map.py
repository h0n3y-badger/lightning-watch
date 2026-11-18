#!/usr/bin/env python3
"""Build the app's offline map layers from Natural Earth (public domain).

Usage:
    python3 tools/build_map.py <natural-earth-geojson-dir>

The input directory holds the 1:10m GeoJSON files from
https://github.com/nvkelso/natural-earth-vector/tree/master/geojson
(ne_10m_admin_0_countries, ne_10m_admin_1_states_provinces_lines,
ne_10m_admin_2_counties, ne_10m_lakes, ne_10m_rivers_lake_centerlines,
ne_10m_roads, ne_10m_populated_places_simple).

Writes app/src/main/assets/map/*.js (GeoJSON wrapped as NE[name]=...) and app/src/main/assets/places.tsv,
clipped to North America and the Caribbean and simplified for a phone.
Needs shapely.
"""
import json
import os
import sys

from shapely.geometry import box, mapping, shape

BBOX = box(-170, 14, -50, 72)
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets")


def load(src, name):
    with open(os.path.join(src, name + ".geojson"), encoding="utf-8") as f:
        return json.load(f)["features"]


def rnd(coords, nd=3):
    if isinstance(coords, (int, float)):
        return round(coords, nd)
    return [rnd(c, nd) for c in coords]


def clip(features, tol, keep=lambda p: True, props=lambda p: {}):
    out = []
    for f in features:
        p = f["properties"]
        if f["geometry"] is None or not keep(p):
            continue
        g = shape(f["geometry"])
        if not g.intersects(BBOX):
            continue
        g = g.intersection(BBOX).simplify(tol, preserve_topology=True)
        if g.is_empty:
            continue
        m = mapping(g)
        if m["type"] == "GeometryCollection":
            continue
        out.append({"type": "Feature", "properties": props(p),
                    "geometry": {"type": m["type"], "coordinates": rnd(m["coordinates"])}})
    return out


def write(name, feats):
    os.makedirs(os.path.join(OUT, "map"), exist_ok=True)
    # Wrapped as JS so map.html can load it with a <script> tag: the
    # WebView has file access off, which also blocks fetch() of assets.
    path = os.path.join(OUT, "map", name + ".js")
    with open(path, "w", encoding="utf-8") as f:
        f.write("NE[%s]=" % json.dumps(name))
        json.dump({"type": "FeatureCollection", "features": feats}, f, separators=(",", ":"))
        f.write(";\n")
    print(f"{name:10s} {len(feats):6d} features {os.path.getsize(path) / 1024:8.0f} KB")


def main(src):
    write("land", clip(load(src, "ne_10m_admin_0_countries"), 0.01))
    write("states", clip(load(src, "ne_10m_admin_1_states_provinces_lines"), 0.005,
                         keep=lambda p: p.get("ADM0_A3") in ("USA", "CAN", "MEX")))
    write("counties", clip(load(src, "ne_10m_admin_2_counties"), 0.004))
    write("lakes", clip(load(src, "ne_10m_lakes"), 0.005, keep=lambda p: (p.get("scalerank") or 0) <= 8))
    write("rivers", clip(load(src, "ne_10m_rivers_lake_centerlines"), 0.005,
                         keep=lambda p: (p.get("scalerank") or 0) <= 8))
    write("roads", clip(load(src, "ne_10m_roads"), 0.005,
                        keep=lambda p: p.get("type") in ("Major Highway", "Secondary Highway")
                        and (p.get("continent") == "North America"),
                        props=lambda p: {"m": 1 if p.get("type") == "Major Highway" else 0}))

    places = []
    rows = []
    for f in load(src, "ne_10m_populated_places_simple"):
        p = f["properties"]
        lon, lat = p["longitude"], p["latitude"]
        if not BBOX.contains(shape(f["geometry"])):
            continue
        name = (p.get("nameascii") or p.get("name") or "").strip()
        if not name:
            continue
        # r: minimum map zoom to label this place (bigger towns earlier)
        r = int(p.get("min_zoom") or 6)
        places.append({"type": "Feature", "properties": {"n": name, "r": r},
                       "geometry": {"type": "Point", "coordinates": [round(lon, 3), round(lat, 3)]}})
        rows.append(f"{name}\t{p.get('adm1name') or ''}\t{lat:.4f}\t{lon:.4f}")
    write("places", places)
    with open(os.path.join(OUT, "places.tsv"), "w", encoding="utf-8") as f:
        f.write("\n".join(rows) + "\n")
    print(f"places.tsv {len(rows)} rows")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(sys.argv[1])
