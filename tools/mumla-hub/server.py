#!/usr/bin/env python3
"""
mumla-hub: Lightweight zero-dependency OTA, Local Log Storage, Telemetry & Live Ski GPS Map Server.

Designed for direct exposure (e.g. Router Port Forwarding -> NAS Docker) or behind an HTTPS reverse proxy:
  - GET  /health           : Lightweight public liveness check (no PII / no disk scan)
  - GET  /latest           : Cached GitHub dev-latest release metadata JSON (includes sha256)
  - GET  /api/apk/latest   : Alias for /latest metadata JSON (includes sha256)
  - GET  /latest.apk       : Disk-cached latest APK stream with HTTP Range resume & SHA-256 header
  - POST /log              : Token-protected (HUB_TOKEN) gzip/plain log upload with streaming decompression limit
  - POST /gps              : Token-protected (HUB_TOKEN) single/batched GPS + optional telemetry metrics upload
  - GET  /logs             : View-password-protected (LOG_VIEW_PASSWORD) HTML/JSON log viewer (?format=json&user=&reason=)
  - GET  /logs/latest      : View-password-protected latest log plain text (?user=&reason=&download=1)
  - GET  /logs/<day>/<fn>  : View-password-protected single log view/download (?download=1)
  - GET  /api/gps          : View-password-protected JSON of live positions, tracks & latest device health (?date=YYYY-MM-DD)
  - GET  /api/health       : View-password-protected JSON of latest per-device health & telemetry snapshots
  - GET  /map              : View-password-protected interactive Leaflet.js Ski Map & Full-Day Track Viewer

All routes work both with and without the `/mumla` prefix.
"""

import base64
import collections
import datetime
import hashlib
import hmac
import html
import json
import math
import os
import re
import secrets
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

PORT = int(os.environ.get("PORT", "8088"))
MIN_TOKEN_LEN = 16
MIN_VIEW_PASSWORD_LEN = 12
HUB_TOKEN = os.environ.get("HUB_TOKEN", "").strip()
# Separate view password for /logs, /map, /api/gps, /api/health.
# By default, sharing HUB_TOKEN is DISABLED (fail-closed) unless ALLOW_SHARED_VIEW_TOKEN=true is explicitly set.
LOG_VIEW_PASSWORD = os.environ.get("LOG_VIEW_PASSWORD", "").strip()
ALLOW_SHARED_VIEW_TOKEN = os.environ.get("ALLOW_SHARED_VIEW_TOKEN", "false").strip().lower() in ("1", "true", "yes")
TRUST_PROXY_HEADERS = os.environ.get("TRUST_PROXY_HEADERS", "false").strip().lower() in ("1", "true", "yes")

GITHUB_REPO = os.environ.get("GITHUB_REPO", "sam0324sam/RustPTT").strip()
RELEASE_TAG = os.environ.get("RELEASE_TAG", "latest").strip()
GITHUB_READ_TOKEN = os.environ.get("GITHUB_READ_TOKEN", "").strip()
CACHE_TTL_SEC = int(os.environ.get("CACHE_TTL_SEC", "120"))

MAX_LOG_BYTES = int(os.environ.get("MAX_LOG_BYTES", str(2 * 1024 * 1024)))
MAX_LOG_DECOMPRESSED_BYTES = int(os.environ.get("MAX_LOG_DECOMPRESSED_BYTES", str(MAX_LOG_BYTES * 4)))
MAX_LOCAL_LOGS = int(os.environ.get("MAX_LOCAL_LOGS", "100"))
MAX_LOG_TOTAL_MB = int(os.environ.get("MAX_LOG_TOTAL_MB", "100"))
MAX_LOG_TOTAL_BYTES = MAX_LOG_TOTAL_MB * 1024 * 1024

MAX_GPS_BODY_BYTES = int(os.environ.get("MAX_GPS_BODY_BYTES", str(256 * 1024)))
MAX_GPS_DECOMPRESSED_BYTES = int(os.environ.get("MAX_GPS_DECOMPRESSED_BYTES", str(512 * 1024)))
MAX_GPS_DAYS = int(os.environ.get("MAX_GPS_DAYS", "30"))
MAX_GPS_POINTS_PER_REQ = int(os.environ.get("MAX_GPS_POINTS_PER_REQ", "100"))
MAX_GPS_DAY_MB = int(os.environ.get("MAX_GPS_DAY_MB", "10"))
MAX_GPS_DAY_BYTES = MAX_GPS_DAY_MB * 1024 * 1024
MAX_METRICS_BYTES = int(os.environ.get("MAX_METRICS_BYTES", "4096"))
MAX_CACHED_APKS = int(os.environ.get("MAX_CACHED_APKS", "2"))

AUTH_RATE_LIMIT_MAX_FAILURES = int(os.environ.get("AUTH_RATE_LIMIT_MAX_FAILURES", "20"))
AUTH_RATE_LIMIT_WINDOW_SEC = int(os.environ.get("AUTH_RATE_LIMIT_WINDOW_SEC", "300"))
SOCKET_TIMEOUT_SEC = float(os.environ.get("SOCKET_TIMEOUT_SEC", "15"))
MAX_CONCURRENT_REQUESTS = int(os.environ.get("MAX_CONCURRENT_REQUESTS", "32"))

DATA_DIR = Path(os.environ.get("DATA_DIR", "/data"))
APK_CACHE_DIR = DATA_DIR / "cache"
LOG_DIR = DATA_DIR / "logs"
GPS_DIR = DATA_DIR / "gps"
HEALTH_FILE = DATA_DIR / "device_health.json"

LEAFLET_CSS_URL = "https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"
LEAFLET_CSS_SRI = "sha256-p4NxAoJBhIIN+hmNHrzRCf9tD/miZyoHS5obTRR9BMY="
LEAFLET_JS_URL = "https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"
LEAFLET_JS_SRI = "sha256-20nQCchB9co0qIjJZRGuk2/Z9VM+kNiyxNV1lvTlZBo="

_release_lock = threading.Lock()
_apk_lock = threading.Lock()
_log_lock = threading.Lock()
_gps_lock = threading.Lock()
_health_lock = threading.Lock()

_cached_release: Optional[dict] = None
_cached_release_ts: float = 0.0
_device_health_cache: Optional[Dict[str, dict]] = None
_TW_TZ = datetime.timezone(datetime.timedelta(hours=8))

_CONTROL_CHAR_RE = re.compile(r"[\x00-\x1f\x7f]")
_DISPLAY_DISALLOWED_RE = re.compile(r"[^\w\s.\-_%:]")
_SHA256_HEX_RE = re.compile(r"^[0-9a-fA-F]{64}$")


class PayloadTooLargeError(ValueError):
    """Raised when a compressed or decompressed request payload exceeds configured bounds."""


class InvalidGzipError(ValueError):
    """Raised when a gzip request body is malformed or truncated."""


class QuotaExceededError(ValueError):
    """Raised when persistent daily/device storage quota is exceeded."""


class AuthRateLimiter:
    """Thread-safe per-IP sliding window failure tracker to throttle brute-force attempts."""

    def __init__(self, max_ips: int = 10000) -> None:
        self._lock = threading.Lock()
        self._failures: Dict[str, collections.deque] = {}
        self._max_ips = max_ips

    def _prune_locked(self, dq: collections.deque, cutoff: float) -> None:
        while dq and dq[0] <= cutoff:
            dq.popleft()

    def is_limited(self, ip: str, now: Optional[float] = None) -> Tuple[bool, int]:
        ts = time.monotonic() if now is None else now
        window = max(1, AUTH_RATE_LIMIT_WINDOW_SEC)
        max_fail = max(1, AUTH_RATE_LIMIT_MAX_FAILURES)
        cutoff = ts - window
        with self._lock:
            dq = self._failures.get(ip)
            if not dq:
                return False, 0
            self._prune_locked(dq, cutoff)
            if not dq:
                self._failures.pop(ip, None)
                return False, 0
            if len(dq) >= max_fail:
                retry_after = max(1, int(math.ceil(window - (ts - dq[0]))))
                return True, retry_after
            return False, 0

    def record_failure(self, ip: str, now: Optional[float] = None) -> Tuple[bool, int]:
        ts = time.monotonic() if now is None else now
        window = max(1, AUTH_RATE_LIMIT_WINDOW_SEC)
        max_fail = max(1, AUTH_RATE_LIMIT_MAX_FAILURES)
        cutoff = ts - window
        with self._lock:
            if ip not in self._failures and len(self._failures) >= self._max_ips:
                # Evict stale entries first; if still full, drop oldest key.
                stale = [k for k, v in self._failures.items() if not v or v[-1] <= cutoff]
                for k in stale:
                    self._failures.pop(k, None)
                if len(self._failures) >= self._max_ips:
                    oldest_key = next(iter(self._failures))
                    self._failures.pop(oldest_key, None)

            dq = self._failures.setdefault(ip, collections.deque())
            self._prune_locked(dq, cutoff)
            dq.append(ts)
            if len(dq) >= max_fail:
                retry_after = max(1, int(math.ceil(window - (ts - dq[0]))))
                return True, retry_after
            return False, 0

    def reset(self, ip: Optional[str] = None) -> None:
        with self._lock:
            if ip is None:
                self._failures.clear()
            else:
                self._failures.pop(ip, None)


