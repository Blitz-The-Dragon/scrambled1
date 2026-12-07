#!/usr/bin/env python3
"""
Builds app/src/main/assets/feeds_bundled.csv, the feed list shipped inside the app.

It lists every open (no API key) GTFS-Realtime vehicle-position feed that can be placed on
the map, from two directories:

* the Mobility Database catalog (feeds_v2.csv), placed by its service-area boxes;
* the Transitland Atlas, for open feeds the Mobility Database lacks, lists as needing a key,
  or can't place. These are checked by fetching them, and placed by the matching schedule
  feed in the Mobility Database, by where their vehicles are right now, or failing that by
  the geohash in their Transitland ID.

Transitland rows get ids starting with "tl:".

Usage: build_feed_bundle.py ATLAS_DIR MDB_CSV OUTPUT_CSV
"""
import concurrent.futures
import csv
import glob
import gzip
import json
import math
import os
import re
import struct
import sys
import urllib.request

COLUMNS = [
    "id", "data_type", "entity_type", "location.country_code", "provider", "name",
    "urls.direct_download", "urls.authentication_type",
    "location.bounding_box.minimum_latitude", "location.bounding_box.maximum_latitude",
    "location.bounding_box.minimum_longitude", "location.bounding_box.maximum_longitude",
    "status", "urls.license",
]
BOX_KEYS = COLUMNS[8:12]
USER_AGENT = "BusTracker-feed-bundler/1.0"
ACCEPT = "application/x-protobuf, application/x-google-protobuf, application/octet-stream;q=0.9, */*;q=0.8"
GEOHASH_ALPHABET = "0123456789bcdefghjkmnpqrstuvwxyz"


# ---------------------------------------------------------------- geometry

def distance_km(lat1, lon1, lat2, lon2):
    p = math.pi / 180
    a = (math.sin((lat2 - lat1) * p / 2) ** 2
         + math.cos(lat1 * p) * math.cos(lat2 * p) * math.sin((lon2 - lon1) * p / 2) ** 2)
    return 2 * 6371 * math.asin(min(1.0, math.sqrt(a)))


def area(box):
    return (box[1] - box[0]) * (box[3] - box[2])


def plausible(box):
    """Same rule as BoundingBox.isPlausible in the app."""
    return box[3] - box[2] <= 60 and distance_km(box[0], box[2], box[1], box[3]) <= 4000


def pad(box, km):
    d_lat = km / 111.0
    d_lon = km / (111.0 * max(math.cos(math.radians((box[0] + box[1]) / 2)), 0.05))
    return (max(-90.0, box[0] - d_lat), min(90.0, box[1] + d_lat),
            max(-180.0, box[2] - d_lon), min(180.0, box[3] + d_lon))


def read_box(row):
    try:
        box = tuple(float(row[k]) for k in BOX_KEYS)
    except (KeyError, TypeError, ValueError):
        return None
    if not (-90 <= box[0] <= box[1] <= 90 and -180 <= box[2] <= box[3] <= 180):
        return None
    return box


def geohash_box(code):
    lat, lon, even = [-90.0, 90.0], [-180.0, 180.0], True
    for ch in code:
        bits = GEOHASH_ALPHABET.index(ch)
        for shift in range(4, -1, -1):
            rng = lon if even else lat
            mid = (rng[0] + rng[1]) / 2
            if (bits >> shift) & 1:
                rng[0] = mid
            else:
                rng[1] = mid
            even = not even
    return lat[0], lat[1], lon[0], lon[1]


def geohash_of(onestop_id):
    parts = onestop_id.split("-")
    if len(parts) >= 3 and re.fullmatch("[0-9bcdefghjkmnpqrstuvwxyz]{3,6}", parts[1]):
        return parts[1]
    return None


def vehicle_box(points):
    """Box around current vehicle positions, ignoring the 2% most extreme on each side."""
    lats = sorted(p[0] for p in points)
    lons = sorted(p[1] for p in points)
    k = len(points) // 50
    return pad((lats[k], lats[-1 - k], lons[k], lons[-1 - k]), 15)


# ---------------------------------------------------------------- URLs and fetching

def norm_url(url):
    return re.sub(r"^https?://", "", url.strip().lower()).rstrip("/")


def without_debug_flag(url):
    """Same rule as RealtimeFeed.request in the app."""
    if "?" not in url:
        return url
    base, query = url.split("?", 1)
    params = [p for p in query.split("&") if p and p.split("=", 1)[0].lower() != "debug"]
    return base + ("?" + "&".join(params) if params else "")


def fetch(url, timeout=15):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept": ACCEPT})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        data = response.read(64 * 1024 * 1024)
        if (response.headers.get("Content-Encoding") or "").lower() == "gzip":
            data = gzip.decompress(data)
    if data[:2] == b"\x1f\x8b":
        data = gzip.decompress(data)
    return data


