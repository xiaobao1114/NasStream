#!/usr/bin/env python3
"""NasStream — Lightweight self-hosted NAS video streaming hub.

Features:
  - Multi-threaded HTTP/1.1 + Range (206) streaming & Blu-ray .m2ts lossless FFmpeg remux
  - Mixed short/long video waterfall & vertical feed Web UI + native Android client API
  - SSD thumbnail cache + stale-while-revalidate (SWR) library snapshot
  - Kodi/Emby .nfo metadata, poster/fanart & external .srt/.vtt/.ass subtitle support
  - Optional real-time AI bilingual subtitles (Whisper ASR + OpenAI-compatible LLM)
  - SQLite WAL watch history, resume position, likes/favorites & multi-device sync
  - Optional auto-cleanup of watched-and-unliked videos (read-only library & hardlink safe)
  - Isolated temporary H5 share links (/s/<token>) & LAN/WAN auth
"""
import hashlib
import hmac
import html
import http.cookies
import http.server
import ipaddress
import json
import math
import mimetypes
import os
import re
import secrets
import shutil
import socketserver
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.parse
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime

try:
    import yaml
except ImportError:
    yaml = None

try:
    import requests
except ImportError:
    requests = None

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(SCRIPT_DIR)


def _env_bool(name, default):
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


def _env_int(name, default):
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    try:
        return int(float(raw.strip()))
    except ValueError:
        return default


def _env_float(name, default):
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    try:
        return float(raw.strip())
    except ValueError:
        return default


def _find_config_file():
    env_cfg = (os.environ.get("NASSTREAM_CONFIG") or "").strip()
    if env_cfg:
        return os.path.abspath(os.path.expanduser(env_cfg))
    for cand in (
        os.path.join(os.getcwd(), "config.yaml"),
        os.path.join(REPO_ROOT, "config.yaml"),
        os.path.join(SCRIPT_DIR, "config.yaml"),
    ):
        if os.path.isfile(cand):
            return os.path.abspath(cand)
    return None


def _sanitize_lib_id(raw_id, fallback_idx=0):
    cleaned = re.sub(r"[^a-zA-Z0-9_-]+", "_", (raw_id or "").strip()).strip("_").lower()
    return cleaned or f"lib{fallback_idx + 1}"


def _resolve_path_rel(path_str, base_dir):
    expanded = os.path.expanduser(str(path_str or "").strip())
    if not expanded:
        return ""
    if os.path.isabs(expanded):
        return os.path.abspath(expanded)
    return os.path.abspath(os.path.join(base_dir, expanded))


def load_config(config_path=None):
    """Load configuration from config.yaml with environment variable overrides."""
    cfg_file = config_path or _find_config_file()
    cfg_base_dir = os.path.dirname(cfg_file) if cfg_file else os.getcwd()
    raw = {}
    if cfg_file and os.path.isfile(cfg_file):
        if yaml is None:
            print(
                f"[NasStream] WARNING: PyYAML is not installed; cannot read {cfg_file}. "
                "Install dependencies with: pip install -r server/requirements.txt",
                file=sys.stderr,
            )
        else:
            try:
                with open(cfg_file, "r", encoding="utf-8") as f:
                    loaded = yaml.safe_load(f)
                    if isinstance(loaded, dict):
                        raw = loaded
            except Exception as exc:
                print(f"[NasStream] WARNING: Failed to parse {cfg_file}: {exc}", file=sys.stderr)

    srv_raw = raw.get("server") if isinstance(raw.get("server"), dict) else {}
    stor_raw = raw.get("storage") if isinstance(raw.get("storage"), dict) else {}
    ai_raw = raw.get("ai_subtitle") if isinstance(raw.get("ai_subtitle"), dict) else {}
    clean_raw = raw.get("auto_cleanup") if isinstance(raw.get("auto_cleanup"), dict) else {}
    qb_raw = clean_raw.get("qbittorrent") if isinstance(clean_raw.get("qbittorrent"), dict) else {}

    host = (os.environ.get("NASSTREAM_HOST") or srv_raw.get("host") or "0.0.0.0").strip()
    port = _env_int("NASSTREAM_PORT", int(srv_raw.get("port") or 18888))
    api_token = (
        os.environ.get("NASSTREAM_API_TOKEN")
        if os.environ.get("NASSTREAM_API_TOKEN") is not None
        else str(srv_raw.get("api_token") or "")
    ).strip()
    lan_no_auth = _env_bool(
        "NASSTREAM_LAN_NO_AUTH",
        bool(srv_raw.get("lan_no_auth", True)),
    )
    share_public_base_url = (
        os.environ.get("NASSTREAM_SHARE_BASE_URL")
        if os.environ.get("NASSTREAM_SHARE_BASE_URL") is not None
        else str(srv_raw.get("share_public_base_url") or "")
    ).strip().rstrip("/")

    raw_data_dir = (
        os.environ.get("NASSTREAM_DATA_DIR")
        or str(stor_raw.get("data_dir") or "./data")
    ).strip()
    data_dir = _resolve_path_rel(raw_data_dir, cfg_base_dir)

    # Parse libraries list from config.yaml or zero-config NASSTREAM_MEDIA_DIR
    libraries = []
    seen_ids = set()
    env_media_dir = (os.environ.get("NASSTREAM_MEDIA_DIR") or "").strip()

    if isinstance(raw.get("libraries"), list) and raw["libraries"] and not env_media_dir:
        for idx_l, entry in enumerate(raw["libraries"]):
            if not isinstance(entry, dict):
                continue
            p_raw = str(entry.get("path") or "").strip()
            if not p_raw:
                continue
            lib_id = _sanitize_lib_id(entry.get("id") or os.path.basename(p_raw), idx_l)
            while lib_id in seen_ids:
                lib_id = f"{lib_id}_{idx_l + 1}"
            seen_ids.add(lib_id)
            kind = str(entry.get("kind") or "library").strip().lower()
            if kind not in ("short", "library"):
                kind = "library"
            libraries.append({
                "id": lib_id,
                "name": str(entry.get("name") or lib_id).strip() or lib_id,
                "path": _resolve_path_rel(p_raw, cfg_base_dir),
                "kind": kind,
                "readonly": bool(entry.get("readonly", False)),
            })
    elif env_media_dir:
        raw_paths = [p.strip() for p in env_media_dir.split(os.pathsep) if p.strip()]
        for idx_l, p_raw in enumerate(raw_paths):
            abs_p = _resolve_path_rel(p_raw, os.getcwd())
            base_name = os.path.basename(abs_p.rstrip(os.sep)) or f"media{idx_l + 1}"
            lib_id = _sanitize_lib_id(base_name if len(raw_paths) > 1 else "media", idx_l)
            while lib_id in seen_ids:
                lib_id = f"{lib_id}_{idx_l + 1}"
            seen_ids.add(lib_id)
            libraries.append({
                "id": lib_id,
                "name": base_name if len(raw_paths) > 1 else "Media Library",
                "path": abs_p,
                "kind": "library",
                "readonly": False,
            })
    elif os.path.isdir("/media"):
        libraries.append({
            "id": "media",
            "name": "Media Library",
            "path": "/media",
            "kind": "library",
            "readonly": False,
        })

    ai_cfg = {
        "enabled": _env_bool("NASSTREAM_AI_SUBTITLE_ENABLED", bool(ai_raw.get("enabled", False))),
        "min_duration_sec": _env_float(
            "NASSTREAM_AI_MIN_DURATION_SEC",
            float(ai_raw.get("min_duration_sec", 300)),
        ),
        "default_lang": (os.environ.get("NASSTREAM_AI_DEFAULT_LANG") or str(ai_raw.get("default_lang") or "auto")).strip(),
        "asr_url": (os.environ.get("NASSTREAM_ASR_URL") or str(ai_raw.get("asr_url") or "")).strip().rstrip("/"),
        "asr_api_key": (os.environ.get("NASSTREAM_ASR_API_KEY") or str(ai_raw.get("asr_api_key") or "")).strip(),
        "asr_model": (os.environ.get("NASSTREAM_ASR_MODEL") or str(ai_raw.get("asr_model") or "whisper-1")).strip(),
        "llm_url": (os.environ.get("NASSTREAM_LLM_URL") or str(ai_raw.get("llm_url") or "")).strip().rstrip("/"),
        "llm_api_key": (os.environ.get("NASSTREAM_LLM_API_KEY") or str(ai_raw.get("llm_api_key") or "")).strip(),
        "llm_model": (os.environ.get("NASSTREAM_LLM_MODEL") or str(ai_raw.get("llm_model") or "gpt-4o-mini")).strip(),
        "target_lang": (os.environ.get("NASSTREAM_AI_TARGET_LANG") or str(ai_raw.get("target_lang") or "Simplified Chinese")).strip(),
    }

    cleanup_cfg = {
        "enabled": _env_bool("NASSTREAM_CLEANUP_ENABLED", bool(clean_raw.get("enabled", False))),
        "days": max(1, _env_int("NASSTREAM_CLEANUP_DAYS", int(clean_raw.get("days", 7)))),
        "protect_liked": bool(clean_raw.get("protect_liked", True)),
        "protect_favorited": bool(clean_raw.get("protect_favorited", True)),
        "dry_run": _env_bool("NASSTREAM_CLEANUP_DRY_RUN", bool(clean_raw.get("dry_run", True))),
        "qbittorrent": {
            "enabled": bool(qb_raw.get("enabled", False)),
            "url": str(qb_raw.get("url") or "").strip().rstrip("/"),
            "username": str(qb_raw.get("username") or "").strip(),
            "password": str(qb_raw.get("password") or "").strip(),
            "download_root": _resolve_path_rel(str(qb_raw.get("download_root") or ""), cfg_base_dir)
            if qb_raw.get("download_root")
            else "",
            "container_download_root": str(qb_raw.get("container_download_root") or "/downloads").strip().rstrip("/"),
        },
    }

    return {
        "config_file": cfg_file,
        "server": {
            "host": host,
            "port": port,
            "api_token": api_token,
            "lan_no_auth": lan_no_auth,
            "share_public_base_url": share_public_base_url,
        },
        "storage": {
            "data_dir": data_dir,
        },
        "libraries": libraries,
        "ai_subtitle": ai_cfg,
        "auto_cleanup": cleanup_cfg,
    }


CONFIG = load_config()
LIBRARIES = CONFIG["libraries"]
LIBRARIES_BY_ID = {lib["id"]: lib for lib in LIBRARIES}
ROOTS = [(lib["id"], lib["path"]) for lib in LIBRARIES]

HOST = CONFIG["server"]["host"]
PORT = CONFIG["server"]["port"]
API_TOKEN = CONFIG["server"]["api_token"]
LAN_NO_AUTH = CONFIG["server"]["lan_no_auth"]
PUBLIC_SHARE_BASE = CONFIG["server"]["share_public_base_url"]
PUBLIC_SHARE_HOST = (urllib.parse.urlparse(PUBLIC_SHARE_BASE).hostname or "").lower()

DATA_DIR = CONFIG["storage"]["data_dir"]
CACHE_DIR = os.path.join(DATA_DIR, "cache")
THUMB_DIR = os.path.join(CACHE_DIR, "thumbs")
LIVE_SUB_CACHE_DIR = os.path.join(CACHE_DIR, "live_subs")
META_FILE = os.path.join(CACHE_DIR, "meta.json")
VIDEOS_SNAPSHOT_FILE = os.path.join(CACHE_DIR, "videos_snapshot.json")
SHARES_FILE = os.path.join(DATA_DIR, "shares.json")
STATE_DB_FILE = os.path.join(DATA_DIR, "library_state.db")
APKS_DIR = os.path.join(DATA_DIR, "apks")
APP_UPDATE_FILE = os.path.join(APKS_DIR, "app_update.json")

APK_STREAM_CHUNK_SIZE = 262144  # 256 KB
CLEANUP_ENABLED = CONFIG["auto_cleanup"]["enabled"]
CLEANUP_DAYS = CONFIG["auto_cleanup"]["days"]
CLEANUP_DAYS_DEFAULT = CLEANUP_DAYS
CLEANUP_PROTECT_LIKED = CONFIG["auto_cleanup"]["protect_liked"]
CLEANUP_PROTECT_FAVORITED = CONFIG["auto_cleanup"]["protect_favorited"]
CLEANUP_DRY_RUN_DEFAULT = CONFIG["auto_cleanup"]["dry_run"]

ASR_HTTP_TIMEOUT_SEC = 180.0
SHORT_VIDEO_MAX_SEC = 180.0
LONG_VIDEO_MIN_SEC = float(CONFIG["ai_subtitle"]["min_duration_sec"])
TRANSLATE_BATCH_SIZE = 25


class ShortVideoSubtitleUnsupportedError(ValueError):
    pass


AUTH_COOKIE_NAME = "nasstream_token"
VIDEO_EXTS = (".mp4", ".mov", ".webm", ".mkv", ".m2ts")
mimetypes.add_type("video/mp2t", ".m2ts")
SUBTITLE_EXTS = (".srt", ".vtt", ".ass")
SUB_EXT_PRIORITY = {".srt": 0, ".vtt": 1, ".ass": 2}
SUB_LANG_PRIORITY = ["zh-CN", "bi", "zh", "zh-TW", "default", "ja", "en"]
SUB_LANG_LABELS = {
    "zh-cn": ("zh-CN", "简中"),
    "chs": ("zh-CN", "简中"),
    "bi": ("bi", "双语"),
    "bilingual": ("bi", "双语"),
    "zh": ("zh", "中文"),
    "zh-hans": ("zh", "中文"),
    "zh-tw": ("zh-TW", "繁中"),
    "cht": ("zh-TW", "繁中"),
    "default": ("default", "默认"),
    "ja": ("ja", "日语"),
    "jp": ("ja", "日语"),
    "en": ("en", "英语"),
}
SUB_CONTENT_TYPES = {
    ".srt": "application/x-subrip; charset=utf-8",
    ".vtt": "text/vtt; charset=utf-8",
    ".ass": "text/x-ssa; charset=utf-8",
}
CHUNK_SIZE = 524288  # 512 KB
SCAN_CACHE_TTL = 300.0

os.makedirs(DATA_DIR, exist_ok=True)
os.makedirs(THUMB_DIR, exist_ok=True)
os.makedirs(LIVE_SUB_CACHE_DIR, exist_ok=True)
os.makedirs(APKS_DIR, exist_ok=True)

_meta_lock = threading.Lock()
_save_lock = threading.Lock()
_meta_cache = {}
_meta_loaded = False
_nfo_lock = threading.Lock()
_nfo_cache = {}
_scan_lock = threading.Lock()
_scan_cache = {"ts": 0.0, "items": None, "json_bytes": None}
_scan_refreshing = False
_scan_ready_event = threading.Event()
_snapshot_save_lock = threading.Lock()
_thumb_locks_guard = threading.Lock()
_thumb_locks = {}
_ffmpeg_sem = threading.Semaphore(2)  # Limit concurrent ffmpeg/ffprobe on low-power NAS CPUs
_bg_executor = ThreadPoolExecutor(max_workers=2, thread_name_prefix="media-warm")
_queued_rel = set()
_queued_lock = threading.Lock()
_shares_lock = threading.Lock()
_apk_hash_lock = threading.Lock()
_apk_hash_cache = {}
_APK_SEMVER_RE = re.compile(r"^nasstream-v(\d+(?:\.\d+)*)\.apk$", re.IGNORECASE)
_db_lock = threading.RLock()
_db_initialized = False
_TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
_HISTORY_THUMB_RE = re.compile(r"^/history-thumb/([0-9a-f]{16,64})\.jpg$")
_live_sub_locks_guard = threading.Lock()
_live_sub_file_locks = {}
_live_sub_gen_locks = {}
_live_sub_prefetch_active = set()
_live_sub_ffmpeg_sem = threading.Semaphore(2)


def _library_for_rel(canon_rel):
    if not canon_rel:
        return None
    prefix = canon_rel.split("/", 1)[0]
    return LIBRARIES_BY_ID.get(prefix)


def _is_library_readonly(canon_rel):
    lib = _library_for_rel(canon_rel)
    return bool(lib and lib.get("readonly"))


def _is_library_rich_kind(canon_rel):
    lib = _library_for_rel(canon_rel)
    return bool(lib and lib.get("kind") == "library")


FALLBACK_POSTER_SVG = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1280 720">'
    '<defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1">'
    '<stop offset="0%" stop-color="#141622"/><stop offset="100%" stop-color="#090a0f"/>'
    '</linearGradient></defs>'
    '<rect width="1280" height="720" fill="url(#g)"/>'
    '<circle cx="640" cy="360" r="76" fill="rgba(29,155,240,0.2)" stroke="#1d9bf0" stroke-width="4"/>'
    '<polygon points="620,322 620,398 684,360" fill="#f5f5f7"/>'
    '</svg>'
).encode("utf-8")


def _video_id_for_rel(rel):
    return hashlib.sha1(rel.encode("utf-8")).hexdigest()[:16]


def _display_title_for_item(item):
    t = (item.get("title") or "").strip()
    if t:
        return t
    rel = item.get("rel") or ""
    stem = os.path.splitext(os.path.basename(rel))[0].strip()
    author = (item.get("author") or "").strip()
    if author and author != "unknown" and stem:
        return f"@{author} · {stem}"
    return stem or "分享视频"


