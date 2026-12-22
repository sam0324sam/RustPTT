import os
import sqlite3
import tempfile
import unittest
import urllib.error
import email.utils
import time

import fetch_tiles as ft


def png(tag=b""):
    """A body the fetcher accepts as a PNG."""
    return ft.PNG_SIGNATURE + tag


class TileMathTest(unittest.TestCase):
    def test_deg2tile_origin(self):
        self.assertEqual(ft.deg2tile(0, 0, 1), (1, 1))
        self.assertEqual(ft.deg2tile(85.0511, -180, 2), (0, 0))

    def test_tms_row(self):
        self.assertEqual(ft.tms_row(10, 0), 1023)
        self.assertEqual(ft.tms_row(1, 1), 0)

    def test_tiles_for_bbox_inclusive(self):
        # z=2 tiles are 90 degrees wide; this box touches x in {2,3}, and y in {1,2}.
        tiles = list(ft.tiles_for_bbox((10.0, -10.0, 100.0, 10.0), 2))
        self.assertEqual(len(tiles), 4)
        self.assertEqual(set(tiles), {(2, x, y) for x in (2, 3) for y in (1, 2)})

    def test_plan_dedupes_and_counts(self):
        areas = {
            "overview": {"bbox": [115.20, 40.85, 115.60, 41.10], "zooms": [10, 11]},
            "resorts": {"a": [115.37, 40.93, 115.43, 40.98],
                        "b": [115.37, 40.93, 115.43, 40.98]},
        }
        plan = ft.plan_tiles(areas)
        self.assertEqual(len(plan), len(set(plan)))
        self.assertEqual(plan, sorted(plan))
        self.assertTrue(any(z == 16 for z, _, _ in plan))
        self.assertEqual(
            sum(1 for z, _, _ in plan if z == 16),
            len(set(ft.tiles_for_bbox(areas["resorts"]["a"], 16))))
        overview_only = {k: v for k, v in areas.items() if k == "overview"}
        self.assertFalse(any(z == 16 for z, _, _ in ft.plan_tiles(overview_only)))
        # a resort box inside the overview must not duplicate z10 tiles
        areas["resorts"]["c"] = [115.2, 40.85, 115.6, 41.1]
        plan2 = ft.plan_tiles(areas)
        self.assertEqual(len(plan2), len(set(plan2)))


class DbCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.path = os.path.join(self.dir.name, "t.mbtiles")
        self.conn = ft.open_mbtiles(self.path)

    def tearDown(self):
        self.conn.close()
        self.dir.cleanup()

    def run_fetch(self, tiles, fetch, rate=1000.0, sleep=lambda s: None):
        return ft.fetch_all(self.conn, tiles, "http://x/{z}/{x}/{y}.png", fetch, rate, sleep)


class MbtilesTest(DbCase):
    def test_mbtiles_schema_and_flip(self):
        self.run_fetch([(10, 840, 380)], lambda url: png(b"tile"))
        row = self.conn.execute(
            "SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles").fetchone()
        self.assertEqual(row, (10, 840, 1023 - 380, png(b"tile")))
        meta = dict(self.conn.execute("SELECT name, value FROM metadata"))
        self.assertEqual(meta["format"], "png")
        for key in ("name", "minzoom", "maxzoom", "bounds", "attribution"):
            self.assertIn(key, meta)
        cols = {r[1]: r[2] for r in self.conn.execute("PRAGMA table_info(tiles)")}
        self.assertEqual(cols, {"zoom_level": "INTEGER", "tile_column": "INTEGER",
                                "tile_row": "INTEGER", "tile_data": "BLOB"})
        # osmdroid queries with text like "1234.0"; INTEGER affinity must match it
        hit = self.conn.execute(
            "SELECT 1 FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?",
            ("10", "840.0", "643.0")).fetchone()
        self.assertIsNotNone(hit)

    def test_resume_skips_existing(self):
        tiles = [(10, 1, 1), (10, 2, 1)]
        self.run_fetch(tiles, lambda url: png(b"a"))
        calls = []
        self.run_fetch(tiles + [(10, 3, 1)], lambda url: calls.append(url) or png(b"b"))
        self.assertEqual(len(calls), 1)
        self.assertIn("/10/3/1.png", calls[0])

    def test_404_stores_nothing(self):
        self.run_fetch([(10, 1, 1)], lambda url: None)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 0)

    def test_retries_then_gives_up(self):
        attempts = []

        def boom(url):
            attempts.append(url)
            raise OSError("down")

        self.run_fetch([(10, 1, 1)], boom)
        self.assertEqual(len(attempts), 3)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 0)

    def test_retry_succeeds(self):
        n = []

        def flaky(url):
            n.append(1)
            if len(n) < 3:
                raise OSError("x")
            return png(b"ok")

        self.run_fetch([(10, 1, 1)], flaky)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 1)

    def test_rate_limit_sleeps(self):
        slept = []
        self.run_fetch([(10, i, 1) for i in range(4)], lambda url: png(b"x"),
                       rate=2.0, sleep=slept.append)
        self.assertTrue(slept)
        self.assertGreaterEqual(sum(slept), 1.5)


def http_error(code, retry_after=None):
    headers = {"Retry-After": retry_after} if retry_after is not None else {}
    return urllib.error.HTTPError("http://x", code, "err", headers, None)