_auth_rate_limiter = AuthRateLimiter()


def _ensure_data_dirs() -> None:
    APK_CACHE_DIR.mkdir(parents=True, exist_ok=True)
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    GPS_DIR.mkdir(parents=True, exist_ok=True)


def _is_valid_secret(secret: str, min_len: int = MIN_TOKEN_LEN) -> bool:
    return bool(secret) and len(secret) >= min_len


def _get_write_secret() -> Optional[str]:
    return HUB_TOKEN if _is_valid_secret(HUB_TOKEN, MIN_TOKEN_LEN) else None


def _get_view_secret() -> Optional[str]:
    if LOG_VIEW_PASSWORD:
        return LOG_VIEW_PASSWORD if _is_valid_secret(LOG_VIEW_PASSWORD, MIN_VIEW_PASSWORD_LEN) else None
    if ALLOW_SHARED_VIEW_TOKEN:
        return _get_write_secret()
    return None


def _verify_secret(provided: str, expected: Optional[str], min_len: int = MIN_VIEW_PASSWORD_LEN) -> bool:
    if not expected or len(expected) < min_len:
        return False
    return hmac.compare_digest(provided or "", expected)


def _sanitize_segment(raw: str, fallback: str = "unknown") -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9._-]+", "_", (raw or "").strip())
    cleaned = cleaned.strip("._-")
    return cleaned[:48] if cleaned else fallback


def _sanitize_display_text(raw: Any, max_len: int, fallback: str = "") -> str:
    text = str(raw if raw is not None else "")
    text = _CONTROL_CHAR_RE.sub("", text)
    text = _DISPLAY_DISALLOWED_RE.sub("", text)
    text = re.sub(r"\s+", " ", text).strip()
    if len(text) > max_len:
        text = text[:max_len].strip()
    return text or fallback


def _sanitize_metric_value(val: Any, depth: int = 0) -> Any:
    if depth > 3:
        return None
    if val is None or isinstance(val, bool):
        return val
    if isinstance(val, int):
        return val
    if isinstance(val, float):
        return round(val, 4) if math.isfinite(val) else None
    if isinstance(val, str):
        return _sanitize_display_text(val, 128)
    if isinstance(val, list):
        out_list = []
        for item in val[:32]:
            clean_item = _sanitize_metric_value(item, depth + 1)
            if clean_item is not None:
                out_list.append(clean_item)
        return out_list
    if isinstance(val, dict):
        out_dict = {}
        for idx, (k, v) in enumerate(val.items()):
            if idx >= 64:
                break
            clean_key = _sanitize_segment(str(k), "")
            if not clean_key:
                continue
            clean_val = _sanitize_metric_value(v, depth + 1)
            if clean_val is not None:
                out_dict[clean_key] = clean_val
        return out_dict
    return _sanitize_display_text(str(val), 128)


def _validate_and_sanitize_metrics(raw_metrics: Any) -> Optional[dict]:
    if raw_metrics is None:
        return None
    if not isinstance(raw_metrics, dict):
        raise ValueError("metrics must be a JSON object")
    encoded = json.dumps(raw_metrics, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) > MAX_METRICS_BYTES:
        raise PayloadTooLargeError(f"metrics exceeds {MAX_METRICS_BYTES} bytes")
    sanitized = _sanitize_metric_value(raw_metrics, depth=0)
    return sanitized if isinstance(sanitized, dict) else {}


def _decompress_gzip_limited(raw: bytes, max_bytes: int) -> bytes:
    """Stream-decompress gzip bytes while enforcing a strict upper bound to block gzip bombs."""
    if not raw:
        raise InvalidGzipError("empty gzip payload")
    decompressor = zlib.decompressobj(16 + zlib.MAX_WBITS)
    chunks: List[bytes] = []
    total = 0
    pos = 0
    step = 65536
    try:
        while pos < len(raw):
            remaining = max_bytes - total + 1
            out = decompressor.decompress(raw[pos:pos + step], remaining)
            pos += step
            if out:
                total += len(out)
                if total > max_bytes:
                    raise PayloadTooLargeError("decompressed payload exceeds limit")
                chunks.append(out)
            while decompressor.unconsumed_tail:
                remaining = max_bytes - total + 1
                out = decompressor.decompress(decompressor.unconsumed_tail, remaining)
                if out:
                    total += len(out)
                    if total > max_bytes:
                        raise PayloadTooLargeError("decompressed payload exceeds limit")
                    chunks.append(out)
                elif decompressor.unconsumed_tail:
                    raise PayloadTooLargeError("decompressed payload exceeds limit")

        remaining = max_bytes - total + 1
        tail = decompressor.flush(remaining)
        if tail:
            total += len(tail)
            if total > max_bytes:
                raise PayloadTooLargeError("decompressed payload exceeds limit")
            chunks.append(tail)
        if not decompressor.eof:
            raise InvalidGzipError("incomplete gzip stream")
    except (PayloadTooLargeError, InvalidGzipError):
        raise
    except zlib.error as exc:
        raise InvalidGzipError(f"invalid gzip stream: {exc}") from exc
    return b"".join(chunks)


def _github_headers(token: str = "") -> dict:
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "mumla-hub/3.0",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return headers


def _parse_iso8601_ms(ts_str: str) -> int:
    if not ts_str:
        return 0
    try:
        dt = datetime.datetime.fromisoformat(ts_str.replace("Z", "+00:00"))
        return int(dt.timestamp() * 1000)
    except Exception:
        return 0


def _extract_sha(release_json: dict) -> str:
    title = release_json.get("name") or ""
    m = re.search(r"\(([0-9a-fA-F]{7,40})\)", title)
    if m:
        return m.group(1)[:7].lower()
    body = release_json.get("body") or ""
    m2 = re.search(r"`([0-9a-fA-F]{7,40})`", body)
    if m2:
        return m2.group(1)[:7].lower()
    commitish = release_json.get("target_commitish") or ""
    if re.fullmatch(r"[0-9a-fA-F]{7,40}", commitish):
        return commitish[:7].lower()
    return str(release_json.get("id", "unknown"))


def _extract_release_sha256(release_json: dict, apk_asset: dict) -> str:
    digest = str(apk_asset.get("digest") or "").strip()
    if digest.lower().startswith("sha256:"):
        cand = digest.split(":", 1)[1].strip().lower()
        if _SHA256_HEX_RE.fullmatch(cand):
            return cand
    body = release_json.get("body") or ""
    m = re.search(r"sha256[:=\s`]+([0-9a-fA-F]{64})", body, re.IGNORECASE)
    if m:
        return m.group(1).lower()
    return ""


def _compute_file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def _get_cached_apk_sha256(apk_path: Path) -> str:
    sidecar = apk_path.with_suffix(apk_path.suffix + ".sha256")
    try:
        if sidecar.is_file():
            val = sidecar.read_text(encoding="utf-8").strip().lower()
            if _SHA256_HEX_RE.fullmatch(val):
                return val
    except OSError:
        pass
    digest = _compute_file_sha256(apk_path)
    try:
        tmp_sidecar = sidecar.with_suffix(".sha256.tmp")
        tmp_sidecar.write_text(digest + "\n", encoding="utf-8")
        os.replace(tmp_sidecar, sidecar)
    except OSError:
        pass
    return digest


def _prune_cached_apks(keep_target: Optional[Path] = None) -> None:
    keep_count = max(1, MAX_CACHED_APKS)
    candidates: List[Tuple[float, Path]] = []
    for p in APK_CACHE_DIR.glob("mumla-*.apk"):
        if p == keep_target:
            continue
        try:
            candidates.append((p.stat().st_mtime, p))
        except OSError:
            continue
    candidates.sort(key=lambda item: item[0], reverse=True)
    allowed_others = max(0, keep_count - (1 if keep_target is not None else 0))
    for _, old in candidates[allowed_others:]:
        try:
            old.unlink()
        except OSError:
            pass
        sidecar = old.with_suffix(old.suffix + ".sha256")
        try:
            sidecar.unlink()
        except OSError:
            pass


