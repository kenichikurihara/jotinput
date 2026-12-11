#!/usr/bin/env python3
"""
Channel-Isolated Release Packager for LLM-Calibrated Japanese MYASRDIC v1 Dictionaries.

Strictly separates permissive dictionaries from Wikipedia CC BY-SA (`jawiki`):
  - Channel `jp`     -> `lexicon-jp-YYYY.MM` / `lexicon-jp-latest`
      Allowed: mozc_general, sudachidict, place_names, personal_names, emoji_symbols
      Metadata: jp-lexicon-metadata.json
  - Channel `jawiki` -> `lexicon-jawiki-YYYY.MM` / `lexicon-jawiki-latest`
      Allowed: jawiki ONLY (requires LICENSE_dict_jawiki.txt with CC BY-SA & Wikipedia attribution)
      Metadata: jawiki-lexicon-metadata.json
"""

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import time
from typing import Dict, List, Optional, Sequence

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

from calibrate_mozc_dict_with_llm import (  # noqa: E402
    DEFAULT_MODEL_ID,
    DICTIONARY_SPECS,
    HEADER_SIZE,
    MAGIC_1,
    MAGIC_2,
    READING_ENTRY_SIZE,
    TOKEN_ENTRY_SIZE,
    VERSION,
    LicenseIsolationError,
    assert_calibration_anchor_safe,
    infer_scoring_method_from_model_id,
    load_score_cache_with_meta,
)

REPO_ROOT = os.path.dirname(TOOLS_DIR)

JP_ALLOWED_DICTS = frozenset(
    {"mozc_general", "sudachidict", "place_names", "personal_names", "emoji_symbols"}
)
JAWIKI_ALLOWED_DICTS = frozenset({"jawiki"})

JP_SNAPSHOT_REGEX = re.compile(r"^lexicon-jp-[0-9]{4}\.[0-9]{2}(-[a-z0-9._-]+)?$")
JAWIKI_SNAPSHOT_REGEX = re.compile(r"^lexicon-jawiki-[0-9]{4}\.[0-9]{2}(-[a-z0-9._-]+)?$")


def validate_channel(channel: str) -> str:
    ch = (channel or "").strip()
    if ch not in ("jp", "jawiki"):
        raise ValueError(f"Unsupported channel {channel!r}; expected 'jp' or 'jawiki'.")
    return ch


def validate_channel_snapshot_tag(channel: str, tag: str) -> str:
    ch = validate_channel(channel)
    value = (tag or "").strip()
    regex = JP_SNAPSHOT_REGEX if ch == "jp" else JAWIKI_SNAPSHOT_REGEX
    if ".." in value or not regex.fullmatch(value):
        raise ValueError(
            f"Invalid {ch} snapshot tag {tag!r}: expected 'lexicon-{ch}-YYYY.MM'"
        )
    return value


def validate_channel_release_tag(channel: str, tag: str) -> str:
    ch = validate_channel(channel)
    value = (tag or "").strip()
    rolling = f"lexicon-{ch}-latest"
    if value == rolling:
        return value
    return validate_channel_snapshot_tag(ch, value)


def extract_channel_version(channel: str, snapshot_tag: str) -> str:
    validated = validate_channel_snapshot_tag(channel, snapshot_tag)
    prefix = f"lexicon-{channel}-"
    return validated[len(prefix) :]


def _resolve_git_sha(explicit_sha: Optional[str]) -> str:
    candidate = (explicit_sha or "").strip()
    if candidate:
        return candidate
    try:
        res = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=True,
        )
        return res.stdout.strip()
    except Exception:
        return ""


