#!/usr/bin/env python3
"""
Upstream Change Detector for Japanese Lexicons (Option A Weekly Release Gate).

Checks GitHub Atom commit feeds for Mozc OSS / mozcdic-ut upstream repositories
against the latest published prebuilt channel metadata:
  - Channel `jp`: `lexicon-jp-latest/jp-lexicon-metadata.json`
  - Channel `jawiki`: `lexicon-jawiki-latest/jawiki-lexicon-metadata.json`

Enforces strict channel isolation between permissive dictionaries (`jp`) and
Wikipedia CC BY-SA (`jawiki`). Safe to run without modifying any files or releases.
"""

import argparse
from datetime import datetime
import json
import os
import sys
from typing import Dict, List, Optional, Sequence, Tuple
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

from calibrate_mozc_dict_with_llm import (  # noqa: E402
    DICTIONARY_SPECS,
    LicenseIsolationError,
    get_dictionary_spec,
)
from package_jp_lexicon_release import (  # noqa: E402
    JAWIKI_ALLOWED_DICTS,
    JP_ALLOWED_DICTS,
)

DEFAULT_DICTS = (
    "mozc_general",
    "sudachidict",
    "place_names",
    "personal_names",
    "emoji_symbols",
    "jawiki",
)

UPSTREAM_ATOM_ENDPOINTS: Dict[str, str] = {
    "mozc_general": "https://github.com/google/mozc/commits/master/src/data/dictionary_oss.atom",
    "sudachidict": "https://github.com/utuhiro78/mozcdic-ut-sudachidict/commits/main.atom",
    "place_names": "https://github.com/utuhiro78/mozcdic-ut-place-names/commits/main.atom",
    "personal_names": "https://github.com/utuhiro78/mozcdic-ut-personal-names/commits/main.atom",
    "emoji_symbols": "https://github.com/google/mozc/commits/master/src/data/emoji.atom",
    "jawiki": "https://github.com/utuhiro78/mozcdic-ut-jawiki/commits/main.atom",
}

ATOM_NS = "{http://www.w3.org/2005/Atom}"


def parse_iso8601_to_ms(iso_str: str) -> int:
    text = (iso_str or "").strip()
    if not text:
        return 0
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    try:
        dt = datetime.fromisoformat(text)
    except ValueError:
        return 0
    ms = int(round(dt.timestamp() * 1000.0))
    return ms if ms > 0 else 0


def _find_child_text(elem: ET.Element, tag: str) -> str:
    for candidate in (f"{ATOM_NS}{tag}", tag):
        child = elem.find(candidate)
        if child is not None and child.text:
            return child.text.strip()
    return ""


def parse_atom_latest_entry(xml_text: str) -> dict:
    """Extracts latest commit timestamp, id, and title from a GitHub Atom feed."""
    if not xml_text or not xml_text.strip():
        raise ValueError("Empty Atom feed response")
    root = ET.fromstring(xml_text)

    entry = root.find(f"{ATOM_NS}entry")
    if entry is None:
        entry = root.find("entry")

    updated_iso = ""
    commit_id = ""
    title = ""
    if entry is not None:
        updated_iso = _find_child_text(entry, "updated")
        commit_id = _find_child_text(entry, "id")
        if "/" in commit_id:
            commit_id = commit_id.rsplit("/", 1)[-1]
        title = _find_child_text(entry, "title")

    if not updated_iso:
        updated_iso = _find_child_text(root, "updated")

    updated_ms = parse_iso8601_to_ms(updated_iso)
    if updated_ms <= 0:
        raise ValueError(f"Could not parse valid Atom <updated> timestamp (got {updated_iso!r})")

    return {
        "updatedAtMs": updated_ms,
        "updatedAtIso": updated_iso,
        "commitId": commit_id,
        "title": title,
    }