def fetch_latest_release(force: bool = False) -> dict:
    global _cached_release, _cached_release_ts
    now = time.time()
    with _release_lock:
        if not force and _cached_release and (now - _cached_release_ts) < CACHE_TTL_SEC:
            return _cached_release

        if RELEASE_TAG.lower() == "latest":
            url = f"https://api.github.com/repos/{GITHUB_REPO}/releases/latest"
        else:
            url = f"https://api.github.com/repos/{GITHUB_REPO}/releases/tags/{RELEASE_TAG}"
        req = urllib.request.Request(url, headers=_github_headers(GITHUB_READ_TOKEN))
        with urllib.request.urlopen(req, timeout=15) as resp:
            data = json.loads(resp.read().decode("utf-8"))

        apk_asset = None
        for asset in data.get("assets", []):
            name = asset.get("name", "")
            if name.endswith(".apk"):
                apk_asset = asset
                break
        if not apk_asset:
            raise RuntimeError("No .apk asset found in GitHub release")

        sha = _extract_sha(data)
        # Prefer the newer timestamp between asset updated_at (updated by atomic `gh release upload --clobber`)
        # and release published_at so OTA clients reliably detect updated rolling releases.
        rel_pub = data.get("published_at") or ""
        asset_upd = apk_asset.get("updated_at") or ""
        rel_ms = _parse_iso8601_ms(rel_pub)
        asset_ms = _parse_iso8601_ms(asset_upd)
        if asset_ms >= rel_ms and asset_upd:
            published_at, published_ms = asset_upd, asset_ms
        else:
            published_at, published_ms = rel_pub, rel_ms

        sha256 = _extract_release_sha256(data, apk_asset)
        if not sha256:
            cached_candidate = APK_CACHE_DIR / f"mumla-{_sanitize_segment(sha, 'latest')}.apk"
            if cached_candidate.is_file():
                try:
                    sha256 = _get_cached_apk_sha256(cached_candidate)
                except OSError:
                    pass

        result = {
            "sha": sha,
            "sha256": sha256,
            "tag": data.get("tag_name", RELEASE_TAG),
            "title": data.get("name", ""),
            "notes": (data.get("body") or "").strip(),
            "published_at": published_at,
            "published_ms": published_ms,
            "apk_name": _sanitize_segment(apk_asset.get("name", "mumla-latest-debug.apk"), "mumla-latest-debug.apk"),
            "size": int(apk_asset.get("size", 0)),
            "download_url": apk_asset.get("browser_download_url", ""),
        }
        _cached_release = result
        _cached_release_ts = now
        return result


def ensure_cached_apk(release: dict, min_valid_bytes: int = 100_000) -> Tuple[Path, str]:
    _ensure_data_dirs()
    sha = _sanitize_segment(release.get("sha", "latest"), "latest")
    target = APK_CACHE_DIR / f"mumla-{sha}.apk"
    try:
        if target.exists() and target.stat().st_size >= min_valid_bytes:
            digest = _get_cached_apk_sha256(target)
            if not release.get("sha256"):
                release["sha256"] = digest
            return target, digest
    except OSError:
        pass

    with _apk_lock:
        try:
            if target.exists() and target.stat().st_size >= min_valid_bytes:
                digest = _get_cached_apk_sha256(target)
                if not release.get("sha256"):
                    release["sha256"] = digest
                return target, digest
        except OSError:
            pass

        download_url = release.get("download_url")
        if not download_url:
            raise RuntimeError("Missing APK download_url")

        tmp = APK_CACHE_DIR / f"mumla-{sha}.apk.{secrets.token_hex(4)}.tmp"
        req = urllib.request.Request(download_url, headers={"User-Agent": "mumla-hub/3.0"})
        hasher = hashlib.sha256()
        try:
            with urllib.request.urlopen(req, timeout=120) as resp, open(tmp, "wb") as out:
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    hasher.update(chunk)
                    out.write(chunk)
            digest = hasher.hexdigest()
            expected_sha256 = (release.get("sha256") or "").strip().lower()
            if expected_sha256 and _SHA256_HEX_RE.fullmatch(expected_sha256) and digest != expected_sha256:
                raise RuntimeError(f"APK sha256 mismatch: expected {expected_sha256}, got {digest}")
            os.replace(tmp, target)
            sidecar = target.with_suffix(target.suffix + ".sha256")
            sidecar_tmp = sidecar.with_suffix(".sha256.tmp")
            sidecar_tmp.write_text(digest + "\n", encoding="utf-8")
            os.replace(sidecar_tmp, sidecar)
            release["sha256"] = digest
            # Retain current + previous 1 APK (MAX_CACHED_APKS=2) to avoid TOCTOU race with active downloads
            _prune_cached_apks(keep_target=target)
            return target, digest
        except Exception:
            try:
                tmp.unlink()
            except OSError:
                pass
            raise


def _parse_http_range(range_header: str, file_size: int) -> Optional[Tuple[int, int]]:
    """Parse single-range HTTP Range header. Returns (start, end) inclusive, or None if invalid/unsatisfiable."""
    if not range_header or file_size <= 0:
        return None
    hdr = range_header.strip()
    if not hdr.lower().startswith("bytes="):
        return None
    spec = hdr[6:].strip()
    if "," in spec:
        # Only single-range requests are supported
        return None
    if "-" not in spec:
        return None
    start_s, end_s = spec.split("-", 1)
    start_s = start_s.strip()
    end_s = end_s.strip()
    try:
        if not start_s:
            # Suffix range: bytes=-<length>
            suffix_len = int(end_s)
            if suffix_len <= 0:
                return None
            start = max(0, file_size - suffix_len)
            end = file_size - 1
            return start, end
        start = int(start_s)
        end = file_size - 1 if not end_s else int(end_s)
    except ValueError:
        return None
    if start < 0 or start >= file_size or end < start:
        return None
    end = min(end, file_size - 1)
    return start, end


def _list_local_logs_with_stat(user_filter: str = "", reason_filter: str = "") -> List[Tuple[Path, os.stat_result]]:
    entries: List[Tuple[Path, os.stat_result]] = []
    if not LOG_DIR.exists():
        return entries
    user_needle = user_filter.lower().strip()
    reason_needle = reason_filter.lower().strip()
    for p in LOG_DIR.rglob("*.log"):
        name_lower = p.name.lower()
        if user_needle and user_needle not in name_lower:
            continue
        if reason_needle and f"_{reason_needle}." not in name_lower and reason_needle not in name_lower:
            continue
        try:
            st = p.stat()
        except OSError:
            continue
        entries.append((p, st))
    entries.sort(key=lambda item: (item[1].st_mtime, item[0].name), reverse=True)
    return entries


def _list_local_logs(user_filter: str = "", reason_filter: str = "") -> List[Path]:
    return [p for p, _ in _list_local_logs_with_stat(user_filter=user_filter, reason_filter=reason_filter)]


def _prune_local_logs_locked() -> None:
    try:
        entries = _list_local_logs_with_stat()
        kept: List[Tuple[Path, os.stat_result]] = []
        to_delete: List[Path] = []
        total_bytes = 0

        for idx, (p, st) in enumerate(entries):
            if idx >= MAX_LOCAL_LOGS:
                to_delete.append(p)
                continue
            if idx > 0 and (total_bytes + st.st_size) > MAX_LOG_TOTAL_BYTES:
                to_delete.append(p)
                continue
            kept.append((p, st))
            total_bytes += st.st_size

        for old in to_delete:
            try:
                old.unlink()
            except OSError:
                pass

        for sub in LOG_DIR.iterdir():
            if sub.is_dir():
                try:
                    if not any(sub.iterdir()):
                        sub.rmdir()
                except OSError:
                    pass
    except Exception:
        pass


def _save_local_log(raw: bytes, device: str, reason: str) -> str:
    _ensure_data_dirs()
    now_tw = datetime.datetime.now(tz=_TW_TZ)
    day_dir = now_tw.strftime("%Y-%m-%d")
    ts = now_tw.strftime("%H%M%S")
    ms = f"{now_tw.microsecond // 1000:03d}"
    rand_suffix = secrets.token_hex(2)
    filename = f"{ts}_{ms}_{rand_suffix}_{device}_{reason}.log"

    with _log_lock:
        local_dir = LOG_DIR / day_dir
        local_dir.mkdir(parents=True, exist_ok=True)
        local_file = local_dir / filename
        tmp_file = local_dir / f".{filename}.tmp"
        tmp_file.write_bytes(raw)
        os.replace(tmp_file, local_file)
        _prune_local_logs_locked()

    return f"{day_dir}/{filename}"


def _load_device_health_locked() -> Dict[str, dict]:
    global _device_health_cache
    if _device_health_cache is not None:
        return _device_health_cache
    loaded: Dict[str, dict] = {}
    if HEALTH_FILE.is_file():
        try:
            data = json.loads(HEALTH_FILE.read_text(encoding="utf-8", errors="replace"))
            if isinstance(data, dict):
                loaded = data
        except Exception:
            loaded = {}
    _device_health_cache = loaded
    return loaded