def _sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def inspect_gzipped_myasrdic_v1(gz_path: str) -> dict:
    """
    Streams & decompresses `dict_<id>.bin.gz`, verifies the 64-byte MYASRDIC v1
    header and section bounds, and computes the uncompressed size & SHA-256.
    """
    if not os.path.isfile(gz_path):
        raise FileNotFoundError(f"Missing gzipped dictionary binary: {gz_path}")

    h_uncomp = hashlib.sha256()
    header_buf = bytearray()
    uncomp_size = 0

    with gzip.open(gz_path, "rb") as gz:
        while True:
            chunk = gz.read(65536)
            if not chunk:
                break
            if len(header_buf) < HEADER_SIZE:
                need = HEADER_SIZE - len(header_buf)
                header_buf.extend(chunk[:need])
            h_uncomp.update(chunk)
            uncomp_size += len(chunk)

    if len(header_buf) < HEADER_SIZE or uncomp_size < HEADER_SIZE or uncomp_size > 0x7FFFFFFF:
        raise ValueError(f"Invalid uncompressed MYASRDIC size ({uncomp_size} bytes) in {gz_path}")

    magic1, magic2, version, _flags, num_readings, num_tokens, r_off, t_off, s_off, s_bytes = (
        struct.unpack_from("<IIHHIIIIII", header_buf, 0)
    )
    if magic1 != MAGIC_1 or magic2 != MAGIC_2 or version != VERSION:
        raise ValueError(
            f"Invalid MYASRDIC v1 header in {gz_path}: magic=({hex(magic1)}, {hex(magic2)}), ver={version}"
        )
    if (
        num_readings <= 0
        or num_tokens <= 0
        or s_bytes < 0
        or r_off < HEADER_SIZE
        or t_off < HEADER_SIZE
        or s_off < HEADER_SIZE
        or r_off + num_readings * READING_ENTRY_SIZE > uncomp_size
        or t_off + num_tokens * TOKEN_ENTRY_SIZE > uncomp_size
        or s_off + s_bytes > uncomp_size
    ):
        raise ValueError(f"Out-of-bounds MYASRDIC v1 header tables in {gz_path}")

    return {
        "numReadings": num_readings,
        "numTokens": num_tokens,
        "uncompressedSizeBytes": uncomp_size,
        "uncompressedSha256": h_uncomp.hexdigest(),
    }


def _assert_channel_dict_isolation(channel: str, dicts: Sequence[str], input_dir: str) -> List[str]:
    ch = validate_channel(channel)
    if not dicts:
        raise ValueError(f"No dictionary IDs specified for channel {ch!r}.")

    unique_dicts: List[str] = []
    seen = set()
    for d in dicts:
        d_clean = d.strip()
        if not d_clean:
            continue
        if d_clean not in DICTIONARY_SPECS:
            raise ValueError(f"Unknown dictionary id {d_clean!r}")
        if d_clean not in seen:
            seen.add(d_clean)
            unique_dicts.append(d_clean)

    if ch == "jp":
        for d in unique_dicts:
            spec = DICTIONARY_SPECS[d]
            if spec.share_alike or d not in JP_ALLOWED_DICTS:
                raise LicenseIsolationError(
                    f"Refusing ShareAlike / non-permissive dictionary {d!r} inside permissive 'jp' channel."
                )
        if os.path.isdir(input_dir):
            for fname in os.listdir(input_dir):
                if "jawiki" in fname.lower():
                    raise LicenseIsolationError(
                        f"Found jawiki file {fname!r} inside 'jp' input directory {input_dir!r}; "
                        "CC BY-SA assets must stay strictly isolated."
                    )
    else:
        for d in unique_dicts:
            if d not in JAWIKI_ALLOWED_DICTS:
                raise LicenseIsolationError(
                    f"Refusing non-jawiki dictionary {d!r} inside isolated 'jawiki' CC BY-SA channel."
                )
        if os.path.isdir(input_dir):
            for fname in os.listdir(input_dir):
                low = fname.lower()
                if (
                    ((low.startswith("dict_") or low.startswith("scores_")) and "jawiki" not in low)
                    or low == "calibration_model.json"
                ):
                    raise LicenseIsolationError(
                        f"Found non-jawiki asset {fname!r} inside 'jawiki' input directory {input_dir!r}."
                    )

    return unique_dicts


def _format_size(num_bytes: int) -> str:
    if num_bytes < 1024:
        return f"{num_bytes} B"
    if num_bytes < 1024 * 1024:
        return f"{num_bytes / 1024.0:.1f} KB"
    return f"{num_bytes / (1024.0 * 1024.0):.2f} MB"


