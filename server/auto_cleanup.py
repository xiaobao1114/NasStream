#!/usr/bin/env python3
"""Standalone auto-cleanup CLI for NasStream media libraries.

Reads the same `config.yaml` (or NASSTREAM_* env vars) as `web_player.py` and reuses
its SQLite WAL database (`library_state.db`) and safe deletion logic.

Safety guarantees:
  - Disabled by default (`auto_cleanup.enabled: false`, `auto_cleanup.dry_run: true`).
  - Read-only libraries (`readonly: true`) are NEVER touched.
  - Unwatched videos are NEVER touched.
  - Liked / favorited videos are protected according to `protect_liked` / `protect_favorited`.
  - Watch history rows and SSD cover thumbnails are permanently preserved.
"""
import argparse
import json
import os
import sys
import urllib.request
from datetime import datetime

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)


def _ts_now():
    return datetime.now().strftime("%Y-%m-%d %H:%M:%S")


def _notify_server_refresh(web_player_mod):
    try:
        headers = {}
        if web_player_mod.API_TOKEN:
            headers["X-Media-Token"] = web_player_mod.API_TOKEN
        req = urllib.request.Request(
            f"http://127.0.0.1:{web_player_mod.PORT}/api/videos?refresh=1",
            headers=headers,
        )
        with urllib.request.urlopen(req, timeout=3):
            pass
    except Exception:
        pass


def main():
    parser = argparse.ArgumentParser(
        description="Auto-cleanup watched NasStream videos older than N days in writable libraries."
    )
    parser.add_argument(
        "--config",
        default="",
        help="Path to config.yaml (overrides NASSTREAM_CONFIG).",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Preview eligible cleanup candidates without deleting any files.",
    )
    parser.add_argument(
        "--execute",
        action="store_true",
        help="Actually delete eligible files (requires auto_cleanup.enabled: true unless --force is passed).",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="Allow execution even when auto_cleanup.enabled is false in config.yaml.",
    )
    parser.add_argument(
        "--days",
        type=float,
        default=None,
        help="Retention days since last watch for unprotected videos (defaults to config.yaml auto_cleanup.days).",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        dest="as_json",
        help="Output JSON result only.",
    )
    args = parser.parse_args()

    if args.config:
        os.environ["NASSTREAM_CONFIG"] = os.path.abspath(os.path.expanduser(args.config))

    import web_player

    eff_days = float(web_player.CLEANUP_DAYS_DEFAULT if args.days is None else args.days)
    if eff_days < 1:
        print(f"[{_ts_now()}] ERROR: --days must be >= 1 (got {eff_days})", file=sys.stderr)
        return 2

    if args.dry_run:
        eff_dry_run = True
    elif args.execute:
        eff_dry_run = False
    else:
        eff_dry_run = bool(web_player.CLEANUP_DRY_RUN_DEFAULT)

    if not eff_dry_run and not web_player.CLEANUP_ENABLED and not args.force:
        msg = (
            "Auto-cleanup is disabled in config.yaml (auto_cleanup.enabled: false). "
            "Use --dry-run to preview, or enable it in config.yaml."
        )
        if args.as_json:
            print(json.dumps({"ok": False, "skipped": True, "reason": msg}, ensure_ascii=False, indent=2))
        else:
            print(f"[{_ts_now()}] [SKIPPED] {msg}")
        return 0

    res = web_player.run_auto_cleanup(days=eff_days, dry_run=eff_dry_run, from_cli=True)

    if not eff_dry_run and res.get("deleted"):
        _notify_server_refresh(web_player)

    if args.as_json:
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0

    mode_lbl = "DRY-RUN" if eff_dry_run else "RUN"
    cands = res.get("candidates") or []
    deleted = res.get("deleted") or []
    if eff_dry_run:
        est_mb = res.get("estimated_freed_mb", 0.0)
        print(
            f"[{_ts_now()}] [{mode_lbl}] days={res['days']} candidates={len(cands)} estimated_freed_mb={est_mb}"
        )
        for c in cands:
            print(
                f"  - CANDIDATE [{c.get('source')}] {c.get('rel')} | {c.get('size_mb')} MB | "
                f"watched {c.get('days_since_watched')}d ago | exists={c.get('file_exists')}"
            )
    else:
        print(
            f"[{_ts_now()}] [{mode_lbl}] days={res['days']} candidates={len(cands)} "
            f"deleted={len(deleted)} freed_mb={res.get('freed_mb', 0.0)}"
        )
        for d in deleted:
            if d.get("error"):
                print(f"  - ERROR {d.get('rel')}: {d.get('error')}")
            else:
                mb = round((d.get("freed_bytes") or 0) / (1024 * 1024), 2)
                print(
                    f"  - DELETED [{d.get('source')}] {d.get('rel')} | freed={mb} MB | {d.get('detail')}"
                )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
