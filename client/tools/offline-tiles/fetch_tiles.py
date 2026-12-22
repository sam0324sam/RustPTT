#!/usr/bin/env python3
"""Download OpenTopoMap / OpenSnowMap tiles for the Chongli area into an MBTiles file.

Python standard library only. Resumable: tiles already in the output are not fetched again.
"""
import argparse
import datetime
import email.utils
import json
import math
import os
import sqlite3
import sys
import time
import urllib.error
import urllib.request

DEFAULT_USER_AGENT = "RustPTT-offline-tiles/1.0"
DEFAULT_RATE = 2.0
RESORT_ZOOM = 16
RETRIES = 3
BACKOFF_BASE = 5.0          # seconds, doubled per attempt for 429/5xx
BACKOFF_CAP = 300.0         # 5 minutes
RETRY_AFTER_CAP = 600.0     # 10 minutes
MAX_CONSECUTIVE_FAILURES = 5
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


class NotPngError(Exception):
    """A 200 reply whose body is not a PNG, e.g. a proxy or captive-portal page."""

    def __init__(self, data):
        super().__init__(
            "reply is not a PNG (starts with %r); a proxy or captive portal (hotel/airport "
            "Wi-Fi login page) may be answering instead of the tile server" % bytes(data[:16]))

LAYERS = {
    "topo": {
        "url": "https://{s}.tile.opentopomap.org/{z}/{x}/{y}.png",
        "name": "OpenTopoMap",
        "attribution": "© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)",
    },
    "snow": {
        "url": "https://tiles.opensnowmap.org/pistes/{z}/{x}/{y}.png",
        "name": "OpenSnowMap pistes",
        "attribution": "© OpenStreetMap contributors | © OpenSnowMap (CC-BY-SA)",
    },
}

DEFAULT_AREAS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "areas.json")


def deg2tile(lat, lon, z):
    """Slippy-map tile (x, y) containing the point, y counted from the top."""
    n = 2 ** z
    x = int((lon + 180.0) / 360.0 * n)
    lat_rad = math.radians(lat)
    y = int((1.0 - math.asinh(math.tan(lat_rad)) / math.pi) / 2.0 * n)
    return max(0, min(n - 1, x)), max(0, min(n - 1, y))


def tms_row(z, y):
    return 2 ** z - 1 - y


def tiles_for_bbox(bbox, z):
    """Yield (z, x, y) for every tile touching bbox = (west, south, east, north), inclusive."""
    west, south, east, north = bbox
    x0, y0 = deg2tile(north, west, z)
    x1, y1 = deg2tile(south, east, z)
    for x in range(x0, x1 + 1):
        for y in range(y0, y1 + 1):
            yield (z, x, y)


def plan_tiles(areas):
    """Overview box over its zoom range, plus each resort box at z16; deduped and sorted."""
    wanted = set()
    overview = areas["overview"]
    lo, hi = overview["zooms"]
    for z in range(lo, hi + 1):
        wanted.update(tiles_for_bbox(overview["bbox"], z))
    for bbox in areas.get("resorts", {}).values():
        wanted.update(tiles_for_bbox(bbox, RESORT_ZOOM))
    return sorted(wanted)


def tile_url(template, z, x, y):
    return template.format(s="abc"[(x + y) % 3], z=z, x=x, y=y)


def open_mbtiles(path, name="tiles", attribution="", bounds=None, minzoom=0, maxzoom=0):
    conn = sqlite3.connect(path)
    conn.execute("CREATE TABLE IF NOT EXISTS metadata (name TEXT, value TEXT)")
    conn.execute(
        "CREATE TABLE IF NOT EXISTS tiles ("
        "zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)")
    conn.execute(
        "CREATE UNIQUE INDEX IF NOT EXISTS tile_index "
        "ON tiles (zoom_level, tile_column, tile_row)")
    meta = {
        "name": name,
        "format": "png",
        "minzoom": str(minzoom),
        "maxzoom": str(maxzoom),
        "bounds": ",".join(str(v) for v in (bounds or (-180, -85, 180, 85))),
        "attribution": attribution,
    }
    conn.execute("DELETE FROM metadata WHERE name IN (%s)" % ",".join("?" * len(meta)),
                 list(meta))
    conn.executemany("INSERT INTO metadata (name, value) VALUES (?, ?)", meta.items())
    conn.commit()
    return conn


def parse_retry_after(value, now=None):
    """Seconds to wait from a Retry-After header (delta-seconds or HTTP-date), or None."""
    if value is None:
        return None
    value = str(value).strip()
    if value.isdigit():
        return min(float(value), RETRY_AFTER_CAP)
    try:
        when = email.utils.parsedate_to_datetime(value)
    except (TypeError, ValueError):
        return None
    if when is None:
        return None
    if when.tzinfo is None:
        when = when.replace(tzinfo=datetime.timezone.utc)
    now = time.time() if now is None else now
    return max(0.0, min(when.timestamp() - now, RETRY_AFTER_CAP))


def backoff_delay(exc, attempt, interval):
    """Seconds to wait after failed attempt number `attempt` (0-based)."""
    code = getattr(exc, "code", None)
    if code == 429 or (isinstance(code, int) and code >= 500):
        if code in (429, 503):
            headers = getattr(exc, "headers", None)
            wait = parse_retry_after(headers.get("Retry-After") if headers else None)
            if wait is not None:
                return max(wait, interval)
        return max(min(BACKOFF_BASE * 2 ** attempt, BACKOFF_CAP), interval)
    return max(2.0 ** attempt, interval)