def _build_release_notes(
    channel: str,
    tag: str,
    snapshot_tag: str,
    git_sha: str,
    run_id: int,
    cal_model_id: str,
    assets: Dict[str, dict],
    score_caches: Optional[Dict[str, dict]] = None,
    calibration_model_asset: Optional[dict] = None,
) -> str:
    short_sha = git_sha[:7] if git_sha else "unknown"
    is_jawiki = (channel == "jawiki")
    title_label = "Wikipedia CC BY-SA (`jawiki`)" if is_jawiki else "Japanese Permissive Lexicons"
    metadata_name = "jawiki-lexicon-metadata.json" if is_jawiki else "jp-lexicon-metadata.json"

    lines = [
        f"## JotInput {title_label} (`{tag}`)",
        "",
        (
            f"Prebuilt `MYASRDIC v1` memory-mapped Japanese dictionary bundle "
            f"(snapshot `{snapshot_tag}`, Run `#{run_id}`, commit `{git_sha or short_sha}`, "
            f"calibration model `{cal_model_id}` anchored exclusively to Mozc OSS)."
        ),
        "",
        (
            "> **Note**: Published as a dedicated prerelease (`--prerelease --latest=false`) "
            "so GitHub `/releases/latest` remains pinned exclusively to official Android APK releases."
        ),
        "",
    ]
    if is_jawiki:
        lines.extend(
            [
                "> **CC BY-SA 3.0 / 4.0 License Notice**: `dict_jawiki.bin.gz` is derived from "
                "Japanese Wikipedia (`https://ja.wikipedia.org/`) via `utuhiro78/mozcdic-ut-jawiki` "
                "and is distributed strictly in isolation on this channel under "
                "**Creative Commons Attribution-ShareAlike 3.0 / 4.0**. See `LICENSE_dict_jawiki.txt`.",
                "",
            ]
        )

    lines.extend(
        [
            "### Packaged Dictionary Assets",
            "",
            "| Dictionary | Archive | Tokens | Readings | Compressed Size | License |",
            "|---|---|---:|---:|---:|---|",
        ]
    )
    for source_id, info in assets.items():
        lines.append(
            f"| `{source_id}` | `{info['name']}` | {info['numTokens']:,} | "
            f"{info['numReadings']:,} | {_format_size(info['sizeBytes'])} | `{info['licenseSpdx']}` |"
        )
    if score_caches or calibration_model_asset:
        lines.extend(["", "### Differential LLM Score Caches", ""])
        if calibration_model_asset:
            lines.append(
                f"- `calibration_model.json` ({_format_size(calibration_model_asset['sizeBytes'])}, "
                f"anchor `{calibration_model_asset['anchorSourceId']}`)"
            )
        for source_id, info in (score_caches or {}).items():
            lines.append(
                f"- `{info['name']}`: {info['surfaceCount']:,} cached surfaces "
                f"({_format_size(info['sizeBytes'])}, method `{info['scoringMethod']}`)"
            )
    lines.extend(
        [
            "",
            f"- `{metadata_name}`: Machine-readable manifest with SHA-256 digests",
            "- `SHA256SUMS.txt`: Checksum verification file",
            "",
        ]
    )
    return "\n".join(lines)