# ---------------------------------------------------------------- GTFS-Realtime

def _varint(buf, i):
    result = shift = 0
    while True:
        byte = buf[i]
        i += 1
        result |= (byte & 0x7F) << shift
        if byte < 0x80:
            return result, i
        shift += 7
        if shift > 63:
            raise ValueError("malformed varint")


def _fields(buf, start=0, end=None):
    i = start
    end = len(buf) if end is None else end
    while i < end:
        tag, i = _varint(buf, i)
        number, wire = tag >> 3, tag & 7
        if wire == 0:
            value, i = _varint(buf, i)
        elif wire == 1:
            value, i = buf[i:i + 8], i + 8
        elif wire == 2:
            length, i = _varint(buf, i)
            value, i = (i, i + length), i + length
        elif wire == 5:
            value, i = buf[i:i + 4], i + 4
        else:
            raise ValueError("unsupported wire type %d" % wire)
        if i > end:
            raise ValueError("truncated message")
        yield number, wire, value


def vehicle_positions(buf):
    if buf[:1] in (b"<", b"{", b"["):
        raise ValueError("not a GTFS-Realtime feed")
    points = []
    for number, wire, value in _fields(buf):
        if number != 2 or wire != 2:
            continue
        for e_number, e_wire, e_value in _fields(buf, *value):
            if e_number != 4 or e_wire != 2:
                continue
            for v_number, v_wire, v_value in _fields(buf, *e_value):
                if v_number != 2 or v_wire != 2:
                    continue
                lat = lon = None
                for p_number, p_wire, p_value in _fields(buf, *v_value):
                    if p_number == 1 and p_wire == 5:
                        lat = struct.unpack("<f", p_value)[0]
                    elif p_number == 2 and p_wire == 5:
                        lon = struct.unpack("<f", p_value)[0]
                if (lat is not None and lon is not None and -90 <= lat <= 90
                        and -180 <= lon <= 180 and not (lat == 0 and lon == 0)):
                    points.append((lat, lon))
    return points


# ---------------------------------------------------------------- sources

def read_mobility_database(path):
    statics, static_by_url, realtime = {}, {}, []
    with open(path, newline="", encoding="utf-8-sig") as f:
        for row in csv.DictReader(f):
            kind = (row.get("data_type") or "").lower()
            if kind == "gtfs":
                box = read_box(row)
                if box:
                    statics[row.get("id", "")] = box
                    for key in ("urls.direct_download", "urls.latest"):
                        if row.get(key):
                            static_by_url[norm_url(row[key])] = box
            elif kind in ("gtfs_rt", "gtfs-rt"):
                entities = re.split(r"[|, ]", (row.get("entity_type") or "").lower())
                auth = (row.get("urls.authentication_type") or "0").strip()
                url = (row.get("urls.direct_download") or "").strip()
                if ("vp" in entities and auth in ("", "0", "0.0")
                        and (row.get("status") or "").lower() != "deprecated"
                        and url.lower().startswith(("http://", "https://"))):
                    realtime.append(row)
    return statics, static_by_url, realtime


def read_atlas(atlas_dir):
    feeds, operators = {}, []
    for path in sorted(glob.glob(os.path.join(atlas_dir, "feeds", "*.dmfr.json"))):
        try:
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
        except (OSError, ValueError):
            continue
        for op in data.get("operators") or []:
            operators.append((op, None))
        for feed in data.get("feeds") or []:
            if isinstance(feed, dict) and feed.get("id"):
                feeds[feed["id"]] = feed
                for op in feed.get("operators") or []:
                    operators.append((op, feed["id"]))
    names, statics_for = {}, {}
    for op, parent in operators:
        linked = set()
        for assoc in op.get("associated_feeds") or []:
            feed_id = assoc.get("feed_onestop_id") or parent
            if feed_id:
                linked.add(feed_id)
        realtime_ids = [x for x in linked if feeds.get(x, {}).get("spec") == "gtfs-rt"]
        static_ids = [x for x in linked if feeds.get(x, {}).get("spec") == "gtfs"]
        for rid in realtime_ids:
            names.setdefault(rid, [])
            if op.get("name") and op["name"] not in names[rid]:
                names[rid].append(op["name"])
            statics_for.setdefault(rid, set()).update(static_ids)
    return feeds, names, statics_for


def name_from_id(onestop_id):
    parts = onestop_id.split("-")
    name = parts[-1] if len(parts) >= 2 else onestop_id
    name = re.sub(r"~rt$", "", name).replace("~", " ")
    return name.title() if name.islower() else name


# ---------------------------------------------------------------- main