def _read_shares_disk_unlocked():
    if not os.path.isfile(SHARES_FILE):
        return {}
    try:
        with open(SHARES_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
            return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _write_shares_disk_unlocked(shares):
    tmp = SHARES_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(shares, f, ensure_ascii=False, indent=2)
    os.replace(tmp, SHARES_FILE)


def create_share_token(video_item, ttl_hours=72):
    ttl_hours = max(1, min(720, int(ttl_hours)))
    now_ts = time.time()
    expires_ts = round(now_ts + ttl_hours * 3600.0, 3)
    created_at = datetime.fromtimestamp(now_ts).strftime("%Y-%m-%d %H:%M")
    expires_at = datetime.fromtimestamp(expires_ts).strftime("%Y-%m-%d %H:%M")
    title = _display_title_for_item(video_item)

    with _shares_lock:
        shares = _read_shares_disk_unlocked()
        shares = {
            k: v for k, v in shares.items()
            if isinstance(v, dict) and float(v.get("expires_ts") or 0) > now_ts
        }
        token = secrets.token_urlsafe(16)
        while token in shares:
            token = secrets.token_urlsafe(16)
        entry = {
            "video_id": video_item["id"],
            "rel_path": video_item["rel"],
            "title": title,
            "ttl_hours": ttl_hours,
            "created_at": created_at,
            "expires_at": expires_at,
            "expires_ts": expires_ts,
        }
        shares[token] = entry
        _write_shares_disk_unlocked(shares)
    return token, entry


def lookup_share_token(token):
    """Return ('ok', entry) if active, ('expired', None) if expired, ('missing', None) if invalid."""
    if not token or not _TOKEN_RE.match(token):
        return "missing", None
    now_ts = time.time()
    with _shares_lock:
        shares = _read_shares_disk_unlocked()
        raw_entry = shares.get(token)
        active = {
            k: v for k, v in shares.items()
            if isinstance(v, dict) and float(v.get("expires_ts") or 0) > now_ts
        }
        if len(active) != len(shares):
            try:
                _write_shares_disk_unlocked(active)
            except Exception:
                pass
        if not isinstance(raw_entry, dict):
            return "missing", None
        if float(raw_entry.get("expires_ts") or 0) <= now_ts:
            return "expired", None
        return "ok", raw_entry


_SRT_TS_RE = re.compile(
    r"(\d{1,2}:\d{2}:\d{2}),(\d{3})\s*-->\s*(\d{1,2}:\d{2}:\d{2}),(\d{3})"
)
_ASS_TAG_RE = re.compile(r"\{[^}]*\}")


def _ass_ts_to_vtt(ts):
    parts = ts.strip().split(":")
    if len(parts) != 3:
        return None
    h = int(parts[0])
    m = int(parts[1])
    sec_parts = parts[2].split(".")
    s = int(sec_parts[0])
    cs = (sec_parts[1] + "000")[:3] if len(sec_parts) > 1 else "000"
    # ASS fractional part is centiseconds (2 digits) -> convert to ms
    if len(sec_parts) > 1 and len(sec_parts[1]) <= 2:
        ms = int(sec_parts[1].ljust(2, "0")) * 10
        cs = f"{ms:03d}"
    return f"{h:02d}:{m:02d}:{s:02d}.{cs}"


def _convert_subtitle_to_vtt(text, ext):
    norm = text.replace("\r\n", "\n").replace("\r", "\n").lstrip("\ufeff")
    ext_low = (ext or "").lower()
    if ext_low == ".vtt":
        if not norm.lstrip().startswith("WEBVTT"):
            return "WEBVTT\n\n" + norm
        return norm
    if ext_low == ".ass":
        cues = []
        for line in norm.split("\n"):
            if not line.startswith("Dialogue:"):
                continue
            fields = line[len("Dialogue:"):].split(",", 9)
            if len(fields) < 10:
                continue
            st_vtt = _ass_ts_to_vtt(fields[1])
            et_vtt = _ass_ts_to_vtt(fields[2])
            if not st_vtt or not et_vtt:
                continue
            body = _ASS_TAG_RE.sub("", fields[9])
            body = body.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").strip()
            if body:
                cues.append((st_vtt, et_vtt, body))
        cues.sort(key=lambda c: c[0])
        out = ["WEBVTT", ""]
        for st_vtt, et_vtt, body in cues:
            out.append(f"{st_vtt} --> {et_vtt}")
            out.append(body)
            out.append("")
        return "\n".join(out)
    # Default: SRT -> WebVTT
    converted = _SRT_TS_RE.sub(r"\1.\2 --> \3.\4", norm)
    return "WEBVTT\n\n" + converted.strip() + "\n"


def _render_expired_share_html():
    return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
<meta name="theme-color" content="#0b0c10" />
<title>分享链接已过期或不存在</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    min-height: 100dvh; background: radial-gradient(circle at top, #171a26 0%, #0b0c10 70%);
    color: #f2f4f8; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Segoe UI", sans-serif;
    display: flex; align-items: center; justify-content: center; padding: 24px;
  }
  .box {
    max-width: 380px; width: 100%; background: rgba(25,28,38,0.88);
    border: 1px solid rgba(255,255,255,0.09); border-radius: 18px;
    padding: 32px 24px; text-align: center; box-shadow: 0 18px 48px rgba(0,0,0,0.45);
  }
  .icon { font-size: 44px; margin-bottom: 14px; }
  h1 { font-size: 18px; font-weight: 600; margin-bottom: 10px; color: #fff; }
  p { font-size: 13px; line-height: 1.6; color: rgba(242,244,248,0.65); }
</style>
</head>
<body>
  <div class="box">
    <div class="icon">⏳</div>
    <h1>分享链接已过期或不存在</h1>
    <p>该视频临时分享已超过有效期或链接有误，请联系分享人重新生成分享链接。</p>
  </div>
</body>
</html>""".encode("utf-8")


def _render_share_player_html(token, share, size_mb, tracks, base_url=""):
    title = share.get("title") or "分享视频"
    esc_title = html.escape(title, quote=True)
    expires_at = share.get("expires_at") or ""
    esc_expires = html.escape(expires_at, quote=True)
    expires_ts_ms = int(float(share.get("expires_ts") or 0) * 1000)
    eff_base = (base_url or PUBLIC_SHARE_BASE or "").rstrip("/")
    og_image = html.escape(f"{eff_base}/s/{token}/poster" if eff_base else f"/s/{token}/poster", quote=True)
    og_url = html.escape(f"{eff_base}/s/{token}" if eff_base else f"/s/{token}", quote=True)
    og_desc = html.escape(f"点击直接在线观看 · {size_mb} MB · 有效期至 {expires_at}", quote=True)

    track_tags = []
    for idx_t, tr in enumerate(tracks):
        t_lang = html.escape(tr["lang"], quote=True)
        t_label = html.escape(tr["label"], quote=True)
        t_src = f"/s/{token}/sub?lang={urllib.parse.quote(tr['lang'])}"
        default_attr = " default" if idx_t == 0 else ""
        track_tags.append(
            f'<track kind="subtitles" srclang="{t_lang}" label="{t_label}" src="{t_src}"{default_attr} />'
        )
    tracks_html = "\n        ".join(track_tags)

    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,viewport-fit=cover" />
<meta name="theme-color" content="#090a0f" />
<meta property="og:type" content="video.other" />
<meta property="og:title" content="{esc_title}" />
<meta property="og:description" content="{og_desc}" />
<meta property="og:image" content="{og_image}" />
<meta property="og:url" content="{og_url}" />
<title>{esc_title}</title>
<style>
  :root {{
    --sat: env(safe-area-inset-top, 0px);
    --sab: env(safe-area-inset-bottom, 0px);
    --accent: #fb7299;
    --accent2: #1d9bf0;
  }}
  * {{ box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }}
  body {{
    min-height: 100dvh; background: #090a0f; color: #f4f5f8;
    font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Segoe UI", Roboto, sans-serif;
    padding: calc(10px + var(--sat)) 0 calc(28px + var(--sab));
  }}
  .container {{ max-width: 860px; margin: 0 auto; padding: 0 14px; }}
  .wx-tip {{
    display: flex; align-items: center; gap: 8px;
    background: rgba(29, 155, 240, 0.12); border: 1px solid rgba(29, 155, 240, 0.28);
    color: #9bd1ff; font-size: 12px; line-height: 1.45;
    padding: 8px 12px; border-radius: 10px; margin-bottom: 12px;
  }}
  .wx-tip.is-wx {{
    background: rgba(251, 114, 153, 0.14); border-color: rgba(251, 114, 153, 0.35); color: #ffc2d4;
  }}
  .player-shell {{
    width: 100%; background: #000; border-radius: 14px; overflow: hidden;
    box-shadow: 0 14px 40px rgba(0, 0, 0, 0.65); border: 1px solid rgba(255,255,255,0.08);
  }}
  video {{
    display: block; width: 100%; max-height: 76dvh; background: #000; outline: none;
  }}
  .card {{
    margin-top: 14px; background: #13151f; border: 1px solid rgba(255,255,255,0.08);
    border-radius: 14px; padding: 15px 16px;
  }}
  .title {{
    font-size: 17px; font-weight: 600; line-height: 1.42; color: #fff; word-break: break-word;
  }}
  .meta-row {{
    margin-top: 8px; display: flex; flex-wrap: wrap; gap: 8px 14px;
    font-size: 12px; color: rgba(244,245,248,0.65); align-items: center;
  }}
  .badge {{
    display: inline-flex; align-items: center; gap: 4px;
    background: rgba(255,255,255,0.07); padding: 3px 8px; border-radius: 6px;
    color: rgba(255,255,255,0.86); font-variant-numeric: tabular-nums;
  }}
  .speed-bar {{
    margin-top: 14px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap;
  }}
  .speed-lbl {{ font-size: 12px; color: rgba(244,245,248,0.6); margin-right: 4px; }}
  .spd-btn {{
    background: rgba(255,255,255,0.07); color: rgba(255,255,255,0.85);
    border: 1px solid rgba(255,255,255,0.1); border-radius: 16px;
    padding: 5px 11px; font-size: 12px; cursor: pointer; font-variant-numeric: tabular-nums;
  }}
  .spd-btn.active {{
    background: var(--accent); border-color: var(--accent); color: #fff; font-weight: 600;
  }}
  .actions {{
    margin-top: 16px; display: flex; gap: 10px; flex-wrap: wrap;
  }}
  .btn {{
    flex: 1; min-width: 140px; display: inline-flex; align-items: center; justify-content: center;
    gap: 6px; text-decoration: none; padding: 11px 14px; border-radius: 11px;
    font-size: 13px; font-weight: 600; cursor: pointer; border: none;
  }}
  .btn-primary {{
    background: linear-gradient(135deg, #fb7299 0%, #ff5c8a 100%); color: #fff;
  }}
  .btn-secondary {{
    background: rgba(255,255,255,0.08); color: #f4f5f8; border: 1px solid rgba(255,255,255,0.14);
  }}
  .toast {{
    position: fixed; left: 50%; bottom: calc(28px + var(--sab)); transform: translateX(-50%);
    background: rgba(20,22,30,0.94); color: #fff; border: 1px solid rgba(255,255,255,0.16);
    padding: 9px 16px; border-radius: 20px; font-size: 13px; opacity: 0;
    pointer-events: none; transition: opacity 0.2s ease; z-index: 99; white-space: nowrap;
  }}
  .toast.show {{ opacity: 1; }}
</style>
</head>
<body>
  <div class="container">
    <div class="wx-tip" id="wxTip">
      <span>💡 如微信内加载慢，可点右上角 <b>···</b> 选择「在浏览器打开」</span>
    </div>

    <div class="player-shell">
      <video id="v" controls playsinline webkit-playsinline x5-video-player-type="h5-page" preload="metadata" poster="/s/{token}/poster" src="/s/{token}/stream">
        {tracks_html}
      </video>
    </div>

    <div class="card">
      <div class="title">{esc_title}</div>
      <div class="meta-row">
        <span class="badge">📦 {size_mb} MB</span>
        <span class="badge" id="expLbl">⏳ 有效期至 {esc_expires}</span>
      </div>

      <div class="speed-bar">
        <span class="speed-lbl">倍速</span>
        <button class="spd-btn" data-rate="0.75">0.75x</button>
        <button class="spd-btn active" data-rate="1">1.0x</button>
        <button class="spd-btn" data-rate="1.25">1.25x</button>
        <button class="spd-btn" data-rate="1.5">1.5x</button>
        <button class="spd-btn" data-rate="2">2.0x</button>
      </div>

      <div class="actions">
        <a class="btn btn-primary" href="/s/{token}/stream?dl=1" download>⬇ 浏览器打开 / 下载视频</a>
        <button class="btn btn-secondary" id="copyBtn" type="button">🔗 复制分享链接</button>
      </div>
    </div>
  </div>
  <div class="toast" id="toast"></div>

<script>
(function() {{
  const v = document.getElementById("v");
  const wxTip = document.getElementById("wxTip");
  const expLbl = document.getElementById("expLbl");
  const toast = document.getElementById("toast");
  const expMs = {expires_ts_ms};

  if (/MicroMessenger/i.test(navigator.userAgent || "")) {{
    wxTip.classList.add("is-wx");
  }}

  function showToast(msg) {{
    toast.textContent = msg;
    toast.classList.add("show");
    setTimeout(() => toast.classList.remove("show"), 2000);
  }}

  document.querySelectorAll(".spd-btn").forEach(btn => {{
    btn.addEventListener("click", () => {{
      const rate = parseFloat(btn.dataset.rate || "1");
      v.playbackRate = rate;
      document.querySelectorAll(".spd-btn").forEach(b => b.classList.toggle("active", b === btn));
      showToast("播放速度 " + rate + "x");
    }});
  }});

  function updateCountdown() {{
    const diff = expMs - Date.now();
    if (diff <= 0) {{
      expLbl.textContent = "⏳ 链接已到期";
      return;
    }}
    const totalMin = Math.floor(diff / 60000);
    const d = Math.floor(totalMin / 1440);
    const h = Math.floor((totalMin % 1440) / 60);
    const m = totalMin % 60;
    const left = d > 0 ? (d + "天" + h + "小时") : (h > 0 ? (h + "小时" + m + "分") : (m + "分钟"));
    expLbl.textContent = "⏳ 剩 " + left + "（至 {esc_expires}）";
  }}
  updateCountdown();
  setInterval(updateCountdown, 30000);

  document.getElementById("copyBtn").addEventListener("click", async () => {{
    const url = window.location.href;
    try {{
      if (navigator.clipboard && window.isSecureContext) {{
        await navigator.clipboard.writeText(url);
        showToast("已复制链接，可粘贴发给微信好友");
        return;
      }}
    }} catch (e) {{}}
    const ta = document.createElement("textarea");
    ta.value = url;
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    document.execCommand("copy");
    document.body.removeChild(ta);
    showToast("已复制链接，可粘贴发给微信好友");
  }});
}})();
</script>
</body>
</html>""".encode("utf-8")


def _load_meta():
    global _meta_cache, _meta_loaded
    if os.path.isfile(META_FILE):
        try:
            with open(META_FILE, "r", encoding="utf-8") as f:
                data = json.load(f)
                if isinstance(data, dict):
                    with _meta_lock:
                        _meta_cache = data
        except Exception:
            with _meta_lock:
                _meta_cache = {}
    _meta_loaded = True


def _save_meta():
    if not _meta_loaded:
        return
    with _meta_lock:
        snapshot = dict(_meta_cache)
    tmp = META_FILE + ".tmp"
    with _save_lock:
        try:
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(snapshot, f, ensure_ascii=False)
            os.replace(tmp, META_FILE)
        except Exception:
            pass


def _save_videos_snapshot_bytes(raw_bytes):
    if not raw_bytes:
        return
    tmp = f"{VIDEOS_SNAPSHOT_FILE}.tmp.{os.getpid()}.{secrets.token_hex(4)}"
    with _snapshot_save_lock:
        try:
            with open(tmp, "wb") as f:
                f.write(raw_bytes)
            os.replace(tmp, VIDEOS_SNAPSHOT_FILE)
        except Exception:
            pass
        finally:
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass


def _load_videos_snapshot():
    if not os.path.isfile(VIDEOS_SNAPSHOT_FILE):
        return False
    try:
        with open(VIDEOS_SNAPSHOT_FILE, "rb") as f:
            raw = f.read()
        data = json.loads(raw.decode("utf-8"))
        if isinstance(data, list):
            with _scan_lock:
                _scan_cache["items"] = data
                _scan_cache["json_bytes"] = raw
                _scan_cache["ts"] = 0.0  # Serve immediately, refresh once in background
            _scan_ready_event.set()
            return True
    except Exception:
        pass
    return False


def _trigger_bg_scan():
    global _scan_refreshing
    with _scan_lock:
        if _scan_refreshing:
            return False
        _scan_refreshing = True

    def _worker():
        global _scan_refreshing
        try:
            items = _scan_videos_uncached()
            raw = json.dumps(items, ensure_ascii=False).encode("utf-8")
            with _scan_lock:
                _scan_cache["items"] = items
                _scan_cache["json_bytes"] = raw
                _scan_cache["ts"] = time.monotonic()
            _scan_ready_event.set()
            _save_videos_snapshot_bytes(raw)
        except Exception:
            pass
        finally:
            with _scan_lock:
                _scan_refreshing = False

    threading.Thread(target=_worker, daemon=True, name="videos-scan-bg").start()
    return True


def _invalidate_scan_cache():
    with _scan_lock:
        _scan_cache["ts"] = 0.0
    _trigger_bg_scan()


def _remove_rel_from_scan_cache(canon_rel):
    raw_to_save = None
    with _scan_lock:
        items = _scan_cache.get("items")
        if isinstance(items, list):
            new_items = [it for it in items if it.get("rel") != canon_rel]
            if len(new_items) != len(items):
                raw_to_save = json.dumps(new_items, ensure_ascii=False).encode("utf-8")
                _scan_cache["items"] = new_items
                _scan_cache["json_bytes"] = raw_to_save
    if raw_to_save is not None:
        threading.Thread(target=_save_videos_snapshot_bytes, args=(raw_to_save,), daemon=True).start()


def _thumb_key(rel, mtime, size):
    return hashlib.md5(f"{rel}|{mtime:.3f}|{size}".encode("utf-8")).hexdigest()


def _get_thumb_lock(key):
    with _thumb_locks_guard:
        lk = _thumb_locks.get(key)
        if lk is None:
            lk = threading.Lock()
            _thumb_locks[key] = lk
        return lk


def _probe_video(full):
    """Return (width, height, duration_sec) using ffprobe."""
    cmd = [
        "ffprobe",
        "-v", "error",
        "-select_streams", "v:0",
        "-show_entries", "stream=width,height,rotation:stream_side_data=rotation:format=duration",
        "-of", "json",
        full,
    ]
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=10)
        if res.returncode != 0:
            return 720, 1280, 0
        info = json.loads(res.stdout or "{}")
        streams = info.get("streams") or [{}]
        s0 = streams[0]
        w = int(s0.get("width") or 720)
        h = int(s0.get("height") or 1280)
        rot = 0
        if "rotation" in s0:
            rot = int(s0.get("rotation") or 0)
        else:
            for sd in s0.get("side_data_list") or []:
                if "rotation" in sd:
                    rot = int(sd.get("rotation") or 0)
                    break
        if abs(rot) in (90, 270):
            w, h = h, w
        dur = float((info.get("format") or {}).get("duration") or 0)
        return max(w, 1), max(h, 1), max(int(round(dur)), 0)
    except Exception:
        return 720, 1280, 0


def _ensure_thumb(full, key):
    """Generate JPEG thumbnail in SSD cache if missing. Returns thumb path or None."""
    thumb_path = os.path.join(THUMB_DIR, f"{key}.jpg")
    if os.path.isfile(thumb_path) and os.path.getsize(thumb_path) > 0:
        return thumb_path

    lk = _get_thumb_lock(key)
    with lk:
        if os.path.isfile(thumb_path) and os.path.getsize(thumb_path) > 0:
            return thumb_path
        tmp_path = thumb_path + ".tmp.jpg"
        with _ffmpeg_sem:
            for ss in ("0.5", "0"):
                cmd = [
                    "ffmpeg", "-y", "-loglevel", "error",
                    "-ss", ss, "-i", full,
                    "-frames:v", "1",
                    "-vf", "scale='min(480,iw)':-2",
                    "-q:v", "5",
                    tmp_path,
                ]
                try:
                    r = subprocess.run(cmd, capture_output=True, timeout=20)
                    if r.returncode == 0 and os.path.isfile(tmp_path) and os.path.getsize(tmp_path) > 0:
                        os.replace(tmp_path, thumb_path)
                        return thumb_path
                except Exception:
                    pass
                if os.path.exists(tmp_path):
                    try:
                        os.remove(tmp_path)
                    except OSError:
                        pass
    return None


def _warm_item(rel, full, mtime, size):
    try:
        key = _thumb_key(rel, mtime, size)
        with _meta_lock:
            entry = _meta_cache.get(rel)
        need_probe = not entry or entry.get("mtime") != mtime or entry.get("size") != size
        if need_probe:
            w, h, dur = _probe_video(full)
            with _meta_lock:
                _meta_cache[rel] = {
                    "mtime": mtime,
                    "size": size,
                    "w": w,
                    "h": h,
                    "dur": dur,
                    "key": key,
                    "has_sub": bool(_find_subtitles(full)),
                }
            _save_meta()
        _ensure_thumb(full, key)
    finally:
        with _queued_lock:
            _queued_rel.discard(rel)


def _schedule_warm(rel, full, mtime, size):
    with _queued_lock:
        if rel in _queued_rel:
            return
        _queued_rel.add(rel)
    _bg_executor.submit(_warm_item, rel, full, mtime, size)


_XML_CTRL_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f]")
_BARE_AMP_RE = re.compile(r"&(?!amp;|lt;|gt;|quot;|apos;|#\d+;|#x[0-9a-fA-F]+;)")


def _safe_int(val, default=0):
    try:
        return int(float(str(val).strip()))
    except (TypeError, ValueError):
        return default