def _update_device_health(snapshots: Dict[str, dict]) -> None:
    if not snapshots:
        return
    _ensure_data_dirs()
    with _health_lock:
        store = _load_device_health_locked()
        for user, snap in snapshots.items():
            prev = store.get(user)
            if isinstance(prev, dict) and snap.get("metrics") is None and "metrics" in prev:
                snap["metrics"] = prev["metrics"]
            store[user] = snap
        # Keep bounded number of tracked devices
        if len(store) > 256:
            ordered = sorted(store.items(), key=lambda kv: kv[1].get("updated_ms", 0), reverse=True)[:256]
            store.clear()
            store.update(ordered)
        tmp = HEALTH_FILE.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(store, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
        os.replace(tmp, HEALTH_FILE)


def _get_device_health_snapshot() -> Dict[str, dict]:
    with _health_lock:
        store = _load_device_health_locked()
        return json.loads(json.dumps(store, ensure_ascii=False))


def _list_gps_dates() -> List[str]:
    if not GPS_DIR.exists():
        return []
    dates = []
    for p in sorted(GPS_DIR.glob("*.jsonl"), reverse=True):
        if re.fullmatch(r"\d{4}-\d{2}-\d{2}", p.stem):
            dates.append(p.stem)
    return dates


def _prune_gps_files_locked() -> None:
    try:
        files = sorted(GPS_DIR.glob("*.jsonl"), reverse=True)
        for old in files[MAX_GPS_DAYS:]:
            try:
                old.unlink()
            except OSError:
                pass
    except Exception:
        pass


def _haversine_km(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    r = 6371.0
    p1 = math.radians(lat1)
    p2 = math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lng2 - lng1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.atan2(math.sqrt(a), math.sqrt(1 - a))


def _save_gps_points(points: list, top_level_metrics: Any = None) -> int:
    if not isinstance(points, list):
        raise ValueError("points must be a list")
    if len(points) > MAX_GPS_POINTS_PER_REQ:
        raise ValueError(f"too_many_gps_points: max {MAX_GPS_POINTS_PER_REQ}")

    validated_top_metrics = _validate_and_sanitize_metrics(top_level_metrics) if top_level_metrics is not None else None

    saved = 0
    by_day: Dict[str, List[dict]] = {}
    health_updates: Dict[str, dict] = {}
    now_ms = int(time.time() * 1000)

    for item in points:
        if not isinstance(item, dict):
            continue
        try:
            lat = float(item["lat"])
            lng = float(item["lng"])
            if not (math.isfinite(lat) and math.isfinite(lng)):
                continue
            if not (-90.0 <= lat <= 90.0 and -180.0 <= lng <= 180.0):
                continue
            if lat == 0.0 and lng == 0.0:
                continue
        except (KeyError, TypeError, ValueError):
            continue

        try:
            ts_ms = int(item.get("ts") or now_ms)
        except (TypeError, ValueError):
            ts_ms = now_ms
        if ts_ms < 1_500_000_000_000:
            ts_ms = now_ms

        try:
            bat = int(item.get("bat", -1))
        except (TypeError, ValueError):
            bat = -1
        bat = max(-1, min(100, bat))

        user = _sanitize_display_text(item.get("user"), 40, fallback="Unknown")
        src = _sanitize_display_text(item.get("src"), 24, fallback="GPS")
        rec: Dict[str, Any] = {
            "user": user,
            "lat": round(lat, 6),
            "lng": round(lng, 6),
            "ts": ts_ms,
            "bat": bat,
            "charging": bool(item.get("charging", False)),
            "src": src,
        }
        if item.get("alt") is not None:
            try:
                alt = float(item["alt"])
                if math.isfinite(alt):
                    rec["alt"] = round(alt, 1)
            except (TypeError, ValueError):
                pass
        if item.get("acc") is not None:
            try:
                acc = float(item["acc"])
                if math.isfinite(acc):
                    rec["acc"] = round(acc, 1)
            except (TypeError, ValueError):
                pass
        if item.get("note"):
            clean_note = _sanitize_display_text(item.get("note"), 48)
            if clean_note:
                rec["note"] = clean_note

        point_metrics = None
        if "metrics" in item and item.get("metrics") is not None:
            point_metrics = _validate_and_sanitize_metrics(item.get("metrics"))
            rec["metrics"] = point_metrics

        day_str = datetime.datetime.fromtimestamp(ts_ms / 1000.0, tz=_TW_TZ).strftime("%Y-%m-%d")
        by_day.setdefault(day_str, []).append(rec)

        effective_metrics = point_metrics if point_metrics is not None else validated_top_metrics
        prev_snap = health_updates.get(user)
        if prev_snap is None or ts_ms >= prev_snap.get("ts", 0):
            snap: Dict[str, Any] = {
                "user": user,
                "ts": ts_ms,
                "updated_ms": now_ms,
                "bat": bat,
                "charging": rec["charging"],
                "src": src,
                "lat": rec["lat"],
                "lng": rec["lng"],
            }
            if effective_metrics is not None:
                snap["metrics"] = effective_metrics
            health_updates[user] = snap
        saved += 1

    if not by_day:
        return 0

    _ensure_data_dirs()
    with _gps_lock:
        for day_str, recs in by_day.items():
            day_file = GPS_DIR / f"{day_str}.jsonl"
            serialized_lines = [
                json.dumps(rec, ensure_ascii=False, separators=(",", ":")) + "\n"
                for rec in recs
            ]
            append_bytes = sum(len(line.encode("utf-8")) for line in serialized_lines)
            existing_size = day_file.stat().st_size if day_file.is_file() else 0
            if existing_size + append_bytes > MAX_GPS_DAY_BYTES:
                raise QuotaExceededError(f"daily GPS quota ({MAX_GPS_DAY_BYTES} bytes) exceeded for {day_str}")
            with open(day_file, "a", encoding="utf-8") as f:
                for line in serialized_lines:
                    f.write(line)
        _prune_gps_files_locked()

    _update_device_health(health_updates)
    return saved


def _load_gps_day(date_str: str) -> dict:
    today_tw = datetime.datetime.now(tz=_TW_TZ).strftime("%Y-%m-%d")
    available_dates = _list_gps_dates()
    if not date_str or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", date_str):
        date_str = available_dates[0] if available_dates else today_tw

    day_file = GPS_DIR / f"{date_str}.jsonl"
    raw_by_user: Dict[str, List[dict]] = {}
    if day_file.is_file():
        with _gps_lock:
            lines = day_file.read_text(encoding="utf-8", errors="replace").splitlines()
        for line in lines:
            line = line.strip()
            if not line:
                continue
            try:
                rec = json.loads(line)
                user = _sanitize_display_text(rec.get("user"), 40, fallback="Unknown")
                rec["user"] = user
                rec["src"] = _sanitize_display_text(rec.get("src"), 24, fallback="GPS")
                if "note" in rec:
                    rec["note"] = _sanitize_display_text(rec.get("note"), 48)
                raw_by_user.setdefault(user, []).append(rec)
            except Exception:
                continue

    health_by_user = _get_device_health_snapshot()
    users_payload = {}
    for user, recs in sorted(raw_by_user.items()):
        recs.sort(key=lambda r: r.get("ts", 0))
        track = []
        dist_km = 0.0
        for r in recs:
            if track and track[-1]["ts"] == r["ts"]:
                track[-1] = r
                continue
            if track:
                seg = _haversine_km(track[-1]["lat"], track[-1]["lng"], r["lat"], r["lng"])
                if seg >= 0.015:  # ignore <15m GPS jitter
                    dist_km += seg
            track.append(r)

        entry = {
            "latest": track[-1],
            "count": len(track),
            "distance_km": round(dist_km, 2),
            "track": track,
        }
        if user in health_by_user and "metrics" in health_by_user[user]:
            entry["health"] = health_by_user[user]["metrics"]
        users_payload[user] = entry

    return {
        "date": date_str,
        "today": today_tw,
        "available_dates": available_dates,
        "server_time_ms": int(time.time() * 1000),
        "users": users_payload,
        "device_health": health_by_user,
    }


def _format_size(num_bytes: int) -> str:
    if num_bytes < 1024:
        return f"{num_bytes} B"
    if num_bytes < 1024 * 1024:
        return f"{num_bytes / 1024:.1f} KB"
    return f"{num_bytes / (1024 * 1024):.2f} MB"


def _render_map_html(prefix: str, csp_nonce: str) -> bytes:
    api_url = f"{prefix}/api/gps"
    logs_url = html.escape(f"{prefix}/logs", quote=True)
    health_url = html.escape(f"{prefix}/api/health", quote=True)
    page = f"""<!doctype html>
<html lang="zh-Hant">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>Mumla 滑雪即時定位地圖</title>
<link rel="stylesheet" href="{LEAFLET_CSS_URL}" integrity="{LEAFLET_CSS_SRI}" crossorigin="">
<style>
  :root {{
    --bg: rgba(15, 23, 42, 0.88);
    --border: rgba(148, 163, 184, 0.25);
    --text: #f8fafc;
    --muted: #94a3b8;
    --accent: #38bdf8;
  }}
  * {{ box-sizing: border-box; }}
  html, body, #map {{ margin:0; padding:0; width:100%; height:100%; background:#0f172a; font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; }}
  .topbar {{
    position:fixed; top:10px; left:10px; right:10px; z-index:1000;
    display:flex; gap:8px; align-items:center; flex-wrap:wrap;
    background:var(--bg); backdrop-filter:blur(12px); -webkit-backdrop-filter:blur(12px);
    border:1px solid var(--border); border-radius:14px; padding:8px 12px; color:var(--text);
    box-shadow:0 8px 24px rgba(0,0,0,0.35);
  }}
  .title {{ font-weight:700; font-size:15px; letter-spacing:0.3px; margin-right:auto; display:flex; align-items:center; gap:6px; }}
  .dot-live {{ width:8px; height:8px; border-radius:50%; background:#22c55e; box-shadow:0 0 8px #22c55e; }}
  select, button, .link-btn {{
    background:rgba(30,41,59,0.9); color:var(--text); border:1px solid var(--border);
    border-radius:9px; padding:6px 10px; font-size:13px; cursor:pointer; text-decoration:none;
  }}
  button:active {{ transform:scale(0.97); }}
  .panel {{
    position:fixed; bottom:12px; left:10px; right:10px; z-index:1000;
    max-height:38vh; overflow-y:auto;
    background:var(--bg); backdrop-filter:blur(12px); -webkit-backdrop-filter:blur(12px);
    border:1px solid var(--border); border-radius:16px; padding:10px 12px; color:var(--text);
    box-shadow:0 8px 30px rgba(0,0,0,0.45);
  }}
  .panel-head {{ display:flex; justify-content:space-between; align-items:center; margin-bottom:8px; font-size:12px; color:var(--muted); }}
  .skiers {{ display:grid; grid-template-columns:repeat(auto-fill, minmax(220px, 1fr)); gap:8px; }}
  .card {{
    display:flex; align-items:center; gap:10px; padding:8px 10px;
    background:rgba(30,41,59,0.75); border:1px solid var(--border); border-radius:12px; cursor:pointer;
  }}
  .card:hover {{ border-color:var(--accent); }}
  .badge {{
    width:32px; height:32px; border-radius:50%; display:flex; align-items:center; justify-content:center;
    font-weight:700; font-size:13px; color:#fff; flex-shrink:0; border:2px solid rgba(255,255,255,0.85);
  }}
  .info {{ flex:1; min-width:0; }}
  .name-row {{ display:flex; align-items:center; gap:6px; font-weight:600; font-size:14px; }}
  .sub-row {{ font-size:11px; color:var(--muted); margin-top:2px; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }}
  .bat {{ font-size:11px; padding:1px 6px; border-radius:99px; background:rgba(34,197,94,0.2); color:#86efac; }}
  .bat.low {{ background:rgba(245,158,11,0.25); color:#fcd34d; }}
  .bat.crit {{ background:rgba(239,68,68,0.25); color:#fca5a5; }}
  .track-toggle {{ accent-color:var(--accent); width:16px; height:16px; cursor:pointer; }}
  .skier-pin {{
    display:flex; flex-direction:column; align-items:center; transform:translate(-50%,-100%);
  }}
  .pin-pill {{
    padding:3px 8px; border-radius:99px; color:#fff; font-weight:700; font-size:12px;
    white-space:nowrap; border:2px solid #fff; box-shadow:0 3px 10px rgba(0,0,0,0.45);
  }}
  .pin-arrow {{
    width:0; height:0; border-left:6px solid transparent; border-right:6px solid transparent;
    border-top:7px solid #fff; margin-top:-1px;
  }}
  .nav-btn {{
    display:inline-block; margin-top:8px; padding:6px 10px; border-radius:8px;
    background:#2563eb; color:#fff !important; text-decoration:none; font-size:12px; font-weight:600;
  }}
  .leaflet-top.leaflet-right {{ top:68px; }}
  .empty {{ text-align:center; color:var(--muted); font-size:13px; padding:10px 0; }}
  .popup-box {{ font-size:13px; line-height:1.5; }}
</style>
</head>
<body>
<div id="map"></div>

<div class="topbar">
  <div class="title"><span class="dot-live"></span> 滑雪隊友定位</div>
  <select id="dateSelect" title="選擇日期"></select>
  <button id="fitBtn" type="button">置中全員</button>
  <button id="refreshBtn" type="button">更新</button>
  <a class="link-btn" href="{health_url}">Health</a>
  <a class="link-btn" href="{logs_url}">Log</a>
</div>

<div class="panel">
  <div class="panel-head">
    <span id="statusText">載入中...</span>
    <span>勾選 = 顯示整日軌跡</span>
  </div>
  <div class="skiers" id="skierList"></div>
</div>

<script src="{LEAFLET_JS_URL}" integrity="{LEAFLET_JS_SRI}" crossorigin=""></script>
<script nonce="{csp_nonce}">
const API_URL = {json.dumps(api_url)};
const COLORS = ['#ef4444','#3b82f6','#22c55e','#f59e0b','#a855f7','#ec4899','#14b8a6','#f97316'];

function escapeHtml(value) {{
  return String(value ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}}

const googleHybrid = L.tileLayer('https://mt1.google.com/vt/lyrs=y&x={{x}}&y={{y}}&z={{z}}', {{
  maxZoom: 20, attribution: 'Google Satellite'
}});
const googleStreets = L.tileLayer('https://mt1.google.com/vt/lyrs=m&x={{x}}&y={{y}}&z={{z}}', {{
  maxZoom: 20, attribution: 'Google Maps'
}});
const openTopo = L.tileLayer('https://{{s}}.tile.opentopomap.org/{{z}}/{{x}}/{{y}}.png', {{
  maxZoom: 17, attribution: 'OpenTopoMap'
}});
const snowPistes = L.tileLayer('https://tiles.opensnowmap.org/pistes/{{z}}/{{x}}/{{y}}.png', {{
  maxZoom: 18, opacity: 0.85, attribution: 'OpenSnowMap'
}});

const map = L.map('map', {{
  center: [36.70, 137.84],
  zoom: 13,
  zoomControl: false,
  layers: [googleHybrid, snowPistes]
}});
L.control.layers(
  {{ '🛰️ Google 衛星混合': googleHybrid, '🗺️ Google 街道': googleStreets, '⛰️ 等高線地形': openTopo }},
  {{ '🎿 滑雪道 / 纜車 (OpenSnowMap)': snowPistes }},
  {{ position: 'topright' }}
).addTo(map);

const userLayers = {{}};
const trackVisible = {{}};
let hasAutoFit = false;
let currentDate = '';

function colorFor(user) {{
  let h = 0;
  for (let i = 0; i < user.length; i++) h = (h * 31 + user.charCodeAt(i)) >>> 0;
  return COLORS[h % COLORS.length];
}}

function relTime(tsMs, nowMs) {{
  const diffSec = Math.max(0, Math.floor((nowMs - tsMs) / 1000));
  if (diffSec < 60) return diffSec + ' 秒前';
  const min = Math.floor(diffSec / 60);
  if (min < 60) return min + ' 分前';
  const hr = Math.floor(min / 60);
  if (hr < 24) return hr + ' 小時前';
  return Math.floor(hr / 24) + ' 天前';
}}

function fmtTime(tsMs) {{
  return new Date(tsMs).toLocaleTimeString('zh-TW', {{ hour12: false, hour:'2-digit', minute:'2-digit', second:'2-digit' }});
}}

function fitAll() {{
  const pts = [];
  Object.values(userLayers).forEach(u => {{
    if (u.latest) pts.push([u.latest.lat, u.latest.lng]);
  }});
  if (pts.length === 1) {{
    map.setView(pts[0], 15);
  }} else if (pts.length > 1) {{
    map.fitBounds(pts, {{ padding: [70, 140], maxZoom: 16 }});
  }}
}}

function clearLayers() {{
  Object.values(userLayers).forEach(u => {{
    if (u.marker) map.removeLayer(u.marker);
    if (u.polyline) map.removeLayer(u.polyline);
  }});
  Object.keys(userLayers).forEach(k => delete userLayers[k]);
}}

function buildPopupNode(user, u, serverTimeMs) {{
  const latest = u.latest;
  const box = document.createElement('div');
  box.className = 'popup-box';

  const headerLine = document.createElement('div');
  const b = document.createElement('b');
  b.textContent = user;
  headerLine.appendChild(b);
  headerLine.appendChild(document.createTextNode(` (${{latest.src || 'GPS'}})`));
  box.appendChild(headerLine);

  const timeLine = document.createElement('div');
  timeLine.textContent = `🕒 ${{fmtTime(latest.ts)}} (${{relTime(latest.ts, serverTimeMs)}})`;
  box.appendChild(timeLine);

  const altStr = latest.alt !== undefined ? ` · 海拔 ${{Number(latest.alt)}}m` : '';
  const batText = latest.bat >= 0 ? `${{Number(latest.bat)}}%${{latest.charging ? ' 充電中' : ''}}` : '未知';
  const batLine = document.createElement('div');
  batLine.textContent = `🔋 ${{batText}}${{altStr}}`;
  box.appendChild(batLine);

  const distLine = document.createElement('div');
  distLine.textContent = `🎿 今日軌跡：${{Number(u.distance_km)}} km (${{Number(u.count)}} 點)`;
  box.appendChild(distLine);

  if (latest.note) {{
    const noteLine = document.createElement('div');
    noteLine.textContent = `📝 ${{latest.note}}`;
    box.appendChild(noteLine);
  }}

  if (u.health && typeof u.health === 'object') {{
    const parts = [];
    if (u.health.rtt_ms !== undefined) parts.push(`RTT ${{u.health.rtt_ms}}ms`);
    if (u.health.packet_loss_pct !== undefined) parts.push(`掉包 ${{u.health.packet_loss_pct}}%`);
    if (u.health.reconnects !== undefined) parts.push(`重連 ${{u.health.reconnects}}`);
    if (parts.length) {{
      const hLine = document.createElement('div');
      hLine.textContent = `📡 ${{parts.join(' · ')}}`;
      box.appendChild(hLine);
    }}
  }}

  const latNum = Number(latest.lat);
  const lngNum = Number(latest.lng);
  if (Number.isFinite(latNum) && Number.isFinite(lngNum)) {{
    const navLink = document.createElement('a');
    navLink.className = 'nav-btn';
    navLink.href = `https://www.google.com/maps/search/?api=1&query=${{encodeURIComponent(latNum + ',' + lngNum)}}`;
    navLink.target = '_blank';
    navLink.rel = 'noopener noreferrer';
    navLink.textContent = '🧭 在 Google 地圖導航';
    box.appendChild(navLink);
  }}
  return box;
}}

async function loadGps(selectedDate) {{
  try {{
    const url = selectedDate ? `${{API_URL}}?date=${{encodeURIComponent(selectedDate)}}` : API_URL;
    const res = await fetch(url, {{ cache: 'no-store' }});
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const data = await res.json();

    const dateSel = document.getElementById('dateSelect');
    const dates = data.available_dates.length ? data.available_dates.slice() : [data.date];
    if (!dates.includes(data.date)) dates.unshift(data.date);
    dateSel.textContent = '';
    dates.forEach(d => {{
      const opt = document.createElement('option');
      opt.value = d;
      opt.textContent = d;
      if (d === data.date) opt.selected = true;
      dateSel.appendChild(opt);
    }});
    currentDate = data.date;

    clearLayers();
    const listEl = document.getElementById('skierList');
    const names = Object.keys(data.users || {{}});

    document.getElementById('statusText').textContent =
      `${{data.date}} · ${{names.length}} 人 · 更新於 ${{fmtTime(data.server_time_ms)}}`;

    listEl.textContent = '';
    if (!names.length) {{
      const emptyEl = document.createElement('div');
      emptyEl.className = 'empty';
      emptyEl.textContent = '今日尚無 GPS 定位紀錄';
      listEl.appendChild(emptyEl);
      return;
    }}

    names.forEach(user => {{
      const u = data.users[user];
      const latest = u.latest;
      const color = colorFor(user);
      if (trackVisible[user] === undefined) trackVisible[user] = true;

      const latlngs = u.track.map(p => [p.lat, p.lng]);
      const polyline = L.polyline(latlngs, {{
        color, weight: 4, opacity: 0.85, lineJoin: 'round'
      }});
      if (trackVisible[user] && latlngs.length > 1) polyline.addTo(map);

      const batLabel = latest.bat >= 0 ? `${{Number(latest.bat)}}%${{latest.charging ? '⚡' : ''}}` : '';
      const safePinText = escapeHtml(batLabel ? `${{user}} ${{batLabel}}` : user);
      const icon = L.divIcon({{
        className: '',
        html: `<div class="skier-pin"><div class="pin-pill" style="background:${{escapeHtml(color)}}">${{safePinText}}</div><div class="pin-arrow"></div></div>`,
        iconSize: [0, 0]
      }});

      const popupNode = buildPopupNode(user, u, data.server_time_ms);
      const marker = L.marker([latest.lat, latest.lng], {{ icon }}).bindPopup(popupNode).addTo(map);
      userLayers[user] = {{ marker, polyline, latest }};

      const batCls = latest.bat >= 0 && latest.bat <= 10 ? 'crit' : (latest.bat >= 0 && latest.bat <= 20 ? 'low' : '');
      const card = document.createElement('div');
      card.className = 'card';

      const badge = document.createElement('div');
      badge.className = 'badge';
      badge.style.background = color;
      badge.textContent = user.slice(0, 2).toUpperCase();

      const info = document.createElement('div');
      info.className = 'info';

      const nameRow = document.createElement('div');
      nameRow.className = 'name-row';
      const nameSpan = document.createElement('span');
      nameSpan.textContent = user;
      nameRow.appendChild(nameSpan);
      if (batLabel) {{
        const batSpan = document.createElement('span');
        batSpan.className = batCls ? `bat ${{batCls}}` : 'bat';
        batSpan.textContent = batLabel;
        nameRow.appendChild(batSpan);
      }}

      const subRow = document.createElement('div');
      subRow.className = 'sub-row';
      subRow.textContent = `${{relTime(latest.ts, data.server_time_ms)}} · ${{Number(u.distance_km)}}km (${{Number(u.count)}}點)`;

      info.appendChild(nameRow);
      info.appendChild(subRow);

      const toggle = document.createElement('input');
      toggle.className = 'track-toggle';
      toggle.type = 'checkbox';
      toggle.checked = Boolean(trackVisible[user]);
      toggle.title = '顯示軌跡';
      toggle.addEventListener('change', (e) => {{
        trackVisible[user] = e.target.checked;
        if (e.target.checked) polyline.addTo(map);
        else map.removeLayer(polyline);
      }});

      card.appendChild(badge);
      card.appendChild(info);
      card.appendChild(toggle);
      card.addEventListener('click', (e) => {{
        if (e.target.tagName === 'INPUT') return;
        map.flyTo([latest.lat, latest.lng], Math.max(map.getZoom(), 15), {{ duration: 0.6 }});
        marker.openPopup();
      }});
      listEl.appendChild(card);
    }});

    if (!hasAutoFit) {{
      fitAll();
      hasAutoFit = true;
    }}
  }} catch (err) {{
    document.getElementById('statusText').textContent = '更新失敗：' + err.message;
  }}
}}

document.getElementById('dateSelect').addEventListener('change', (e) => {{
  hasAutoFit = false;
  loadGps(e.target.value);
}});
document.getElementById('fitBtn').addEventListener('click', fitAll);
document.getElementById('refreshBtn').addEventListener('click', () => loadGps(currentDate));

loadGps('');
setInterval(() => loadGps(currentDate), 30000);
</script>
</body>
</html>
"""
    return page.encode("utf-8")


class BoundedThreadingHTTPServer(ThreadingHTTPServer):
    """ThreadingHTTPServer with a strict upper bound on concurrent active request threads."""

    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address, RequestHandlerClass, max_concurrent: int = MAX_CONCURRENT_REQUESTS):
        self._max_concurrent = max(1, int(max_concurrent))
        self._semaphore = threading.BoundedSemaphore(self._max_concurrent)
        super().__init__(server_address, RequestHandlerClass)

    def process_request(self, request, client_address):
        if not self._semaphore.acquire(blocking=False):
            try:
                request.settimeout(2.0)
                body = b'{"error":"server_busy"}'
                resp = (
                    b"HTTP/1.1 503 Service Unavailable\r\n"
                    b"Content-Type: application/json; charset=utf-8\r\n"
                    + f"Content-Length: {len(body)}\r\n".encode("ascii")
                    + b"Connection: close\r\n\r\n"
                    + body
                )
                request.sendall(resp)
            except Exception:
                pass
            finally:
                self.shutdown_request(request)
            return

        try:
            super().process_request(request, client_address)
        except Exception:
            self._semaphore.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._semaphore.release()


class HubHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self) -> None:
        super().setup()
        try:
            self.request.settimeout(SOCKET_TIMEOUT_SEC)
        except Exception:
            pass

    def _client_ip(self) -> str:
        if TRUST_PROXY_HEADERS:
            xff = (self.headers.get("X-Forwarded-For") or "").split(",")[0].strip()
            if xff:
                return xff
        if self.client_address:
            return str(self.client_address[0])
        return "unknown"

    def _split_path(self) -> Tuple[str, str, dict]:
        parsed = urllib.parse.urlsplit(self.path)
        raw_path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)
        prefix = ""
        if raw_path == "/mumla" or raw_path.startswith("/mumla/"):
            prefix = "/mumla"
            norm = raw_path[len("/mumla"):] or "/"
        else:
            norm = raw_path or "/"
        norm = norm.rstrip("/") or "/"
        return prefix, norm, query

    def _send_security_headers(self) -> None:
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")

    def _send_json(self, code: int, obj: dict, extra_headers: Optional[Dict[str, str]] = None) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        if code >= 400:
            self.close_connection = True
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if code >= 400:
            self.send_header("Connection", "close")
        self._send_security_headers()
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _send_rate_limited(self, retry_after: int) -> None:
        self._send_json(
            429,
            {"error": "too_many_auth_failures", "retry_after_sec": retry_after},
            extra_headers={"Retry-After": str(retry_after)},
        )

    def _send_basic_auth_challenge(self) -> None:
        body = b"Unauthorized: please enter Mumla Hub view password.\n"
        self.close_connection = True
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Basic realm="Mumla Hub", charset="UTF-8"')
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self._send_security_headers()
        self.end_headers()
        self.wfile.write(body)

    def _require_read_auth(self) -> bool:
        expected = _get_view_secret()
        if expected is None:
            self._send_json(503, {
                "error": "server_misconfigured",
                "detail": "LOG_VIEW_PASSWORD must be configured with at least 16 characters",
            })
            return False

        ip = self._client_ip()
        limited, retry_after = _auth_rate_limiter.is_limited(ip)
        if limited:
            self._send_rate_limited(retry_after)
            return False

        header_token = self.headers.get("X-Mumla-Token", "")
        if header_token and _verify_secret(header_token, expected):
            return True

        auth = self.headers.get("Authorization", "")
        if auth.startswith("Basic "):
            try:
                decoded = base64.b64decode(auth[6:].strip()).decode("utf-8", errors="replace")
                if ":" in decoded:
                    user_part, pass_part = decoded.split(":", 1)
                    if _verify_secret(pass_part, expected) or _verify_secret(user_part, expected):
                        return True
            except Exception:
                pass

        now_limited, retry_after = _auth_rate_limiter.record_failure(ip)
        if now_limited:
            self._send_rate_limited(retry_after)
        else:
            self._send_basic_auth_challenge()
        return False

    def _require_write_auth(self) -> bool:
        expected = _get_write_secret()
        if expected is None:
            self._send_json(503, {
                "error": "server_misconfigured",
                "detail": "HUB_TOKEN must be configured with at least 16 characters",
            })
            return False

        ip = self._client_ip()
        limited, retry_after = _auth_rate_limiter.is_limited(ip)
        if limited:
            self._send_rate_limited(retry_after)
            return False

        provided = self.headers.get("X-Mumla-Token", "")
        if _verify_secret(provided, expected):
            return True

        now_limited, retry_after = _auth_rate_limiter.record_failure(ip)
        if now_limited:
            self._send_rate_limited(retry_after)
        else:
            self._send_json(401, {"error": "unauthorized"})
        return False

    def _send_log_file(self, file_path: Path, download: bool = False) -> None:
        try:
            data = file_path.read_bytes()
        except OSError:
            self._send_json(404, {"error": "not_found"})
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self._send_security_headers()
        if download:
            safe_name = _sanitize_segment(file_path.name, "log.txt")
            self.send_header("Content-Disposition", f'attachment; filename="{safe_name}"')
        self.end_headers()
        self.wfile.write(data)

    def _send_logs_index(self, prefix: str, query: dict) -> None:
        user_filter = (query.get("user", [""])[0] or "").strip()
        reason_filter = (query.get("reason", [""])[0] or "").strip()
        entries = _list_local_logs_with_stat(user_filter=user_filter, reason_filter=reason_filter)
        fmt = (query.get("format", [""])[0] or "").lower()

        if fmt == "json":
            items = []
            for p, st in entries:
                try:
                    rel = p.relative_to(LOG_DIR).as_posix()
                except ValueError:
                    continue
                mtime_tw = datetime.datetime.fromtimestamp(st.st_mtime, tz=_TW_TZ).strftime("%Y-%m-%d %H:%M:%S +0800")
                items.append({
                    "path": rel,
                    "name": p.name,
                    "size": st.st_size,
                    "mtime": mtime_tw,
                    "url": f"{prefix}/logs/{rel}",
                })
            self._send_json(200, {"count": len(items), "logs": items})
            return

        rows = []
        for p, st in entries:
            try:
                rel = p.relative_to(LOG_DIR).as_posix()
            except ValueError:
                continue
            rel_quoted = urllib.parse.quote(rel, safe="/")
            mtime_tw = datetime.datetime.fromtimestamp(st.st_mtime, tz=_TW_TZ).strftime("%Y-%m-%d %H:%M:%S")
            view_url = html.escape(f"{prefix}/logs/{rel_quoted}", quote=True)
            dl_url = html.escape(f"{prefix}/logs/{rel_quoted}?download=1", quote=True)
            rows.append(
                f"<tr>"
                f"<td><a href=\"{view_url}\">{html.escape(rel)}</a></td>"
                f"<td class=\"meta\">{mtime_tw}</td>"
                f"<td class=\"meta\">{_format_size(st.st_size)}</td>"
                f"<td><a class=\"btn\" href=\"{dl_url}\">下載</a></td>"
                f"</tr>"
            )

        table_body = "\n".join(rows) if rows else '<tr><td colspan="4" class="meta">目前尚無任何 Log 紀錄</td></tr>'
        latest_url = html.escape(f"{prefix}/logs/latest", quote=True)
        json_url = html.escape(f"{prefix}/logs?format=json", quote=True)
        map_url = html.escape(f"{prefix}/map", quote=True)
        health_url = html.escape(f"{prefix}/api/health", quote=True)
        crash_url = html.escape(f"{prefix}/logs?reason=crash", quote=True)
        page = f"""<!doctype html>
<html lang="zh-Hant">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Mumla Logs</title>
<style>
  body {{ font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; background:#111; color:#eee; margin:0; padding:16px; }}
  h1 {{ font-size:20px; margin:0 0 12px; }}
  .bar {{ display:flex; gap:10px; flex-wrap:wrap; margin-bottom:14px; }}
  a {{ color:#58a6ff; text-decoration:none; }}
  a:hover {{ text-decoration:underline; }}
  .btn {{ display:inline-block; padding:4px 10px; border:1px solid #30363d; border-radius:6px; background:#21262d; color:#f0f6fc; font-size:13px; }}
  table {{ width:100%; border-collapse:collapse; font-size:14px; }}
  th, td {{ text-align:left; padding:8px 6px; border-bottom:1px solid #262c36; word-break:break-all; }}
  .meta {{ color:#8b949e; white-space:nowrap; font-size:12px; }}
</style>
</head>
<body>
  <h1>Mumla 診斷日誌 ({len(rows)} 筆)</h1>
  <div class="bar">
    <a class="btn" href="{map_url}">🗺️ 即時滑雪地圖</a>
    <a class="btn" href="{health_url}">📡 裝置健康指標</a>
    <a class="btn" href="{latest_url}">查看最新一筆 Log</a>
    <a class="btn" href="{crash_url}">只看 Crash</a>
    <a class="btn" href="{json_url}">JSON 清單</a>
  </div>
  <table>
    <thead><tr><th>檔案</th><th>時間 (GMT+8)</th><th>大小</th><th>操作</th></tr></thead>
    <tbody>{table_body}</tbody>
  </table>
</body>
</html>
""".encode("utf-8")

        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(page)))
        self.send_header("Cache-Control", "no-store")
        self.send_header(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
        )
        self._send_security_headers()
        self.end_headers()
        self.wfile.write(page)

    def _serve_apk(self, head_only: bool = False) -> None:
        try:
            rel = fetch_latest_release()
            apk_path, sha256 = ensure_cached_apk(rel)
            file_size = apk_path.stat().st_size
        except Exception as e:
            print(f"[mumla-hub] /latest.apk error: {e}", flush=True)
            self._send_json(502, {"error": str(e)})
            return

        range_header = self.headers.get("Range")
        start = 0
        end = file_size - 1
        status_code = 200

        if range_header:
            parsed_range = _parse_http_range(range_header, file_size)
            if parsed_range is None:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{file_size}")
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", "0")
                self._send_security_headers()
                self.end_headers()
                return
            start, end = parsed_range
            status_code = 206

        content_len = (end - start + 1) if file_size > 0 else 0
        safe_apk_name = _sanitize_segment(rel.get("apk_name", "mumla-latest-debug.apk"), "mumla-latest-debug.apk")

        self.send_response(status_code)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Disposition", f'attachment; filename="{safe_apk_name}"')
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(content_len))
        if status_code == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{file_size}")
        self.send_header("X-Mumla-Sha", rel.get("sha", ""))
        self.send_header("X-Mumla-Sha256", sha256)
        self.send_header("ETag", f'"{sha256}"')
        self._send_security_headers()
        self.end_headers()

        if head_only or content_len == 0:
            return

        remaining = content_len
        with open(apk_path, "rb") as f:
            f.seek(start)
            while remaining > 0:
                chunk = f.read(min(65536, remaining))
                if not chunk:
                    break
                self.wfile.write(chunk)
                remaining -= len(chunk)

    def do_HEAD(self) -> None:
        _, route, _ = self._split_path()
        if route in ("/", "/health"):
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", "0")
            self._send_security_headers()
            self.end_headers()
            return
        if route in ("/latest.apk", "/api/apk/latest.apk"):
            self._serve_apk(head_only=True)
            return
        self.send_response(404)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self) -> None:
        prefix, route, query = self._split_path()

        if route in ("/", "/health"):
            self._send_json(200, {
                "status": "ok",
                "repo": GITHUB_REPO,
                "tag": RELEASE_TAG,
                "write_auth_ready": _get_write_secret() is not None,
                "view_auth_ready": _get_view_secret() is not None,
            })
            return

        if route in ("/latest", "/api/apk/latest"):
            try:
                rel = fetch_latest_release()
                sha256 = rel.get("sha256") or ""
                if not sha256:
                    cached = APK_CACHE_DIR / f"mumla-{_sanitize_segment(rel.get('sha', 'latest'), 'latest')}.apk"
                    if cached.is_file():
                        try:
                            sha256 = _get_cached_apk_sha256(cached)
                            rel["sha256"] = sha256
                        except OSError:
                            pass
                public_meta = {
                    "sha": rel["sha"],
                    "sha256": sha256,
                    "tag": rel["tag"],
                    "title": rel["title"],
                    "notes": rel["notes"],
                    "published_at": rel["published_at"],
                    "published_ms": rel["published_ms"],
                    "apk_name": rel["apk_name"],
                    "size": rel["size"],
                }
                self._send_json(200, public_meta)
            except Exception as e:
                print(f"[mumla-hub] {route} error: {e}", flush=True)
                self._send_json(502, {"error": str(e)})
            return

        if route in ("/latest.apk", "/api/apk/latest.apk"):
            self._serve_apk(head_only=False)
            return

        if route == "/map":
            if not self._require_read_auth():
                return
            nonce = secrets.token_urlsafe(16)
            page = _render_map_html(prefix, nonce)
            csp = (
                f"default-src 'self'; "
                f"script-src 'nonce-{nonce}' https://unpkg.com; "
                f"style-src 'unsafe-inline' https://unpkg.com; "
                f"img-src 'self' data: https://mt1.google.com https://*.tile.opentopomap.org "
                f"https://tiles.opensnowmap.org https://unpkg.com; "
                f"connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; object-src 'none'"
            )
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(page)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Security-Policy", csp)
            self._send_security_headers()
            self.end_headers()
            self.wfile.write(page)
            return

        if route == "/api/gps":
            if not self._require_read_auth():
                return
            date_str = (query.get("date", [""])[0] or "").strip()
            self._send_json(200, _load_gps_day(date_str))
            return

        if route == "/api/health":
            if not self._require_read_auth():
                return
            devices = _get_device_health_snapshot()
            self._send_json(200, {
                "status": "ok",
                "server_time_ms": int(time.time() * 1000),
                "device_count": len(devices),
                "devices": devices,
            })
            return

        if route == "/logs" or route.startswith("/logs/"):
            if not self._require_read_auth():
                return

            if route == "/logs":
                self._send_logs_index(prefix, query)
                return

            if route == "/logs/latest":
                user_filter = (query.get("user", [""])[0] or "").strip()
                reason_filter = (query.get("reason", [""])[0] or "").strip()
                files = _list_local_logs(user_filter=user_filter, reason_filter=reason_filter)
                if not files:
                    self._send_json(404, {"error": "no_logs_found"})
                    return
                download = (query.get("download", ["0"])[0] == "1")
                self._send_log_file(files[0], download=download)
                return

            rel_req = urllib.parse.unquote(route[len("/logs/"):])
            try:
                base_resolved = LOG_DIR.resolve()
                target = (LOG_DIR / rel_req).resolve()
                if not target.is_relative_to(base_resolved) or not target.is_file() or target.suffix != ".log":
                    self._send_json(404, {"error": "not_found"})
                    return
                download = (query.get("download", ["0"])[0] == "1")
                self._send_log_file(target, download=download)
            except Exception:
                self._send_json(404, {"error": "not_found"})
            return

        self._send_json(404, {"error": "not_found"})

    def _read_request_body(self, max_compressed: int, max_decompressed: int) -> Optional[bytes]:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send_json(400, {"error": "invalid_content_length"})
            return None

        if length <= 0 or length > max_compressed:
            self._send_json(413, {"error": "payload_too_large_or_empty"})
            return None

        raw = self.rfile.read(length)
        if len(raw) != length:
            self._send_json(400, {"error": "incomplete_request_body"})
            return None

        encoding = (self.headers.get("Content-Encoding") or "").strip().lower()
        if encoding == "gzip":
            try:
                raw = _decompress_gzip_limited(raw, max_decompressed)
            except PayloadTooLargeError:
                self._send_json(413, {"error": "decompressed_too_large"})
                return None
            except InvalidGzipError:
                self._send_json(400, {"error": "invalid_gzip"})
                return None
        elif encoding not in ("", "identity"):
            self._send_json(415, {"error": "unsupported_content_encoding"})
            return None

        if len(raw) > max_decompressed:
            self._send_json(413, {"error": "decompressed_too_large"})
            return None

        return raw

    def do_POST(self) -> None:
        _, route, _ = self._split_path()
        if route not in ("/log", "/gps"):
            self._send_json(404, {"error": "not_found"})
            return

        if not self._require_write_auth():
            return

        if route == "/gps":
            raw = self._read_request_body(MAX_GPS_BODY_BYTES, MAX_GPS_DECOMPRESSED_BYTES)
            if raw is None:
                return
            try:
                payload = json.loads(raw.decode("utf-8"))
                top_metrics = None
                if isinstance(payload, list):
                    points = payload
                elif isinstance(payload, dict):
                    top_metrics = payload.get("metrics")
                    if "points" in payload:
                        points = payload.get("points")
                    else:
                        points = [payload]
                else:
                    raise ValueError("payload must be a JSON object or array")
                saved = _save_gps_points(points, top_level_metrics=top_metrics)
                if saved == 0:
                    self._send_json(400, {"error": "no_valid_gps_points"})
                    return
                self._send_json(200, {"status": "ok", "saved": saved})
            except PayloadTooLargeError as e:
                self._send_json(413, {"error": str(e)})
            except QuotaExceededError as e:
                self._send_json(413, {"error": str(e)})
            except Exception as e:
                self._send_json(400, {"error": f"invalid_gps_json: {e}"})
            return

        # route == "/log"
        raw = self._read_request_body(MAX_LOG_BYTES, MAX_LOG_DECOMPRESSED_BYTES)
        if raw is None:
            return

        device = _sanitize_segment(self.headers.get("X-Device-Name", ""), "device")
        reason = _sanitize_segment(self.headers.get("X-Log-Reason", ""), "manual")
        rel_path = _save_local_log(raw, device, reason)

        print(f"[mumla-hub] Saved log {rel_path} ({len(raw)} bytes)", flush=True)
        self._send_json(200, {
            "status": "ok",
            "path": rel_path,
            "bytes": len(raw),
        })

    def log_message(self, fmt: str, *args) -> None:
        print(f"[mumla-hub] {self.address_string()} - {fmt % args}", flush=True)