def row_for(feed_id, provider, name, url, box, country="", status="active", license_url=""):
    return {
        "id": feed_id, "data_type": "gtfs_rt", "entity_type": "vp", "location.country_code": country,
        "provider": provider, "name": name, "urls.direct_download": url, "urls.authentication_type": "0",
        BOX_KEYS[0]: "%.5f" % box[0], BOX_KEYS[1]: "%.5f" % box[1],
        BOX_KEYS[2]: "%.5f" % box[2], BOX_KEYS[3]: "%.5f" % box[3],
        "status": status, "urls.license": license_url,
    }


def main(atlas_dir, mdb_csv, out_csv):
    rows, located_urls = [], set()

    statics, static_by_url = {}, {}
    try:
        statics, static_by_url, mdb_realtime = read_mobility_database(mdb_csv)
    except OSError as error:
        print("Mobility Database catalog unavailable:", error)
        mdb_realtime = []
    for row in mdb_realtime:
        boxes = []
        own = read_box(row)
        if own:
            boxes.append(own)
        for ref in (row.get("static_reference") or "").split("|"):
            box = statics.get(ref.strip())
            if box and box not in boxes:
                boxes.append(box)
        if not boxes:
            continue
        url = without_debug_flag(row["urls.direct_download"].strip())
        located_urls.add(norm_url(url))
        for box in boxes:
            rows.append(row_for(row.get("id", ""), row.get("provider", ""), row.get("name", ""), url, box,
                                (row.get("location.country_code") or "").upper(),
                                (row.get("status") or "").lower(), row.get("urls.license", "")))
    mdb_rows = len(rows)

    candidates = []
    try:
        feeds, names, statics_for = read_atlas(atlas_dir)
    except OSError as error:
        print("Transitland Atlas unavailable:", error)
        feeds, names, statics_for = {}, {}, {}
    for feed_id, feed in sorted(feeds.items()):
        if feed.get("spec") != "gtfs-rt" or feed.get("authorization"):
            continue
        url = ((feed.get("urls") or {}).get("realtime_vehicle_positions") or "").strip()
        if not url.lower().startswith(("http://", "https://")):
            continue
        url = without_debug_flag(url)
        if norm_url(url) in located_urls:
            continue
        static_box = None
        for static_id in statics_for.get(feed_id, ()):
            urls = feeds[static_id].get("urls") or {}
            for static_url in [urls.get("static_current")] + list(urls.get("static_historic") or []):
                box = static_by_url.get(norm_url(static_url)) if static_url else None
                if box and plausible(box) and (static_box is None or area(box) < area(static_box)):
                    static_box = box
        license_url = ((feed.get("license") or {}).get("url") or "")
        candidates.append((feed_id, url, names.get(feed_id, []), static_box, license_url))
        located_urls.add(norm_url(url))

    def check(candidate):
        try:
            return candidate, vehicle_positions(fetch(candidate[1])), None
        except Exception as error:  # noqa: BLE001 - any failure just means the feed is left out
            return candidate, None, "%s: %s" % (type(error).__name__, error)

    added, failed, unplaced = [], [], []
    with concurrent.futures.ThreadPoolExecutor(max_workers=24) as pool:
        for (feed_id, url, op_names, static_box, license_url), points, error in pool.map(check, candidates):
            if error is not None:
                failed.append("%s (%s)" % (feed_id, error[:80]))
                continue
            box, how = static_box, "schedule"
            if box is None and points:
                box, how = vehicle_box(points), "vehicles"
            if box is None:
                code = geohash_of(feed_id)
                if code:
                    box, how = pad(geohash_box(code), 10), "geohash"
            if box is None:
                unplaced.append(feed_id)
                continue
            provider = op_names[0] if op_names else name_from_id(feed_id)
            rows.append(row_for("tl:" + feed_id, provider, "", url, box, license_url=license_url))
            added.append("%s | %s | %d vehicles | placed by %s at %.2f,%.2f" % (
                feed_id, provider, len(points), how, (box[0] + box[1]) / 2, (box[2] + box[3]) / 2))

    os.makedirs(os.path.dirname(os.path.abspath(out_csv)), exist_ok=True)
    with open(out_csv, "w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=COLUMNS)
        writer.writeheader()
        writer.writerows(rows)

    print("Mobility Database rows: %d (from %d open vehicle feeds)" % (mdb_rows, len(mdb_realtime)))
    print("Transitland candidates: %d, added: %d, failed: %d, unplaced: %d"
          % (len(candidates), len(added), len(failed), len(unplaced)))
    for line in added:
        print("ADDED", line)
    for line in failed:
        print("FAILED", line)
    for line in unplaced:
        print("UNPLACED", line)
    print("Wrote", len(rows), "rows to", out_csv)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    main(*sys.argv[1:4])