def _decode_text_safe(raw):
    for enc in ("utf-8-sig", "utf-8", "gb18030"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def _parse_nfo(full, dir_files=None):
    """Parse Kodi/Emby .nfo metadata if present alongside video."""
    stem = os.path.splitext(os.path.basename(full))[0]
    folder = os.path.dirname(full)
    nfo_path = None
    if dir_files is not None:
        lower_map = {fn.lower(): fn for fn in dir_files}
        for cand_name in (stem + ".nfo", "movie.nfo"):
            actual = lower_map.get(cand_name.lower())
            if actual:
                nfo_path = os.path.join(folder, actual)
                break
        if not nfo_path:
            video_cnt = sum(1 for fn in dir_files if fn.lower().endswith(VIDEO_EXTS))
            if video_cnt <= 1:
                for fn in dir_files:
                    if fn.lower().endswith(".nfo"):
                        nfo_path = os.path.join(folder, fn)
                        break
    else:
        candidates = [os.path.join(folder, stem + ".nfo"), os.path.join(folder, "movie.nfo")]
        nfo_path = next((p for p in candidates if os.path.isfile(p)), None)
        if not nfo_path:
            try:
                for fn in os.listdir(folder):
                    if fn.lower().endswith(".nfo"):
                        nfo_path = os.path.join(folder, fn)
                        break
            except OSError:
                pass
    if not nfo_path:
        return {}
    try:
        st = os.stat(nfo_path)
    except OSError:
        return {}
    cache_key = (nfo_path, st.st_mtime, st.st_size)
    with _nfo_lock:
        cached = _nfo_cache.get(cache_key)
    if cached is not None:
        return cached
    try:
        with open(nfo_path, "rb") as f:
            raw = f.read()
        text = _decode_text_safe(raw).lstrip()
        text = _XML_CTRL_RE.sub("", text)
        try:
            root = ET.fromstring(text)
        except ET.ParseError:
            text = _BARE_AMP_RE.sub("&amp;", text)
            root = ET.fromstring(text)
        title = (root.findtext("title") or "").strip()
        plot = (root.findtext("plot") or root.findtext("outline") or "").strip()
        num = (root.findtext("num") or root.findtext("id") or "").strip()
        actors = [
            (a.findtext("name") or "").strip()
            for a in root.findall("actor")
            if (a.findtext("name") or "").strip()
        ]
        skip_exact = {"4K", "720P", "1080P", "2160P", "MP4", "MKV", "HD", "FHD", "UHD", "HEVC", "H264", "H265", "HDR"}
        genres = []
        seen_g = set()
        for tag_name in ("genre", "tag"):
            for elem in root.findall(tag_name):
                g = (elem.text or "").strip()
                if not g or len(g) > 16 or g.upper() in skip_exact:
                    continue
                if g not in seen_g:
                    seen_g.add(g)
                    genres.append(g)
        w = _safe_int(root.findtext(".//video/width"))
        h = _safe_int(root.findtext(".//video/height"))
        dur = _safe_int(root.findtext(".//video/durationinseconds"))
        if dur <= 0:
            rt = (root.findtext("runtime") or "").strip()
            if rt.isdigit():
                dur = int(rt) * 60
        result = {
            "title": title,
            "plot": plot,
            "num": num,
            "actors": ", ".join(actors[:6]),
            "genres": genres[:10],
            "w": w,
            "h": h,
            "dur": dur,
        }
    except Exception:
        result = {}
    with _nfo_lock:
        _nfo_cache[cache_key] = result
    return result


def _find_poster(full, dir_files=None):
    """Return existing Emby poster/cover path if available."""
    stem = os.path.splitext(os.path.basename(full))[0]
    folder = os.path.dirname(full)
    if dir_files is not None:
        lower_map = {fn.lower(): fn for fn in dir_files}
        for name in (
            stem + "-poster.jpg",
            stem + "-poster.png",
            stem + "-thumb.jpg",
            stem + "-fanart.jpg",
            "poster.jpg",
            "poster.png",
            "cover.jpg",
            "folder.jpg",
            "thumb.jpg",
            "fanart.jpg",
        ):
            actual = lower_map.get(name.lower())
            if actual:
                p = os.path.join(folder, actual)
                if os.path.isfile(p) and os.path.getsize(p) > 0:
                    return p
        video_cnt = sum(1 for fn in dir_files if fn.lower().endswith(VIDEO_EXTS))
        if video_cnt <= 1:
            for suffix in ("-poster.jpg", "-poster.png", "-thumb.jpg", "-fanart.jpg"):
                for fn in sorted(dir_files):
                    if fn.lower().endswith(suffix):
                        p = os.path.join(folder, fn)
                        if os.path.isfile(p) and os.path.getsize(p) > 0:
                            return p
        return None

    stem_full, _ = os.path.splitext(full)
    for p in (
        stem_full + "-poster.jpg",
        stem_full + "-poster.png",
        stem_full + "-thumb.jpg",
        stem_full + "-fanart.jpg",
        os.path.join(folder, "poster.jpg"),
        os.path.join(folder, "poster.png"),
        os.path.join(folder, "cover.jpg"),
        os.path.join(folder, "folder.jpg"),
        os.path.join(folder, "thumb.jpg"),
        os.path.join(folder, "fanart.jpg"),
    ):
        if os.path.isfile(p) and os.path.getsize(p) > 0:
            return p
    try:
        files = sorted(os.listdir(folder))
        video_cnt = sum(1 for fn in files if fn.lower().endswith(VIDEO_EXTS))
        if video_cnt <= 1:
            for suffix in ("-poster.jpg", "-poster.png", "-thumb.jpg", "-fanart.jpg"):
                for fn in files:
                    if fn.lower().endswith(suffix):
                        p = os.path.join(folder, fn)
                        if os.path.isfile(p) and os.path.getsize(p) > 0:
                            return p
    except OSError:
        pass
    return None


def _find_backdrop(full):
    """Return landscape fanart/thumb path for library detail header."""
    stem, _ = os.path.splitext(full)
    folder = os.path.dirname(full)
    for p in (
        stem + "-fanart.jpg",
        os.path.join(folder, "fanart.jpg"),
        os.path.join(folder, "thumb.jpg"),
        os.path.join(folder, "backdrop.jpg"),
    ):
        if os.path.isfile(p) and os.path.getsize(p) > 0:
            return p
    return _find_poster(full)


def _find_subtitles(full, dir_files=None):
    """Return sorted list of sidecar subtitle tracks: [{'lang', 'label', 'ext', 'path'}]."""
    stem = os.path.splitext(os.path.basename(full))[0]
    folder = os.path.dirname(full)
    if dir_files is None:
        try:
            dir_files = os.listdir(folder)
        except OSError:
            return []

    prefix = stem + "."
    by_lang = {}
    for fn in dir_files:
        if not fn.startswith(prefix):
            continue
        low = fn.lower()
        ext = next((e for e in SUBTITLE_EXTS if low.endswith(e)), None)
        if not ext:
            continue
        rest = fn[len(prefix):-len(ext)]
        if rest == "":
            raw_lang = "default"
        elif rest.endswith("."):
            raw_lang = rest[:-1] or "default"
        else:
            raw_lang = rest
        norm_lang, label = SUB_LANG_LABELS.get(raw_lang.lower(), (raw_lang, raw_lang))
        path = os.path.join(folder, fn)
        existing = by_lang.get(norm_lang)
        if existing is None or SUB_EXT_PRIORITY[ext] < SUB_EXT_PRIORITY[existing["ext"]]:
            by_lang[norm_lang] = {
                "lang": norm_lang,
                "label": label,
                "ext": ext,
                "path": path,
            }

    def _sort_key(item):
        lang = item["lang"]
        try:
            prio = SUB_LANG_PRIORITY.index(lang)
        except ValueError:
            prio = len(SUB_LANG_PRIORITY)
        return (prio, SUB_EXT_PRIORITY[item["ext"]], lang.lower())

    return sorted(by_lang.values(), key=_sort_key)


def _enrich_bluray_metadata(sub_rel, fn, author, nfo):
    """Enrich .m2ts Blu-ray metadata with '蓝光' genre and clean fallback title."""
    is_m2ts = fn.lower().endswith(".m2ts")
    title = (nfo.get("title") or "").strip()
    actors = (nfo.get("actors") or "").strip()
    num = (nfo.get("num") or "").strip()
    genres = list(nfo.get("genres") or [])

    if is_m2ts and "蓝光" not in genres:
        genres = ["蓝光"] + genres

    if is_m2ts and not title:
        stem = os.path.splitext(fn)[0].strip()
        parts = [p for p in sub_rel.split("/")[:-1] if p and not p.upper().startswith(("BDMV", "STREAM"))]
        parent = parts[-1] if parts else ""
        title = f"{parent} · {stem}" if parent and parent not in stem else (stem or "Blu-ray Video")

    return author, title, actors, num, genres


def _scan_videos_uncached():
    items = []
    seen_inodes = set()
    meta_dirty = False
    for lib in LIBRARIES:
        prefix = lib["id"]
        base_dir = lib["path"]
        lib_name = lib["name"]
        lib_kind = lib["kind"]
        lib_readonly = bool(lib["readonly"])
        is_rich = (lib_kind == "library")
        if not os.path.isdir(base_dir):
            continue
        for root, dirs, files in os.walk(base_dir):
            dirs[:] = [d for d in dirs if not d.startswith(".")]
            for fn in files:
                if not fn.lower().endswith(VIDEO_EXTS):
                    continue
                full = os.path.join(root, fn)
                try:
                    st = os.stat(full)
                except OSError:
                    continue
                inode_key = (st.st_dev, st.st_ino)
                if inode_key in seen_inodes:
                    continue
                seen_inodes.add(inode_key)

                sub_rel = os.path.relpath(full, base_dir).replace("\\", "/")
                rel = f"{prefix}/{sub_rel}"
                parts = sub_rel.split("/")
                source = prefix
                if is_rich:
                    author = parts[0] if len(parts) >= 2 else lib_name
                else:
                    author = parts[-2] if len(parts) >= 2 else lib_name

                key = _thumb_key(rel, st.st_mtime, st.st_size)
                nfo = _parse_nfo(full, files) if is_rich else {}
                poster_path = _find_poster(full, files) if is_rich else None
                has_poster = poster_path is not None
                has_sub = bool(_find_subtitles(full, files))

                with _meta_lock:
                    cached = _meta_cache.get(rel)

                if cached and cached.get("mtime") == st.st_mtime and cached.get("size") == st.st_size:
                    w = cached.get("w", 1280 if is_rich else 720)
                    h = cached.get("h", 720 if is_rich else 1280)
                    dur = cached.get("dur", 0)
                    if cached.get("has_sub") is not has_sub:
                        with _meta_lock:
                            if rel in _meta_cache:
                                _meta_cache[rel]["has_sub"] = has_sub
                        meta_dirty = True
                    thumb_file = os.path.join(THUMB_DIR, f"{key}.jpg")
                    if not has_poster and not os.path.isfile(thumb_file):
                        _schedule_warm(rel, full, st.st_mtime, st.st_size)
                elif nfo.get("w") and nfo.get("h"):
                    w = nfo["w"]
                    h = nfo["h"]
                    dur = nfo.get("dur", 0)
                    with _meta_lock:
                        _meta_cache[rel] = {"mtime": st.st_mtime, "size": st.st_size, "w": w, "h": h, "dur": dur, "key": key, "has_sub": has_sub}
                    meta_dirty = True
                    if not has_poster:
                        _schedule_warm(rel, full, st.st_mtime, st.st_size)
                else:
                    w, h, dur = (1280, 720, nfo.get("dur", 0)) if is_rich else (720, 1280, 0)
                    if not has_poster:
                        _schedule_warm(rel, full, st.st_mtime, st.st_size)

                # For library cards with portrait poster, use poster aspect ratio so waterfall avoids awkward crops
                card_w, card_h = w, h
                if poster_path:
                    bn = os.path.basename(poster_path).lower()
                    if "poster" in bn or "cover" in bn or "folder" in bn:
                        card_w, card_h = 400, 560

                eff_author = author
                eff_title = nfo.get("title", "")
                eff_actors = nfo.get("actors", "")
                eff_num = nfo.get("num", "")
                eff_genres = nfo.get("genres", [])
                if is_rich or fn.lower().endswith(".m2ts"):
                    eff_author, eff_title, eff_actors, eff_num, eff_genres = _enrich_bluray_metadata(
                        sub_rel, fn, eff_author, nfo
                    )

                items.append({
                    "id": _video_id_for_rel(rel),
                    "rel": rel,
                    "source": source,
                    "library_name": lib_name,
                    "kind": lib_kind,
                    "readonly": lib_readonly,
                    "author": eff_author,
                    "title": eff_title,
                    "plot": nfo.get("plot", ""),
                    "actors": eff_actors,
                    "num": eff_num,
                    "size_mb": round(st.st_size / (1024 * 1024), 1),
                    "mtime": st.st_mtime,
                    "date": datetime.fromtimestamp(st.st_mtime).strftime("%Y-%m-%d %H:%M"),
                    "w": card_w,
                    "h": card_h,
                    "dur": dur,
                    "has_sub": has_sub,
                    "genres": eff_genres,
                    "v": key[:10],
                })
    if meta_dirty:
        _save_meta()
    items.sort(key=lambda x: x["mtime"], reverse=True)
    return items


def scan_videos(force_refresh=False):
    now = time.monotonic()
    need_bg = False
    with _scan_lock:
        items = _scan_cache["items"]
        if items is not None:
            if force_refresh or (now - _scan_cache["ts"]) >= SCAN_CACHE_TTL:
                need_bg = True
            else:
                return items
    if items is not None:
        if need_bg:
            _trigger_bg_scan()
        return items
    # Cold start fallback (no SSD snapshot yet): share the single background scan
    _trigger_bg_scan()
    _scan_ready_event.wait(timeout=60.0)
    with _scan_lock:
        if _scan_cache["items"] is not None:
            return _scan_cache["items"]
    fresh = _scan_videos_uncached()
    raw = json.dumps(fresh, ensure_ascii=False).encode("utf-8")
    with _scan_lock:
        _scan_cache["items"] = fresh
        _scan_cache["json_bytes"] = raw
        _scan_cache["ts"] = time.monotonic()
    _scan_ready_event.set()
    threading.Thread(target=_save_videos_snapshot_bytes, args=(raw,), daemon=True).start()
    return fresh


def get_videos_json_bytes(force_refresh=False):
    now = time.monotonic()
    need_bg = False
    with _scan_lock:
        raw = _scan_cache["json_bytes"]
        if raw is not None:
            if force_refresh or (now - _scan_cache["ts"]) >= SCAN_CACHE_TTL:
                need_bg = True
            else:
                return raw
    if raw is not None:
        if need_bg:
            _trigger_bg_scan()
        return raw
    items = scan_videos(force_refresh=force_refresh)
    with _scan_lock:
        if _scan_cache["json_bytes"] is not None:
            return _scan_cache["json_bytes"]
    return json.dumps(items, ensure_ascii=False).encode("utf-8")


def _is_safe_rel(rel):
    if not isinstance(rel, str):
        return False
    s = rel.strip()
    if not s or "\x00" in s:
        return False
    parts = s.replace("\\", "/").split("/")
    if ".." in parts:
        return False
    return True


def _resolve_rel_path(rel):
    """Resolve a relative library path to (canonical_rel, absolute_file_path) if it exists."""
    if not _is_safe_rel(rel):
        return None, None
    clean = rel.strip().replace("\\", "/").lstrip("/")
    for prefix, base_dir in ROOTS:
        if clean.startswith(prefix + "/"):
            sub = clean[len(prefix) + 1:]
            root_abs = os.path.abspath(base_dir)
            full = os.path.abspath(os.path.join(root_abs, sub))
            if full.startswith(root_abs + os.sep) and os.path.isfile(full):
                canon = f"{prefix}/" + os.path.relpath(full, root_abs).replace(os.sep, "/")
                return canon, full
            return None, None
    # Fallback: try matching unprefixed relative path against configured libraries in order
    for prefix, base_dir in ROOTS:
        root_abs = os.path.abspath(base_dir)
        full = os.path.abspath(os.path.join(root_abs, clean))
        if full.startswith(root_abs + os.sep) and os.path.isfile(full):
            canon = f"{prefix}/" + os.path.relpath(full, root_abs).replace(os.sep, "/")
            return canon, full
    return None, None


def _canonicalize_rel(raw_rel):
    """Return (canonical_rel, full_or_None). Raises ValueError if unsafe/empty."""
    if not _is_safe_rel(raw_rel):
        raise ValueError("invalid rel")
    clean = raw_rel.strip().replace("\\", "/").lstrip("/")
    canon, full = _resolve_rel_path(clean)
    if full:
        return canon, full
    if "%" in clean:
        unq = urllib.parse.unquote(clean)
        if _is_safe_rel(unq):
            canon2, full2 = _resolve_rel_path(unq)
            if full2:
                return canon2, full2
    return clean, None


def _db_connect():
    conn = sqlite3.connect(STATE_DB_FILE, timeout=15.0, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute("PRAGMA busy_timeout=5000")
    return conn


def init_state_db():
    global _db_initialized
    with _db_lock:
        if _db_initialized and os.path.isfile(STATE_DB_FILE):
            return
        os.makedirs(os.path.dirname(STATE_DB_FILE), exist_ok=True)
        conn = _db_connect()
        try:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS watch_history (
                    rel TEXT PRIMARY KEY,
                    video_id TEXT NOT NULL DEFAULT '',
                    source TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    num TEXT NOT NULL DEFAULT '',
                    author TEXT NOT NULL DEFAULT '',
                    actors TEXT NOT NULL DEFAULT '',
                    dur INTEGER NOT NULL DEFAULT 0,
                    size_mb REAL NOT NULL DEFAULT 0.0,
                    thumb_key TEXT NOT NULL DEFAULT '',
                    first_watched_at REAL NOT NULL,
                    last_watched_at REAL NOT NULL,
                    watch_count INTEGER NOT NULL DEFAULT 1,
                    last_pos_sec REAL NOT NULL DEFAULT 0.0,
                    status TEXT NOT NULL DEFAULT 'active',
                    deleted_at REAL
                );
                CREATE INDEX IF NOT EXISTS idx_watch_history_last ON watch_history(last_watched_at DESC);
                CREATE INDEX IF NOT EXISTS idx_watch_history_status ON watch_history(status);

                CREATE TABLE IF NOT EXISTS likes (
                    rel TEXT PRIMARY KEY,
                    created_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS favorites (
                    rel TEXT PRIMARY KEY,
                    created_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS cleanup_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    rel TEXT NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    source TEXT NOT NULL DEFAULT '',
                    size_mb REAL NOT NULL DEFAULT 0.0,
                    deleted_at REAL NOT NULL,
                    freed_bytes INTEGER NOT NULL DEFAULT 0,
                    detail TEXT NOT NULL DEFAULT ''
                );
                """
            )
            conn.commit()
            _db_initialized = True
        finally:
            conn.close()


def _preserve_history_thumb(canon_rel, full, tkey):
    """Ensure cache/thumbs/<tkey>.jpg exists on SSD so deleted history cards keep covers."""
    if not tkey or not full or not os.path.isfile(full):
        return ""
    dst = os.path.join(THUMB_DIR, f"{tkey}.jpg")
    if os.path.isfile(dst) and os.path.getsize(dst) > 0:
        return tkey
    if _is_library_rich_kind(canon_rel):
        poster = _find_poster(full)
        if poster and os.path.isfile(poster) and os.path.getsize(poster) > 0:
            lk = _get_thumb_lock(tkey)
            with lk:
                if os.path.isfile(dst) and os.path.getsize(dst) > 0:
                    return tkey
                tmp = f"{dst}.tmp.{os.getpid()}.{secrets.token_hex(4)}.jpg"
                try:
                    if poster.lower().endswith((".jpg", ".jpeg")):
                        shutil.copyfile(poster, tmp)
                        if os.path.isfile(tmp) and os.path.getsize(tmp) > 0:
                            os.replace(tmp, dst)
                            return tkey
                    else:
                        with _ffmpeg_sem:
                            r = subprocess.run(
                                [
                                    "ffmpeg", "-y", "-loglevel", "error",
                                    "-i", poster,
                                    "-vf", "scale='min(480,iw)':-2",
                                    "-q:v", "4",
                                    tmp,
                                ],
                                capture_output=True,
                                timeout=20,
                            )
                        if r.returncode == 0 and os.path.isfile(tmp) and os.path.getsize(tmp) > 0:
                            os.replace(tmp, dst)
                            return tkey
                        shutil.copyfile(poster, tmp)
                        if os.path.isfile(tmp) and os.path.getsize(tmp) > 0:
                            os.replace(tmp, dst)
                            return tkey
                except Exception:
                    pass
                finally:
                    if os.path.exists(tmp):
                        try:
                            os.remove(tmp)
                        except OSError:
                            pass
    if _ensure_thumb(full, tkey):
        return tkey
    return ""


def _resolve_item_metadata(canon_rel, full, fallback=None):
    """Resolve current video metadata cleanly without triggering a full directory walk."""
    fb = fallback if isinstance(fallback, dict) else {}
    info = {
        "video_id": _video_id_for_rel(canon_rel),
        "source": str(fb.get("source") or "").strip(),
        "title": str(fb.get("title") or "").strip(),
        "num": str(fb.get("num") or "").strip(),
        "author": str(fb.get("author") or "").strip(),
        "actors": str(fb.get("actors") or "").strip(),
        "dur": _safe_int(fb.get("dur"), 0),
        "size_mb": 0.0,
        "thumb_key": "",
    }
    try:
        if fb.get("size_mb") is not None and fb.get("size_mb") != "":
            info["size_mb"] = round(max(0.0, float(fb.get("size_mb"))), 1)
    except (TypeError, ValueError):
        pass

    # Derive source & author from canonical path if missing
    parts = canon_rel.split("/")
    lib = _library_for_rel(canon_rel)
    if not info["source"]:
        info["source"] = lib["id"] if lib else (parts[0] if parts else "")
    if not info["author"]:
        if lib and lib.get("kind") == "library":
            info["author"] = parts[1] if len(parts) >= 3 else lib["name"]
        elif lib:
            info["author"] = parts[-2] if len(parts) >= 3 else lib["name"]
        else:
            info["author"] = parts[-2] if len(parts) >= 3 else "unknown"

    # Check warm in-memory scan cache first
    cached_item = None
    with _scan_lock:
        items = _scan_cache.get("items")
        if isinstance(items, list):
            for it in items:
                if it.get("rel") == canon_rel:
                    cached_item = it
                    break

    if cached_item:
        info["video_id"] = cached_item.get("id") or info["video_id"]
        info["source"] = cached_item.get("source") or info["source"]
        info["title"] = cached_item.get("title") or info["title"]
        info["num"] = cached_item.get("num") or info["num"]
        info["author"] = cached_item.get("author") or info["author"]
        info["actors"] = cached_item.get("actors") or info["actors"]
        if cached_item.get("dur"):
            info["dur"] = _safe_int(cached_item.get("dur"), info["dur"])
        if cached_item.get("size_mb"):
            info["size_mb"] = round(float(cached_item.get("size_mb")), 1)

    if full and os.path.isfile(full):
        try:
            st = os.stat(full)
            info["size_mb"] = round(st.st_size / (1024 * 1024), 1)
            info["thumb_key"] = _thumb_key(canon_rel, st.st_mtime, st.st_size)
        except OSError:
            pass
        if _is_library_rich_kind(canon_rel) and not info["title"]:
            nfo = _parse_nfo(full)
            if nfo:
                info["title"] = nfo.get("title") or info["title"]
                info["num"] = nfo.get("num") or info["num"]
                info["actors"] = nfo.get("actors") or info["actors"]
                if nfo.get("dur") and not info["dur"]:
                    info["dur"] = _safe_int(nfo.get("dur"), 0)
        with _meta_lock:
            mc = _meta_cache.get(canon_rel)
        if mc and mc.get("dur") and not info["dur"]:
            info["dur"] = _safe_int(mc.get("dur"), 0)

    if not info["title"]:
        stem = os.path.splitext(os.path.basename(canon_rel))[0].strip()
        info["title"] = stem or canon_rel
    return info


def _serialize_history_row(row, likes_set, favorites_set, now_ts, cleanup_days=CLEANUP_DAYS_DEFAULT):
    rel = row["rel"]
    is_liked = rel in likes_set
    is_favorited = rel in favorites_set
    status = row["status"] or "active"
    last_watched_at = float(row["last_watched_at"] or 0.0)
    is_protected = (
        (CLEANUP_PROTECT_LIKED and is_liked)
        or (CLEANUP_PROTECT_FAVORITED and is_favorited)
        or _is_library_readonly(rel)
    )
    if status == "active" and not is_protected:
        expires_at = round(last_watched_at + float(cleanup_days) * 86400.0, 3)
        days_left = max(0.0, round((expires_at - now_ts) / 86400.0, 2))
    else:
        expires_at = None
        days_left = None
    return {
        "rel": rel,
        "id": row["video_id"] or _video_id_for_rel(rel),
        "source": row["source"] or "",
        "title": row["title"] or "",
        "num": row["num"] or "",
        "author": row["author"] or "",
        "actors": row["actors"] or "",
        "dur": int(row["dur"] or 0),
        "size_mb": round(float(row["size_mb"] or 0.0), 1),
        "thumb_key": row["thumb_key"] or "",
        "first_watched_at": float(row["first_watched_at"] or 0.0),
        "last_watched_at": last_watched_at,
        "watch_count": int(row["watch_count"] or 1),
        "last_pos_sec": round(float(row["last_pos_sec"] or 0.0), 3),
        "status": status,
        "deleted_at": float(row["deleted_at"]) if row["deleted_at"] is not None else None,
        "is_liked": is_liked,
        "is_favorited": is_favorited,
        "expires_at": expires_at,
        "days_left": days_left,
    }


def get_library_state(cleanup_days=CLEANUP_DAYS_DEFAULT):
    init_state_db()
    now_ts = time.time()
    conn = _db_connect()
    try:
        likes_rows = conn.execute("SELECT rel FROM likes ORDER BY created_at DESC").fetchall()
        fav_rows = conn.execute("SELECT rel FROM favorites ORDER BY created_at DESC").fetchall()
        hist_rows = conn.execute(
            "SELECT * FROM watch_history ORDER BY last_watched_at DESC"
        ).fetchall()
    finally:
        conn.close()

    likes_list = [r["rel"] for r in likes_rows]
    fav_list = [r["rel"] for r in fav_rows]
    likes_set = set(likes_list)
    fav_set = set(fav_list)

    history = []
    pending_cleanup_count = 0
    due_cleanup_count = 0
    deleted_auto_count = 0
    for r in hist_rows:
        item = _serialize_history_row(r, likes_set, fav_set, now_ts, cleanup_days=cleanup_days)
        history.append(item)
        if item["status"] == "active" and item["expires_at"] is not None:
            pending_cleanup_count += 1
            if item["days_left"] is not None and item["days_left"] <= 0:
                due_cleanup_count += 1
        elif item["status"] == "deleted_auto":
            deleted_auto_count += 1

    return {
        "ok": True,
        "likes": likes_list,
        "favorites": fav_list,
        "history": history,
        "cleanup_enabled": bool(CLEANUP_ENABLED),
        "cleanup_days": int(cleanup_days),
        "pending_cleanup_count": pending_cleanup_count,
        "due_cleanup_count": due_cleanup_count,
        "deleted_auto_count": deleted_auto_count,
    }


def record_watch(raw_rel, payload=None):
    init_state_db()
    canon_rel, full = _canonicalize_rel(raw_rel)
    req = payload if isinstance(payload, dict) else {}
    has_pos = "pos_sec" in req and req.get("pos_sec") is not None and req.get("pos_sec") != ""
    pos_sec = None
    if has_pos:
        try:
            pos_val = float(req.get("pos_sec"))
            if not math.isfinite(pos_val):
                raise ValueError("non-finite pos_sec")
            pos_sec = round(max(0.0, pos_val), 3)
        except (TypeError, ValueError):
            raise ValueError("invalid pos_sec")

    meta = _resolve_item_metadata(canon_rel, full, fallback=req)
    file_exists = bool(full and os.path.isfile(full))
    if file_exists and meta["thumb_key"]:
        thumb_dst = os.path.join(THUMB_DIR, f"{meta['thumb_key']}.jpg")
        if not (os.path.isfile(thumb_dst) and os.path.getsize(thumb_dst) > 0):
            _bg_executor.submit(_preserve_history_thumb, canon_rel, full, meta["thumb_key"])

    now_ts = round(time.time(), 3)
    with _db_lock:
        conn = _db_connect()
        try:
            existing = conn.execute(
                "SELECT * FROM watch_history WHERE rel = ?",
                (canon_rel,),
            ).fetchone()
            if existing is None:
                conn.execute(
                    """
                    INSERT INTO watch_history (
                        rel, video_id, source, title, num, author, actors,
                        dur, size_mb, thumb_key, first_watched_at, last_watched_at,
                        watch_count, last_pos_sec, status, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, 'active', NULL)
                    """,
                    (
                        canon_rel,
                        meta["video_id"],
                        meta["source"],
                        meta["title"],
                        meta["num"],
                        meta["author"],
                        meta["actors"],
                        meta["dur"],
                        meta["size_mb"],
                        meta["thumb_key"],
                        now_ts,
                        now_ts,
                        pos_sec if pos_sec is not None else 0.0,
                    ),
                )
            else:
                prev_last = float(existing["last_watched_at"] or 0.0)
                prev_count = int(existing["watch_count"] or 1)
                new_count = prev_count + 1 if (now_ts - prev_last) > 30.0 else prev_count
                new_pos = pos_sec if pos_sec is not None else float(existing["last_pos_sec"] or 0.0)
                prev_status = existing["status"] or "active"
                if prev_status in ("deleted_auto", "deleted_manual") and file_exists:
                    new_status = "active"
                    new_deleted_at = None
                else:
                    new_status = prev_status
                    new_deleted_at = existing["deleted_at"]

                conn.execute(
                    """
                    UPDATE watch_history
                    SET video_id = ?,
                        source = ?,
                        title = ?,
                        num = ?,
                        author = ?,
                        actors = ?,
                        dur = ?,
                        size_mb = ?,
                        thumb_key = ?,
                        last_watched_at = ?,
                        watch_count = ?,
                        last_pos_sec = ?,
                        status = ?,
                        deleted_at = ?
                    WHERE rel = ?
                    """,
                    (
                        meta["video_id"] or existing["video_id"],
                        meta["source"] or existing["source"],
                        meta["title"] or existing["title"],
                        meta["num"] or existing["num"],
                        meta["author"] or existing["author"],
                        meta["actors"] or existing["actors"],
                        meta["dur"] if meta["dur"] > 0 else int(existing["dur"] or 0),
                        meta["size_mb"] if meta["size_mb"] > 0 else float(existing["size_mb"] or 0.0),
                        meta["thumb_key"] or existing["thumb_key"],
                        now_ts,
                        new_count,
                        new_pos,
                        new_status,
                        new_deleted_at,
                        canon_rel,
                    ),
                )
            conn.commit()
            row = conn.execute("SELECT * FROM watch_history WHERE rel = ?", (canon_rel,)).fetchone()
            liked = conn.execute("SELECT 1 FROM likes WHERE rel = ?", (canon_rel,)).fetchone() is not None
            favorited = conn.execute("SELECT 1 FROM favorites WHERE rel = ?", (canon_rel,)).fetchone() is not None
        finally:
            conn.close()

    item = _serialize_history_row(
        row,
        {canon_rel} if liked else set(),
        {canon_rel} if favorited else set(),
        now_ts,
    )
    return {"ok": True, "rel": canon_rel, "item": item}


def set_or_toggle_flag(table, raw_rel, value=None):
    if table not in ("likes", "favorites"):
        raise ValueError("invalid table")
    init_state_db()
    canon_rel, _ = _canonicalize_rel(raw_rel)
    now_ts = round(time.time(), 3)
    with _db_lock:
        conn = _db_connect()
        try:
            exists = conn.execute(f"SELECT 1 FROM {table} WHERE rel = ?", (canon_rel,)).fetchone() is not None
            target = (not exists) if value is None else bool(value)
            if target:
                conn.execute(
                    f"INSERT OR IGNORE INTO {table} (rel, created_at) VALUES (?, ?)",
                    (canon_rel, now_ts),
                )
            else:
                conn.execute(f"DELETE FROM {table} WHERE rel = ?", (canon_rel,))
            conn.commit()
        finally:
            conn.close()
    key_name = "liked" if table == "likes" else "favorited"
    return {"ok": True, "rel": canon_rel, key_name: target}


def sync_likes_favorites(likes_in=None, favorites_in=None):
    init_state_db()
    now_ts = round(time.time(), 3)
    clean_likes = []
    if isinstance(likes_in, list):
        for raw in likes_in:
            if not isinstance(raw, str):
                continue
            try:
                c, _ = _canonicalize_rel(raw)
                clean_likes.append(c)
            except ValueError:
                continue
    clean_favs = []
    if isinstance(favorites_in, list):
        for raw in favorites_in:
            if not isinstance(raw, str):
                continue
            try:
                c, _ = _canonicalize_rel(raw)
                clean_favs.append(c)
            except ValueError:
                continue

    with _db_lock:
        conn = _db_connect()
        try:
            if clean_likes:
                conn.executemany(
                    "INSERT OR IGNORE INTO likes (rel, created_at) VALUES (?, ?)",
                    [(r, now_ts) for r in clean_likes],
                )
            if clean_favs:
                conn.executemany(
                    "INSERT OR IGNORE INTO favorites (rel, created_at) VALUES (?, ?)",
                    [(r, now_ts) for r in clean_favs],
                )
            conn.commit()
            likes_out = [r["rel"] for r in conn.execute("SELECT rel FROM likes ORDER BY created_at DESC").fetchall()]
            favs_out = [r["rel"] for r in conn.execute("SELECT rel FROM favorites ORDER BY created_at DESC").fetchall()]
        finally:
            conn.close()
    return {"ok": True, "likes": likes_out, "favorites": favs_out}


def delete_watch_history(raw_rel=None, clear_deleted=False):
    init_state_db()
    with _db_lock:
        conn = _db_connect()
        try:
            if clear_deleted:
                cur = conn.execute(
                    "DELETE FROM watch_history WHERE status IN ('deleted_auto', 'deleted_manual')"
                )
                conn.commit()
                return {"ok": True, "clear_deleted": True, "deleted_count": cur.rowcount}
            canon_rel, _ = _canonicalize_rel(raw_rel or "")
            cur = conn.execute("DELETE FROM watch_history WHERE rel = ?", (canon_rel,))
            conn.commit()
            return {"ok": True, "rel": canon_rel, "deleted_count": cur.rowcount}
        finally:
            conn.close()


_SIDECAR_EXTS = (".srt", ".vtt", ".ass", ".nfo", ".audio.m4a", ".audio.done")
_FOLDER_LEFTOVER_EXTS = (".nfo", ".jpg", ".jpeg", ".png")
_DOWNLOAD_STRAY_EXTS = (".nfo", ".txt", ".url", ".jpg", ".jpeg", ".png", ".torrent", ".html", ".htm")


def _get_qb_cfg():
    return CONFIG["auto_cleanup"]["qbittorrent"]


def _qb_container_to_host(cpath):
    qb = _get_qb_cfg()
    host_root = qb.get("download_root") or ""
    cont_root = qb.get("container_download_root") or "/downloads"
    if not cpath or not host_root:
        return None
    norm = os.path.normpath(str(cpath))
    if norm == cont_root:
        return host_root
    prefix = cont_root + "/"
    if norm.startswith(prefix):
        return os.path.abspath(os.path.join(host_root, norm[len(prefix):]))
    if norm.startswith(os.path.abspath(host_root)):
        return os.path.abspath(norm)
    return None


def _host_to_qb_container(hpath):
    qb = _get_qb_cfg()
    host_root = qb.get("download_root") or ""
    cont_root = qb.get("container_download_root") or "/downloads"
    if not hpath or not host_root:
        return None
    habs = os.path.abspath(hpath)
    root_abs = os.path.abspath(host_root)
    if habs == root_abs:
        return cont_root
    if habs.startswith(root_abs + os.sep):
        rel = os.path.relpath(habs, root_abs).replace(os.sep, "/")
        return f"{cont_root}/{rel}"
    return None


def _qb_session():
    qb = _get_qb_cfg()
    if not qb.get("enabled") or not qb.get("url") or requests is None:
        return None
    sess = requests.Session()
    sess.trust_env = False
    if qb.get("username") or qb.get("password"):
        try:
            r = sess.post(
                f"{qb['url']}/api/v2/auth/login",
                data={"username": qb.get("username", ""), "password": qb.get("password", "")},
                timeout=10,
            )
            if r.status_code != 200 or r.text.strip().lower() != "ok.":
                return None
        except Exception:
            return None
    return sess


def _qb_api_get_json(sess, api_subpath):
    qb = _get_qb_cfg()
    if sess is None or not qb.get("url"):
        return None
    try:
        r = sess.get(f"{qb['url']}/api/v2/{api_subpath.lstrip('/')}", timeout=10)
        if r.status_code != 200:
            return None
        return r.json()
    except Exception:
        return None


def _qb_api_delete_torrent(sess, torrent_hash, delete_files=True):
    qb = _get_qb_cfg()
    if sess is None or not qb.get("url") or not torrent_hash:
        return False
    try:
        r = sess.post(
            f"{qb['url']}/api/v2/torrents/delete",
            data={"hashes": torrent_hash, "deleteFiles": "true" if delete_files else "false"},
            timeout=10,
        )
        return r.status_code == 200
    except Exception:
        return False


def _find_download_hardlinks(orig_dev, orig_ino, orig_size, download_root):
    """Fast size-filtered recursive scan under download_root for matching (st_dev, st_ino)."""
    if not download_root:
        return []
    root_abs = os.path.abspath(download_root)
    if not os.path.isdir(root_abs):
        return []
    matches = []
    stack = [root_abs]
    while stack:
        cur = stack.pop()
        try:
            with os.scandir(cur) as it:
                for entry in it:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            if not entry.name.startswith("."):
                                stack.append(entry.path)
                        elif entry.is_file(follow_symlinks=False):
                            est = entry.stat(follow_symlinks=False)
                            if est.st_size == orig_size and est.st_dev == orig_dev and est.st_ino == orig_ino:
                                p_abs = os.path.abspath(entry.path)
                                if p_abs.startswith(root_abs + os.sep):
                                    matches.append(p_abs)
                    except OSError:
                        continue
        except OSError:
            continue
    return matches


def _cleanup_empty_download_dir(hl_dir, root_abs):
    """Remove stray leftovers and empty folder strictly deeper than download_root."""
    removed = []
    freed = 0
    if not hl_dir or not root_abs:
        return removed, freed
    dir_abs = os.path.abspath(hl_dir)
    if dir_abs == root_abs or not dir_abs.startswith(root_abs + os.sep):
        return removed, freed
    if not os.path.isdir(dir_abs):
        return removed, freed

    has_video = False
    has_subdir = False
    try:
        with os.scandir(dir_abs) as it:
            for entry in it:
                if entry.is_dir(follow_symlinks=False):
                    has_subdir = True
                    break
                if entry.is_file(follow_symlinks=False) and entry.name.lower().endswith(VIDEO_EXTS):
                    has_video = True
                    break
    except OSError:
        return removed, freed

    if has_video or has_subdir:
        return removed, freed

    try:
        for fn in os.listdir(dir_abs):
            if fn.lower().endswith(_DOWNLOAD_STRAY_EXTS):
                lp = os.path.join(dir_abs, fn)
                if os.path.isfile(lp):
                    try:
                        lsz = os.path.getsize(lp)
                        os.remove(lp)
                        removed.append(lp)
                        freed += lsz
                    except OSError:
                        pass
        os.rmdir(dir_abs)
        removed.append(dir_abs)
    except OSError:
        pass
    return removed, freed


def _cleanup_download_hardlinks_and_qb(orig_dev, orig_ino, orig_size):
    """Optionally clean matching hardlinks in configured download_root and single-video qB torrents."""
    qb = _get_qb_cfg()
    download_root = qb.get("download_root") or ""
    if not qb.get("enabled") or not download_root:
        return [], 0, []
    root_abs = os.path.abspath(download_root)
    hl_paths = _find_download_hardlinks(orig_dev, orig_ino, orig_size, root_abs)
    if not hl_paths:
        return [], 0, []

    removed = []
    freed_extra = 0
    details = []
    qb_deleted_hashes = set()
    hl_set = set(hl_paths)
    hl_cpaths = [(p, _host_to_qb_container(p)) for p in hl_paths]

    sess = _qb_session()
    torrents = _qb_api_get_json(sess, "torrents/info") if sess else None
    if isinstance(torrents, list) and torrents:
        matched_torrents = []
        seen_hashes = set()
        for t in torrents:
            if not isinstance(t, dict):
                continue
            thash = str(t.get("hash") or "").strip()
            if not thash or thash in seen_hashes:
                continue
            cp = os.path.normpath(str(t.get("content_path") or "").strip())
            sp = os.path.normpath(str(t.get("save_path") or "").strip())
            tname = str(t.get("name") or "").strip()
            if not cp or cp == ".":
                cp = os.path.normpath(os.path.join(sp, tname)) if (sp and tname) else ""
            if not cp:
                continue
            for _hp, hc in hl_cpaths:
                if hc and (hc == cp or hc.startswith(cp + "/")):
                    matched_torrents.append(t)
                    seen_hashes.add(thash)
                    break

        for t in matched_torrents:
            thash = str(t.get("hash") or "").strip()
            sp = os.path.normpath(str(t.get("save_path") or "").strip())
            tfiles = _qb_api_get_json(sess, f"torrents/files?hash={urllib.parse.quote(thash)}")
            if not isinstance(tfiles, list):
                continue

            other_kept_videos = 0
            for tf in tfiles:
                if not isinstance(tf, dict):
                    continue
                fname = str(tf.get("name") or "").strip()
                if not fname or not fname.lower().endswith(VIDEO_EXTS):
                    continue
                c_full = os.path.normpath(os.path.join(sp, fname))
                h_full = _qb_container_to_host(c_full)
                if not h_full or h_full in hl_set:
                    continue
                try:
                    fst = os.stat(h_full)
                except OSError:
                    continue
                if fst.st_dev == orig_dev and fst.st_ino == orig_ino:
                    continue
                if fst.st_nlink > 1:
                    other_kept_videos += 1

            if other_kept_videos == 0:
                if _qb_api_delete_torrent(sess, thash, delete_files=True):
                    qb_deleted_hashes.add(thash)
                    details.append(f"deleted qB torrent {thash[:8]}")
                    for _ in range(15):
                        if not any(os.path.exists(p) for p in hl_paths):
                            break
                        time.sleep(0.1)
            else:
                details.append(f"kept multi-video qB torrent {thash[:8]} ({other_kept_videos} other video(s))")

    unlinked_direct = 0
    touched_dirs = set()
    for hp in hl_paths:
        if not hp.startswith(root_abs + os.sep):
            continue
        touched_dirs.add(os.path.dirname(hp))
        if os.path.isfile(hp):
            try:
                os.remove(hp)
                removed.append(hp)
                unlinked_direct += 1
            except OSError:
                pass
        elif qb_deleted_hashes:
            removed.append(hp)

    if unlinked_direct:
        details.append(f"unlinked {unlinked_direct} download hardlink(s)")

    for td in touched_dirs:
        d_rem, d_freed = _cleanup_empty_download_dir(td, root_abs)
        if d_rem:
            removed.extend(d_rem)
            freed_extra += d_freed
            if td in d_rem:
                details.append("removed empty download folder")

    return removed, freed_extra, details


def _remove_matching_stem_sidecars(folder, stem, include_images=False):
    removed = []
    freed = 0
    if not folder or not stem or not os.path.isdir(folder):
        return removed, freed
    try:
        entries = os.listdir(folder)
    except OSError:
        return removed, freed
    img_suffixes = ("-poster.jpg", "-poster.png", "-fanart.jpg", "-thumb.jpg") if include_images else ()
    for fn in entries:
        low = fn.lower()
        matched = False
        if fn.startswith(stem + ".") and low.endswith(_SIDECAR_EXTS):
            matched = True
        elif include_images and fn.startswith(stem + "-") and low.endswith(img_suffixes):
            matched = True
        if not matched:
            continue
        p = os.path.join(folder, fn)
        if not os.path.isfile(p):
            continue
        try:
            sz = os.path.getsize(p)
            os.remove(p)
            removed.append(p)
            freed += sz
        except OSError:
            pass
    return removed, freed


def _delete_video_file(rel, reason="manual", keep_thumb=True, update_meta_cache=True):
    """Safely delete a video from a writable library, clean sidecars/hardlinks, preserve history & cover."""
    init_state_db()
    canon_rel, full = _canonicalize_rel(rel)
    if _is_library_readonly(canon_rel):
        raise PermissionError("Target library is configured as read-only")
    now_ts = round(time.time(), 3)
    new_status = "deleted_auto" if reason == "auto" else "deleted_manual"
    removed_paths = []
    freed_bytes = 0
    tkey = ""
    detail_parts = []

    if not full or not os.path.isfile(full):
        # Update watch_history status if present
        with _db_lock:
            conn = _db_connect()
            try:
                row = conn.execute("SELECT title, source, size_mb FROM watch_history WHERE rel = ?", (canon_rel,)).fetchone()
                if row is not None:
                    conn.execute(
                        "UPDATE watch_history SET status = ?, deleted_at = ? WHERE rel = ?",
                        (new_status, now_ts, canon_rel),
                    )
                    if reason == "auto":
                        conn.execute(
                            """
                            INSERT INTO cleanup_log (rel, title, source, size_mb, deleted_at, freed_bytes, detail)
                            VALUES (?, ?, ?, ?, ?, 0, ?)
                            """,
                            (canon_rel, row["title"], row["source"], row["size_mb"], now_ts, "file already missing"),
                        )
                    conn.commit()
            finally:
                conn.close()
        return {
            "ok": False,
            "missing": True,
            "rel": canon_rel,
            "freed_bytes": 0,
            "removed_paths": [],
            "detail": "file not found",
        }

    if not full.lower().endswith(VIDEO_EXTS):
        raise ValueError("target is not a video file")

    st = os.stat(full)
    orig_size = st.st_size
    orig_dev, orig_ino, orig_nlink = st.st_dev, st.st_ino, st.st_nlink
    tkey = _thumb_key(canon_rel, st.st_mtime, st.st_size)

    # Preserve cover thumbnail BEFORE unlinking video/poster
    if keep_thumb:
        _preserve_history_thumb(canon_rel, full, tkey)

    # Gather metadata before deleting (for cleanup_log)
    meta = _resolve_item_metadata(canon_rel, full)

    # Remove primary video file
    os.remove(full)
    removed_paths.append(full)
    freed_bytes += orig_size

    # Remove live subtitle chunk cache for this rel
    live_sub_path = os.path.join(
        LIVE_SUB_CACHE_DIR,
        f"{hashlib.md5(canon_rel.encode('utf-8')).hexdigest()}.json",
    )
    if os.path.isfile(live_sub_path):
        try:
            lsz = os.path.getsize(live_sub_path)
            os.remove(live_sub_path)
            removed_paths.append(live_sub_path)
            freed_bytes += lsz
        except OSError:
            pass

    # Sidecar & empty folder cleanup
    folder = os.path.dirname(full)
    stem = os.path.splitext(os.path.basename(full))[0]
    sc_rem, sc_freed = _remove_matching_stem_sidecars(folder, stem, include_images=False)
    removed_paths.extend(sc_rem)
    freed_bytes += sc_freed

    lib = _library_for_rel(canon_rel)
    if lib and lib.get("kind") == "library":
        lib_root_abs = os.path.abspath(lib["path"])
        folder_abs = os.path.abspath(folder)
        if folder_abs != lib_root_abs and folder_abs.startswith(lib_root_abs + os.sep):
            has_remaining_video = False
            has_non_hidden_subdir = False
            try:
                for entry in os.scandir(folder_abs):
                    if entry.is_dir(follow_symlinks=False):
                        if not entry.name.startswith("."):
                            has_non_hidden_subdir = True
                            break
                    elif entry.is_file(follow_symlinks=False):
                        if entry.name.lower().endswith(VIDEO_EXTS):
                            has_remaining_video = True
                            break
            except OSError:
                has_remaining_video = True

            if not has_remaining_video and not has_non_hidden_subdir:
                try:
                    for fn in os.listdir(folder_abs):
                        if fn.lower().endswith(_FOLDER_LEFTOVER_EXTS):
                            lp = os.path.join(folder_abs, fn)
                            if os.path.isfile(lp):
                                try:
                                    lsz = os.path.getsize(lp)
                                    os.remove(lp)
                                    removed_paths.append(lp)
                                    freed_bytes += lsz
                                except OSError:
                                    pass
                    os.rmdir(folder_abs)
                    removed_paths.append(folder_abs)
                    detail_parts.append("removed empty media folder")
                except OSError:
                    pass

        # Optional qBittorrent hardlink cleanup when explicitly enabled in config.yaml
        if orig_nlink > 1:
            dl_rem, dl_freed, dl_details = _cleanup_download_hardlinks_and_qb(
                orig_dev, orig_ino, orig_size
            )
            if dl_rem:
                removed_paths.extend(dl_rem)
            freed_bytes += dl_freed
            if dl_details:
                detail_parts.extend(dl_details)

    if not keep_thumb and tkey:
        tp = os.path.join(THUMB_DIR, f"{tkey}.jpg")
        if os.path.isfile(tp):
            try:
                os.remove(tp)
            except OSError:
                pass

    if update_meta_cache:
        with _meta_lock:
            _meta_cache.pop(canon_rel, None)
        _save_meta()
        _remove_rel_from_scan_cache(canon_rel)

    detail_str = "; ".join(detail_parts) if detail_parts else f"removed {len(removed_paths)} item(s)"
    with _db_lock:
        conn = _db_connect()
        try:
            row = conn.execute("SELECT title, source, size_mb FROM watch_history WHERE rel = ?", (canon_rel,)).fetchone()
            if row is not None:
                conn.execute(
                    """
                    UPDATE watch_history
                    SET status = ?,
                        deleted_at = ?,
                        thumb_key = CASE WHEN thumb_key = '' THEN ? ELSE thumb_key END
                    WHERE rel = ?
                    """,
                    (new_status, now_ts, tkey, canon_rel),
                )
            if reason == "auto":
                log_title = (row["title"] if row and row["title"] else meta["title"])
                log_source = (row["source"] if row and row["source"] else meta["source"])
                log_size_mb = (
                    float(row["size_mb"])
                    if row and row["size_mb"]
                    else round(orig_size / (1024 * 1024), 1)
                )
                conn.execute(
                    """
                    INSERT INTO cleanup_log (rel, title, source, size_mb, deleted_at, freed_bytes, detail)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    (canon_rel, log_title, log_source, log_size_mb, now_ts, int(freed_bytes), detail_str),
                )
            conn.commit()
        finally:
            conn.close()

    return {
        "ok": True,
        "missing": False,
        "rel": canon_rel,
        "thumb_key": tkey,
        "freed_bytes": int(freed_bytes),
        "removed_paths": removed_paths,
        "detail": detail_str,
    }


def run_auto_cleanup(days=CLEANUP_DAYS_DEFAULT, dry_run=None, from_cli=False):
    """Find and optionally delete active watched videos older than `days` in writable libraries."""
    init_state_db()
    if dry_run is None:
        dry_run = CLEANUP_DRY_RUN_DEFAULT
    eff_days = max(1.0, min(3650.0, float(days)))
    now_ts = time.time()
    cutoff = now_ts - eff_days * 86400.0

    where_clauses = ["w.status = 'active'", "w.last_watched_at <= ?"]
    if CLEANUP_PROTECT_LIKED:
        where_clauses.append("w.rel NOT IN (SELECT rel FROM likes)")
    if CLEANUP_PROTECT_FAVORITED:
        where_clauses.append("w.rel NOT IN (SELECT rel FROM favorites)")
    where_sql = " AND ".join(where_clauses)

    conn = _db_connect()
    try:
        rows = conn.execute(
            f"""
            SELECT w.*
            FROM watch_history w
            WHERE {where_sql}
            ORDER BY w.last_watched_at ASC
            """,
            (cutoff,),
        ).fetchall()
    finally:
        conn.close()

    candidates = []
    est_bytes = 0
    for r in rows:
        rel = r["rel"]
        if _is_library_readonly(rel):
            continue
        _, full = _resolve_rel_path(rel)
        exists = bool(full and os.path.isfile(full))
        size_mb = float(r["size_mb"] or 0.0)
        if exists:
            try:
                sz = os.path.getsize(full)
                est_bytes += sz
                size_mb = round(sz / (1024 * 1024), 1)
            except OSError:
                pass
        last_w = float(r["last_watched_at"] or 0.0)
        candidates.append({
            "rel": rel,
            "id": r["video_id"] or _video_id_for_rel(rel),
            "source": r["source"] or "",
            "title": r["title"] or "",
            "author": r["author"] or "",
            "size_mb": round(size_mb, 1),
            "last_watched_at": last_w,
            "days_since_watched": round(max(0.0, (now_ts - last_w) / 86400.0), 2),
            "file_exists": exists,
        })

    if dry_run:
        return {
            "ok": True,
            "dry_run": True,
            "days": eff_days,
            "candidates": candidates,
            "deleted": [],
            "freed_mb": 0.0,
            "estimated_freed_mb": round(est_bytes / (1024 * 1024), 2),
        }

    deleted = []
    total_freed = 0
    for cand in candidates:
        rel = cand["rel"]
        if _is_library_readonly(rel):
            continue
        # Re-verify protection immediately before deleting to avoid TOCTOU race
        with _db_lock:
            c2 = _db_connect()
            try:
                still_eligible = c2.execute(
                    f"""
                    SELECT 1 FROM watch_history w
                    WHERE w.rel = ?
                      AND {where_sql}
                    """,
                    (rel, cutoff),
                ).fetchone() is not None
            finally:
                c2.close()
        if not still_eligible:
            continue
        try:
            res = _delete_video_file(
                rel,
                reason="auto",
                keep_thumb=True,
                update_meta_cache=(not from_cli),
            )
            fb = int(res.get("freed_bytes") or 0)
            total_freed += fb
            deleted.append({
                "rel": rel,
                "title": cand["title"],
                "source": cand["source"],
                "size_mb": cand["size_mb"],
                "freed_bytes": fb,
                "missing": bool(res.get("missing")),
                "detail": res.get("detail") or "",
            })
        except Exception as e:
            deleted.append({
                "rel": rel,
                "title": cand["title"],
                "source": cand["source"],
                "size_mb": cand["size_mb"],
                "freed_bytes": 0,
                "error": str(e),
            })

    return {
        "ok": True,
        "dry_run": False,
        "days": eff_days,
        "candidates": candidates,
        "deleted": deleted,
        "freed_mb": round(total_freed / (1024 * 1024), 2),
    }


_SRT_TIME_RE = re.compile(
    r"^\s*(?:(\d+):)?(\d{1,2}):(\d{2})[,.](\d{1,3})\s*-->\s*(?:(\d+):)?(\d{1,2}):(\d{2})[,.](\d{1,3})"
)
_ASS_TAG_RE = re.compile(r"\{\\[^}]*\}")
_CUE_NORM_RE = re.compile(r"[\s\W_]+", re.UNICODE)


def _get_asr_runtime_config():
    ai_cfg = CONFIG["ai_subtitle"]
    return {
        "enabled": bool(ai_cfg.get("enabled")),
        "min_duration_sec": float(ai_cfg.get("min_duration_sec", 300.0)),
        "default_lang": (ai_cfg.get("default_lang") or "auto").strip(),
        "asr_url": (ai_cfg.get("asr_url") or "").strip().rstrip("/"),
        "asr_api_key": (ai_cfg.get("asr_api_key") or "").strip(),
        "asr_model": (ai_cfg.get("asr_model") or "whisper-1").strip(),
        "llm_url": (ai_cfg.get("llm_url") or "").strip().rstrip("/"),
        "llm_api_key": (ai_cfg.get("llm_api_key") or "").strip(),
        "llm_model": (ai_cfg.get("llm_model") or "gpt-4o-mini").strip(),
        "target_lang": (ai_cfg.get("target_lang") or "Simplified Chinese").strip(),
    }


def _get_live_file_lock(key):
    with _live_sub_locks_guard:
        lk = _live_sub_file_locks.get(key)
        if lk is None:
            lk = threading.Lock()
            _live_sub_file_locks[key] = lk
        return lk


def _get_live_gen_lock(key):
    with _live_sub_locks_guard:
        lk = _live_sub_gen_locks.get(key)
        if lk is None:
            lk = threading.Lock()
            _live_sub_gen_locks[key] = lk
        return lk


def _atomic_write_utf8(path, content):
    parent = os.path.dirname(path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = os.path.join(parent, f".{os.path.basename(path)}.tmp.{os.getpid()}.{secrets.token_hex(4)}")
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            f.write(content)
        os.replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            try:
                os.remove(tmp)
            except OSError:
                pass


def _format_srt_ts(seconds):
    if seconds < 0:
        seconds = 0.0
    millis = int(round(float(seconds) * 1000))
    hours, rem = divmod(millis, 3_600_000)
    minutes, rem = divmod(rem, 60_000)
    secs, ms = divmod(rem, 1000)
    return f"{hours:02d}:{minutes:02d}:{secs:02d},{ms:03d}"


def _build_cue_text(orig, zh):
    orig_s = (orig or "").strip()
    zh_s = (zh or "").strip()
    if zh_s and orig_s and zh_s != orig_s:
        return f"{zh_s}\n{orig_s}"
    return zh_s or orig_s


def _parse_srt_cues(srt_path, lang_hint="bi"):
    try:
        with open(srt_path, "rb") as f:
            raw = f.read()
    except OSError:
        return []
    text = _decode_text_safe(raw).replace("\r\n", "\n").replace("\r", "\n")
    cues = []
    for block in re.split(r"\n\s*\n", text.strip()):
        lines = [ln.strip() for ln in block.split("\n") if ln.strip()]
        if len(lines) < 2:
            continue
        ts_idx = -1
        m = None
        for idx_l, ln in enumerate(lines[:3]):
            m_cand = _SRT_TIME_RE.match(ln)
            if m_cand:
                ts_idx = idx_l
                m = m_cand
                break
        if ts_idx < 0 or m is None:
            continue
        payload_lines = [
            _ASS_TAG_RE.sub("", ln).strip()
            for ln in lines[ts_idx + 1:]
        ]
        payload_lines = [ln for ln in payload_lines if ln]
        if not payload_lines:
            continue

        sh = int(m.group(1) or 0)
        sm = int(m.group(2) or 0)
        ss = int(m.group(3) or 0)
        sms_raw = m.group(4) or "0"
        sms = int(sms_raw.ljust(3, "0")[:3])
        eh = int(m.group(5) or 0)
        em = int(m.group(6) or 0)
        es = int(m.group(7) or 0)
        ems_raw = m.group(8) or "0"
        ems = int(ems_raw.ljust(3, "0")[:3])

        start_sec = round(sh * 3600 + sm * 60 + ss + sms / 1000.0, 3)
        end_sec = round(eh * 3600 + em * 60 + es + ems / 1000.0, 3)
        if end_sec <= start_sec:
            end_sec = round(start_sec + 0.5, 3)

        if len(payload_lines) >= 2 and lang_hint not in ("zh-CN", "zh", "zh-TW"):
            # Standard .bi.srt layout: line 0 = original language, line 1+ = translated language
            orig = payload_lines[0]
            zh = " ".join(payload_lines[1:])
        elif lang_hint in ("zh-CN", "zh", "zh-TW"):
            zh = " ".join(payload_lines)
            orig = zh
        else:
            orig = payload_lines[0]
            zh = payload_lines[0]

        cues.append({
            "start": start_sec,
            "end": end_sec,
            "orig": orig,
            "zh": zh,
            "text": _build_cue_text(orig, zh),
        })
    cues.sort(key=lambda c: (c["start"], c["end"]))
    return cues


def _find_existing_ai_srt(full):
    """Check if <stem>.bi.srt (or .zh-CN.srt / .srt) already exists beside video."""
    folder = os.path.dirname(full)
    stem = os.path.splitext(os.path.basename(full))[0]
    try:
        dir_files = os.listdir(folder)
    except OSError:
        return None, None
    lower_map = {fn.lower(): fn for fn in dir_files}
    stem_low = stem.lower()
    candidates = [
        (f"{stem_low}.bi.srt", "bi"),
        (f"{stem_low}.bilingual.srt", "bi"),
        (f"{stem_low}.zh-cn.srt", "zh-CN"),
        (f"{stem_low}.chs.srt", "zh-CN"),
        (f"{stem_low}.zh.srt", "zh"),
        (f"{stem_low}.zh-hans.srt", "zh"),
        (f"{stem_low}.srt", "default"),
    ]
    for target_low, lang_hint in candidates:
        real_fn = lower_map.get(target_low)
        if not real_fn:
            continue
        p = os.path.join(folder, real_fn)
        try:
            if os.path.isfile(p) and os.path.getsize(p) > 0:
                return p, lang_hint
        except OSError:
            continue
    return None, None


def _probe_duration_exact(full):
    cmd = [
        "ffprobe",
        "-v", "error",
        "-show_entries", "format=duration",
        "-of", "default=nw=1:nk=1",
        full,
    ]
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=20)
        if r.returncode == 0 and (r.stdout or "").strip():
            val = float(r.stdout.strip())
            if val > 0:
                return val
    except Exception:
        pass
    return 0.0


def _get_or_probe_duration(canon_rel, full):
    with _meta_lock:
        entry = _meta_cache.get(canon_rel)
    if entry:
        try:
            cached_dur = float(entry.get("dur") or 0)
            if cached_dur > 0:
                # Guard against bogus NFO runtime (e.g. 120 written as seconds instead of minutes on multi-GB movies)
                if cached_dur <= SHORT_VIDEO_MAX_SEC and os.path.getsize(full) > 100 * 1024 * 1024:
                    cached_dur = 0.0
                if cached_dur > 0:
                    return cached_dur
        except (TypeError, ValueError, OSError):
            pass
    dur = _probe_duration_exact(full)
    if dur > 0:
        try:
            st = os.stat(full)
            key = _thumb_key(canon_rel, st.st_mtime, st.st_size)
            is_rich = _is_library_rich_kind(canon_rel)
            with _meta_lock:
                cur = dict(_meta_cache.get(canon_rel) or {})
                cur.setdefault("mtime", st.st_mtime)
                cur.setdefault("size", st.st_size)
                cur.setdefault("w", 1280 if is_rich else 720)
                cur.setdefault("h", 720 if is_rich else 1280)
                cur["dur"] = int(round(dur))
                cur["key"] = key
                _meta_cache[canon_rel] = cur
            _save_meta()
        except OSError:
            pass
    return dur


def _postprocess_ja_text(text):
    t = re.sub(r"\s+", "", (text or "").strip())
    if not t:
        return ""
    t = re.sub(
        r"^(そして|しかし|だから|それで|でも|または|ところが|ただし|すなわち|一方|また|それから|それに)",
        r"\1、",
        t,
    )
    if not t.endswith(("。", "、", "?", "？", "!", "！")):
        if re.search(r"[あ-ん]$", t) and len(t) >= 3:
            t += "。"
    return t


def _extract_json_array(text):
    text = (text or "").strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text)
        text = re.sub(r"\s*```$", "", text)
    cands = [text]
    s = text.find("[")
    e = text.rfind("]")
    if s != -1 and e != -1 and e > s:
        cands.append(text[s:e + 1])
    for cand in cands:
        try:
            parsed = json.loads(cand)
            if isinstance(parsed, list):
                return parsed
        except json.JSONDecodeError:
            continue
    return None


def _translate_batch_llm_once(lines, source_lang, cfg):
    if requests is None:
        raise RuntimeError("Python 'requests' package is required for AI subtitle translation")
    base = (cfg.get("llm_url") or "").strip().rstrip("/")
    if not base:
        raise RuntimeError("ai_subtitle.llm_url not configured")
    api_key = cfg.get("llm_api_key") or ""
    model = cfg.get("llm_model") or "gpt-4o-mini"
    target_lang = cfg.get("target_lang") or "Simplified Chinese"
    lang_map = {"ja": "Japanese", "en": "English", "ko": "Korean", "zh": "Chinese"}
    full_name = lang_map.get(source_lang, source_lang or "foreign language")
    if base.endswith("/chat/completions"):
        url = base
    elif base.endswith("/v1"):
        url = f"{base}/chat/completions"
    else:
        url = f"{base}/v1/chat/completions"
    prompt = (
        f"Translate each {full_name} subtitle line into natural {target_lang}.\n"
        "Return a JSON array of strings only.\n"
        "The array length must exactly match the input array length.\n"
        "Preserve order. Do not add explanations or markdown.\n\n"
        + json.dumps(lines, ensure_ascii=False)
    )
    payload = {
        "model": model,
        "temperature": 0.2,
        "messages": [
            {
                "role": "system",
                "content": f"You are a careful {full_name} to {target_lang} subtitle translator.",
            },
            {"role": "user", "content": prompt},
        ],
    }
    headers = {"Content-Type": "application/json"}
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    sess = requests.Session()
    sess.trust_env = False
    resp = sess.post(url, headers=headers, json=payload, timeout=(15.0, 120.0))
    if resp.status_code != 200:
        raise RuntimeError(f"LLM HTTP {resp.status_code}: {resp.text[:240]}")
    data = resp.json()
    content = ((data.get("choices") or [{}])[0].get("message") or {}).get("content") or ""
    parsed = _extract_json_array(content)
    if isinstance(parsed, list) and len(parsed) == len(lines):
        return [str(x).strip() for x in parsed]
    out = []
    for raw in content.splitlines():
        ln = raw.strip()
        if not ln:
            continue
        ln = re.sub(r"^\s*\d+[\.\)、:：-]\s*", "", ln)
        out.append(ln)
    if len(out) != len(lines):
        raise RuntimeError(f"LLM count mismatch: expected {len(lines)}, got {len(out)}")
    return out


def _translate_batch_llm(lines, source_lang, cfg):
    try:
        return _translate_batch_llm_once(lines, source_lang, cfg)
    except Exception:
        if len(lines) <= 1:
            raise
        mid = len(lines) // 2
        return _translate_batch_llm(lines[:mid], source_lang, cfg) + _translate_batch_llm(
            lines[mid:], source_lang, cfg
        )


def _translate_lines_to_target(lines, source_lang, cfg):
    if not lines:
        return []
    if not cfg.get("llm_url"):
        return list(lines)
    out = []
    for i in range(0, len(lines), TRANSLATE_BATCH_SIZE):
        batch = lines[i:i + TRANSLATE_BATCH_SIZE]
        out.extend(_translate_batch_llm(batch, source_lang, cfg))
    return out


def _transcribe_and_translate_audio(full, asr_lang, cfg, start_sec=None, dur_sec=None):
    """Extract Opus 16kHz mono to /tmp, call Whisper-compatible ASR + optional OpenAI-compatible LLM.
    Returns (detected_lang, is_zh, cues).
    """
    if requests is None:
        raise RuntimeError("Python 'requests' package is required for AI subtitles")
    asr_url = (cfg.get("asr_url") or "").strip().rstrip("/")
    if not asr_url:
        raise RuntimeError("ai_subtitle.asr_url is not configured in config.yaml")

    ogg_path = f"/tmp/live_sub_{os.getpid()}_{secrets.token_hex(6)}.ogg"
    offset = float(start_sec) if (start_sec is not None and float(start_sec) > 0) else 0.0
    try:
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin", "-y"]
        if start_sec is not None and dur_sec is not None:
            cmd.extend(["-ss", f"{float(start_sec):.3f}", "-t", f"{float(dur_sec):.3f}"])
        cmd.extend([
            "-i", full,
            "-vn", "-ac", "1", "-ar", "16000",
            "-c:a", "libopus", "-b:a", "32k",
            ogg_path,
        ])
        with _live_sub_ffmpeg_sem:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
        if proc.returncode != 0 or not os.path.isfile(ogg_path) or os.path.getsize(ogg_path) == 0:
            err_msg = (proc.stderr or "").strip()
            low_err = err_msg.lower()
            if (
                "does not contain any stream" in low_err
                or "matches no streams" in low_err
                or "output file is empty" in low_err
            ):
                return "", True, []
            raise RuntimeError(f"ffmpeg audio extract failed (rc={proc.returncode}): {err_msg[-240:]}")

        use_custom_srt = asr_url.endswith("/v1/transcribe_srt")
        if use_custom_srt:
            endpoint = asr_url
            form_data = {
                "language": asr_lang,
                "beam_size": "5",
                "vad_filter": "true",
            }
            if offset > 0:
                form_data["offset_sec"] = f"{offset:.3f}"
        else:
            if asr_url.endswith("/audio/transcriptions"):
                endpoint = asr_url
            elif asr_url.endswith("/v1"):
                endpoint = f"{asr_url}/audio/transcriptions"
            else:
                endpoint = f"{asr_url}/v1/audio/transcriptions"
            form_data = {
                "model": cfg.get("asr_model") or "whisper-1",
                "response_format": "verbose_json",
            }
            if asr_lang and asr_lang.lower() != "auto":
                form_data["language"] = asr_lang

        headers = {}
        if cfg.get("asr_api_key"):
            headers["Authorization"] = f"Bearer {cfg['asr_api_key']}"

        asr_data = None
        last_err = None
        for attempt in range(2):
            try:
                sess = requests.Session()
                sess.trust_env = False
                with open(ogg_path, "rb") as fh:
                    files = {"file": ("audio.ogg", fh, "audio/ogg")}
                    resp = sess.post(
                        endpoint,
                        headers=headers,
                        data=form_data,
                        files=files,
                        timeout=(15.0, ASR_HTTP_TIMEOUT_SEC),
                    )
                if resp.status_code != 200:
                    raise RuntimeError(f"ASR HTTP {resp.status_code}: {resp.text[:240]}")
                asr_data = resp.json()
                break
            except Exception as exc:
                last_err = exc
                if attempt == 0:
                    time.sleep(1.5)
        if asr_data is None:
            raise RuntimeError(f"ASR transcription failed: {last_err}")
    finally:
        if os.path.exists(ogg_path):
            try:
                os.remove(ogg_path)
            except OSError:
                pass

    detected_lang = str(asr_data.get("language") or asr_lang or "").strip().lower()
    is_zh = detected_lang in ("zh", "zh-cn", "zh-tw", "zh-hans", "zh-hant", "yue", "chinese") or detected_lang.startswith("zh")
    is_ja = detected_lang.startswith("ja")
    add_offset = 0.0 if use_custom_srt else offset

    raw_segs = []
    for seg in asr_data.get("segments") or []:
        txt = " ".join(str(seg.get("text") or "").split()).strip()
        if not txt:
            continue
        if is_ja:
            txt = _postprocess_ja_text(txt)
            if not txt:
                continue
        s_val = round(max(0.0, float(seg.get("start") or 0.0) + add_offset), 3)
        e_val = round(max(s_val + 0.05, float(seg.get("end") or (s_val + 0.5)) + add_offset), 3)
        raw_segs.append({"start": s_val, "end": e_val, "orig": txt})

    if not raw_segs:
        return detected_lang, is_zh, []

    if is_zh or not cfg.get("llm_url"):
        cues = [
            {
                "start": seg["start"],
                "end": seg["end"],
                "orig": seg["orig"],
                "zh": seg["orig"],
                "text": seg["orig"],
            }
            for seg in raw_segs
        ]
        return detected_lang, is_zh, cues

    orig_lines = [seg["orig"] for seg in raw_segs]
    zh_lines = _translate_lines_to_target(orig_lines, detected_lang or asr_lang or "auto", cfg)
    cues = []
    for seg, zh_raw in zip(raw_segs, zh_lines):
        zh_clean = " ".join(str(zh_raw or "").split()).strip() or seg["orig"]
        cues.append({
            "start": seg["start"],
            "end": seg["end"],
            "orig": seg["orig"],
            "zh": zh_clean,
            "text": _build_cue_text(seg["orig"], zh_clean),
        })
    return detected_lang, False, cues


def _write_short_video_srts(full, detected_lang, is_zh, cues):
    if not cues:
        return
    folder = os.path.dirname(full)
    stem = os.path.splitext(os.path.basename(full))[0]

    zh_blocks = []
    bi_blocks = []
    orig_blocks = []
    for idx, c in enumerate(cues, start=1):
        ts_line = f"{_format_srt_ts(c['start'])} --> {_format_srt_ts(c['end'])}"
        orig = (c.get("orig") or "").strip()
        zh = (c.get("zh") or orig).strip()
        zh_blocks.append(f"{idx}\n{ts_line}\n{zh}")
        orig_blocks.append(f"{idx}\n{ts_line}\n{orig}")
        if is_zh or not orig or orig == zh:
            bi_blocks.append(f"{idx}\n{ts_line}\n{zh or orig}")
        else:
            bi_blocks.append(f"{idx}\n{ts_line}\n{orig}\n{zh}")

    if not is_zh and re.match(r"^[a-z]{2}(?:-[A-Za-z]{2,4})?$", detected_lang or ""):
        if detected_lang not in ("bi", "zh", "zh-cn"):
            _atomic_write_utf8(
                os.path.join(folder, f"{stem}.{detected_lang}.srt"),
                "\n\n".join(orig_blocks) + "\n",
            )
    _atomic_write_utf8(
        os.path.join(folder, f"{stem}.zh-CN.srt"),
        "\n\n".join(zh_blocks) + "\n",
    )
    _atomic_write_utf8(
        os.path.join(folder, f"{stem}.bi.srt"),
        "\n\n".join(bi_blocks) + "\n",
    )


def _mark_video_has_sub(canon_rel, full, duration):
    try:
        st = os.stat(full)
        key = _thumb_key(canon_rel, st.st_mtime, st.st_size)
        with _meta_lock:
            cur = dict(_meta_cache.get(canon_rel) or {})
            cur.update({
                "mtime": st.st_mtime,
                "size": st.st_size,
                "w": cur.get("w") or (1280 if _is_library_rich_kind(canon_rel) else 720),
                "h": cur.get("h") or (720 if _is_library_rich_kind(canon_rel) else 1280),
                "dur": int(round(duration)) if duration > 0 else cur.get("dur", 0),
                "key": key,
                "has_sub": True,
            })
            _meta_cache[canon_rel] = cur
        _save_meta()
    except OSError:
        pass
    raw_to_save = None
    with _scan_lock:
        items = _scan_cache.get("items")
        if isinstance(items, list):
            changed = False
            for it in items:
                if it.get("rel") == canon_rel and not it.get("has_sub"):
                    it["has_sub"] = True
                    changed = True
            if changed:
                raw_to_save = json.dumps(items, ensure_ascii=False).encode("utf-8")
                _scan_cache["json_bytes"] = raw_to_save
    if raw_to_save is not None:
        threading.Thread(target=_save_videos_snapshot_bytes, args=(raw_to_save,), daemon=True).start()


def _coalesce_intervals(intervals):
    cleaned = []
    for iv in intervals or []:
        if not isinstance(iv, (list, tuple)) or len(iv) < 2:
            continue
        try:
            a = round(max(0.0, float(iv[0])), 3)
            b = round(max(a, float(iv[1])), 3)
        except (TypeError, ValueError):
            continue
        if b > a:
            cleaned.append([a, b])
    if not cleaned:
        return []
    cleaned.sort(key=lambda x: (x[0], x[1]))
    merged = [cleaned[0]]
    for a, b in cleaned[1:]:
        prev = merged[-1]
        if a <= prev[1] + 0.5:
            prev[1] = round(max(prev[1], b), 3)
        else:
            merged.append([a, b])
    return merged


def _find_covering_interval(covered, start_sec, end_sec):
    for a, b in covered:
        if a <= start_sec + 0.5 and b >= end_sec - 0.5:
            return a, b
    return None


def _find_interval_at_pos(covered, pos_sec):
    for a, b in covered:
        if a <= pos_sec + 0.5 and b >= pos_sec - 0.5:
            return a, b
    return None


def _merge_and_dedup_cues(existing_cues, new_cues):
    combined = []
    for c in (existing_cues or []) + (new_cues or []):
        if not isinstance(c, dict):
            continue
        try:
            s = round(float(c.get("start") or 0.0), 3)
            e = round(float(c.get("end") or 0.0), 3)
        except (TypeError, ValueError):
            continue
        orig = str(c.get("orig") or "").strip()
        zh = str(c.get("zh") or "").strip()
        txt = str(c.get("text") or "").strip() or _build_cue_text(orig, zh)
        if not txt:
            continue
        if e <= s:
            e = round(s + 0.5, 3)
        combined.append({
            "start": s,
            "end": e,
            "orig": orig,
            "zh": zh,
            "text": txt,
        })
    combined.sort(key=lambda x: (x["start"], x["end"]))
    merged = []
    for c in combined:
        norm_c = _CUE_NORM_RE.sub("", (c["orig"] or c["text"]).lower())
        replaced = False
        for idx_back in range(len(merged) - 1, max(-1, len(merged) - 5), -1):
            prev = merged[idx_back]
            if prev["end"] <= c["start"] + 0.12:
                break
            ov = min(prev["end"], c["end"]) - max(prev["start"], c["start"])
            min_dur = max(0.05, min(prev["end"] - prev["start"], c["end"] - c["start"]))
            norm_p = _CUE_NORM_RE.sub("", (prev["orig"] or prev["text"]).lower())
            same_time = abs(prev["start"] - c["start"]) < 0.6 and abs(prev["end"] - c["end"]) < 0.8
            same_text = bool(norm_c and norm_p and (norm_c == norm_p or norm_c in norm_p or norm_p in norm_c))
            if same_time or (ov / min_dur >= 0.5 and same_text) or (ov / min_dur >= 0.8):
                if len(c["orig"]) + len(c["zh"]) > len(prev["orig"]) + len(prev["zh"]):
                    merged[idx_back] = c
                replaced = True
                break
        if not replaced:
            merged.append(c)
    merged.sort(key=lambda x: (x["start"], x["end"]))
    return merged


def _read_live_chunk_cache_unlocked(cache_path):
    if not os.path.isfile(cache_path):
        return {"covered": [], "cues": []}
    try:
        with open(cache_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        if not isinstance(data, dict):
            return {"covered": [], "cues": []}
        return {
            "covered": _coalesce_intervals(data.get("covered") or []),
            "cues": data.get("cues") if isinstance(data.get("cues"), list) else [],
        }
    except Exception:
        return {"covered": [], "cues": []}


def _write_live_chunk_cache_unlocked(cache_path, covered, cues):
    payload = {
        "covered": _coalesce_intervals(covered),
        "cues": cues,
    }
    _atomic_write_utf8(cache_path, json.dumps(payload, ensure_ascii=False))
    return payload


def _generate_and_store_chunk(cache_key, cache_path, full, duration, chunk_start, chunk_dur, asr_lang, cfg):
    file_lock = _get_live_file_lock(cache_key)
    gen_lock = _get_live_gen_lock(f"chunk:{cache_key}:{int(round(chunk_start))}")
    eff_dur = min(chunk_dur, max(1.0, duration - chunk_start)) if duration > 0 else chunk_dur
    target_end = round(chunk_start + eff_dur, 3)

    with gen_lock:
        with file_lock:
            state = _read_live_chunk_cache_unlocked(cache_path)
        if _find_covering_interval(state["covered"], chunk_start, target_end) is not None:
            return state

        _, _, new_cues = _transcribe_and_translate_audio(
            full=full,
            asr_lang=asr_lang,
            cfg=cfg,
            start_sec=chunk_start,
            dur_sec=eff_dur,
        )
        with file_lock:
            latest = _read_live_chunk_cache_unlocked(cache_path)
            cov = _coalesce_intervals(latest["covered"] + [[round(chunk_start, 3), target_end]])
            cues = _merge_and_dedup_cues(latest["cues"], new_cues)
            return _write_live_chunk_cache_unlocked(cache_path, cov, cues)


def _spawn_chunk_prefetch(cache_key, cache_path, full, duration, next_start, next_dur, asr_lang, cfg):
    if duration > 0 and next_start >= duration - 1.0:
        return
    pf_end = min(duration, next_start + next_dur) if duration > 0 else (next_start + next_dur)
    if pf_end <= next_start + 0.5:
        return
    pf_token = (cache_key, int(round(next_start)))
    with _live_sub_locks_guard:
        if pf_token in _live_sub_prefetch_active:
            return
        _live_sub_prefetch_active.add(pf_token)

    def _worker():
        try:
            file_lock = _get_live_file_lock(cache_key)
            with file_lock:
                st = _read_live_chunk_cache_unlocked(cache_path)
            if _find_covering_interval(st["covered"], next_start, pf_end) is not None:
                return
            _generate_and_store_chunk(
                cache_key=cache_key,
                cache_path=cache_path,
                full=full,
                duration=duration,
                chunk_start=next_start,
                chunk_dur=next_dur,
                asr_lang=asr_lang,
                cfg=cfg,
            )
        except Exception:
            pass
        finally:
            with _live_sub_locks_guard:
                _live_sub_prefetch_active.discard(pf_token)

    threading.Thread(target=_worker, daemon=True, name=f"sub-pf-{cache_key[:8]}").start()


def handle_ai_subtitle_request(canon_rel, full, pos_sec, window_sec, req_lang):
    cfg = _get_asr_runtime_config()
    if not cfg.get("enabled"):
        raise ShortVideoSubtitleUnsupportedError(
            "AI bilingual subtitles are disabled in config.yaml (set ai_subtitle.enabled: true)"
        )

    # a) Long-videos-only guard
    duration = _get_or_probe_duration(canon_rel, full)
    min_dur = float(cfg.get("min_duration_sec", LONG_VIDEO_MIN_SEC))
    if not _is_library_rich_kind(canon_rel) and duration < min_dur:
        raise ShortVideoSubtitleUnsupportedError(
            f"short videos (<{int(min_dur)}s) do not use AI bilingual subtitles"
        )

    # b) Immediate fast path if sidecar .bi.srt / .zh-CN.srt / .srt already exists
    existing_srt, lang_hint = _find_existing_ai_srt(full)
    if existing_srt:
        cues = _parse_srt_cues(existing_srt, lang_hint=lang_hint)
        win_end = round(float(duration or (cues[-1]["end"] if cues else 0.0)), 3)
        return {
            "ok": True,
            "mode": "full",
            "complete": True,
            "window_start": 0.0,
            "window_end": win_end,
            "cues": cues,
        }

    # c) Choose ASR language
    clean_lang = (req_lang or cfg.get("default_lang") or "auto").strip()
    if not clean_lang or clean_lang.lower() == "auto":
        asr_lang = ""
    else:
        asr_lang = clean_lang

    cache_key = hashlib.md5(canon_rel.encode("utf-8")).hexdigest()

    # d) 30s-aligned chunk cache + background next-chunk prefetch
    cache_path = os.path.join(LIVE_SUB_CACHE_DIR, f"{cache_key}.json")
    file_lock = _get_live_file_lock(cache_key)

    pos = max(0.0, float(pos_sec or 0.0))
    if duration > 0 and pos >= duration:
        pos = max(0.0, duration - 5.0)

    chunk_start = max(0.0, math.floor(pos / 30.0) * 30.0)
    if duration > 0 and chunk_start >= duration:
        chunk_start = max(0.0, math.floor(max(0.0, duration - 1.0) / 30.0) * 30.0)

    raw_win = float(window_sec or 45.0)
    chunk_dur = max(30.0, min(raw_win if raw_win > 0 else 45.0, 90.0))
    check_end = min(duration, pos + 20.0) if duration > 0 else (pos + 20.0)
    if check_end <= pos:
        check_end = min(duration, pos + 1.0) if duration > 0 else (pos + 1.0)

    with file_lock:
        state = _read_live_chunk_cache_unlocked(cache_path)

    if _find_covering_interval(state["covered"], pos, check_end) is None:
        # If an existing covered interval already covers pos..cov_b (with cov_b < check_end),
        # start right at cov_b instead of re-transcribing the already covered prefix.
        partial_iv = _find_interval_at_pos(state["covered"], pos)
        if partial_iv is not None and partial_iv[1] > chunk_start:
            fetch_start = round(partial_iv[1], 3)
            fetch_dur = chunk_dur
        else:
            fetch_start = chunk_start
            # Ensure chunk reaches at least pos + 25s even if pos is near the end of a 30s bucket (e.g. pos=628 -> chunk_start=600)
            min_needed_dur = (pos - chunk_start) + 25.0
            fetch_dur = max(chunk_dur, min(90.0, min_needed_dur))

        state = _generate_and_store_chunk(
            cache_key=cache_key,
            cache_path=cache_path,
            full=full,
            duration=duration,
            chunk_start=fetch_start,
            chunk_dur=fetch_dur,
            asr_lang=asr_lang,
            cfg=cfg,
        )
        next_start = round(fetch_start + fetch_dur, 3)
    else:
        cov_iv = _find_interval_at_pos(state["covered"], pos)
        next_start = round(cov_iv[1] if cov_iv else (chunk_start + chunk_dur), 3)

    # Background prefetch of NEXT 45s chunk if not yet covered
    _spawn_chunk_prefetch(
        cache_key=cache_key,
        cache_path=cache_path,
        full=full,
        duration=duration,
        next_start=next_start,
        next_dur=45.0,
        asr_lang=asr_lang,
        cfg=cfg,
    )

    cov_around = _find_interval_at_pos(state["covered"], pos)
    if cov_around is not None:
        max_cov_end = cov_around[1]
    else:
        max_cov_end = min(duration, chunk_start + chunk_dur) if duration > 0 else (chunk_start + chunk_dur)

    sorted_cues = sorted(state["cues"], key=lambda x: (x["start"], x["end"]))
    return {
        "ok": True,
        "mode": "chunk",
        "complete": False,
        "window_start": round(chunk_start, 3),
        "window_end": round(float(max_cov_end), 3),
        "cues": sorted_cues,
    }


HTML_PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover" />
<meta name="apple-mobile-web-app-capable" content="yes" />
<meta name="theme-color" content="#0b0b0f" />
<title>NasStream · 私有影音流</title>
<style>
  :root {
    --sat: env(safe-area-inset-top, 0px);
    --sab: env(safe-area-inset-bottom, 0px);
    --accent: #1d9bf0;
    --bg: #0b0b0f;
    --card-bg: #16161e;
  }
  * { box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }
  html, body {
    height: 100dvh; width: 100%; background: var(--bg); color: #f5f5f7;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    overflow: hidden; overscroll-behavior: none;
  }

  .topbar {
    position: fixed; top: 0; left: 0; right: 0; z-index: 30;
    display: flex; align-items: center; flex-wrap: wrap; gap: 6px;
    padding: calc(10px + var(--sat)) 10px 10px;
    background: linear-gradient(180deg, rgba(11,11,15,0.9) 0%, rgba(11,11,15,0.5) 75%, rgba(11,11,15,0) 100%);
    pointer-events: none;
  }
  .topbar > * { pointer-events: auto; }
  select, button {
    background: rgba(28,28,36,0.82); color: #fff;
    border: 1px solid rgba(255,255,255,0.14);
    border-radius: 18px; padding: 6px 10px; font-size: 12px;
    cursor: pointer; backdrop-filter: blur(10px); -webkit-backdrop-filter: blur(10px);
    line-height: 1.2; white-space: nowrap;
  }
  select {
    max-width: 30vw; overflow: hidden; text-overflow: ellipsis;
  }
  button.active { background: var(--accent); border-color: var(--accent); }
  .spacer { flex: 1; min-width: 4px; }
  .counter {
    font-size: 12px; color: rgba(255,255,255,0.78);
    font-variant-numeric: tabular-nums; white-space: nowrap;
  }

  /* Feed view */
  #feedView {
    position: relative; width: 100%; height: 100dvh;
    display: flex; align-items: center; justify-content: center;
    touch-action: none; overflow: hidden; background: #000;
  }
  #stage {
    width: 100%; height: 100%; display: flex; align-items: center; justify-content: center;
    transition: transform 0.22s cubic-bezier(0.22, 1, 0.36, 1), opacity 0.22s ease;
    will-change: transform;
  }
  #stage.dragging { transition: none; }
  #player {
    width: 100%; height: 100%; max-height: 100dvh; max-width: 100vw;
    object-fit: contain; background: #000;
  }

  .spinner {
    position: absolute; top: 50%; left: 50%; width: 42px; height: 42px;
    margin: -21px 0 0 -21px; border-radius: 50%;
    border: 3px solid rgba(255,255,255,0.2); border-top-color: var(--accent);
    animation: spin 0.75s linear infinite; pointer-events: none;
    opacity: 0; transition: opacity 0.15s; z-index: 18;
  }
  .spinner.show { opacity: 1; }
  @keyframes spin { to { transform: rotate(360deg); } }

  .play-flash {
    position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%) scale(0.8);
    width: 64px; height: 64px; border-radius: 50%;
    background: rgba(0,0,0,0.55); color: #fff; font-size: 26px;
    display: flex; align-items: center; justify-content: center;
    pointer-events: none; opacity: 0; transition: opacity 0.18s, transform 0.18s; z-index: 19;
  }
  .play-flash.show { opacity: 1; transform: translate(-50%, -50%) scale(1); }

  .info {
    position: fixed; left: 14px; bottom: calc(34px + var(--sab)); z-index: 20;
    max-width: calc(100vw - 84px);
    text-shadow: 0 1px 6px rgba(0,0,0,0.92); pointer-events: none;
  }
  .info .author { font-weight: 700; font-size: 15px; color: var(--accent); margin-bottom: 4px; }
  .info .meta { font-size: 12px; color: rgba(255,255,255,0.82); }

  .controls {
    position: fixed; right: 12px; bottom: calc(34px + var(--sab)); z-index: 22;
    display: flex; flex-direction: column; gap: 10px;
  }
  .ctrl-btn {
    width: 44px; height: 44px; border-radius: 50%;
    display: flex; align-items: center; justify-content: center;
    font-size: 17px; padding: 0; background: rgba(22,22,30,0.72);
    border: 1px solid rgba(255,255,255,0.16);
    transition: transform 0.12s ease, background 0.15s ease, border-color 0.15s ease;
  }
  .ctrl-btn:active { transform: scale(0.92); }
  .ctrl-btn.liked {
    background: rgba(251, 114, 153, 0.9); border-color: #fb7299; color: #fff;
    box-shadow: 0 0 12px rgba(251, 114, 153, 0.45);
  }
  .ctrl-btn.faved {
    background: rgba(245, 180, 0, 0.9); border-color: #f5b400; color: #111;
    box-shadow: 0 0 12px rgba(245, 180, 0, 0.45);
  }

  /* Progress bar */
  .progress-wrap {
    position: fixed; left: 0; right: 0; bottom: calc(4px + var(--sab)); z-index: 25;
    padding: 10px 14px 6px; display: flex; align-items: center; gap: 8px;
    touch-action: none; cursor: pointer;
  }
  .progress-track {
    flex: 1; height: 4px; background: rgba(255,255,255,0.22);
    border-radius: 2px; position: relative; overflow: hidden;
  }
  .progress-fill {
    height: 100%; width: 0%; background: var(--accent); border-radius: 2px;
  }
  .time-lbl {
    font-size: 11px; color: rgba(255,255,255,0.78);
    font-variant-numeric: tabular-nums; text-shadow: 0 1px 3px rgba(0,0,0,0.9);
    min-width: 72px; text-align: right;
  }

  /* Waterfall view */
  #gridView {
    display: none; position: fixed; inset: 0;
    padding: calc(54px + var(--sat)) 8px calc(24px + var(--sab));
    overflow-y: auto; -webkit-overflow-scrolling: touch;
    background: var(--bg);
  }
  .masonry {
    display: flex; align-items: flex-start; gap: 8px; width: 100%;
  }
  .masonry-col {
    flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 8px;
  }
  .card {
    background: var(--card-bg); border: 1px solid rgba(255,255,255,0.08);
    border-radius: 10px; overflow: hidden; cursor: pointer;
    display: flex; flex-direction: column; transition: transform 0.12s ease, border-color 0.12s ease;
  }
  .card:active { transform: scale(0.98); }
  .card.playing { border-color: var(--accent); box-shadow: 0 0 0 1px var(--accent); }
  .thumb-box {
    position: relative; width: 100%; background: #1c1c26; overflow: hidden;
  }
  .thumb-box img {
    position: absolute; inset: 0; width: 100%; height: 100%;
    object-fit: cover; display: block; opacity: 0; transition: opacity 0.2s ease;
  }
  .thumb-box img.loaded { opacity: 1; }
  .dur-badge {
    position: absolute; right: 6px; bottom: 6px;
    background: rgba(0,0,0,0.72); color: #fff;
    font-size: 11px; padding: 2px 6px; border-radius: 6px;
    font-variant-numeric: tabular-nums; backdrop-filter: blur(4px);
  }
  .card-flags {
    position: absolute; left: 6px; top: 6px;
    display: flex; gap: 4px; pointer-events: none;
  }
  .card-flag {
    background: rgba(0,0,0,0.72); color: #fff;
    font-size: 11px; padding: 2px 5px; border-radius: 6px;
    backdrop-filter: blur(4px);
  }
  .card .cap {
    padding: 7px 8px; font-size: 12px; color: #ddd;
    display: flex; justify-content: space-between; align-items: center; gap: 6px;
  }
  .card .cap .a { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: #eaeaf0; font-weight: 500; }
  .card .cap .s { flex-shrink: 0; font-size: 11px; color: rgba(255,255,255,0.55); }

  @media (min-width: 640px) {
    #gridView { padding: calc(58px + var(--sat)) 14px calc(28px + var(--sab)); }
    .masonry, .masonry-col { gap: 12px; }
  }

  /* Share modal & toast */
  .share-backdrop {
    display: none; position: fixed; inset: 0; z-index: 60;
    background: rgba(0,0,0,0.68); backdrop-filter: blur(4px); -webkit-backdrop-filter: blur(4px);
    align-items: center; justify-content: center; padding: 16px;
  }
  .share-backdrop.open { display: flex; }
  .share-modal {
    width: 100%; max-width: 380px; background: #181924;
    border: 1px solid rgba(255,255,255,0.14); border-radius: 16px;
    padding: 18px; color: #f5f5f7; box-shadow: 0 18px 48px rgba(0,0,0,0.6);
  }
  .share-modal h3 { font-size: 16px; margin-bottom: 6px; }
  .share-modal .sub { font-size: 12px; color: rgba(255,255,255,0.65); margin-bottom: 12px; word-break: break-all; }
  .ttl-row { display: flex; gap: 8px; margin-bottom: 12px; }
  .ttl-btn { flex: 1; border-radius: 10px; padding: 8px 6px; font-size: 12px; text-align: center; }
  .ttl-btn.active { background: #fb7299; border-color: #fb7299; font-weight: 600; }
  .share-box {
    width: 100%; background: rgba(0,0,0,0.38); border: 1px solid rgba(255,255,255,0.12);
    border-radius: 10px; padding: 10px; color: #eaeaf0; font-size: 12px; line-height: 1.45;
    margin-bottom: 12px; word-break: break-all; min-height: 54px;
  }
  .share-actions { display: flex; gap: 8px; }
  .share-actions button { flex: 1; padding: 10px; border-radius: 10px; font-size: 13px; font-weight: 600; }
  .share-primary { background: #fb7299 !important; border-color: #fb7299 !important; color: #fff; }
  .toast-msg {
    position: fixed; left: 50%; bottom: calc(64px + var(--sab)); transform: translateX(-50%);
    background: rgba(20,22,30,0.95); color: #fff; border: 1px solid rgba(255,255,255,0.18);
    padding: 9px 16px; border-radius: 20px; font-size: 13px; z-index: 80;
    opacity: 0; pointer-events: none; transition: opacity 0.2s ease; white-space: nowrap;
  }
  .toast-msg.show { opacity: 1; }

  /* Watch History / Likes / Favorites Modal */
  .hist-backdrop {
    display: none; position: fixed; inset: 0; z-index: 65;
    background: rgba(0,0,0,0.74); backdrop-filter: blur(5px); -webkit-backdrop-filter: blur(5px);
    align-items: center; justify-content: center; padding: 12px;
  }
  .hist-backdrop.open { display: flex; }
  .hist-modal {
    width: 100%; max-width: 680px; max-height: 86dvh; background: #141520;
    border: 1px solid rgba(255,255,255,0.14); border-radius: 16px;
    display: flex; flex-direction: column; overflow: hidden;
    box-shadow: 0 20px 54px rgba(0,0,0,0.7);
  }
  .hist-head {
    display: flex; align-items: center; gap: 8px; padding: 14px 16px 10px;
    border-bottom: 1px solid rgba(255,255,255,0.08);
  }
  .hist-head h3 { font-size: 16px; font-weight: 600; flex: 1; }
  .hist-tabs {
    display: flex; gap: 6px; padding: 10px 16px 8px; flex-wrap: wrap;
    border-bottom: 1px solid rgba(255,255,255,0.06);
  }
  .hist-tab {
    padding: 6px 12px; border-radius: 16px; font-size: 12px;
    background: rgba(255,255,255,0.07); border: 1px solid rgba(255,255,255,0.1);
  }
  .hist-tab.active { background: var(--accent); border-color: var(--accent); font-weight: 600; }
  .hist-subbar {
    display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px;
    padding: 8px 16px; background: rgba(255,255,255,0.03);
    border-bottom: 1px solid rgba(255,255,255,0.06); font-size: 12px;
  }
  .hist-subfilters { display: flex; gap: 6px; flex-wrap: wrap; align-items: center; }
  .hist-subbtn {
    padding: 4px 10px; border-radius: 12px; font-size: 11px;
    background: rgba(255,255,255,0.06); border: 1px solid rgba(255,255,255,0.1);
  }
  .hist-subbtn.active { background: rgba(29,155,240,0.28); border-color: var(--accent); color: #9ad4ff; }
  .hist-list {
    flex: 1; overflow-y: auto; -webkit-overflow-scrolling: touch;
    padding: 10px 14px 16px; display: flex; flex-direction: column; gap: 8px;
  }
  .hist-row {
    display: flex; align-items: center; gap: 10px; padding: 8px;
    background: rgba(255,255,255,0.04); border: 1px solid rgba(255,255,255,0.08);
    border-radius: 12px; transition: border-color 0.15s ease;
  }
  .hist-row.clickable { cursor: pointer; }
  .hist-row.clickable:hover { border-color: rgba(29,155,240,0.55); }
  .hist-row.deleted { opacity: 0.78; background: rgba(255,255,255,0.02); }
  .hist-thumb {
    width: 68px; height: 68px; border-radius: 8px; object-fit: cover;
    background: #1d1e2b; flex-shrink: 0;
  }
  .hist-body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 4px; }
  .hist-title {
    font-size: 13px; font-weight: 600; color: #f5f5f7;
    overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  }
  .hist-meta { font-size: 11px; color: rgba(255,255,255,0.62); }
  .hist-chips { display: flex; gap: 5px; flex-wrap: wrap; align-items: center; }
  .hist-chip {
    font-size: 10px; padding: 2px 7px; border-radius: 999px; font-weight: 500;
    background: rgba(255,255,255,0.08); color: rgba(255,255,255,0.86);
  }
  .hist-chip.safe-fav { background: rgba(245,180,0,0.22); color: #ffd666; }
  .hist-chip.safe-like { background: rgba(251,114,153,0.22); color: #ff9eb9; }
  .hist-chip.countdown { background: rgba(29,155,240,0.2); color: #8fd0ff; }
  .hist-chip.urgent { background: rgba(255,95,86,0.25); color: #ff948d; }
  .hist-chip.cleaned { background: rgba(160,164,178,0.2); color: #c4c7d4; }
  .hist-ops { display: flex; gap: 5px; flex-shrink: 0; align-items: center; }
  .hist-op-btn {
    width: 30px; height: 30px; padding: 0; border-radius: 50%;
    display: flex; align-items: center; justify-content: center; font-size: 13px;
  }
  .hist-op-btn.on-like { background: rgba(251,114,153,0.85); border-color: #fb7299; }
  .hist-op-btn.on-fav { background: rgba(245,180,0,0.85); border-color: #f5b400; color: #111; }
  .hist-empty {
    text-align: center; padding: 36px 16px; font-size: 13px; color: rgba(255,255,255,0.5);
  }
</style>
</head>
<body>
  <div class="topbar">
    <select id="authorSel"></select>
    <select id="collectionSel" title="按喜欢/收藏筛选">
      <option value="all">全部</option>
      <option value="likes">👍 点赞</option>
      <option value="favorites">⭐ 收藏</option>
    </select>
    <select id="dateSel" title="按日期筛选">
      <option value="all">全部日期</option>
      <option value="today">今天</option>
      <option value="7d">近 7 天</option>
      <option value="30d">近 30 天</option>
      <option value="older">30 天前</option>
    </select>
    <button id="sortBtn" title="切换排序">最新</button>
    <button id="modeBtn">瀑布流</button>
    <button id="historyBtn" title="观看历史 / 点赞 / 收藏与自动清理">历史</button>
    <div class="spacer"></div>
    <span class="counter" id="counter">0 / 0</span>
  </div>

  <div id="feedView">
    <div id="stage">
      <video id="player" playsinline webkit-playsinline preload="auto" autoplay loop></video>
    </div>
    <div class="spinner" id="spinner"></div>
    <div class="play-flash" id="playFlash">⏸</div>
    <div class="info">
      <div class="author" id="authorLbl"></div>
      <div class="meta" id="metaLbl"></div>
    </div>
    <div class="controls">
      <button class="ctrl-btn" id="prevBtn" title="上一个 (↑)">↑</button>
      <button class="ctrl-btn" id="nextBtn" title="下一个 (↓)">↓</button>
      <button class="ctrl-btn" id="likeBtn" title="点赞（喜欢，免自动清理）">👍</button>
      <button class="ctrl-btn" id="favBtn" title="收藏（特别喜欢，免自动清理）">⭐</button>
      <button class="ctrl-btn" id="muteBtn" title="静音/有声">🔊</button>
      <button class="ctrl-btn" id="shareBtn" title="生成临时分享链接" style="font-size:13px;font-weight:600;">分享</button>
    </div>
    <div class="progress-wrap" id="progressWrap">
      <div class="progress-track"><div class="progress-fill" id="progressFill"></div></div>
      <div class="time-lbl" id="timeLbl">0:00 / 0:00</div>
    </div>
  </div>

  <div id="gridView">
    <div class="masonry" id="masonry"></div>
  </div>

  <video id="preloadPlayer" playsinline webkit-playsinline muted preload="auto" style="display:none"></video>

  <div class="share-backdrop" id="shareBackdrop">
    <div class="share-modal" onclick="event.stopPropagation()">
      <h3>分享视频链接</h3>
      <div class="sub" id="shareTitleLbl">正在生成临时加密链接…</div>
      <div class="ttl-row">
        <button class="ttl-btn" data-ttl="24">24小时</button>
        <button class="ttl-btn active" data-ttl="72">3天 (默认)</button>
        <button class="ttl-btn" data-ttl="168">7天</button>
      </div>
      <div class="share-box" id="shareUrlBox">正在生成…</div>
      <div class="share-actions">
        <button id="shareCloseBtn" type="button">关闭</button>
        <button id="shareCopyBtn" class="share-primary" type="button">复制分享文案</button>
      </div>
    </div>
  </div>
  <div class="hist-backdrop" id="historyBackdrop">
    <div class="hist-modal" onclick="event.stopPropagation()">
      <div class="hist-head">
        <h3>观看历史与喜欢收藏</h3>
        <button id="cleanupPreviewBtn" type="button">清理检查</button>
        <button id="historyCloseBtn" type="button">关闭</button>
      </div>
      <div class="hist-tabs">
        <button class="hist-tab active" data-tab="history" type="button">观看历史</button>
        <button class="hist-tab" data-tab="likes" type="button">👍 点赞</button>
        <button class="hist-tab" data-tab="favorites" type="button">⭐ 收藏</button>
      </div>
      <div class="hist-subbar" id="histSubbar">
        <div class="hist-subfilters" id="histSubfilters">
          <button class="hist-subbtn active" data-hfilter="all" type="button">全部</button>
          <button class="hist-subbtn" data-hfilter="pending" type="button">⏳ 待清理</button>
          <button class="hist-subbtn" data-hfilter="deleted" type="button">🗑 已清理</button>
          <button class="hist-subbtn" id="clearDeletedHistBtn" type="button" style="display:none;">清空已清理</button>
        </div>
        <span id="histSummaryLbl" style="color:rgba(255,255,255,0.68);"></span>
      </div>
      <div class="hist-list" id="histList"></div>
    </div>
  </div>
  <div class="toast-msg" id="toastMsg"></div>

<script>
let allVideos = [];
let filtered = [];
let idx = 0;
let sortMode = "newest"; // newest | random
let viewMode = "feed";   // feed | grid
let gridDirty = true;
let lastCols = 0;
let gridScrollTop = 0;
let likedSet = new Set();
let favoritedSet = new Set();
let serverState = {
  likes: [],
  favorites: [],
  history: [],
  cleanup_days: 7,
  pending_cleanup_count: 0,
  deleted_auto_count: 0,
};
let histTab = "history";   // history | likes | favorites
let histSubFilter = "all"; // all | pending | deleted

const player = document.getElementById("player");
const preloadPlayer = document.getElementById("preloadPlayer");
const stage = document.getElementById("stage");
const spinner = document.getElementById("spinner");
const playFlash = document.getElementById("playFlash");
const authorSel = document.getElementById("authorSel");
const collectionSel = document.getElementById("collectionSel");
const dateSel = document.getElementById("dateSel");
const sortBtn = document.getElementById("sortBtn");
const modeBtn = document.getElementById("modeBtn");
const historyBtn = document.getElementById("historyBtn");
const counter = document.getElementById("counter");
const authorLbl = document.getElementById("authorLbl");
const metaLbl = document.getElementById("metaLbl");
const feedView = document.getElementById("feedView");
const gridView = document.getElementById("gridView");
const masonry = document.getElementById("masonry");
const likeBtn = document.getElementById("likeBtn");
const favBtn = document.getElementById("favBtn");
const muteBtn = document.getElementById("muteBtn");
const progressWrap = document.getElementById("progressWrap");
const progressFill = document.getElementById("progressFill");
const timeLbl = document.getElementById("timeLbl");
const historyBackdrop = document.getElementById("historyBackdrop");
const histList = document.getElementById("histList");
const histSummaryLbl = document.getElementById("histSummaryLbl");
const histSubbar = document.getElementById("histSubbar");
const clearDeletedHistBtn = document.getElementById("clearDeletedHistBtn");

function escHtml(s) {
  return String(s).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}
function fmtDur(sec) {
  sec = Math.max(0, Math.floor(sec || 0));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${m}:${s < 10 ? "0" : ""}${s}`;
}
function videoUrl(v) {
  const base = (v.rel || "").toLowerCase().endsWith(".m2ts") ? "/remux/" : "/video/";
  return base + encodeURIComponent(v.rel).replace(/%2F/g, "/");
}
function thumbUrl(v) {
  return "/thumb/" + encodeURIComponent(v.rel).replace(/%2F/g, "/") + "?v=" + encodeURIComponent(v.v || "");
}
function historyThumbUrl(key) {
  return key ? ("/history-thumb/" + encodeURIComponent(key) + ".jpg") : "";
}
function fmtTs(ts) {
  if (!ts) return "";
  const d = new Date(ts * 1000);
  const pad = n => (n < 10 ? "0" + n : "" + n);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}
function fmtDateOnly(ts) {
  if (!ts) return "";
  const d = new Date(ts * 1000);
  const pad = n => (n < 10 ? "0" + n : "" + n);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}
function updateActionButtons() {
  const cur = filtered[idx];
  const rel = cur ? cur.rel : "";
  likeBtn.classList.toggle("liked", Boolean(rel && likedSet.has(rel)));
  favBtn.classList.toggle("faved", Boolean(rel && favoritedSet.has(rel)));
}
async function fetchState() {
  try {
    const res = await fetch("/api/state");
    if (!res.ok) return;
    const data = await res.json();
    if (data && data.ok) {
      serverState = data;
      likedSet = new Set(data.likes || []);
      favoritedSet = new Set(data.favorites || []);
      updateActionButtons();
      if (historyBackdrop.classList.contains("open")) {
        renderHistoryModal();
      }
    }
  } catch (e) {}
}
async function recordWatch(v, posSec) {
  if (!v || !v.rel) return;
  try {
    const body = {
      rel: v.rel,
      title: v.title || "",
      source: v.source || "",
      author: v.author || "",
      actors: v.actors || "",
      num: v.num || "",
      dur: v.dur || 0,
      size_mb: v.size_mb || 0,
    };
    if (typeof posSec === "number" && isFinite(posSec) && posSec >= 0) {
      body.pos_sec = Math.round(posSec * 10) / 10;
    }
    const res = await fetch("/api/watch", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    if (res.ok) {
      const data = await res.json();
      if (data && data.ok && data.item) {
        const list = (serverState.history || []).filter(h => h.rel !== data.item.rel);
        list.unshift(data.item);
        serverState.history = list;
      }
    }
  } catch (e) {}
}
async function toggleLikeForRel(rel) {
  if (!rel) return;
  const nextVal = !likedSet.has(rel);
  if (nextVal) likedSet.add(rel);
  else likedSet.delete(rel);
  updateActionButtons();
  gridDirty = true;
  if (viewMode === "grid") renderGrid();
  if (historyBackdrop.classList.contains("open")) renderHistoryModal();
  try {
    const res = await fetch("/api/like", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ rel, value: nextVal }),
    });
    const data = await res.json();
    if (data && data.ok) {
      if (data.liked) likedSet.add(data.rel);
      else likedSet.delete(data.rel);
      showToastMsg(data.liked ? `👍 已点赞（免${serverState.cleanup_days || 1}天自动清理）` : "已取消点赞");
      fetchState();
    }
  } catch (e) {
    showToastMsg("点赞同步失败");
  }
}
async function toggleFavoriteForRel(rel) {
  if (!rel) return;
  const nextVal = !favoritedSet.has(rel);
  if (nextVal) favoritedSet.add(rel);
  else favoritedSet.delete(rel);
  updateActionButtons();
  gridDirty = true;
  if (viewMode === "grid") renderGrid();
  if (historyBackdrop.classList.contains("open")) renderHistoryModal();
  try {
    const res = await fetch("/api/favorite", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ rel, value: nextVal }),
    });
    const data = await res.json();
    if (data && data.ok) {
      if (data.favorited) favoritedSet.add(data.rel);
      else favoritedSet.delete(data.rel);
      showToastMsg(data.favorited ? `⭐ 已收藏（免${serverState.cleanup_days || 1}天自动清理）` : "已取消收藏");
      fetchState();
    }
  } catch (e) {
    showToastMsg("收藏同步失败");
  }
}
function getColCount() {
  const w = window.innerWidth;
  if (w < 640) return 2;
  if (w < 960) return 3;
  if (w < 1280) return 4;
  return 5;
}

async function load() {
  const [vRes] = await Promise.all([fetch("/api/videos"), fetchState()]);
  allVideos = await vRes.json();
  const authors = ["全部频道", ...new Set(allVideos.map(v => v.author))];
  authorSel.innerHTML = authors.map(a => `<option value="${escHtml(a)}">${escHtml(a)}</option>`).join("");
  applyFilter();
}

function applyFilter() {
  const sel = authorSel.value;
  const cf = collectionSel.value;
  const df = dateSel.value;
  const nowSec = Date.now() / 1000;
  const startOfToday = new Date();
  startOfToday.setHours(0, 0, 0, 0);
  const todaySec = startOfToday.getTime() / 1000;

  filtered = allVideos.filter(v => {
    if (sel !== "全部频道" && v.author !== sel) return false;
    if (cf === "likes" && !likedSet.has(v.rel)) return false;
    if (cf === "favorites" && !favoritedSet.has(v.rel)) return false;
    if (df === "today" && v.mtime < todaySec) return false;
    if (df === "7d" && v.mtime < nowSec - 7 * 86400) return false;
    if (df === "30d" && v.mtime < nowSec - 30 * 86400) return false;
    if (df === "older" && v.mtime >= nowSec - 30 * 86400) return false;
    return true;
  });

  if (sortMode === "random") {
    for (let i = filtered.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1));
      [filtered[i], filtered[j]] = [filtered[j], filtered[i]];
    }
  } else if (sortMode === "largest") {
    filtered.sort((a, b) => b.size_mb - a.size_mb);
  } else if (sortMode === "longest") {
    filtered.sort((a, b) => (b.dur || 0) - (a.dur || 0));
  }
  idx = 0;
  gridDirty = true;
  gridScrollTop = 0;
  if (viewMode === "grid") {
    renderGrid();
    counter.textContent = `${filtered.length} 条`;
  } else {
    playAt(0);
  }
}

function preloadNext() {
  if (filtered.length <= 1) return;
  const next = filtered[(idx + 1) % filtered.length];
  const url = videoUrl(next);
  if (preloadPlayer.dataset.rel !== next.rel) {
    preloadPlayer.dataset.rel = next.rel;
    preloadPlayer.src = url;
    preloadPlayer.load();
  }
}

function playAt(i) {
  if (!filtered.length) {
    player.removeAttribute("src");
    counter.textContent = "0 / 0";
    authorLbl.textContent = "暂无视频";
    metaLbl.textContent = "";
    spinner.classList.remove("show");
    return;
  }
  idx = (i + filtered.length) % filtered.length;
  const v = filtered[idx];
  spinner.classList.add("show");
  progressFill.style.width = "0%";
  timeLbl.textContent = `0:00 / ${fmtDur(v.dur)}`;
  player.src = videoUrl(v);
  player.play().catch(() => {
    player.muted = true;
    muteBtn.textContent = "🔇";
    player.play().catch(() => {});
  });
  counter.textContent = `${idx + 1} / ${filtered.length}`;
  authorLbl.textContent = v.title ? v.title : ("@" + v.author);
  metaLbl.textContent = `@${v.author} · ${v.size_mb} MB · ${v.date}`;
  updateActionButtons();
  updateGridActive();
  recordWatch(v);
}

function updateGridActive() {
  const cards = masonry.querySelectorAll(".card");
  cards.forEach(c => {
    c.classList.toggle("playing", Number(c.dataset.idx) === idx);
  });
}

function renderGrid() {
  const cols = getColCount();
  lastCols = cols;
  gridDirty = false;
  masonry.innerHTML = "";
  const colEls = [];
  const colHeights = new Array(cols).fill(0);
  for (let c = 0; c < cols; c++) {
    const col = document.createElement("div");
    col.className = "masonry-col";
    masonry.appendChild(col);
    colEls.push(col);
  }

  filtered.forEach((v, i) => {
    // Find shortest column using aspect ratio
    let minC = 0;
    for (let c = 1; c < cols; c++) {
      if (colHeights[c] < colHeights[minC]) minC = c;
    }
    const w = v.w || 720;
    const h = v.h || 1280;
    const ratio = Math.min(Math.max(h / w, 0.55), 1.9);
    colHeights[minC] += ratio + 0.16; // include caption height weight

    const card = document.createElement("div");
    card.className = "card" + (i === idx ? " playing" : "");
    card.dataset.idx = i;

    const durHtml = v.dur > 0 ? `<span class="dur-badge">${fmtDur(v.dur)}</span>` : "";
    const flags = [];
    if (likedSet.has(v.rel)) flags.push('<span class="card-flag">👍</span>');
    if (favoritedSet.has(v.rel)) flags.push('<span class="card-flag">⭐</span>');
    const flagsHtml = flags.length ? `<div class="card-flags">${flags.join("")}</div>` : "";
    card.innerHTML = `
      <div class="thumb-box" style="aspect-ratio:${w}/${h};max-height:72vh;">
        <img src="${thumbUrl(v)}" loading="lazy" decoding="async" onload="this.classList.add('loaded')" />
        ${flagsHtml}
        ${durHtml}
      </div>
      <div class="cap">
        <span class="a">${escHtml(v.title || ("@" + v.author))}</span>
        <span class="s">${v.size_mb}M</span>
      </div>`;
    card.onclick = () => {
      gridScrollTop = gridView.scrollTop;
      toggleView("feed");
      playAt(i);
    };
    colEls[minC].appendChild(card);
  });
}

function toggleView(target) {
  viewMode = target || (viewMode === "feed" ? "grid" : "feed");
  if (viewMode === "grid") {
    player.pause();
    feedView.style.display = "none";
    gridView.style.display = "block";
    modeBtn.textContent = "刷视频";
    modeBtn.classList.add("active");
    if (gridDirty || lastCols !== getColCount()) {
      renderGrid();
    } else {
      updateGridActive();
    }
    gridView.scrollTop = gridScrollTop;
  } else {
    gridScrollTop = gridView.scrollTop;
    gridView.style.display = "none";
    feedView.style.display = "flex";
    modeBtn.textContent = "瀑布流";
    modeBtn.classList.remove("active");
    if (!player.src && filtered.length) {
      playAt(idx);
    } else {
      player.play().catch(() => {});
    }
  }
}

// Player events
player.addEventListener("loadstart", () => spinner.classList.add("show"));
player.addEventListener("waiting", () => spinner.classList.add("show"));
player.addEventListener("canplay", () => {
  spinner.classList.remove("show");
  preloadNext();
});
player.addEventListener("playing", () => spinner.classList.remove("show"));
player.addEventListener("error", () => spinner.classList.remove("show"));
player.addEventListener("timeupdate", () => {
  const d = player.duration;
  if (d && isFinite(d)) {
    progressFill.style.width = ((player.currentTime / d) * 100).toFixed(2) + "%";
    timeLbl.textContent = `${fmtDur(player.currentTime)} / ${fmtDur(d)}`;
  }
});

// Progress seek
function seekAtClientX(clientX) {
  const rect = progressWrap.querySelector(".progress-track").getBoundingClientRect();
  const ratio = Math.min(1, Math.max(0, (clientX - rect.left) / rect.width));
  if (player.duration && isFinite(player.duration)) {
    player.currentTime = ratio * player.duration;
  }
}
let seeking = false;
progressWrap.addEventListener("pointerdown", (e) => {
  e.stopPropagation();
  seeking = true;
  progressWrap.setPointerCapture(e.pointerId);
  seekAtClientX(e.clientX);
});
progressWrap.addEventListener("pointermove", (e) => {
  if (seeking) seekAtClientX(e.clientX);
});
progressWrap.addEventListener("pointerup", (e) => {
  seeking = false;
  progressWrap.releasePointerCapture(e.pointerId);
});

let flashTimer = null;
function showFlash(icon) {
  playFlash.textContent = icon;
  playFlash.classList.add("show");
  clearTimeout(flashTimer);
  flashTimer = setTimeout(() => playFlash.classList.remove("show"), 420);
}

function togglePlayPause() {
  if (player.paused) {
    player.play().catch(() => {});
    showFlash("▶");
  } else {
    player.pause();
    showFlash("⏸");
  }
}

document.getElementById("prevBtn").onclick = (e) => { e.stopPropagation(); playAt(idx - 1); };
document.getElementById("nextBtn").onclick = (e) => { e.stopPropagation(); playAt(idx + 1); };
likeBtn.onclick = (e) => {
  e.stopPropagation();
  if (filtered[idx]) toggleLikeForRel(filtered[idx].rel);
};
favBtn.onclick = (e) => {
  e.stopPropagation();
  if (filtered[idx]) toggleFavoriteForRel(filtered[idx].rel);
};
muteBtn.onclick = (e) => {
  e.stopPropagation();
  player.muted = !player.muted;
  muteBtn.textContent = player.muted ? "🔇" : "🔊";
};
authorSel.onchange = applyFilter;
collectionSel.onchange = applyFilter;
dateSel.onchange = applyFilter;
const SORT_CYCLE = [
  ["newest", "最新"],
  ["random", "随机"],
  ["largest", "最大"],
  ["longest", "最长"],
];
sortBtn.onclick = () => {
  const cur = SORT_CYCLE.findIndex(x => x[0] === sortMode);
  const [nextMode, nextLabel] = SORT_CYCLE[(cur + 1) % SORT_CYCLE.length];
  sortMode = nextMode;
  sortBtn.textContent = nextLabel;
  sortBtn.classList.toggle("active", sortMode !== "newest");
  applyFilter();
};
modeBtn.onclick = () => toggleView();

window.addEventListener("keydown", (e) => {
  if (viewMode !== "feed") return;
  if (e.key === "ArrowDown" || e.key === "j") playAt(idx + 1);
  else if (e.key === "ArrowUp" || e.key === "k") playAt(idx - 1);
  else if (e.key === " ") { e.preventDefault(); togglePlayPause(); }
});

let wheelLock = false;
feedView.addEventListener("wheel", (e) => {
  if (viewMode !== "feed" || wheelLock || Math.abs(e.deltaY) < 25) return;
  wheelLock = true;
  if (e.deltaY > 0) playAt(idx + 1);
  else playAt(idx - 1);
  setTimeout(() => wheelLock = false, 350);
}, { passive: true });

// Touch swipe with visual drag feedback + tap to pause
let touchStartY = null;
let touchMoved = false;
let touchStartTime = 0;

stage.addEventListener("touchstart", (e) => {
  if (e.touches.length !== 1) return;
  touchStartY = e.touches[0].clientY;
  touchMoved = false;
  touchStartTime = Date.now();
  stage.classList.add("dragging");
}, { passive: true });

stage.addEventListener("touchmove", (e) => {
  if (touchStartY === null || viewMode !== "feed") return;
  const dy = e.touches[0].clientY - touchStartY;
  if (Math.abs(dy) > 8) touchMoved = true;
  const damped = dy * 0.45;
  stage.style.transform = `translateY(${damped}px)`;
}, { passive: true });

stage.addEventListener("touchend", (e) => {
  stage.classList.remove("dragging");
  stage.style.transform = "";
  if (touchStartY === null || viewMode !== "feed") return;
  const dy = touchStartY - e.changedTouches[0].clientY;
  const dt = Date.now() - touchStartTime;
  touchStartY = null;
  if (!touchMoved && dt < 280) {
    togglePlayPause();
    return;
  }
  if (Math.abs(dy) > 55 || (Math.abs(dy) > 25 && dt < 220)) {
    if (dy > 0) playAt(idx + 1);
    else playAt(idx - 1);
  }
}, { passive: true });

// Desktop click to pause/play
stage.addEventListener("click", (e) => {
  if (e.pointerType === "touch") return;
  if ("ontouchstart" in window && touchMoved) return;
  togglePlayPause();
});

let resizeTimer = null;
window.addEventListener("resize", () => {
  if (viewMode !== "grid") return;
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => {
    if (lastCols !== getColCount()) renderGrid();
  }, 150);
});

load();

// WeChat Friend Share Modal logic
const shareBackdrop = document.getElementById("shareBackdrop");
const shareTitleLbl = document.getElementById("shareTitleLbl");
const shareUrlBox = document.getElementById("shareUrlBox");
const toastMsg = document.getElementById("toastMsg");
let shareTtl = 72;
let latestShareText = "";
let toastTimer = null;

function showToastMsg(msg) {
  toastMsg.textContent = msg;
  toastMsg.classList.add("show");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toastMsg.classList.remove("show"), 2200);
}

async function copyTextSafe(text) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch (e) {}
  const ta = document.createElement("textarea");
  ta.value = text;
  ta.style.position = "fixed";
  ta.style.opacity = "0";
  document.body.appendChild(ta);
  ta.focus();
  ta.select();
  let ok = false;
  try { ok = document.execCommand("copy"); } catch (e) {}
  document.body.removeChild(ta);
  return ok;
}

async function requestShareLink() {
  if (!filtered.length) return;
  const v = filtered[idx];
  shareTitleLbl.textContent = v.title || ("@" + v.author);
  shareUrlBox.textContent = "正在生成分享链接…";
  latestShareText = "";
  try {
    const res = await fetch("/api/share", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id: v.id || v.rel, ttl_hours: shareTtl }),
    });
    const data = await res.json();
    if (!res.ok || !data.ok) {
      shareUrlBox.textContent = "生成失败：" + (data.error || res.status);
      return;
    }
    latestShareText = `🎬 给你分享一个视频：《${data.title}》\n👉 点开直接在线看：${data.share_url}\n（有效期至 ${data.expires_at}）`;
    shareUrlBox.textContent = data.share_url + `\n有效期至：${data.expires_at}`;
    await copyTextSafe(latestShareText);
    showToastMsg("已复制微信分享链接");
  } catch (err) {
    shareUrlBox.textContent = "请求失败：" + err;
  }
}

document.getElementById("shareBtn").onclick = (e) => {
  e.stopPropagation();
  if (!filtered.length) return;
  shareBackdrop.classList.add("open");
  requestShareLink();
};
document.getElementById("shareCloseBtn").onclick = () => shareBackdrop.classList.remove("open");
shareBackdrop.onclick = () => shareBackdrop.classList.remove("open");
document.querySelectorAll(".ttl-btn").forEach(btn => {
  btn.onclick = () => {
    shareTtl = parseInt(btn.dataset.ttl || "72", 10);
    document.querySelectorAll(".ttl-btn").forEach(b => b.classList.toggle("active", b === btn));
    requestShareLink();
  };
});
document.getElementById("shareCopyBtn").onclick = async () => {
  if (!latestShareText) return;
  await copyTextSafe(latestShareText);
  showToastMsg("已复制，可直接粘贴给微信好友");
};

// Watch History / Likes / Favorites Modal logic
function playRelInFeed(rel) {
  const foundIdx = allVideos.findIndex(v => v.rel === rel);
  if (foundIdx < 0) {
    showToastMsg("该视频文件已不在库中");
    return;
  }
  authorSel.value = "全部频道";
  collectionSel.value = "all";
  dateSel.value = "all";
  sortMode = "newest";
  sortBtn.textContent = "最新";
  sortBtn.classList.remove("active");
  filtered = [...allVideos];
  const targetIdx = filtered.findIndex(v => v.rel === rel);
  historyBackdrop.classList.remove("open");
  if (viewMode !== "feed") toggleView("feed");
  playAt(targetIdx >= 0 ? targetIdx : 0);
}

async function deleteHistoryRow(rel) {
  try {
    const res = await fetch("/api/history/delete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ rel }),
    });
    const data = await res.json();
    if (data && data.ok) {
      showToastMsg("已移除观看记录");
      await fetchState();
    }
  } catch (e) {
    showToastMsg("移除失败");
  }
}

async function clearDeletedHistory() {
  try {
    const res = await fetch("/api/history/delete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ clear_deleted: true }),
    });
    const data = await res.json();
    if (data && data.ok) {
      showToastMsg(`已清空 ${data.deleted_count || 0} 条已清理记录`);
      await fetchState();
    }
  } catch (e) {
    showToastMsg("清空失败");
  }
}

function renderHistoryModal() {
  const videoMap = new Map(allVideos.map(v => [v.rel, v]));
  const historyArr = serverState.history || [];
  const likesArr = serverState.likes || [];
  const favsArr = serverState.favorites || [];

  const pendingCnt = serverState.pending_cleanup_count || 0;
  const cleanedCnt = serverState.deleted_auto_count || 0;
  histSummaryLbl.textContent = `👍 ${likesArr.length} · ⭐ ${favsArr.length} · 待清理 ${pendingCnt} · 已自动清理 ${cleanedCnt}`;
  histSubbar.style.display = "flex";
  document.getElementById("histSubfilters").style.display = histTab === "history" ? "flex" : "none";
  const hasDeleted = historyArr.some(h => h.status !== "active");
  clearDeletedHistBtn.style.display = (histTab === "history" && hasDeleted) ? "inline-block" : "none";

  let rows = [];
  if (histTab === "history") {
    rows = historyArr.filter(h => {
      if (histSubFilter === "pending") return h.status === "active" && !likedSet.has(h.rel) && !favoritedSet.has(h.rel);
      if (histSubFilter === "deleted") return h.status !== "active";
      return true;
    });
  } else {
    const rels = histTab === "likes" ? likesArr : favsArr;
    const histMap = new Map(historyArr.map(h => [h.rel, h]));
    rows = rels.map(rel => {
      const v = videoMap.get(rel);
      const h = histMap.get(rel);
      if (h) return h;
      if (v) {
        return {
          rel: v.rel,
          title: v.title || ("@" + v.author),
          author: v.author,
          num: v.num || "",
          size_mb: v.size_mb || 0,
          dur: v.dur || 0,
          thumb_key: "",
          last_watched_at: 0,
          status: "active",
          deleted_at: null,
          is_liked: likedSet.has(v.rel),
          is_favorited: favoritedSet.has(v.rel),
          days_left: null,
        };
      }
      return {
        rel,
        title: rel.split("/").pop() || rel,
        author: "",
        num: "",
        size_mb: 0,
        dur: 0,
        thumb_key: "",
        last_watched_at: 0,
        status: "deleted_manual",
        deleted_at: null,
        is_liked: likedSet.has(rel),
        is_favorited: favoritedSet.has(rel),
        days_left: null,
      };
    });
  }

  if (!rows.length) {
    histList.innerHTML = `<div class="hist-empty">暂无记录</div>`;
    return;
  }

  histList.innerHTML = "";
  rows.forEach(item => {
    const liveV = videoMap.get(item.rel);
    const isDeleted = item.status !== "active" || !liveV;
    const isLiked = likedSet.has(item.rel);
    const isFav = favoritedSet.has(item.rel);

    let imgSrc = "";
    if (!isDeleted && liveV) {
      imgSrc = thumbUrl(liveV);
    } else if (item.thumb_key) {
      imgSrc = historyThumbUrl(item.thumb_key);
    }

    let chipHtml = "";
    if (item.status === "deleted_auto") {
      chipHtml = `<span class="hist-chip cleaned">已自动清理${item.deleted_at ? " · " + fmtDateOnly(item.deleted_at) : ""}</span>`;
    } else if (item.status === "deleted_manual") {
      chipHtml = `<span class="hist-chip cleaned">已手动删除${item.deleted_at ? " · " + fmtDateOnly(item.deleted_at) : ""}</span>`;
    } else if (!liveV) {
      chipHtml = `<span class="hist-chip cleaned">文件已移除</span>`;
    } else if (isFav && isLiked) {
      chipHtml = `<span class="hist-chip safe-fav">⭐👍 已收藏/点赞免删</span>`;
    } else if (isFav) {
      chipHtml = `<span class="hist-chip safe-fav">⭐ 已收藏免删</span>`;
    } else if (isLiked) {
      chipHtml = `<span class="hist-chip safe-like">👍 已点赞免删</span>`;
    } else if (typeof item.days_left === "number") {
      const hoursLeft = item.days_left * 24;
      const isUrgent = (serverState.cleanup_days || 1) <= 1 ? (hoursLeft <= 6) : (item.days_left <= 2);
      const cls = isUrgent ? "urgent" : "countdown";
      let label;
      if (item.days_left <= 0) {
        label = "⏳ 已到期，待清理";
      } else if (item.days_left < 1) {
        label = hoursLeft < 1 ? "⏳ <1小时后自动清理" : `⏳ ${Math.max(1, Math.round(hoursLeft))}小时后自动清理`;
      } else {
        label = `⏳ ${item.days_left}天后自动清理`;
      }
      chipHtml = `<span class="hist-chip ${cls}">${label}</span>`;
    }

    const row = document.createElement("div");
    row.className = "hist-row" + (isDeleted ? " deleted" : " clickable");
    const displayTitle = item.title || (item.author ? "@" + item.author : item.rel);
    const metaParts = [];
    if (item.num) metaParts.push(item.num);
    if (item.author) metaParts.push("@" + item.author);
    if (item.size_mb > 0) metaParts.push(item.size_mb + " MB");
    if (item.last_watched_at) metaParts.push("看过 " + fmtTs(item.last_watched_at));

    const fallbackThumb = item.thumb_key ? historyThumbUrl(item.thumb_key) : "";
    row.innerHTML = `
      <img class="hist-thumb" src="${escHtml(imgSrc)}" loading="lazy" onerror="if(this.dataset.fb && this.src!==this.dataset.fb){this.src=this.dataset.fb;}else{this.style.visibility='hidden';}" data-fb="${escHtml(fallbackThumb)}" />
      <div class="hist-body">
        <div class="hist-title">${escHtml(displayTitle)}</div>
        <div class="hist-meta">${escHtml(metaParts.join(" · "))}</div>
        <div class="hist-chips">${chipHtml}</div>
      </div>
      <div class="hist-ops">
        ${!isDeleted ? `<button class="hist-op-btn ${isLiked ? "on-like" : ""}" data-op="like" title="点赞免删">👍</button>` : ""}
        ${!isDeleted ? `<button class="hist-op-btn ${isFav ? "on-fav" : ""}" data-op="fav" title="收藏免删">⭐</button>` : ""}
        ${histTab === "history" ? `<button class="hist-op-btn" data-op="del" title="删除此条记录">✕</button>` : ""}
      </div>`;

    if (!isDeleted) {
      row.onclick = () => playRelInFeed(item.rel);
    }
    row.querySelectorAll(".hist-op-btn").forEach(btn => {
      btn.onclick = (e) => {
        e.stopPropagation();
        const op = btn.dataset.op;
        if (op === "like") toggleLikeForRel(item.rel);
        else if (op === "fav") toggleFavoriteForRel(item.rel);
        else if (op === "del") deleteHistoryRow(item.rel);
      };
    });
    histList.appendChild(row);
  });
}

historyBtn.onclick = async () => {
  historyBackdrop.classList.add("open");
  await fetchState();
  renderHistoryModal();
};
document.getElementById("historyCloseBtn").onclick = () => historyBackdrop.classList.remove("open");
historyBackdrop.onclick = () => historyBackdrop.classList.remove("open");
document.querySelectorAll(".hist-tab").forEach(btn => {
  btn.onclick = () => {
    histTab = btn.dataset.tab || "history";
    document.querySelectorAll(".hist-tab").forEach(b => b.classList.toggle("active", b === btn));
    renderHistoryModal();
  };
});
document.querySelectorAll(".hist-subbtn[data-hfilter]").forEach(btn => {
  btn.onclick = () => {
    histSubFilter = btn.dataset.hfilter || "all";
    document.querySelectorAll(".hist-subbtn[data-hfilter]").forEach(b => b.classList.toggle("active", b === btn));
    renderHistoryModal();
  };
});
clearDeletedHistBtn.onclick = () => clearDeletedHistory();
document.getElementById("cleanupPreviewBtn").onclick = async () => {
  try {
    const reqDays = serverState.cleanup_days || 1;
    const res = await fetch("/api/cleanup/run", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ dry_run: true, days: reqDays }),
    });
    const data = await res.json();
    if (!data || !data.ok) {
      showToastMsg("清理检查失败");
      return;
    }
    const cnt = (data.candidates || []).length;
    if (cnt === 0) {
      showToastMsg(`暂无满${reqDays}天未点赞/收藏的到期视频`);
      return;
    }
    const est = data.estimated_freed_mb || 0;
    if (confirm(`发现 ${cnt} 个已看过满 ${data.days} 天且未点赞/收藏的视频（预计释放 ${est} MB）。\n立即清理吗？（观看记录与封面将永久保留）`)) {
      const runRes = await fetch("/api/cleanup/run", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ dry_run: false, days: data.days }),
      });
      const runData = await runRes.json();
      if (runData && runData.ok) {
        showToastMsg(`已清理 ${(runData.deleted || []).length} 个视频，释放 ${runData.freed_mb || 0} MB`);
        await load();
        renderHistoryModal();
      }
    }
  } catch (e) {
    showToastMsg("清理请求失败");
  }
};
</script>
</body>
</html>
"""


def _is_safe_apk_basename(name):
    if not isinstance(name, str):
        return False
    s = name.strip()
    if not s or not s.lower().endswith(".apk"):
        return False
    if "/" in s or "\\" in s or ".." in s or "\x00" in s:
        return False
    return os.path.basename(s) == s


def _apk_file_digest_cached(apk_path):
    st = os.stat(apk_path)
    cache_key = (apk_path, st.st_mtime, st.st_size)
    with _apk_hash_lock:
        cached = _apk_hash_cache.get(apk_path)
        if cached and cached[0] == cache_key:
            return st.st_size, cached[1]
    h = hashlib.sha256()
    with open(apk_path, "rb") as f:
        while True:
            chunk = f.read(APK_STREAM_CHUNK_SIZE)
            if not chunk:
                break
            h.update(chunk)
    digest = h.hexdigest()
    with _apk_hash_lock:
        _apk_hash_cache[apk_path] = (cache_key, digest)
    return st.st_size, digest


def _find_highest_semver_apk():
    best = None
    for search_dir in (APKS_DIR, DATA_DIR):
        if not os.path.isdir(search_dir):
            continue
        try:
            entries = os.listdir(search_dir)
        except OSError:
            continue
        for fn in entries:
            m = _APK_SEMVER_RE.match(fn)
            if not m:
                continue
            p = os.path.join(search_dir, fn)
            if not os.path.isfile(p):
                continue
            ver_str = m.group(1)
            ver_tuple = tuple(int(part) for part in ver_str.split("."))
            if best is None or ver_tuple > best[0]:
                best = (ver_tuple, p, fn, ver_str)
    if best is None:
        return None, None
    return best[1], best[2]


def _resolve_app_update_info():
    """Read app_update.json if present and resolve authoritative APK path, size_bytes, and sha256."""
    meta = {}
    meta_dir = APKS_DIR
    for cand_meta in (APP_UPDATE_FILE, os.path.join(DATA_DIR, "app_update.json")):
        if os.path.isfile(cand_meta):
            try:
                with open(cand_meta, "r", encoding="utf-8") as f:
                    parsed = json.load(f)
                    if isinstance(parsed, dict):
                        meta = parsed
                        meta_dir = os.path.dirname(cand_meta)
                        break
            except Exception:
                meta = {}

    apk_path = None
    apk_name = None

    raw_apk = meta.get("apk_file")
    if _is_safe_apk_basename(raw_apk):
        for base_cand in (meta_dir, APKS_DIR, DATA_DIR):
            base_abs = os.path.abspath(base_cand)
            cand = os.path.abspath(os.path.join(base_abs, raw_apk.strip()))
            if cand.startswith(base_abs + os.sep) and os.path.isfile(cand):
                apk_path = cand
                apk_name = raw_apk.strip()
                break

    if not apk_path:
        apk_path, apk_name = _find_highest_semver_apk()

    if not apk_path or not apk_name:
        return None

    size_bytes, sha256_hex = _apk_file_digest_cached(apk_path)
    st = os.stat(apk_path)

    ver_name = str(meta.get("version_name") or "").strip()
    if not ver_name:
        m = _APK_SEMVER_RE.match(apk_name)
        ver_name = m.group(1) if m else "0.0.0"

    ver_code = _safe_int(meta.get("version_code"), 0)
    published_at = str(meta.get("published_at") or "").strip() or datetime.fromtimestamp(st.st_mtime).strftime("%Y-%m-%d %H:%M")
    changelog = str(meta.get("changelog") or "").strip()
    app_id = str(meta.get("app_id") or "com.nasstream.app").strip() or "com.nasstream.app"

    m_name = _APK_SEMVER_RE.match(apk_name)
    dl_ver = m_name.group(1) if m_name else ver_name
    dl_name = f"NasStream-v{dl_ver}.apk" if dl_ver else apk_name

    return {
        "apk_path": apk_path,
        "apk_file": apk_name,
        "download_filename": dl_name,
        "payload": {
            "ok": True,
            "app_id": app_id,
            "version_code": ver_code,
            "version_name": ver_name,
            "changelog": changelog,
            "size_bytes": int(size_bytes),
            "sha256": sha256_hex,
            "download_path": "/download-apk",
            "published_at": published_at,
        },
    }


def _get_api_token():
    return API_TOKEN


def _is_private_ip(ip_str):
    if not ip_str:
        return False
    raw = ip_str.strip()
    if raw.startswith("[") and "]" in raw:
        raw = raw[1:raw.index("]")]
    elif raw.count(":") == 1 and "." in raw:
        raw = raw.split(":", 1)[0]
    try:
        addr = ipaddress.ip_address(raw)
        if getattr(addr, "ipv4_mapped", None) is not None:
            addr = addr.ipv4_mapped
        return addr.is_private or addr.is_loopback or addr.is_link_local
    except ValueError:
        return False


def _render_remote_login_html(bad_token=False):
    err_html = '<div class="err">访问密钥无效，请重新输入。</div>' if bad_token else ""
    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
<meta name="robots" content="noindex, nofollow" />
<meta name="theme-color" content="#0b0b0f" />
<title>NasStream · 访问验证</title>
<style>
  * {{ box-sizing: border-box; margin: 0; padding: 0; }}
  body {{
    min-height: 100dvh; background: radial-gradient(circle at top, #171a26 0%, #0b0b0f 70%);
    color: #f4f5f8; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Segoe UI", sans-serif;
    display: flex; align-items: center; justify-content: center; padding: 24px;
  }}
  .card {{
    width: 100%; max-width: 380px; background: rgba(24,25,36,0.94);
    border: 1px solid rgba(255,255,255,0.1); border-radius: 18px;
    padding: 28px 24px; box-shadow: 0 20px 54px rgba(0,0,0,0.55);
  }}
  h1 {{ font-size: 18px; font-weight: 600; margin-bottom: 8px; }}
  p {{ font-size: 13px; color: rgba(244,245,248,0.65); line-height: 1.5; margin-bottom: 18px; }}
  input {{
    width: 100%; padding: 11px 13px; border-radius: 10px;
    background: rgba(0,0,0,0.42); border: 1px solid rgba(255,255,255,0.15);
    color: #fff; font-size: 14px; outline: none; margin-bottom: 12px;
  }}
  input:focus {{ border-color: #1d9bf0; }}
  button {{
    width: 100%; padding: 11px; border-radius: 10px; border: none;
    background: linear-gradient(135deg, #1d9bf0 0%, #fb7299 100%);
    color: #fff; font-size: 14px; font-weight: 600; cursor: pointer;
  }}
  .err {{
    margin-bottom: 12px; padding: 8px 10px; border-radius: 8px; font-size: 12px;
    background: rgba(255,95,86,0.18); border: 1px solid rgba(255,95,86,0.4); color: #ffb3ae;
  }}
</style>
</head>
<body>
  <form class="card" method="GET" action="/">
    <h1>🔐 NasStream 访问验证</h1>
    <p>请输入访问令牌（API Token）以解锁私有媒体库。</p>
    {err_html}
    <input type="password" name="token" placeholder="输入 API Token" autocomplete="current-password" required autofocus />
    <button type="submit">验证并进入</button>
  </form>
</body>
</html>""".encode("utf-8")


class RangeHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        pass

    def handle_one_request(self):
        try:
            super().handle_one_request()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError, OSError):
            self.close_connection = True

    def _conn_header(self):
        req_conn = (self.headers.get("Connection") or "").lower()
        if req_conn == "close" or self.close_connection:
            self.close_connection = True
            return "close"
        return "keep-alive"

    def _send_bytes(self, code, ctype, data, extra_headers=None):
        conn = self._conn_header()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", conn)
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD" and data:
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                self.close_connection = True

    def _send_simple_error(self, code, msg=""):
        body = msg.encode("utf-8")
        self._send_bytes(code, "text/plain; charset=utf-8", body)

    def _resolve_rel(self, rel):
        return _resolve_rel_path(rel)

    def _resolve_video(self, encoded_rel):
        return _resolve_rel_path(urllib.parse.unquote(encoded_rel))

    def _send_json(self, code, payload, extra_headers=None):
        hdrs = {"Cache-Control": "no-store"}
        if extra_headers:
            hdrs.update(extra_headers)
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self._send_bytes(code, "application/json; charset=utf-8", body, hdrs)

    def _is_public_share_request(self):
        if not PUBLIC_SHARE_HOST:
            return False
        for hdr in ("X-Forwarded-Host", "Host"):
            val = (self.headers.get(hdr) or "").split(",")[0].strip().lower()
            if ":" in val:
                val = val.split(":", 1)[0]
            if val == PUBLIC_SHARE_HOST:
                return True
        return False

    def _share_base_url_for_request(self):
        if PUBLIC_SHARE_BASE:
            return PUBLIC_SHARE_BASE
        proto = (self.headers.get("X-Forwarded-Proto") or "http").split(",")[0].strip().lower()
        if proto not in ("http", "https"):
            proto = "http"
        host = (self.headers.get("X-Forwarded-Host") or self.headers.get("Host") or f"127.0.0.1:{PORT}").split(",")[0].strip()
        return f"{proto}://{host}".rstrip("/")

    def _is_lan_client(self):
        peer_ip = self.client_address[0] if self.client_address else ""
        if not _is_private_ip(peer_ip):
            return False
        # Behind reverse proxy (Caddy/Nginx), respect X-Forwarded-For / X-Real-IP
        xff = (self.headers.get("X-Forwarded-For") or "").strip()
        if xff:
            first_ip = xff.split(",")[0].strip()
            return _is_private_ip(first_ip)
        xri = (self.headers.get("X-Real-IP") or "").strip()
        if xri:
            return _is_private_ip(xri)
        return True

    def _extract_remote_tokens(self, parsed_query):
        """Return (candidates_list, query_token_str)."""
        cands = []
        hdr_tok = (self.headers.get("X-Media-Token") or "").strip()
        if hdr_tok:
            cands.append(hdr_tok)
        auth_hdr = (self.headers.get("Authorization") or "").strip()
        if len(auth_hdr) > 7 and auth_hdr[:7].lower() == "bearer ":
            b_tok = auth_hdr[7:].strip()
            if b_tok:
                cands.append(b_tok)
        q_tok = ""
        if parsed_query:
            qs = urllib.parse.parse_qs(parsed_query)
            q_tok = (qs.get("token") or [""])[0].strip()
            if q_tok:
                cands.append(q_tok)
        cookie_hdr = self.headers.get("Cookie") or ""
        if cookie_hdr:
            try:
                jar = http.cookies.SimpleCookie()
                jar.load(cookie_hdr)
                if AUTH_COOKIE_NAME in jar:
                    c_tok = (jar[AUTH_COOKIE_NAME].value or "").strip()
                    if c_tok:
                        cands.append(c_tok)
            except Exception:
                for part in cookie_hdr.split(";"):
                    if "=" in part:
                        ck, cv = part.split("=", 1)
                        if ck.strip() == AUTH_COOKIE_NAME and cv.strip():
                            cands.append(cv.strip())
                            break
        return cands, q_tok

    def _enforce_auth(self, parsed, allow_browser_cookie_redirect=False):
        """Enforce server.api_token when configured (bypassed on private LAN if server.lan_no_auth is True).
        Returns True if request may proceed, False if response has already been sent (302 or 401).
        """
        expected = _get_api_token()
        if not expected:
            return True
        if LAN_NO_AUTH and self._is_lan_client():
            return True

        cands, q_tok = self._extract_remote_tokens(parsed.query)
        is_https = (self.headers.get("X-Forwarded-Proto") or "").split(",")[0].strip().lower() == "https"
        secure_attr = "; Secure" if is_https else ""

        if allow_browser_cookie_redirect and self.command == "GET" and parsed.path in ("/", "/index.html") and q_tok:
            if hmac.compare_digest(q_tok, expected):
                cookie_val = (
                    f"{AUTH_COOKIE_NAME}={expected}; Path=/; Max-Age=2592000; "
                    f"HttpOnly{secure_attr}; SameSite=Lax"
                )
                self._send_bytes(
                    302,
                    "text/plain; charset=utf-8",
                    b"Redirecting...",
                    {
                        "Location": "/",
                        "Set-Cookie": cookie_val,
                        "Cache-Control": "no-store",
                    },
                )
                return False

        for cand in cands:
            if cand and hmac.compare_digest(cand, expected):
                return True

        self.close_connection = True
        auth_hdrs = {
            "WWW-Authenticate": 'Bearer realm="NasStream"',
            "Cache-Control": "no-store",
        }
        if self.command == "GET" and parsed.path in ("/", "/index.html"):
            self._send_bytes(
                401,
                "text/html; charset=utf-8",
                _render_remote_login_html(bad_token=bool(cands)),
                auth_hdrs,
            )
            return False
        if parsed.path.startswith("/api/"):
            self._send_json(401, {"ok": False, "error": "unauthorized"}, auth_hdrs)
            return False
        self._send_bytes(401, "text/plain; charset=utf-8", b"Unauthorized", auth_hdrs)
        return False

    def _read_json_body(self, max_bytes=1048576):
        raw_len = self.headers.get("Content-Length")
        try:
            length = int(raw_len or 0)
        except ValueError:
            self.close_connection = True
            self._send_bytes(400, "application/json; charset=utf-8", b'{"ok":false,"error":"invalid content-length"}')
            return None
        if length < 0:
            self.close_connection = True
            self._send_bytes(400, "application/json; charset=utf-8", b'{"ok":false,"error":"invalid content-length"}')
            return None
        if length > max_bytes:
            self.close_connection = True
            self._send_bytes(413, "application/json; charset=utf-8", b'{"ok":false,"error":"payload too large"}')
            return None
        raw_body = self.rfile.read(length) if length > 0 else b""
        try:
            req = json.loads(raw_body.decode("utf-8") or "{}")
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_bytes(400, "application/json; charset=utf-8", b'{"ok":false,"error":"invalid json"}')
            return None
        if not isinstance(req, dict):
            self._send_bytes(400, "application/json; charset=utf-8", b'{"ok":false,"error":"invalid json object"}')
            return None
        return req

    def _parse_ss_param(self, query):
        if not query:
            return None
        qs = urllib.parse.parse_qs(query)
        raw = (qs.get("ss") or [""])[0].strip()
        if not raw:
            return None
        try:
            val = float(raw)
            if math.isfinite(val) and 0.0 < val < 86400.0:
                return val
        except (TypeError, ValueError):
            pass
        return None

    def _stream_ffmpeg_mp4(self, primary_cmd, fallback_cmd=None):
        self.close_connection = True
        if self.command == "HEAD":
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            return

        cmds = [primary_cmd] + ([fallback_cmd] if fallback_cmd else [])
        headers_sent = False
        for idx_cmd, cmd in enumerate(cmds):
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            try:
                first_chunk = proc.stdout.read(65536) if proc.stdout else b""
                if not first_chunk and idx_cmd + 1 < len(cmds):
                    continue
                if not headers_sent:
                    self.send_response(200)
                    self.send_header("Content-Type", "video/mp4")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    headers_sent = True
                if first_chunk:
                    self.wfile.write(first_chunk)
                while proc.stdout:
                    chunk = proc.stdout.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                return
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                return
            finally:
                try:
                    if proc.stdout:
                        proc.stdout.close()
                except Exception:
                    pass
                try:
                    proc.kill()
                    proc.wait(timeout=2)
                except Exception:
                    pass
        if not headers_sent:
            self._send_simple_error(500, "Stream failed")

    def _serve_video_file(self, full, cache_control="public, max-age=86400", download_title=None):
        try:
            st = os.stat(full)
        except OSError:
            self._send_simple_error(404, "Not found")
            return
        file_size = st.st_size
        etag = f'"{file_size}-{int(st.st_mtime)}"'
        ext_low = os.path.splitext(full)[1].lower()
        ctype = "video/mp2t" if ext_low == ".m2ts" else (mimetypes.guess_type(full)[0] or "video/mp4")
        range_hdr = self.headers.get("Range")

        disp_hdr = None
        if download_title is not None:
            ext = os.path.splitext(full)[1] or ".mp4"
            clean_title = re.sub(r'[\\/:*?"<>|\r\n]+', "_", download_title).strip() or "video"
            utf8_name = urllib.parse.quote(clean_title + ext)
            disp_hdr = f"attachment; filename=\"video{ext}\"; filename*=UTF-8''{utf8_name}"

        if not range_hdr and self.headers.get("If-None-Match") == etag:
            hdrs = {"ETag": etag, "Cache-Control": cache_control}
            if disp_hdr:
                hdrs["Content-Disposition"] = disp_hdr
            self._send_bytes(304, ctype, b"", hdrs)
            return

        if range_hdr and range_hdr.startswith("bytes="):
            spec = range_hdr[6:].split(",")[0].strip()
            if "-" not in spec:
                self._send_simple_error(416, "Invalid range")
                return
            start_s, end_s = spec.split("-", 1)
            try:
                if not start_s and end_s:
                    suffix = int(end_s)
                    start = max(0, file_size - suffix)
                    end = file_size - 1
                else:
                    start = int(start_s) if start_s else 0
                    end = int(end_s) if end_s else file_size - 1
            except ValueError:
                self._send_simple_error(416, "Invalid range")
                return
            end = min(end, file_size - 1)
            if start < 0 or start > end or start >= file_size:
                self._send_bytes(
                    416,
                    "text/plain",
                    b"",
                    {"Content-Range": f"bytes */{file_size}"},
                )
                return
            length = end - start + 1
            conn = self._conn_header()
            self.send_response(206)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Range", f"bytes {start}-{end}/{file_size}")
            self.send_header("Content-Length", str(length))
            self.send_header("ETag", etag)
            self.send_header("Cache-Control", cache_control)
            if disp_hdr:
                self.send_header("Content-Disposition", disp_hdr)
            self.send_header("Connection", conn)
            self.end_headers()
            if self.command == "HEAD":
                return
            with open(full, "rb") as f:
                f.seek(start)
                rem = length
                while rem > 0:
                    chunk = f.read(min(CHUNK_SIZE, rem))
                    if not chunk:
                        break
                    try:
                        self.wfile.write(chunk)
                    except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                        self.close_connection = True
                        break
                    rem -= len(chunk)
        else:
            conn = self._conn_header()
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(file_size))
            self.send_header("ETag", etag)
            self.send_header("Cache-Control", cache_control)
            if disp_hdr:
                self.send_header("Content-Disposition", disp_hdr)
            self.send_header("Connection", conn)
            self.end_headers()
            if self.command == "HEAD":
                return
            with open(full, "rb") as f:
                while True:
                    chunk = f.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    try:
                        self.wfile.write(chunk)
                    except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                        self.close_connection = True
                        break

    def _handle_public_share_get(self, path, query):
        rest = path[len("/s/"):]
        parts = [p for p in rest.split("/") if p]
        if not parts or len(parts) > 2:
            self._send_bytes(404, "text/html; charset=utf-8", _render_expired_share_html(), {"Cache-Control": "no-store"})
            return
        token = parts[0]
        action = parts[1] if len(parts) == 2 else "page"
        if action not in ("page", "stream", "poster", "sub"):
            self._send_bytes(404, "text/html; charset=utf-8", _render_expired_share_html(), {"Cache-Control": "no-store"})
            return

        status, share = lookup_share_token(token)
        if status != "ok" or not share:
            code = 410 if status == "expired" else 404
            self._send_bytes(code, "text/html; charset=utf-8", _render_expired_share_html(), {"Cache-Control": "no-store"})
            return

        rel, full = self._resolve_rel(share.get("rel_path") or "")
        if not full:
            self._send_bytes(404, "text/html; charset=utf-8", _render_expired_share_html(), {"Cache-Control": "no-store"})
            return

        if action == "page":
            st = os.stat(full)
            size_mb = round(st.st_size / (1024 * 1024), 1)
            tracks = _find_subtitles(full)
            body = _render_share_player_html(token, share, size_mb, tracks, base_url=self._share_base_url_for_request())
            self._send_bytes(
                200,
                "text/html; charset=utf-8",
                body,
                {"Cache-Control": "no-cache, private"},
            )
            return

        if action == "stream":
            qs = urllib.parse.parse_qs(query)
            dl_flag = (qs.get("dl") or [""])[0] == "1"
            dl_title = (share.get("title") or "video") if dl_flag else None
            self._serve_video_file(full, cache_control="private, max-age=3600", download_title=dl_title)
            return

        if action == "poster":
            st = os.stat(full)
            tkey = _thumb_key(rel, st.st_mtime, st.st_size)
            etag = f'"{tkey}-sp"'
            if self.headers.get("If-None-Match") == etag:
                self._send_bytes(304, "image/jpeg", b"", {"ETag": etag, "Cache-Control": "private, max-age=3600"})
                return
            poster = (_find_backdrop(full) or _find_poster(full)) if _is_library_rich_kind(rel) else None
            thumb_path = poster or _ensure_thumb(full, tkey)
            if thumb_path and os.path.isfile(thumb_path):
                ctype = "image/png" if thumb_path.lower().endswith(".png") else "image/jpeg"
                with open(thumb_path, "rb") as f:
                    data = f.read()
                self._send_bytes(200, ctype, data, {"ETag": etag, "Cache-Control": "private, max-age=3600"})
            else:
                self._send_bytes(200, "image/svg+xml; charset=utf-8", FALLBACK_POSTER_SVG, {"Cache-Control": "private, max-age=300"})
            return

        if action == "sub":
            tracks = _find_subtitles(full)
            if not tracks:
                self._send_simple_error(404, "No subtitles")
                return
            qs = urllib.parse.parse_qs(query)
            req_lang = (qs.get("lang") or [""])[0].strip()
            chosen = None
            if req_lang:
                chosen = next((t for t in tracks if t["lang"].lower() == req_lang.lower()), None)
            if not chosen:
                chosen = tracks[0]
            try:
                with open(chosen["path"], "rb") as f:
                    raw = f.read()
            except OSError:
                self._send_simple_error(404, "Subtitle read error")
                return
            vtt_text = _convert_subtitle_to_vtt(_decode_text_safe(raw), chosen["ext"])
            self._send_bytes(
                200,
                "text/vtt; charset=utf-8",
                vtt_text.encode("utf-8"),
                {"Cache-Control": "private, max-age=3600"},
            )
            return

    def do_HEAD(self):
        self.do_GET()

    def do_POST(self):
        if self._is_public_share_request():
            self.close_connection = True
            self._send_simple_error(403, "Forbidden")
            return
        parsed = urllib.parse.urlparse(self.path)
        if not self._enforce_auth(parsed, allow_browser_cookie_redirect=False):
            return
        if parsed.path == "/api/share":
            try:
                req = self._read_json_body()
                if req is None:
                    return
                target_id = str(req.get("id") or req.get("rel") or "").strip()
                if not target_id:
                    self._send_bytes(
                        400,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"Missing video id"}',
                    )
                    return
                raw_ttl = req.get("ttl_hours", 72)
                if raw_ttl is None or raw_ttl == "":
                    ttl_hours = 72
                else:
                    try:
                        ttl_hours = int(float(raw_ttl))
                    except (TypeError, ValueError):
                        self._send_bytes(
                            400,
                            "application/json; charset=utf-8",
                            b'{"ok":false,"error":"Invalid ttl_hours"}',
                        )
                        return
                ttl_hours = max(1, min(720, ttl_hours))

                unquoted_id = urllib.parse.unquote(target_id)
                items = scan_videos()
                matched = next(
                    (
                        v for v in items
                        if v.get("id") == target_id
                        or v.get("rel") == target_id
                        or v.get("rel") == unquoted_id
                        or v.get("v") == target_id
                    ),
                    None,
                )
                if not matched:
                    self._send_bytes(
                        404,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"Video not found"}',
                    )
                    return
                _, full = self._resolve_rel(matched["rel"])
                if not full:
                    self._send_bytes(
                        404,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"Video not found"}',
                    )
                    return

                token, entry = create_share_token(matched, ttl_hours=ttl_hours)
                share_base = self._share_base_url_for_request()
                resp = {
                    "ok": True,
                    "token": token,
                    "share_url": f"{share_base}/s/{token}",
                    "expires_at": entry["expires_at"],
                    "title": entry["title"],
                }
                self._send_bytes(
                    200,
                    "application/json; charset=utf-8",
                    json.dumps(resp, ensure_ascii=False).encode("utf-8"),
                    {"Cache-Control": "no-store"},
                )
            except Exception as e:
                err = json.dumps({"ok": False, "error": str(e)}, ensure_ascii=False).encode("utf-8")
                self._send_bytes(500, "application/json; charset=utf-8", err)
            return

        if parsed.path == "/api/ai_subtitle":
            try:
                req = self._read_json_body()
                if req is None:
                    return
                raw_rel = str(req.get("rel") or "").strip()
                if not raw_rel:
                    self._send_bytes(
                        400,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"missing rel"}',
                    )
                    return
                norm_parts = raw_rel.replace("\\", "/").split("/")
                if "\x00" in raw_rel or ".." in norm_parts:
                    self._send_bytes(
                        400,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"invalid rel"}',
                    )
                    return
                resolved_rel, full = self._resolve_rel(raw_rel)
                if not full and "%" in raw_rel:
                    unq = urllib.parse.unquote(raw_rel)
                    if "\x00" not in unq and ".." not in unq.replace("\\", "/").split("/"):
                        resolved_rel, full = self._resolve_rel(unq)
                if not full or not full.lower().endswith(VIDEO_EXTS):
                    self._send_bytes(
                        404,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"video not found"}',
                    )
                    return

                canon_rel = resolved_rel

                try:
                    pos_sec = float(req.get("pos_sec") or 0.0)
                    window_sec = float(req.get("window_sec") or 45.0)
                except (TypeError, ValueError):
                    self._send_bytes(
                        400,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"invalid pos_sec or window_sec"}',
                    )
                    return
                if not math.isfinite(pos_sec) or not math.isfinite(window_sec):
                    self._send_bytes(
                        400,
                        "application/json; charset=utf-8",
                        b'{"ok":false,"error":"non-finite pos_sec or window_sec"}',
                    )
                    return
                req_lang = str(req.get("lang") or "auto").strip()

                resp = handle_ai_subtitle_request(
                    canon_rel=canon_rel,
                    full=full,
                    pos_sec=pos_sec,
                    window_sec=window_sec,
                    req_lang=req_lang,
                )
                self._send_bytes(
                    200,
                    "application/json; charset=utf-8",
                    json.dumps(resp, ensure_ascii=False).encode("utf-8"),
                    {"Cache-Control": "no-store"},
                )
            except ShortVideoSubtitleUnsupportedError as e:
                err = json.dumps({"ok": False, "error": str(e)}, ensure_ascii=False).encode("utf-8")
                self._send_bytes(400, "application/json; charset=utf-8", err)
            except Exception as e:
                err = json.dumps({"ok": False, "error": str(e)}, ensure_ascii=False).encode("utf-8")
                self._send_bytes(500, "application/json; charset=utf-8", err)
            return

        if parsed.path == "/api/watch":
            try:
                req = self._read_json_body()
                if req is None:
                    return
                raw_rel = str(req.get("rel") or "").strip()
                if not raw_rel:
                    self._send_json(400, {"ok": False, "error": "missing rel"})
                    return
                resp = record_watch(raw_rel, req)
                self._send_json(200, resp)
            except ValueError as e:
                self._send_json(400, {"ok": False, "error": str(e)})
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        if parsed.path in ("/api/like", "/api/favorite"):
            try:
                req = self._read_json_body()
                if req is None:
                    return
                raw_rel = str(req.get("rel") or "").strip()
                if not raw_rel:
                    self._send_json(400, {"ok": False, "error": "missing rel"})
                    return
                val = None
                if "value" in req and req.get("value") is not None:
                    raw_val = req.get("value")
                    if isinstance(raw_val, bool):
                        val = raw_val
                    elif isinstance(raw_val, str):
                        val = raw_val.strip().lower() in ("1", "true", "yes", "on")
                    else:
                        val = bool(raw_val)
                table = "likes" if parsed.path == "/api/like" else "favorites"
                resp = set_or_toggle_flag(table, raw_rel, value=val)
                self._send_json(200, resp)
            except ValueError as e:
                self._send_json(400, {"ok": False, "error": str(e)})
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        if parsed.path == "/api/sync":
            try:
                req = self._read_json_body(max_bytes=2 * 1024 * 1024)
                if req is None:
                    return
                likes_in = req.get("likes")
                favs_in = req.get("favorites")
                if likes_in is not None and not isinstance(likes_in, list):
                    self._send_json(400, {"ok": False, "error": "likes must be a list"})
                    return
                if favs_in is not None and not isinstance(favs_in, list):
                    self._send_json(400, {"ok": False, "error": "favorites must be a list"})
                    return
                resp = sync_likes_favorites(likes_in=likes_in, favorites_in=favs_in)
                self._send_json(200, resp)
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        if parsed.path == "/api/history/delete":
            try:
                req = self._read_json_body()
                if req is None:
                    return
                clear_deleted = bool(req.get("clear_deleted"))
                raw_rel = str(req.get("rel") or "").strip()
                if not clear_deleted and not raw_rel:
                    self._send_json(400, {"ok": False, "error": "missing rel or clear_deleted"})
                    return
                resp = delete_watch_history(raw_rel=raw_rel, clear_deleted=clear_deleted)
                self._send_json(200, resp)
            except ValueError as e:
                self._send_json(400, {"ok": False, "error": str(e)})
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        if parsed.path == "/api/cleanup/run":
            try:
                req = self._read_json_body()
                if req is None:
                    return
                raw_dry = req.get("dry_run", CLEANUP_DRY_RUN_DEFAULT)
                if isinstance(raw_dry, bool):
                    dry_run = raw_dry
                elif isinstance(raw_dry, str):
                    dry_run = raw_dry.strip().lower() in ("1", "true", "yes", "on")
                else:
                    dry_run = bool(raw_dry)
                if not dry_run and (not CLEANUP_ENABLED or CLEANUP_DRY_RUN_DEFAULT):
                    self._send_json(
                        403,
                        {
                            "ok": False,
                            "error": "Auto-cleanup deletion is disabled in config.yaml (set auto_cleanup.enabled: true and dry_run: false)",
                        },
                    )
                    return
                raw_days = req.get("days", CLEANUP_DAYS_DEFAULT)
                try:
                    days = float(CLEANUP_DAYS_DEFAULT if raw_days is None or raw_days == "" else raw_days)
                    if not math.isfinite(days) or days <= 0:
                        raise ValueError("invalid days")
                except (TypeError, ValueError):
                    self._send_json(400, {"ok": False, "error": "invalid days"})
                    return
                resp = run_auto_cleanup(days=days, dry_run=dry_run, from_cli=False)
                self._send_json(200, resp)
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        if parsed.path != "/api/delete":
            self.close_connection = True
            self._send_simple_error(404, "Not found")
            return
        try:
            req = self._read_json_body()
            if req is None:
                return
            rel = str(req.get("rel") or "").strip()
            if not rel:
                self._send_bytes(400, "application/json; charset=utf-8", b'{"ok":false,"error":"missing rel"}')
                return
            res = _delete_video_file(rel, reason="manual", keep_thumb=True, update_meta_cache=True)
            if res.get("missing"):
                self._send_bytes(404, "application/json; charset=utf-8", b'{"ok":false,"error":"not found"}')
                return
            self._send_json(
                200,
                {
                    "ok": True,
                    "rel": res.get("rel"),
                    "freed_mb": round(float(res.get("freed_bytes") or 0) / (1024 * 1024), 2),
                },
            )
        except ValueError as e:
            self._send_json(400, {"ok": False, "error": str(e)})
        except PermissionError as e:
            self._send_json(403, {"ok": False, "error": str(e) or "permission denied"})
        except Exception as e:
            err = json.dumps({"ok": False, "error": str(e)}, ensure_ascii=False).encode("utf-8")
            self._send_bytes(500, "application/json; charset=utf-8", err)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path.startswith("/s/"):
            self._handle_public_share_get(path, parsed.query)
            return

        if self._is_public_share_request():
            self._send_simple_error(403, "Forbidden")
            return

        if not self._enforce_auth(parsed, allow_browser_cookie_redirect=True):
            return

        if path == "/" or path == "/index.html":
            body = HTML_PAGE.encode("utf-8")
            self._send_bytes(
                200,
                "text/html; charset=utf-8",
                body,
                {"Cache-Control": "no-cache"},
            )
            return

        if path == "/api/config":
            self._send_json(
                200,
                {
                    "ok": True,
                    "libraries": [
                        {
                            "id": lib["id"],
                            "name": lib["name"],
                            "kind": lib["kind"],
                            "readonly": bool(lib["readonly"]),
                        }
                        for lib in LIBRARIES
                    ],
                    "ai_subtitle_enabled": bool(CONFIG["ai_subtitle"]["enabled"]),
                    "ai_min_duration_sec": int(CONFIG["ai_subtitle"]["min_duration_sec"]),
                    "cleanup_enabled": bool(CLEANUP_ENABLED),
                    "cleanup_days": int(CLEANUP_DAYS_DEFAULT),
                    "cleanup_dry_run": bool(CLEANUP_DRY_RUN_DEFAULT),
                    "share_public_base_url_configured": bool(PUBLIC_SHARE_BASE),
                    "auth_enabled": bool(API_TOKEN),
                },
            )
            return

        if path == "/api/app-update":
            try:
                info = _resolve_app_update_info()
                if not info:
                    self._send_json(404, {"ok": False, "error": "APK not found"})
                    return
                self._send_json(200, info["payload"])
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        if path == "/download-apk":
            info = _resolve_app_update_info()
            if not info:
                self._send_simple_error(404, "APK not found")
                return
            apk_p = info["apk_path"]
            dl_name = info["download_filename"]
            try:
                file_size = os.path.getsize(apk_p)
            except OSError:
                self._send_simple_error(404, "APK not found")
                return
            conn = self._conn_header()
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Length", str(file_size))
            self.send_header("Content-Disposition", f'attachment; filename="{dl_name}"')
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", conn)
            self.end_headers()
            if self.command == "HEAD":
                return
            try:
                with open(apk_p, "rb") as f:
                    while True:
                        chunk = f.read(APK_STREAM_CHUNK_SIZE)
                        if not chunk:
                            break
                        self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                self.close_connection = True
            return

        if path == "/api/state":
            try:
                qs = urllib.parse.parse_qs(parsed.query or "")
                raw_days = (qs.get("days") or [""])[0].strip()
                days = CLEANUP_DAYS_DEFAULT
                if raw_days:
                    try:
                        d_val = int(float(raw_days))
                        if 1 <= d_val <= 3650:
                            days = d_val
                    except (TypeError, ValueError):
                        pass
                state = get_library_state(cleanup_days=days)
                self._send_json(200, state)
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        if path.startswith("/history-thumb/"):
            m = _HISTORY_THUMB_RE.match(path)
            if not m:
                self._send_simple_error(400, "Invalid thumb key")
                return
            tkey = m.group(1)
            thumb_dir_abs = os.path.abspath(THUMB_DIR)
            thumb_path = os.path.abspath(os.path.join(thumb_dir_abs, f"{tkey}.jpg"))
            if not thumb_path.startswith(thumb_dir_abs + os.sep) or not os.path.isfile(thumb_path):
                self._send_simple_error(404, "Not found")
                return
            etag = f'"{tkey}-hist"'
            if self.headers.get("If-None-Match") == etag:
                self._send_bytes(304, "image/jpeg", b"", {"ETag": etag, "Cache-Control": "public, max-age=604800"})
                return
            try:
                with open(thumb_path, "rb") as f:
                    data = f.read()
            except OSError:
                self._send_simple_error(404, "Not found")
                return
            ctype = "image/png" if data.startswith(b"\x89PNG") else "image/jpeg"
            self._send_bytes(
                200,
                ctype,
                data,
                {"ETag": etag, "Cache-Control": "public, max-age=604800"},
            )
            return

        if path == "/api/videos":
            force_refresh = "refresh=1" in (parsed.query or "")
            if self.command == "HEAD":
                now = time.monotonic()
                need_bg = False
                with _scan_lock:
                    raw = _scan_cache.get("json_bytes")
                    if raw is None or force_refresh or (now - _scan_cache["ts"]) >= SCAN_CACHE_TTL:
                        need_bg = True
                if need_bg:
                    _trigger_bg_scan()
                conn = self._conn_header()
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw) if raw is not None else 0))
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", conn)
                self.end_headers()
                return
            body = get_videos_json_bytes(force_refresh=force_refresh)
            self._send_bytes(
                200,
                "application/json; charset=utf-8",
                body,
                {"Cache-Control": "no-cache"},
            )
            return

        if path.startswith("/thumb/") or path.startswith("/backdrop/"):
            is_backdrop = path.startswith("/backdrop/")
            prefix_len = len("/backdrop/") if is_backdrop else len("/thumb/")
            rel, full = self._resolve_video(path[prefix_len:])
            if not full:
                self._send_simple_error(404, "Not found")
                return
            st = os.stat(full)
            key = _thumb_key(rel, st.st_mtime, st.st_size) + ("_bd" if is_backdrop else "")
            etag = f'"{key}"'
            if self.headers.get("If-None-Match") == etag:
                self._send_bytes(304, "image/jpeg", b"", {"ETag": etag, "Cache-Control": "public, max-age=604800"})
                return
            if is_backdrop:
                poster = _find_backdrop(full)
            else:
                poster = _find_poster(full) if _is_library_rich_kind(rel) else None
            thumb_path = poster or _ensure_thumb(full, _thumb_key(rel, st.st_mtime, st.st_size))
            if not thumb_path:
                self._send_simple_error(404, "Thumb failed")
                return
            ctype = "image/png" if thumb_path.lower().endswith(".png") else "image/jpeg"
            with open(thumb_path, "rb") as f:
                data = f.read()
            self._send_bytes(
                200,
                ctype,
                data,
                {"ETag": etag, "Cache-Control": "public, max-age=604800"},
            )
            return

        if path.startswith("/subtitles/"):
            rel, full = self._resolve_video(path[len("/subtitles/"):])
            if not full:
                self._send_simple_error(404, "Not found")
                return
            encoded_rel = urllib.parse.quote(rel, safe="/")
            tracks = [
                {
                    "lang": t["lang"],
                    "label": t["label"],
                    "format": t["ext"].lstrip("."),
                    "url": f"/subtitle/{encoded_rel}?lang={urllib.parse.quote(t['lang'])}",
                }
                for t in _find_subtitles(full)
            ]
            body = json.dumps(tracks, ensure_ascii=False).encode("utf-8")
            self._send_bytes(
                200,
                "application/json; charset=utf-8",
                body,
                {"Cache-Control": "no-cache"},
            )
            return

        if path.startswith("/subtitle/"):
            rel, full = self._resolve_video(path[len("/subtitle/"):])
            if not full:
                self._send_simple_error(404, "Not found")
                return
            tracks = _find_subtitles(full)
            if not tracks:
                self._send_simple_error(404, "No subtitles")
                return
            qs = urllib.parse.parse_qs(parsed.query)
            req_lang = (qs.get("lang") or [""])[0].strip()
            chosen = None
            if req_lang:
                chosen = next((t for t in tracks if t["lang"] == req_lang), None)
                if not chosen:
                    chosen = next((t for t in tracks if t["lang"].lower() == req_lang.lower()), None)
                if not chosen:
                    self._send_simple_error(404, "Subtitle track not found")
                    return
            else:
                chosen = tracks[0]

            sub_path = chosen["path"]
            try:
                st = os.stat(sub_path)
                with open(sub_path, "rb") as f:
                    raw = f.read()
            except OSError:
                self._send_simple_error(404, "Subtitle read error")
                return
            etag = f'"{st.st_size}-{int(st.st_mtime)}-{chosen["lang"]}"'
            ctype = SUB_CONTENT_TYPES.get(chosen["ext"], "application/x-subrip; charset=utf-8")
            if self.headers.get("If-None-Match") == etag:
                self._send_bytes(304, ctype, b"", {"ETag": etag, "Cache-Control": "public, max-age=3600"})
                return
            text = _decode_text_safe(raw)
            data = text.encode("utf-8")
            self._send_bytes(
                200,
                ctype,
                data,
                {"ETag": etag, "Cache-Control": "public, max-age=3600"},
            )
            return

        if path.startswith("/remux/"):
            rel, full = self._resolve_video(path[len("/remux/"):])
            if not full:
                self._send_simple_error(404, "Not found")
                return
            ss_val = self._parse_ss_param(parsed.query)
            cmd = ["ffmpeg", "-loglevel", "error"]
            if ss_val is not None:
                cmd.extend(["-ss", f"{ss_val:.3f}"])
            cmd.extend([
                "-i", full,
                "-map", "0:v:0", "-map", "0:a:0?",
                "-c:v", "copy",
                "-c:a", "aac", "-b:a", "192k", "-ac", "2",
                "-movflags", "frag_keyframe+empty_moov+default_base_moof",
                "-f", "mp4", "pipe:1",
            ])
            self._stream_ffmpeg_mp4(cmd)
            return

        if path.startswith("/transcode/"):
            rel, full = self._resolve_video(path[len("/transcode/"):])
            if not full:
                self._send_simple_error(404, "Not found")
                return
            ss_val = self._parse_ss_param(parsed.query)
            sw_cmd = ["ffmpeg", "-loglevel", "error"]
            if ss_val is not None:
                sw_cmd.extend(["-ss", f"{ss_val:.3f}"])
            sw_cmd.extend([
                "-i", full,
                "-map", "0:v:0", "-map", "0:a:0?",
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "24",
                "-pix_fmt", "yuv420p",
                "-vf", "scale='min(1280,iw)':-2",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2",
                "-movflags", "frag_keyframe+empty_moov+default_base_moof",
                "-f", "mp4", "pipe:1",
            ])
            vaapi_dev = "/dev/dri/renderD128"
            if os.path.exists(vaapi_dev) and os.access(vaapi_dev, os.R_OK | os.W_OK):
                hw_cmd = ["ffmpeg", "-loglevel", "error", "-vaapi_device", vaapi_dev]
                if ss_val is not None:
                    hw_cmd.extend(["-ss", f"{ss_val:.3f}"])
                hw_cmd.extend([
                    "-i", full,
                    "-map", "0:v:0", "-map", "0:a:0?",
                    "-vf", "format=nv12,hwupload,scale_vaapi=w=min(1280\\,iw):h=-2",
                    "-c:v", "h264_vaapi", "-qp", "24",
                    "-c:a", "aac", "-b:a", "128k", "-ac", "2",
                    "-movflags", "frag_keyframe+empty_moov+default_base_moof",
                    "-f", "mp4", "pipe:1",
                ])
                self._stream_ffmpeg_mp4(hw_cmd, fallback_cmd=sw_cmd)
            else:
                self._stream_ffmpeg_mp4(sw_cmd)
            return

        if path.startswith("/video/") or path.startswith("/stream/"):
            prefix = "/video/" if path.startswith("/video/") else "/stream/"
            rel, full = self._resolve_video(path[len(prefix):])
            if not full:
                self._send_simple_error(404, "Not found")
                return
            self._serve_video_file(full, cache_control="public, max-age=86400")
            return

        self._send_simple_error(404, "Not found")


class ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 64


if __name__ == "__main__":
    init_state_db()
    _load_meta()
    _load_videos_snapshot()
    _trigger_bg_scan()
    lib_summary = ", ".join(
        f"{lib['id']}={lib['path']}{'(ro)' if lib['readonly'] else ''}" for lib in LIBRARIES
    ) or "(none)"
    print(
        f"[NasStream] Listening on http://{HOST}:{PORT} | data_dir={DATA_DIR} | libraries=[{lib_summary}]",
        flush=True,
    )
    srv = ThreadingHTTPServer((HOST, PORT), RangeHandler)
    srv.serve_forever()