def _log_startup_security_warnings() -> None:
    if _get_write_secret() is None:
        print(
            f"[mumla-hub] ERROR: HUB_TOKEN is unset or shorter than {MIN_TOKEN_LEN} chars! "
            "Write endpoints (/log, /gps) will FAIL-CLOSED with 503 Service Unavailable.",
            flush=True,
        )
    if _get_view_secret() is None:
        print(
            f"[mumla-hub] ERROR: LOG_VIEW_PASSWORD is unset or shorter than {MIN_VIEW_PASSWORD_LEN} chars "
            f"(ALLOW_SHARED_VIEW_TOKEN={ALLOW_SHARED_VIEW_TOKEN})! "
            "View endpoints (/logs, /map, /api/gps, /api/health) will FAIL-CLOSED with 503 Service Unavailable.",
            flush=True,
        )
    elif not LOG_VIEW_PASSWORD and ALLOW_SHARED_VIEW_TOKEN:
        print(
            "[mumla-hub] WARNING: LOG_VIEW_PASSWORD is not set; reusing HUB_TOKEN because "
            "ALLOW_SHARED_VIEW_TOKEN=true. Strongly recommend separating HUB_TOKEN and LOG_VIEW_PASSWORD.",
            flush=True,
        )


def main() -> None:
    _ensure_data_dirs()
    _log_startup_security_warnings()
    server = BoundedThreadingHTTPServer(("0.0.0.0", PORT), HubHandler, max_concurrent=MAX_CONCURRENT_REQUESTS)
    print(
        f"[mumla-hub] Listening on 0.0.0.0:{PORT} (max_concurrent={MAX_CONCURRENT_REQUESTS}, "
        f"timeout={SOCKET_TIMEOUT_SEC}s) | repo={GITHUB_REPO} ({RELEASE_TAG}) | logs={LOG_DIR} | gps={GPS_DIR}",
        flush=True,
    )
    server.serve_forever()


if __name__ == "__main__":
    main()