class PolitenessTest(DbCase):
    def test_retry_after_seconds_honoured(self):
        slept = []
        calls = []

        def f(url):
            calls.append(1)
            if len(calls) == 1:
                raise http_error(429, "42")
            return png(b"x")

        self.run_fetch([(10, 1, 1)], f, rate=1000.0, sleep=slept.append)
        self.assertIn(42.0, slept)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 1)

    def test_retry_after_capped_at_10_minutes(self):
        slept = []
        calls = []

        def f(url):
            calls.append(1)
            if len(calls) == 1:
                raise http_error(503, "99999")
            return png(b"x")

        self.run_fetch([(10, 1, 1)], f, sleep=slept.append)
        self.assertEqual(max(slept), 600.0)

    def test_retry_after_http_date(self):
        now = 1_800_000_000.0
        date = email.utils.formatdate(now + 30, usegmt=True)
        self.assertEqual(ft.parse_retry_after(date, now=now), 30.0)
        self.assertEqual(ft.parse_retry_after("garbage"), None)
        self.assertEqual(ft.parse_retry_after(
            email.utils.formatdate(now - 100, usegmt=True), now=now), 0.0)

    def test_exponential_backoff_and_cap(self):
        exc = http_error(500)
        got = [ft.backoff_delay(exc, a, 0.5) for a in range(0, 9)]
        self.assertEqual(got, [5.0, 10.0, 20.0, 40.0, 80.0, 160.0, 300.0, 300.0, 300.0])
        # without Retry-After, 429 backs off the same way
        self.assertEqual(ft.backoff_delay(http_error(429), 1, 0.5), 10.0)

    def test_backoff_used_between_retries(self):
        slept = []

        def boom(url):
            raise http_error(500)

        self.run_fetch([(10, 1, 1)], boom, rate=1000.0, sleep=slept.append)
        self.assertEqual([s for s in slept if s >= 1], [5.0, 10.0])

    def test_circuit_breaker_stops_and_keeps_stored(self):
        calls = []

        def f(url):
            calls.append(url)
            if len(calls) <= 2:
                return png(b"ok")
            raise http_error(429)

        tiles = [(10, i, 1) for i in range(1, 40)]
        res = self.run_fetch(tiles, f)
        stored, missing, failed, skipped, aborted = res
        self.assertTrue(aborted)
        self.assertEqual(stored, 2)
        self.assertEqual(len(calls), 2 + ft.MAX_CONSECUTIVE_FAILURES)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 2)

    def test_success_resets_failure_count(self):
        n = []

        def f(url):
            n.append(1)
            if len(n) % 2:
                raise OSError("blip")
            return png(b"x")

        res = self.run_fetch([(10, i, 1) for i in range(1, 10)], f)
        self.assertFalse(res[4])
        self.assertEqual(res[0], 9)


class NotPngTest(DbCase):
    PORTAL = b"<html><body>Please log in to the Wi-Fi</body></html>"

    def test_png_signature(self):
        self.assertEqual(ft.PNG_SIGNATURE, b"\x89PNG\r\n\x1a\n")

    def test_html_reply_is_not_stored_and_counts_as_failed(self):
        attempts = []
        logged = []

        def portal(url):
            attempts.append(url)
            return self.PORTAL

        res = ft.fetch_all(self.conn, [(10, 1, 1)], "http://x/{z}/{x}/{y}.png", portal,
                           1000.0, lambda s: None, log=logged.append)
        stored, missing, failed, skipped, aborted = res
        self.assertEqual((stored, missing, failed), (0, 0, 1))
        self.assertEqual(len(attempts), ft.RETRIES)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 0)
        self.assertTrue(any("captive portal" in m for m in logged))

    def test_truncated_signature_is_rejected(self):
        res = self.run_fetch([(10, 1, 1)], lambda url: ft.PNG_SIGNATURE[:4])
        self.assertEqual(res[2], 1)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 0)

    def test_html_replies_trip_the_circuit_breaker(self):
        calls = []

        def f(url):
            calls.append(url)
            return png(b"ok") if len(calls) <= 2 else self.PORTAL

        res = self.run_fetch([(10, i, 1) for i in range(1, 40)], f)
        stored, missing, failed, skipped, aborted = res
        self.assertTrue(aborted)
        self.assertEqual(stored, 2)
        self.assertEqual(len(calls), 2 + ft.MAX_CONSECUTIVE_FAILURES)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM tiles").fetchone()[0], 2)

    def test_404_still_stores_nothing_without_failing(self):
        res = self.run_fetch([(10, 1, 1)], lambda url: None)
        self.assertEqual((res[1], res[2]), (1, 0))


class UrlTest(unittest.TestCase):
    def test_topo_rotates_subdomain(self):
        self.assertEqual(ft.tile_url(ft.LAYERS["topo"]["url"], 10, 0, 0),
                         "https://a.tile.opentopomap.org/10/0/0.png")
        self.assertIn("//b.", ft.tile_url(ft.LAYERS["topo"]["url"], 10, 1, 0))
        self.assertIn("//c.", ft.tile_url(ft.LAYERS["topo"]["url"], 10, 1, 1))

    def test_default_user_agent(self):
        self.assertEqual(ft.DEFAULT_USER_AGENT, "RustPTT-offline-tiles/1.0")


if __name__ == "__main__":
    unittest.main()