def fetch_https_text(url: str, accept: str, timeout: int = 15, max_bytes: int = 1048576) -> Tuple[int, Optional[str]]:
    if not (url or "").startswith("https://"):
        raise ValueError(f"Refusing non-HTTPS URL: {url!r}")
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "JotInput-JpLexiconChecker/1.0",
            "Accept": accept,
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read(max_bytes + 1)
            if len(raw) > max_bytes:
                raw = raw[:max_bytes]
            return int(resp.status), raw.decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return 404, None
        raise RuntimeError(f"HTTP {exc.code} fetching {url}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"Network error fetching {url}: {exc.reason}") from exc


def fetch_upstream_atom_info(
    dicts: Sequence[str],
    timeout: int = 15,
) -> Tuple[Dict[str, dict], Dict[str, str]]:
    info: Dict[str, dict] = {}
    errors: Dict[str, str] = {}
    for source_id in dicts:
        get_dictionary_spec(source_id)
        atom_url = UPSTREAM_ATOM_ENDPOINTS.get(source_id)
        if not atom_url:
            errors[source_id] = f"Missing Atom endpoint for {source_id!r}"
            continue
        try:
            code, body = fetch_https_text(
                atom_url,
                accept="application/atom+xml, application/xml, text/xml",
                timeout=timeout,
            )
            if code != 200 or not body:
                errors[source_id] = f"HTTP {code} from {atom_url}"
                continue
            parsed = parse_atom_latest_entry(body)
            parsed["atomUrl"] = atom_url
            info[source_id] = parsed
        except Exception as exc:
            errors[source_id] = str(exc)
    return info, errors


def fetch_published_channel_metadata(
    channel: str,
    repo: str = "kenichikurihara/jotinput",
    timeout: int = 15,
) -> Tuple[Optional[dict], Optional[str]]:
    if channel not in ("jp", "jawiki"):
        raise ValueError(f"Unsupported channel {channel!r}")
    meta_filename = "jawiki-lexicon-metadata.json" if channel == "jawiki" else "jp-lexicon-metadata.json"
    url = f"https://github.com/{repo}/releases/download/lexicon-{channel}-latest/{meta_filename}"
    try:
        code, body = fetch_https_text(url, accept="application/json", timeout=timeout)
        if code == 404 or not body:
            return None, None
        data = json.loads(body)
        if not isinstance(data, dict):
            return None, f"Invalid metadata JSON root type at {url}"
        return data, None
    except Exception as exc:
        return None, str(exc)


def _published_ms_for_source(source_id: str, metadata: Optional[dict]) -> Tuple[int, str]:
    if metadata is None:
        return 0, "not_yet_published"
    published_ms = int(metadata.get("publishedAtMs") or 0)
    if published_ms <= 0:
        return 0, "not_yet_published"
    assets = metadata.get("assets")
    if isinstance(assets, dict) and source_id not in assets:
        return 0, "missing_from_release_assets"
    return published_ms, ""


def evaluate_upstream_changes(
    dicts: Sequence[str],
    upstream_info: Dict[str, dict],
    jp_metadata: Optional[dict],
    jawiki_metadata: Optional[dict],
    cascade_anchor: bool = True,
    fetch_errors: Optional[Dict[str, str]] = None,
) -> dict:
    """
    Compares upstream commit timestamps against channel-isolated prebuilt metadata.
    Never mixes `jp` and `jawiki` release lists.
    """
    ordered_dicts: List[str] = []
    seen = set()
    for d in dicts:
        if d not in seen:
            get_dictionary_spec(d)
            ordered_dicts.append(d)
            seen.add(d)

    errors = dict(fetch_errors or {})
    per_dict: Dict[str, dict] = {}
    anchor_changed = False

    for source_id in ordered_dicts:
        spec = get_dictionary_spec(source_id)
        channel = spec.release_channel
        if spec.share_alike and channel != "jawiki":
            raise LicenseIsolationError(
                f"ShareAlike source {source_id!r} must use 'jawiki' channel, got {channel!r}"
            )
        if not spec.share_alike and source_id not in JP_ALLOWED_DICTS:
            raise LicenseIsolationError(f"Unexpected non-ShareAlike dict {source_id!r}")
        if spec.share_alike and source_id not in JAWIKI_ALLOWED_DICTS:
            raise LicenseIsolationError(f"Unexpected ShareAlike dict {source_id!r}")

        channel_meta = jawiki_metadata if channel == "jawiki" else jp_metadata
        published_ms, meta_missing_reason = _published_ms_for_source(source_id, channel_meta)
        up = upstream_info.get(source_id) or {}
        upstream_ms = int(up.get("updatedAtMs") or 0)
        err = errors.get(source_id)

        if upstream_ms <= 0 and err:
            changed = False
            reason = f"upstream_check_error: {err}"
        elif published_ms <= 0:
            changed = True
            reason = meta_missing_reason or "not_yet_published"
        elif upstream_ms > published_ms:
            changed = True
            reason = "upstream_newer"
        else:
            changed = False
            reason = "up_to_date"

        if source_id == "mozc_general" and changed:
            anchor_changed = True

        per_dict[source_id] = {
            "channel": channel,
            "shareAlike": bool(spec.share_alike),
            "calibrateByDefault": bool(spec.calibrate_by_default),
            "upstreamUpdatedAtMs": upstream_ms,
            "upstreamUpdatedAtIso": str(up.get("updatedAtIso") or ""),
            "upstreamCommitId": str(up.get("commitId") or ""),
            "upstreamTitle": str(up.get("title") or ""),
            "publishedAtMs": published_ms,
            "changed": changed,
            "reason": reason,
        }

    # If the Mozc OSS calibration anchor changed, recalibrate dependent dictionaries
    # while keeping JP and Wikipedia release build targets strictly isolated.
    if cascade_anchor and anchor_changed:
        for source_id in ordered_dicts:
            entry = per_dict[source_id]
            if not entry["changed"] and entry["calibrateByDefault"]:
                entry["changed"] = True
                entry["reason"] = "anchor_mozc_general_updated"

    jp_requested = [d for d in ordered_dicts if d in JP_ALLOWED_DICTS]
    jawiki_requested = [d for d in ordered_dicts if d in JAWIKI_ALLOWED_DICTS]

    jp_changed = [d for d in jp_requested if per_dict[d]["changed"]]
    jawiki_changed = [d for d in jawiki_requested if per_dict[d]["changed"]]

    jp_needs_release = bool(jp_changed)
    jawiki_needs_release = bool(jawiki_changed)

    # Preserve all requested JP dictionaries inside lexicon-jp-latest whenever JP releases
    jp_build_dicts = list(jp_requested) if jp_needs_release else []
    jawiki_build_dicts = ["jawiki"] if jawiki_needs_release else []

    changed_dicts = [d for d in ordered_dicts if per_dict[d]["changed"]]
    return {
        "schemaVersion": 1,
        "hasChanges": bool(changed_dicts),
        "anchorUpdated": anchor_changed,
        "cascadeAnchor": bool(cascade_anchor),
        "changedDicts": changed_dicts,
        "jpNeedsRelease": jp_needs_release,
        "jpChangedDicts": jp_changed,
        "jpBuildDicts": jp_build_dicts,
        "jawikiNeedsRelease": jawiki_needs_release,
        "jawikiChangedDicts": jawiki_changed,
        "jawikiBuildDicts": jawiki_build_dicts,
        "errors": errors,
        "dictionaries": per_dict,
    }


def compare_jp_channel_release_content(
    channel: str,
    local_metadata: dict,
    published_metadata: Optional[dict],
) -> dict:
    """
    Compares content hashes of a packaged JP (`jp` or `jawiki`) release metadata
    manifest against the currently published `lexicon-<channel>-latest` manifest,
    ignoring volatile fields (publishedAtMs, gitSha, runId, tag, snapshotTag,
    version, downloadUrl, licenseUrl).
    """
    if channel not in ("jp", "jawiki"):
        raise ValueError(f"Unsupported channel {channel!r}; expected 'jp' or 'jawiki'")

    local_channel = local_metadata.get("channel")
    if local_channel is not None and str(local_channel) != channel:
        raise ValueError(
            f"Metadata channel mismatch: expected {channel!r}, got {local_channel!r}"
        )

    local_assets = local_metadata.get("assets") if isinstance(local_metadata.get("assets"), dict) else {}
    if published_metadata is None:
        return {
            "channel": channel,
            "changed": True,
            "reason": "not_yet_published",
            "changedItems": sorted(local_assets.keys()),
            "publishedTag": "",
            "publishedAtMs": 0,
        }

    pub_assets = (
        published_metadata.get("assets") if isinstance(published_metadata.get("assets"), dict) else {}
    )
    local_caches = (
        local_metadata.get("scoreCaches") if isinstance(local_metadata.get("scoreCaches"), dict) else {}
    )
    pub_caches = (
        published_metadata.get("scoreCaches")
        if isinstance(published_metadata.get("scoreCaches"), dict)
        else {}
    )

    def _norm_sha(entry: dict, field: str) -> str:
        val = entry.get(field)
        return str(val).strip().lower() if val is not None else ""

    changed_items: List[str] = []

    if sorted(local_assets.keys()) != sorted(pub_assets.keys()):
        all_asset_keys = sorted(set(local_assets.keys()) | set(pub_assets.keys()))
        for key in all_asset_keys:
            if (key in local_assets) != (key in pub_assets):
                changed_items.append(f"asset:{key}")
    for key in sorted(set(local_assets.keys()) & set(pub_assets.keys())):
        la = local_assets[key] if isinstance(local_assets[key], dict) else {}
        pa = pub_assets[key] if isinstance(pub_assets[key], dict) else {}
        if (
            _norm_sha(la, "uncompressedSha256") != _norm_sha(pa, "uncompressedSha256")
            or _norm_sha(la, "sha256") != _norm_sha(pa, "sha256")
            or _norm_sha(la, "licenseSha256") != _norm_sha(pa, "licenseSha256")
        ):
            changed_items.append(f"asset:{key}")

    if sorted(local_caches.keys()) != sorted(pub_caches.keys()):
        all_cache_keys = sorted(set(local_caches.keys()) | set(pub_caches.keys()))
        for key in all_cache_keys:
            if (key in local_caches) != (key in pub_caches):
                changed_items.append(f"scoreCache:{key}")
    for key in sorted(set(local_caches.keys()) & set(pub_caches.keys())):
        lc = local_caches[key] if isinstance(local_caches[key], dict) else {}
        pc = pub_caches[key] if isinstance(pub_caches[key], dict) else {}
        if _norm_sha(lc, "sha256") != _norm_sha(pc, "sha256") or lc.get("surfaceCount") != pc.get(
            "surfaceCount"
        ):
            changed_items.append(f"scoreCache:{key}")

    if channel == "jp":
        local_cal = local_metadata.get("calibrationModelAsset")
        pub_cal = published_metadata.get("calibrationModelAsset")
        if (local_cal is not None) or (pub_cal is not None):
            lc_dict = local_cal if isinstance(local_cal, dict) else {}
            pc_dict = pub_cal if isinstance(pub_cal, dict) else {}
            if _norm_sha(lc_dict, "sha256") != _norm_sha(pc_dict, "sha256"):
                changed_items.append("calibrationModelAsset")

    return {
        "channel": channel,
        "changed": bool(changed_items),
        "reason": "content_changed" if changed_items else "up_to_date",
        "changedItems": changed_items,
        "publishedTag": str(published_metadata.get("snapshotTag") or published_metadata.get("tag") or ""),
        "publishedAtMs": int(published_metadata.get("publishedAtMs") or 0),
    }


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Detect upstream changes vs published channel-isolated JP lexicon releases."
    )
    parser.add_argument(
        "--dicts",
        default=",".join(DEFAULT_DICTS),
        help="Comma-separated dictionary source IDs to check",
    )
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY", "kenichikurihara/jotinput"),
        help="GitHub owner/repo hosting lexicon-jp-latest & lexicon-jawiki-latest",
    )
    parser.add_argument(
        "--no-cascade-anchor",
        action="store_true",
        help="Do not mark calibrated downstream dictionaries for rebuild when mozc_general changes",
    )
    parser.add_argument(
        "--compare-metadata",
        default=None,
        help="Path to a packaged jp-lexicon-metadata.json or jawiki-lexicon-metadata.json to compare against latest published release",
    )
    parser.add_argument(
        "--channel",
        choices=("jp", "jawiki"),
        default=None,
        help="Release channel ('jp' or 'jawiki'); required with --compare-metadata",
    )
    parser.add_argument("--timeout", type=int, default=15)
    parser.add_argument("--json", action="store_true", help="Output machine-readable JSON report")
    parser.add_argument(
        "--exit-code-on-change",
        action="store_true",
        help="Exit with code 10 if upstream changes or content diffs require a release rebuild, 0 otherwise",
    )
    parser.add_argument(
        "--fail-on-error",
        action="store_true",
        help="Exit non-zero if any Atom feed or release metadata check returns an error",
    )
    args = parser.parse_args()

    if args.compare_metadata:
        if not args.channel:
            parser.error("--channel is required when --compare-metadata is specified")
        with open(args.compare_metadata, "r", encoding="utf-8") as f:
            local_meta = json.load(f)
        if not isinstance(local_meta, dict):
            sys.stderr.write(f"ERROR: Invalid metadata JSON root type in {args.compare_metadata}\n")
            sys.exit(1)
        pub_meta, err = fetch_published_channel_metadata(
            args.channel, repo=args.repo, timeout=args.timeout
        )
        if err:
            result = {
                "channel": args.channel,
                "changed": True,
                "reason": "metadata_fetch_error",
                "changedItems": [],
                "publishedTag": "",
                "publishedAtMs": 0,
                "error": err,
            }
        else:
            result = compare_jp_channel_release_content(
                channel=args.channel,
                local_metadata=local_meta,
                published_metadata=pub_meta,
            )
        if args.json:
            print(json.dumps(result, indent=2, ensure_ascii=False))
        else:
            print(
                f"channel={result['channel']} changed={result['changed']} "
                f"reason={result['reason']} changedItems={result['changedItems']}"
            )
            if err:
                print(f"error={err}")
        if args.fail_on_error and err:
            sys.exit(1)
        if args.exit_code_on_change and result["changed"]:
            sys.exit(10)
        return

    dicts = [d.strip() for d in args.dicts.split(",") if d.strip()]
    if not dicts:
        sys.stderr.write("ERROR: --dicts must not be empty\n")
        sys.exit(1)

    for d in dicts:
        if d not in DICTIONARY_SPECS:
            sys.stderr.write(f"ERROR: Unknown dictionary {d!r}. Valid: {sorted(DICTIONARY_SPECS.keys())}\n")
            sys.exit(1)

    upstream_info, fetch_errors = fetch_upstream_atom_info(dicts, timeout=args.timeout)

    needs_jp = any(d in JP_ALLOWED_DICTS for d in dicts)
    needs_jawiki = "jawiki" in dicts

    jp_meta: Optional[dict] = None
    jawiki_meta: Optional[dict] = None
    if needs_jp:
        jp_meta, jp_err = fetch_published_channel_metadata("jp", repo=args.repo, timeout=args.timeout)
        if jp_err:
            fetch_errors["_metadata_jp"] = jp_err
    if needs_jawiki:
        jawiki_meta, wiki_err = fetch_published_channel_metadata("jawiki", repo=args.repo, timeout=args.timeout)
        if wiki_err:
            fetch_errors["_metadata_jawiki"] = wiki_err

    report = evaluate_upstream_changes(
        dicts=dicts,
        upstream_info=upstream_info,
        jp_metadata=jp_meta,
        jawiki_metadata=jawiki_meta,
        cascade_anchor=not args.no_cascade_anchor,
        fetch_errors=fetch_errors,
    )

    if args.json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        print(
            f"hasChanges={report['hasChanges']} "
            f"jpNeedsRelease={report['jpNeedsRelease']} "
            f"jawikiNeedsRelease={report['jawikiNeedsRelease']}"
        )
        for sid, d in report["dictionaries"].items():
            print(
                f"  - {sid} [{d['channel']}]: changed={d['changed']} "
                f"reason={d['reason']} upstream={d['upstreamUpdatedAtMs']} published={d['publishedAtMs']}"
            )
        if report["errors"]:
            print(f"errors={report['errors']}")

    if args.fail_on_error and report["errors"]:
        sys.exit(1)
    if args.exit_code_on_change and report["hasChanges"]:
        sys.exit(10)


if __name__ == "__main__":
    main()