def fetch_all(conn, tiles, url_template, fetch, rate, sleep, log=None,
              max_failures=MAX_CONSECUTIVE_FAILURES):
    """Fetch tiles not yet stored.

    Returns (stored, missing, failed, skipped, aborted). The run stops early (aborted=True)
    after `max_failures` consecutive failed requests; stored tiles are committed first.
    A reply that is not a PNG is never stored; it counts as a failed request.
    """
    interval = 1.0 / rate if rate > 0 else 0.0
    stored = missing = failed = skipped = 0
    consecutive = 0
    aborted = False
    total = len(tiles)
    for i, (z, x, y) in enumerate(tiles, 1):
        row = tms_row(z, y)
        if conn.execute(
                "SELECT 1 FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?",
                (z, x, row)).fetchone():
            skipped += 1
            continue
        url = tile_url(url_template, z, x, y)
        data = None
        ok = False
        for attempt in range(RETRIES):
            try:
                data = fetch(url)
                if data is not None and not data.startswith(PNG_SIGNATURE):
                    raise NotPngError(data)
                ok = True
                consecutive = 0
                break
            except Exception as exc:  # noqa: BLE001 - any network error is retried
                consecutive += 1
                if log:
                    log("retry %d/%d %s: %s" % (attempt + 1, RETRIES, url, exc))
                if consecutive >= max_failures:
                    aborted = True
                    break
                if attempt < RETRIES - 1:
                    sleep(backoff_delay(exc, attempt, interval))
        if aborted:
            failed += 1
            break
        if not ok:
            failed += 1
        elif data is None:
            missing += 1
        else:
            conn.execute(
                "INSERT OR REPLACE INTO tiles "
                "(zoom_level, tile_column, tile_row, tile_data) VALUES (?, ?, ?, ?)",
                (z, x, row, data))
            stored += 1
            if stored % 50 == 0:
                conn.commit()
        if interval:
            sleep(interval)
        if log and i % 100 == 0:
            log("%d/%d" % (i, total))
    conn.commit()
    return stored, missing, failed, skipped, aborted


def make_http_fetch(user_agent, timeout=30):
    def fetch(url):
        req = urllib.request.Request(url, headers={"User-Agent": user_agent})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.read()
        except urllib.error.HTTPError as exc:
            if exc.code == 404:
                return None
            raise
    return fetch


def zoom_counts(plan):
    counts = {}
    for z, _, _ in plan:
        counts[z] = counts.get(z, 0) + 1
    return dict(sorted(counts.items()))


def overall_bounds(areas):
    boxes = [areas["overview"]["bbox"]] + list(areas.get("resorts", {}).values())
    return (min(b[0] for b in boxes), min(b[1] for b in boxes),
            max(b[2] for b in boxes), max(b[3] for b in boxes))


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--layer", choices=sorted(LAYERS), required=True)
    p.add_argument("--out", help="output .mbtiles file (required unless --dry-run)")
    p.add_argument("--areas", default=DEFAULT_AREAS)
    p.add_argument("--rate", type=float, default=DEFAULT_RATE,
                   help="requests per second (default %(default)s)")
    p.add_argument("--user-agent", default=DEFAULT_USER_AGENT)
    p.add_argument("--dry-run", action="store_true",
                   help="only print tile counts per zoom, download nothing")
    args = p.parse_args(argv)
    if not args.dry_run and not args.out:
        p.error("--out is required unless --dry-run")
    if args.rate <= 0:
        p.error("--rate must be positive")

    with open(args.areas, encoding="utf-8") as f:
        areas = json.load(f)
    plan = plan_tiles(areas)
    counts = zoom_counts(plan)
    for z, n in counts.items():
        print("z%d: %d tiles" % (z, n))
    print("total: %d tiles (about %.0f minutes at %.1f req/s)"
          % (len(plan), len(plan) / args.rate / 60.0, args.rate))
    if args.dry_run:
        return 0

    layer = LAYERS[args.layer]
    conn = open_mbtiles(args.out, name=layer["name"], attribution=layer["attribution"],
                        bounds=overall_bounds(areas),
                        minzoom=min(counts), maxzoom=max(counts))
    try:
        stored, missing, failed, skipped, aborted = fetch_all(
            conn, plan, layer["url"], make_http_fetch(args.user_agent),
            args.rate, time.sleep, log=lambda m: print(m, file=sys.stderr))
    except KeyboardInterrupt:
        conn.commit()
        print("interrupted; tiles so far are saved, rerun the same command to resume",
              file=sys.stderr)
        return 130
    finally:
        conn.commit()
        conn.close()
    print("stored %d, empty(404) %d, failed %d, already had %d"
          % (stored, missing, failed, skipped))
    if aborted:
        print("stopped early: the server keeps failing or pushing back (429/5xx/network), "
              "or replies are not PNG images (a proxy or captive portal: log in to the "
              "network or bypass the proxy first). Tiles so far are saved. Wait a while, "
              "then rerun the same command to resume.",
              file=sys.stderr)
        return 1
    if failed:
        print("some tiles failed; run the same command again to fill the gaps",
              file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