def package_jp_release(
    channel: str,
    tag: str,
    snapshot_tag: str,
    input_dir: str,
    out_dir: str,
    dicts: Sequence[str],
    repo: str = "kenichikurihara/jotinput",
    git_sha: Optional[str] = None,
    run_id: int = 0,
    calibration_model_id: str = DEFAULT_MODEL_ID,
    published_at_ms: Optional[int] = None,
) -> dict:
    ch = validate_channel(channel)
    validated_tag = validate_channel_release_tag(ch, tag)
    validated_snapshot = validate_channel_snapshot_tag(ch, snapshot_tag)
    version = extract_channel_version(ch, validated_snapshot)
    ordered_dicts = _assert_channel_dict_isolation(ch, dicts, input_dir)

    resolved_sha = _resolve_git_sha(git_sha)
    resolved_repo = (repo or "kenichikurihara/jotinput").strip()
    if "/" not in resolved_repo:
        raise ValueError(f"Invalid GitHub repository slug {repo!r}: expected 'owner/repo'")

    os.makedirs(out_dir, exist_ok=True)
    base_url = f"https://github.com/{resolved_repo}/releases/download/{validated_tag}"

    assets: Dict[str, dict] = {}
    score_caches: Dict[str, dict] = {}
    checksum_files: List[str] = []

    for source_id in ordered_dicts:
        spec = DICTIONARY_SPECS[source_id]
        gz_name = f"dict_{source_id}.bin.gz"
        lic_name = f"LICENSE_dict_{source_id}.txt"

        src_gz = os.path.join(input_dir, gz_name)
        src_lic = os.path.join(input_dir, lic_name)
        if not os.path.isfile(src_gz):
            raise FileNotFoundError(f"Missing packaged dictionary binary {src_gz}")
        if not os.path.isfile(src_lic):
            if ch == "jawiki":
                raise LicenseIsolationError(
                    f"Missing required CC BY-SA license file: {src_lic}"
                )
            raise FileNotFoundError(f"Missing license file {src_lic}")

        with open(src_lic, "r", encoding="utf-8") as f_lic:
            lic_text = f_lic.read()
        if source_id == "jawiki":
            if "CC BY-SA" not in lic_text or "Wikipedia" not in lic_text:
                raise LicenseIsolationError(
                    f"{src_lic} must explicitly contain 'CC BY-SA' and 'Wikipedia' attribution."
                )

        bin_info = inspect_gzipped_myasrdic_v1(src_gz)

        dst_gz = os.path.join(out_dir, gz_name)
        dst_lic = os.path.join(out_dir, lic_name)
        if os.path.abspath(src_gz) != os.path.abspath(dst_gz):
            shutil.copyfile(src_gz, dst_gz)
        if os.path.abspath(src_lic) != os.path.abspath(dst_lic):
            shutil.copyfile(src_lic, dst_lic)

        gz_sha = _sha256_file(dst_gz)
        lic_sha = _sha256_file(dst_lic)
        checksum_files.extend([gz_name, lic_name])

        assets[source_id] = {
            "name": gz_name,
            "downloadUrl": f"{base_url}/{gz_name}",
            "sizeBytes": os.path.getsize(dst_gz),
            "sha256": gz_sha,
            "uncompressedSizeBytes": bin_info["uncompressedSizeBytes"],
            "uncompressedSha256": bin_info["uncompressedSha256"],
            "numReadings": bin_info["numReadings"],
            "numTokens": bin_info["numTokens"],
            "licenseFile": lic_name,
            "licenseUrl": f"{base_url}/{lic_name}",
            "licenseSha256": lic_sha,
            "licenseSpdx": spec.license_spdx,
            "shareAlike": spec.share_alike,
        }

        if source_id != "emoji_symbols":
            scores_gz_name = f"scores_{source_id}.tsv.gz"
            src_scores_gz = os.path.join(input_dir, scores_gz_name)
            if os.path.isfile(src_scores_gz):
                dst_scores_gz = os.path.join(out_dir, scores_gz_name)
                if os.path.abspath(src_scores_gz) != os.path.abspath(dst_scores_gz):
                    shutil.copyfile(src_scores_gz, dst_scores_gz)
                scores_map, score_meta = load_score_cache_with_meta(dst_scores_gz)
                score_sha = _sha256_file(dst_scores_gz)
                checksum_files.append(scores_gz_name)
                score_model_id = str(score_meta.get("model_id") or calibration_model_id)
                scoring_method = str(
                    score_meta.get("scoring_method")
                    or infer_scoring_method_from_model_id(score_model_id)
                )
                score_caches[source_id] = {
                    "name": scores_gz_name,
                    "downloadUrl": f"{base_url}/{scores_gz_name}",
                    "sizeBytes": os.path.getsize(dst_scores_gz),
                    "sha256": score_sha,
                    "surfaceCount": len(scores_map),
                    "scoringMethod": scoring_method,
                    "modelId": score_model_id,
                    "shareAlike": spec.share_alike,
                }

    # Include calibration_model.json cleanly ONLY on permissive jp channel
    cal_src = os.path.join(input_dir, "calibration_model.json")
    effective_cal_model_id = calibration_model_id
    calibration_model_asset: Optional[dict] = None
    if ch == "jp" and os.path.isfile(cal_src):
        with open(cal_src, "r", encoding="utf-8") as f_cal:
            cal_json = json.load(f_cal)
            anchor_id = str(cal_json.get("anchorSourceId") or "")
            assert_calibration_anchor_safe(anchor_id)
            effective_cal_model_id = str(cal_json.get("modelId") or effective_cal_model_id)
        dst_cal = os.path.join(out_dir, "calibration_model.json")
        if os.path.abspath(cal_src) != os.path.abspath(dst_cal):
            shutil.copyfile(cal_src, dst_cal)
        checksum_files.append("calibration_model.json")
        calibration_model_asset = {
            "name": "calibration_model.json",
            "downloadUrl": f"{base_url}/calibration_model.json",
            "sizeBytes": os.path.getsize(dst_cal),
            "sha256": _sha256_file(dst_cal),
            "modelId": effective_cal_model_id,
            "anchorSourceId": anchor_id,
        }
    elif ch == "jawiki" and effective_cal_model_id == DEFAULT_MODEL_ID and "jawiki" in score_caches:
        wiki_model = str(score_caches["jawiki"].get("modelId") or "").strip()
        if wiki_model:
            effective_cal_model_id = wiki_model

    sha_map = {}
    for fname in checksum_files:
        sha_map[fname] = _sha256_file(os.path.join(out_dir, fname))

    sums_path = os.path.join(out_dir, "SHA256SUMS.txt")
    with open(sums_path, "w", encoding="utf-8") as f_sums:
        for fname in sorted(checksum_files):
            f_sums.write(f"{sha_map[fname]}  {fname}\n")

    ts_ms = int(published_at_ms if published_at_ms is not None else time.time() * 1000)
    metadata_filename = "jawiki-lexicon-metadata.json" if ch == "jawiki" else "jp-lexicon-metadata.json"
    metadata: Dict[str, object] = {
        "schemaVersion": 1,
        "channel": ch,
        "tag": validated_tag,
        "snapshotTag": validated_snapshot,
        "version": version,
        "shareAlike": (ch == "jawiki"),
        "publishedAtMs": ts_ms,
        "gitSha": resolved_sha,
        "runId": int(run_id),
        "calibrationModel": effective_cal_model_id,
        "calibrationAnchor": "mozc_general",
        "assets": assets,
        "scoreCaches": score_caches,
    }
    if calibration_model_asset is not None:
        metadata["calibrationModelAsset"] = calibration_model_asset

    metadata_path = os.path.join(out_dir, metadata_filename)
    with open(metadata_path, "w", encoding="utf-8") as f_meta:
        json.dump(metadata, f_meta, indent=2, ensure_ascii=False)
        f_meta.write("\n")

    notes_path = os.path.join(out_dir, "RELEASE_NOTES.md")
    with open(notes_path, "w", encoding="utf-8") as f_notes:
        f_notes.write(
            _build_release_notes(
                channel=ch,
                tag=validated_tag,
                snapshot_tag=validated_snapshot,
                git_sha=resolved_sha,
                run_id=int(run_id),
                cal_model_id=effective_cal_model_id,
                assets=assets,
                score_caches=score_caches,
                calibration_model_asset=calibration_model_asset,
            )
        )

    return metadata


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Package channel-isolated Japanese MYASRDIC v1 lexicon bundles"
    )
    parser.add_argument("--channel", required=True, choices=("jp", "jawiki"))
    parser.add_argument("--tag", required=True)
    parser.add_argument("--snapshot-tag", required=True)
    parser.add_argument("--input-dir", required=True)
    parser.add_argument("--out-dir", required=True)
    parser.add_argument(
        "--dicts",
        required=True,
        help="Comma-separated dictionary source IDs belonging strictly to --channel",
    )
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY", "kenichikurihara/jotinput"),
    )
    parser.add_argument("--git-sha", default=os.environ.get("GITHUB_SHA", ""))
    parser.add_argument("--run-id", type=int, default=int(os.environ.get("GITHUB_RUN_ID", "0") or "0"))
    parser.add_argument("--calibration-model-id", default=DEFAULT_MODEL_ID)
    parser.add_argument("--published-at-ms", type=int, default=None)
    args = parser.parse_args()

    dicts = [d.strip() for d in args.dicts.split(",") if d.strip()]
    try:
        meta = package_jp_release(
            channel=args.channel,
            tag=args.tag,
            snapshot_tag=args.snapshot_tag,
            input_dir=args.input_dir,
            out_dir=args.out_dir,
            dicts=dicts,
            repo=args.repo,
            git_sha=args.git_sha,
            run_id=args.run_id,
            calibration_model_id=args.calibration_model_id,
            published_at_ms=args.published_at_ms,
        )
    except LicenseIsolationError as exc:
        sys.stderr.write(f"LICENSE ISOLATION VIOLATION: {exc}\n")
        sys.exit(2)
    except Exception as exc:
        sys.stderr.write(f"ERROR: Failed to package {args.channel} lexicon release: {exc}\n")
        sys.exit(1)

    print(
        f"Packaged {meta['channel']} lexicon release '{meta['tag']}' "
        f"(snapshot={meta['snapshotTag']}, dicts={sorted(meta['assets'].keys())}, "
        f"scoreCaches={sorted(meta['scoreCaches'].keys())}) -> {args.out_dir}"
    )


if __name__ == "__main__":
    main()
