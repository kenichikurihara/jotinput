#!/usr/bin/env python3
"""
Mozc-Compatible LLM Cost Exporter (`export`, `validate`, `apply-overlay`).

Exports JotInput's Mozc-anchored Qwen3.5-2B calibrated unigram weights into
formats natively consumable by `google/mozc` and `utuhiro78/merge-ut-dictionaries`:
  - F1: `mozcdic-llmcost-<id>.txt.bz2` (5-col Mozc system dictionary TSV + `.meta.json`)
  - F2: `mozc-llmcost-overlay-<id>.tsv.gz` (9-col surface + mergeut-normalized cost overlay)
  - F3: `scores_<id>.tsv.gz` + `calibration_model.json` (`jp` only) + `SCHEMA.md`

Enforces strict CC BY-SA (`jawiki`) channel isolation, fail-closed validation (V1-V8),
deterministic packaging, and pure Python 3.12 standard library portability.
"""

import argparse
import bz2
import gc
import gzip
import hashlib
import json
import math
import os
import re
import shutil
import struct
import sys
import tempfile
import urllib.error
import urllib.request
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Tuple

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

from calibrate_mozc_dict_with_llm import (  # noqa: E402
    DEFAULT_CONTEXT_PREFIX,
    DEFAULT_MODEL_ID,
    DICTIONARY_SPECS,
    HEADER_SIZE,
    MAGIC_1,
    MAGIC_2,
    READING_ENTRY_SIZE,
    TOKEN_ENTRY_SIZE,
    VERSION,
    LicenseIsolationError,
    MozcCostCalibrator,
    TokenRecord,
    _default_download_https_bytes,
    _sha256_file,
    _write_deterministic_gzip,
    assert_calibration_anchor_safe,
    assert_score_cache_compatible,
    assert_score_cache_isolated,
    assert_single_dictionary_binary_isolation,
    build_dictionary_license_text,
    classify_cost_source,
    ensure_upstream_inputs,
    get_dictionary_spec,
    infer_scoring_method_from_model_id,
    load_score_cache_with_meta,
    normalize_reading,
    parse_dictionary_file,
    resolve_score_cache_path,
)
from mozc_compat.mergeut_normalize import (  # noqa: E402
    UPSTREAM_MERGEUT_COMMIT,
    normalize_mergeut_surface,
)

JP_EXPORTABLE_DICTS: Tuple[str, ...] = ("sudachidict", "place_names", "personal_names")
JAWIKI_EXPORTABLE_DICTS: Tuple[str, ...] = ("jawiki",)

OVERLAY_COLUMNS: Tuple[str, ...] = (
    "reading",
    "surface",
    "surface_mergeut",
    "llm_cost",
    "llm_cost_raw",
    "nll",
    "n_tokens",
    "upstream_cost",
    "cost_source",
)
OVERLAY_HEADER: str = "\t".join(OVERLAY_COLUMNS)

VALID_FORMATS = ("f1", "f2", "f3")
VALID_ID_POLICIES = ("noun-general", "preserve")
VALID_COST_SOURCES = ("llm", "upstream_fallback", "default")
EXACT_NOUN_GENERAL_POS = "名詞,一般,*,*,*,*,*"


# ==============================================================================
# Channel, License & Format Validation Helpers
# ==============================================================================


def validate_channel_name(channel: str) -> str:
    ch = (channel or "").strip().lower()
    if ch not in ("jp", "jawiki"):
        raise ValueError(f"Unsupported channel {channel!r}. Expected 'jp' or 'jawiki'.")
    return ch


def validate_channel_export_dicts(
    channel: str, dicts: Optional[Sequence[str]] = None
) -> List[str]:
    ch = validate_channel_name(channel)
    if not dicts:
        return list(JP_EXPORTABLE_DICTS if ch == "jp" else JAWIKI_EXPORTABLE_DICTS)

    ordered: List[str] = []
    seen = set()
    for raw_sid in dicts:
        sid = raw_sid.strip()
        if not sid:
            continue
        spec = get_dictionary_spec(sid)
        if ch == "jp":
            if sid == "jawiki" or spec.share_alike:
                raise LicenseIsolationError(
                    f"Refusing ShareAlike dictionary {sid!r} in permissive 'jp' export channel."
                )
            if sid not in JP_EXPORTABLE_DICTS:
                raise ValueError(
                    f"Dictionary {sid!r} is not exportable in 'jp' Mozc LLM-cost format "
                    f"(allowed: {JP_EXPORTABLE_DICTS})."
                )
        else:
            if sid != "jawiki":
                raise LicenseIsolationError(
                    f"Isolated 'jawiki' channel rejects non-jawiki dictionary {sid!r}."
                )
        if sid not in seen:
            seen.add(sid)
            ordered.append(sid)

    if not ordered:
        raise ValueError("No exportable dictionaries specified.")
    return ordered


def validate_release_tag_channel(channel: str, tag: str, purpose: str = "release tag") -> None:
    ch = validate_channel_name(channel)
    clean_tag = (tag or "").strip()
    if not clean_tag:
        raise ValueError(f"Empty {purpose}.")
    if ch == "jp" and "jawiki" in clean_tag.lower():
        raise LicenseIsolationError(
            f"Permissive 'jp' channel cannot use jawiki {purpose} {clean_tag!r}."
        )
    if ch == "jawiki" and "jawiki" not in clean_tag.lower():
        raise LicenseIsolationError(
            f"Isolated 'jawiki' channel requires a jawiki {purpose}, got {clean_tag!r}."
        )


def parse_formats_arg(formats: Optional[Sequence[str] | str]) -> Tuple[str, ...]:
    if formats is None:
        return VALID_FORMATS
    if isinstance(formats, str):
        raw = [x.strip().lower() for x in formats.split(",") if x.strip()]
    else:
        raw = [str(x).strip().lower() for x in formats if str(x).strip()]
    if not raw:
        raise ValueError("At least one export format must be enabled (f1, f2, f3).")
    out: List[str] = []
    for fmt in raw:
        if fmt not in VALID_FORMATS:
            raise ValueError(f"Unsupported format {fmt!r}. Valid: {VALID_FORMATS}")
        if fmt not in out:
            out.append(fmt)
    return tuple(out)


def parse_id_def(path: str) -> Tuple[Dict[int, str], int, str]:
    """
    Parses Mozc `id.def` (`<int_id> <pos_desc>`) and locates the unique ID for
    exact POS descriptor `名詞,一般,*,*,*,*,*`.
    """
    if not os.path.isfile(path):
        raise FileNotFoundError(f"Missing Mozc id.def file: {path}")

    id_to_pos: Dict[int, str] = {}
    noun_matches: List[int] = []
    with open(path, "r", encoding="utf-8") as f:
        for lineno, raw_line in enumerate(f, 1):
            line = raw_line.rstrip("\r\n")
            if not line.strip():
                continue
            parts = line.split(" ", 1)
            if len(parts) != 2 or not parts[1].strip():
                raise ValueError(f"Malformed id.def line #{lineno} in {path}: {raw_line!r}")
            try:
                pos_id = int(parts[0])
            except ValueError as exc:
                raise ValueError(f"Invalid POS id at line #{lineno} in {path}: {parts[0]!r}") from exc
            if pos_id < 0:
                raise ValueError(f"Negative POS id {pos_id} at line #{lineno} in {path}")
            if pos_id in id_to_pos:
                raise ValueError(f"Duplicate POS id {pos_id} at line #{lineno} in {path}")
            pos_desc = parts[1].strip()
            id_to_pos[pos_id] = pos_desc
            if pos_desc == EXACT_NOUN_GENERAL_POS:
                noun_matches.append(pos_id)

    if len(noun_matches) != 1:
        raise ValueError(
            f"Expected exactly 1 entry with POS {EXACT_NOUN_GENERAL_POS!r} in {path}, found {noun_matches}"
        )
    return id_to_pos, noun_matches[0], _sha256_file(path)


def fetch_mozc_id_def(
    mozc_commit: str,
    dest_path: str,
    timeout: int = 60,
    downloader: Optional[Callable[[str], bytes]] = None,
) -> str:
    commit = (mozc_commit or "").strip()
    if not re.fullmatch(r"(?:[0-9a-fA-F]{7,40}|master)", commit):
        raise ValueError(f"Invalid mozc commit/ref for id.def fetch: {mozc_commit!r}")
    url = f"https://raw.githubusercontent.com/google/mozc/{commit}/src/data/dictionary_oss/id.def"
    fetch_fn = downloader or (lambda u: _default_download_https_bytes(u, timeout=timeout))
    raw_bytes = fetch_fn(url)
    os.makedirs(os.path.dirname(os.path.abspath(dest_path)), exist_ok=True)
    tmp_path = f"{dest_path}.tmp"
    with open(tmp_path, "wb") as f:
        f.write(raw_bytes)
    os.replace(tmp_path, dest_path)
    parse_id_def(dest_path)
    return dest_path


def is_valid_mozc_reading(reading: str) -> bool:
    if not reading:
        return False
    for ch in reading:
        cp = ord(ch)
        if ch in "\t\r\n " or cp < 0x20 or cp == 0x7F:
            return False
        if 0x30A1 <= cp <= 0x30F6:
            return False
        if 0x4E00 <= cp <= 0x9FFF:
            return False
        allowed = (
            (0x3041 <= cp <= 0x3096)
            or (0x309B <= cp <= 0x309F)
            or cp in (0x30FC, 0x30FB, 0x301C)
            or (0x21 <= cp <= 0x7E)
        )
        if not allowed:
            return False
    return True


def is_valid_mozc_surface(surface: str) -> bool:
    if not surface:
        return False
    return not any(ch in surface for ch in ("\t", "\r", "\n", "\x00"))


def read_myasrdic_v1_min_costs(path: str) -> Dict[Tuple[str, str], int]:
    """
    Reads an uncompressed `.bin` or gzipped `.bin.gz` MYASRDIC v1 binary and returns
    a `(reading, surface) -> min(cost)` map for V5 parity verification.
    """
    if not os.path.isfile(path):
        raise FileNotFoundError(f"Missing MYASRDIC v1 binary: {path}")
    with open(path, "rb") as f:
        raw = f.read()
    if raw[:2] == b"\x1f\x8b" or path.lower().endswith(".gz"):
        data = gzip.decompress(raw)
    else:
        data = raw

    if len(data) < HEADER_SIZE or len(data) > 0x7FFFFFFF:
        raise ValueError(f"Invalid MYASRDIC v1 size {len(data)} for {path}")

    magic1, magic2, version, _flags, num_readings, num_tokens, r_off, t_off, s_off, s_bytes = (
        struct.unpack_from("<IIHHIIIIII", data, 0)
    )
    if magic1 != MAGIC_1 or magic2 != MAGIC_2 or version != VERSION:
        raise ValueError(f"Invalid MYASRDIC v1 header in {path}")
    if (
        r_off < HEADER_SIZE
        or t_off < HEADER_SIZE
        or s_off < HEADER_SIZE
        or r_off + num_readings * READING_ENTRY_SIZE > len(data)
        or t_off + num_tokens * TOKEN_ENTRY_SIZE > len(data)
        or s_off + s_bytes > len(data)
    ):
        raise ValueError(f"Out-of-bounds MYASRDIC v1 header offsets in {path}")

    costs: Dict[Tuple[str, str], int] = {}
    pool_mv = memoryview(data)[s_off : s_off + s_bytes]
    for r_idx in range(num_readings):
        r_str_off, r_len, t_count, t_start = struct.unpack_from(
            "<IHHI", data, r_off + r_idx * READING_ENTRY_SIZE
        )
        if r_str_off + r_len > s_bytes or t_start + t_count > num_tokens:
            raise ValueError(f"Out-of-bounds reading entry #{r_idx} in {path}")
        reading = bytes(pool_mv[r_str_off : r_str_off + r_len]).decode("utf-8")
        for t_idx in range(t_start, t_start + t_count):
            s_str_off, s_len, cost_i16, _lid, _rid = struct.unpack_from(
                "<IHhHH", data, t_off + t_idx * TOKEN_ENTRY_SIZE
            )
            if s_str_off + s_len > s_bytes:
                raise ValueError(f"Out-of-bounds token entry #{t_idx} in {path}")
            surface = bytes(pool_mv[s_str_off : s_str_off + s_len]).decode("utf-8")
            key = (reading, surface)
            prev = costs.get(key)
            if prev is None or cost_i16 < prev:
                costs[key] = cost_i16
    return costs


# ==============================================================================
# GitHub Release Hydration Helpers (Channel-Isolated)
# ==============================================================================


def _fetch_release_tag_metadata(
    channel: str,
    release_tag: str,
    repo: str,
    timeout: int = 60,
    downloader: Optional[Callable[[str], bytes]] = None,
) -> dict:
    ch = validate_channel_name(channel)
    validate_release_tag_channel(ch, release_tag)
    meta_filename = "jawiki-lexicon-metadata.json" if ch == "jawiki" else "jp-lexicon-metadata.json"
    url = f"https://github.com/{repo}/releases/download/{release_tag}/{meta_filename}"
    fetch_fn = downloader or (lambda u: _default_download_https_bytes(u, timeout=timeout))
    raw = fetch_fn(url)
    meta = json.loads(raw.decode("utf-8"))
    if not isinstance(meta, dict):
        raise ValueError(f"Malformed metadata JSON from {url}")

    assets = meta.get("assets") or {}
    caches = meta.get("scoreCaches") or {}
    if ch == "jp":
        for k in list(assets.keys()) + list(caches.keys()):
            spec = DICTIONARY_SPECS.get(k)
            if k == "jawiki" or (spec and spec.share_alike):
                raise LicenseIsolationError(
                    f"Refusing ShareAlike entry {k!r} inside permissive 'jp' release metadata."
                )
    else:
        if meta.get("calibrationModelAsset"):
            raise LicenseIsolationError(
                "jawiki release metadata must never host calibrationModelAsset."
            )
        for k in list(assets.keys()) + list(caches.keys()):
            if k != "jawiki":
                raise LicenseIsolationError(
                    f"Refusing non-jawiki entry {k!r} inside isolated 'jawiki' release metadata."
                )
    return meta


def _download_verified_release_asset(
    entry: dict,
    dest_path: str,
    label: str,
    timeout: int = 60,
    downloader: Optional[Callable[[str], bytes]] = None,
) -> str:
    url = str(entry.get("downloadUrl") or "").strip()
    expected_sha = str(entry.get("sha256") or "").strip().lower()
    if not url.startswith("https://"):
        raise ValueError(f"Invalid HTTPS downloadUrl for {label}: {url!r}")
    if len(expected_sha) != 64:
        raise ValueError(f"Missing/invalid sha256 for {label}: {expected_sha!r}")

    fetch_fn = downloader or (lambda u: _default_download_https_bytes(u, timeout=timeout))
    raw_bytes = fetch_fn(url)
    actual_sha = hashlib.sha256(raw_bytes).hexdigest().lower()
    if actual_sha != expected_sha:
        raise ValueError(
            f"SHA-256 mismatch downloading {label}: expected {expected_sha}, got {actual_sha}"
        )
    os.makedirs(os.path.dirname(os.path.abspath(dest_path)), exist_ok=True)
    tmp_path = f"{dest_path}.tmp"
    with open(tmp_path, "wb") as f:
        f.write(raw_bytes)
    os.replace(tmp_path, dest_path)
    return dest_path


def _write_text_atomic(path: str, text: str) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    tmp_path = f"{path}.tmp"
    with open(tmp_path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    os.replace(tmp_path, path)


def _write_json_atomic(path: str, obj: Any) -> None:
    _write_text_atomic(path, json.dumps(obj, indent=2, sort_keys=True, ensure_ascii=False) + "\n")


def _build_schema_markdown() -> str:
    return "\n".join(
        [
            "# Mozc LLM-Cost Export Schema (`formatVersion: 1`)",
            "",
            "This bundle exports Qwen3.5-2B unigram NLL scores calibrated monotonically",
            "to Mozc OSS CRF integer unigram costs (`i16`), preserving strict license",
            "channel separation between permissive sources (`jp`) and Japanese Wikipedia",
            "CC BY-SA (`jawiki`).",
            "",
            "## 1. F1: Mozc System Dictionary TSV (`mozcdic-llmcost-<id>.txt.bz2`)",
            "",
            "- Encoding / Compression: UTF-8 (no BOM), LF line endings, bzip2 level 9.",
            "- Header / Comments: **None** (safe for `#`-prefixed surfaces such as `#SleepMeister`).",
            "- Sort order: ascending `(reading_utf8_bytes, surface_utf8_bytes, cost)` with unique `(reading, surface)` keys.",
            "- Columns (`\\t`-separated, exact `dictionary_oss/dictionary*.txt` 5-column layout):",
            "  1. `reading` — Hiragana-normalized reading.",
            "  2. `left_id` — Mozc `id.def` POS ID (default: unique `名詞,一般,*,*,*,*,*` ID `1851`).",
            "  3. `right_id` — Mozc `id.def` POS ID (matching `left_id` under `noun-general` policy).",
            "  4. `cost` — Calibrated signed `i16` unigram cost.",
            "  5. `surface` — Upstream dictionary surface string.",
            "- Sidecar: `mozcdic-llmcost-<id>.meta.json` records `mozcCommit`, `idDefSha256`, counts, and cost bounds.",
            "",
            "## 2. F2: Cost Overlay TSV (`mozc-llmcost-overlay-<id>.tsv.gz`)",
            "",
            "- Encoding / Compression: UTF-8 (no BOM), LF line endings, deterministic gzip (`mtime=0`, level 9).",
            "- Header: Line 1 is ALWAYS the 9-column header below; readers MUST skip line 1 and MUST NOT ignore `#`-prefixed data rows.",
            "- Columns:",
            "  1. `reading` — Normalized Hiragana reading.",
            "  2. `surface` — Original upstream surface.",
            f"  3. `surface_mergeut` — `utuhiro78/merge-ut-dictionaries` (`{UPSTREAM_MERGEUT_COMMIT[:12]}`) length-checked + NFKC + tilde-normalized surface (empty string when dropped by length filter `<2` or `>25`).",
            "  4. `llm_cost` — Shifted & clamped `i16` calibrated cost (identical to F1 `cost`).",
            "  5. `llm_cost_raw` — Unshifted, unclamped calibrated float cost (2 decimal places).",
            "  6. `nll` — Bigram-factorized NLL under `Qwen/Qwen3.5-2B` with context prefix `\"これは\"` (empty when missing).",
            "  7. `n_tokens` — Subword token count of `surface` (empty when NLL missing).",
            "  8. `upstream_cost` — Original cost column from upstream source TSV (empty if unweighted).",
            "  9. `cost_source` — `llm` | `upstream_fallback` | `default`.",
            "",
            "## 3. F3: Raw Surface Scores & Calibrator",
            "",
            "- `scores_<id>.tsv.gz`: `surface\\tnll\\tn_tokens` with `# key=value` metadata headers.",
            "- `calibration_model.json` (`jp` channel ONLY): Mozc OSS CRF-anchored 5-feature Ridge + PAVA piecewise-linear monotone calibrator (`anchorSourceId == \"mozc_general\"`).",
            "- Pseudocode to reproduce raw calibrated cost from `scores_<id>` and `calibration_model.json`:",
            "  ```python",
            "  bucket = model['buckets'].get(pos_bucket(lid), model['buckets']['global'])",
            "  feats = [1.0, nll, nll / max(1, len(surface)), float(max(1, len(surface))), float(max(1, len(reading)))]",
            "  z = sum(w * f for w, f in zip(bucket['weights'], feats))",
            "  raw_cost = piecewise_linear_interp(z, bucket['x_knots'], bucket['y_knots'])",
            "  clamped_i16 = round(max(floor, min(ceiling, raw_cost + cost_offset)))",
            "  ```",
            "",
        ]
    )


def _open_dict_text_writer(path: str):
    lower = path.lower()
    tmp_path = f"{path}.tmp"
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    if lower.endswith(".bz2"):
        return tmp_path, bz2.open(tmp_path, "wt", encoding="utf-8", newline="\n", compresslevel=9)
    if lower.endswith(".gz"):
        raw_out = open(tmp_path, "wb")
        gz = gzip.GzipFile(filename="", mode="wb", compresslevel=9, fileobj=raw_out, mtime=0)
        import io
        wrapper = io.TextIOWrapper(gz, encoding="utf-8", newline="\n")
        return tmp_path, _ClosingGzipText(wrapper, gz, raw_out)
    return tmp_path, open(tmp_path, "w", encoding="utf-8", newline="\n")


class _ClosingGzipText:
    def __init__(self, wrapper, gz, raw_out):
        self.wrapper = wrapper
        self.gz = gz
        self.raw_out = raw_out

    def write(self, s: str) -> int:
        return self.wrapper.write(s)

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        try:
            self.wrapper.flush()
            self.wrapper.detach()
        finally:
            try:
                self.gz.close()
            finally:
                self.raw_out.close()


def _open_dict_text_reader(path: str):
    lower = path.lower()
    is_bz2 = lower.endswith(".bz2")
    is_gz = lower.endswith(".gz")
    if not is_bz2 and not is_gz:
        with open(path, "rb") as fb:
            magic = fb.read(3)
        if magic == b"BZh":
            is_bz2 = True
        elif magic[:2] == b"\x1f\x8b":
            is_gz = True
    if is_bz2:
        return bz2.open(path, "rt", encoding="utf-8")
    if is_gz:
        return gzip.open(path, "rt", encoding="utf-8")
    return open(path, "r", encoding="utf-8")


# ==============================================================================
# Core Export (`export`)
# ==============================================================================


def export_channel(
    channel: str,
    out_dir: str,
    dicts: Optional[Sequence[str]] = None,
    release_tag: Optional[str] = None,
    calibration_from: Optional[str] = None,
    repo: str = "kenichikurihara/jotinput",
    scores_dir: Optional[str] = None,
    calibration_model_path: Optional[str] = None,
    upstream_dir: Optional[str] = None,
    offline: bool = False,
    mozc_id_def_path: Optional[str] = None,
    mozc_commit: Optional[str] = None,
    formats: Optional[Sequence[str] | str] = None,
    id_policy: str = "noun-general",
    cost_floor: Optional[int] = None,
    cost_ceiling: Optional[int] = None,
    cost_offset: int = 0,
    max_fallback_ratio: float = 0.001,
    allow_mixed_scoring: bool = False,
    metadata_downloader: Optional[Callable[[str], bytes]] = None,
) -> dict:
    ch = validate_channel_name(channel)
    ordered_dicts = validate_channel_export_dicts(ch, dicts)
    enabled_formats = parse_formats_arg(formats)
    if id_policy not in VALID_ID_POLICIES:
        raise ValueError(f"Unsupported id_policy {id_policy!r}. Valid: {VALID_ID_POLICIES}")
    if max_fallback_ratio < 0.0 or max_fallback_ratio > 1.0:
        raise ValueError(f"max_fallback_ratio must be in [0, 1], got {max_fallback_ratio}")
    if release_tag:
        validate_release_tag_channel(ch, release_tag, purpose="release tag")
    if calibration_from:
        validate_release_tag_channel("jp", calibration_from, purpose="calibration-from release tag")

    if not mozc_id_def_path and not mozc_commit:
        raise ValueError("Must specify --mozc-id-def or --mozc-commit.")

    with tempfile.TemporaryDirectory(prefix="mozc_llmcost_work_") as work_dir:
        eff_upstream_dir = upstream_dir or os.path.join(work_dir, "upstream")
        eff_scores_dir = scores_dir or os.path.join(work_dir, "scores")
        os.makedirs(out_dir, exist_ok=True)
        os.makedirs(eff_scores_dir, exist_ok=True)

        # 1. Resolve id.def
        resolved_id_def = mozc_id_def_path
        if not resolved_id_def:
            if offline:
                raise FileNotFoundError(
                    "Cannot fetch Mozc id.def in --offline mode without --mozc-id-def."
                )
            resolved_id_def = fetch_mozc_id_def(
                mozc_commit=mozc_commit or "",
                dest_path=os.path.join(work_dir, "id.def"),
                downloader=metadata_downloader,
            )
        id_to_pos, noun_general_id, id_def_sha = parse_id_def(resolved_id_def)

        # 2. Resolve release hydration if needed
        release_meta: Optional[dict] = None
        if release_tag and not offline:
            need_release_meta = any(
                not os.path.isfile(resolve_score_cache_path(eff_scores_dir, sid))
                for sid in ordered_dicts
            ) or (ch == "jp" and not calibration_model_path)
            if need_release_meta:
                release_meta = _fetch_release_tag_metadata(
                    ch, release_tag, repo=repo, downloader=metadata_downloader
                )

        # 3. Resolve calibration_model.json (read-only anchor from jp channel)
        resolved_cal_path = calibration_model_path
        if not resolved_cal_path:
            candidate = os.path.join(eff_scores_dir, "calibration_model.json")
            if os.path.isfile(candidate):
                resolved_cal_path = candidate
            elif not offline:
                if ch == "jp" and release_meta is not None:
                    cal_asset = release_meta.get("calibrationModelAsset")
                    if isinstance(cal_asset, dict) and cal_asset.get("downloadUrl"):
                        resolved_cal_path = _download_verified_release_asset(
                            cal_asset,
                            os.path.join(work_dir, "calibration_model.json"),
                            "calibration_model.json",
                            downloader=metadata_downloader,
                        )
                elif ch == "jawiki" and calibration_from:
                    jp_meta = _fetch_release_tag_metadata(
                        "jp", calibration_from, repo=repo, downloader=metadata_downloader
                    )
                    cal_asset = jp_meta.get("calibrationModelAsset")
                    if isinstance(cal_asset, dict) and cal_asset.get("downloadUrl"):
                        resolved_cal_path = _download_verified_release_asset(
                            cal_asset,
                            os.path.join(work_dir, "calibration_model.json"),
                            "calibration_model.json",
                            downloader=metadata_downloader,
                        )
        if not resolved_cal_path or not os.path.isfile(resolved_cal_path):
            raise FileNotFoundError(
                "Missing calibration_model.json (provide --calibration-model, or for jawiki specify --calibration-from <jp-tag>)."
            )

        with open(resolved_cal_path, "r", encoding="utf-8") as f_cal:
            cal_dict = json.load(f_cal)
        calibrator = MozcCostCalibrator.from_dict(cal_dict)
        assert_calibration_anchor_safe(calibrator.anchor_source_id)
        cal_sha = _sha256_file(resolved_cal_path)

        effective_floor = int(cost_floor if cost_floor is not None else calibrator.cost_floor)
        effective_ceiling = int(
            cost_ceiling if cost_ceiling is not None else calibrator.max_cost_ceiling
        )
        effective_offset = int(cost_offset)
        if effective_floor > effective_ceiling:
            raise ValueError(
                f"cost_floor ({effective_floor}) exceeds cost_ceiling ({effective_ceiling})."
            )
        cost_bounds_overridden = (
            effective_floor != calibrator.cost_floor
            or effective_ceiling != calibrator.max_cost_ceiling
            or effective_offset != 0
        )
        expected_method = infer_scoring_method_from_model_id(calibrator.model_id)
        anchor_cache_sentinel = os.path.join(eff_scores_dir, "scores_mozc_general.tsv")

        checksum_files: List[str] = []
        assets_manifest: Dict[str, dict] = {}
        upstream_manifest: Dict[str, dict] = {}
        score_cache_shas: Dict[str, str] = {}
        per_dict_counts: Dict[str, dict] = {}
        license_manifest: Dict[str, dict] = {}

        # 4. Export each source dictionary cleanly in isolation
        for source_id in ordered_dicts:
            spec = get_dictionary_spec(source_id)
            assert_single_dictionary_binary_isolation([source_id])

            score_path = resolve_score_cache_path(eff_scores_dir, source_id)
            if not os.path.isfile(score_path):
                if release_meta is None or offline:
                    raise FileNotFoundError(
                        f"Missing score cache for {source_id!r} in {eff_scores_dir} "
                        "(pass --scores-dir or --release-tag)."
                    )
                caches_meta = release_meta.get("scoreCaches") or {}
                if source_id not in caches_meta:
                    raise FileNotFoundError(
                        f"Score cache for {source_id!r} not found in release {release_tag!r}."
                    )
                score_path = os.path.join(eff_scores_dir, f"scores_{source_id}.tsv.gz")
                _download_verified_release_asset(
                    caches_meta[source_id],
                    score_path,
                    f"scores_{source_id}.tsv.gz",
                    downloader=metadata_downloader,
                )

            assert_score_cache_isolated(anchor_cache_sentinel, score_path, source_id)
            scores_map, score_meta = load_score_cache_with_meta(score_path)
            if not scores_map:
                raise ValueError(f"Empty score cache for {source_id!r}: {score_path}")
            expected_backend = (
                "llama_bigram" if expected_method == "bigram_factorized" else "hf"
            )
            assert_score_cache_compatible(
                cache_meta=score_meta,
                backend=expected_backend,
                context_prefix=calibrator.context_prefix,
                allow_mixed=allow_mixed_scoring,
            )

            upstream_files = ensure_upstream_inputs(source_id, eff_upstream_dir, offline=offline)
            upstream_manifest[source_id] = {
                "files": [
                    {
                        "name": os.path.basename(p),
                        "url": u,
                        "sha256": _sha256_file(p),
                        "sizeBytes": os.path.getsize(p),
                    }
                    for p, u in upstream_files
                ]
            }

            deduped: Dict[
                Tuple[str, str],
                Tuple[int, float, int, int, Optional[float], Optional[int], Optional[int], str],
            ] = {}
            raw_record_count = 0
            dedup_removed = 0

            for file_path, hint in upstream_files:
                records = parse_dictionary_file(file_path, source_id=source_id, url_hint=hint)
                raw_record_count += len(records)
                for rec in records:
                    if not is_valid_mozc_reading(rec.reading):
                        raise ValueError(
                            f"Invalid reading {rec.reading!r} in {source_id!r} (fails V2 validation)."
                        )
                    if not is_valid_mozc_surface(rec.surface):
                        raise ValueError(
                            f"Invalid surface {rec.surface!r} in {source_id!r} (fails V2 validation)."
                        )
                    if id_policy == "noun-general":
                        out_lid = noun_general_id
                        out_rid = noun_general_id
                    else:
                        out_lid = rec.lid
                        out_rid = rec.rid
                        if out_lid not in id_to_pos or out_rid not in id_to_pos:
                            raise ValueError(
                                f"Unknown POS ID ({out_lid}, {out_rid}) for {rec.reading}/{rec.surface} "
                                f"not present in {resolved_id_def}."
                            )

                    sc = scores_map.get(rec.surface)
                    nll = sc[0] if sc is not None else None
                    n_tok = sc[1] if sc is not None else None
                    cost_source = classify_cost_source(nll, rec.orig_cost)
                    # Pass rec.lid (matching compile_myasrdic_v1 / apply_calibration) so V5 parity holds
                    # even if target id.def renumbers noun_general_id.
                    raw_cost = calibrator.predict_cost_raw(
                        reading=rec.reading,
                        surface=rec.surface,
                        lid=rec.lid,
                        nll=nll,
                        orig_cost=rec.orig_cost,
                    )
                    shifted = raw_cost + float(effective_offset)
                    clamped = max(float(effective_floor), min(float(effective_ceiling), shifted))
                    clamped = max(-32768.0, min(32767.0, clamped))
                    llm_cost = int(round(clamped))

                    key = (rec.reading, rec.surface)
                    candidate = (
                        llm_cost,
                        raw_cost,
                        out_lid,
                        out_rid,
                        nll,
                        n_tok,
                        rec.orig_cost,
                        cost_source,
                    )
                    prev = deduped.get(key)
                    if prev is None:
                        deduped[key] = candidate
                    else:
                        dedup_removed += 1
                        prev_tie = (
                            prev[0],
                            prev[2],
                            prev[3],
                            prev[6] if prev[6] is not None else 10**9,
                        )
                        cand_tie = (
                            llm_cost,
                            out_lid,
                            out_rid,
                            rec.orig_cost if rec.orig_cost is not None else 10**9,
                        )
                        if cand_tie < prev_tie:
                            deduped[key] = candidate
                del records

            if not deduped:
                raise ValueError(f"Zero valid entries produced for {source_id!r}.")

            # Deterministic sort by (reading UTF-8 bytes, surface UTF-8 bytes, llm_cost)
            sorted_items = sorted(
                deduped.items(),
                key=lambda kv: (kv[0][0].encode("utf-8"), kv[0][1].encode("utf-8"), kv[1][0]),
            )
            del deduped

            counts = {
                "rawRecords": raw_record_count,
                "entries": len(sorted_items),
                "dedupRemoved": dedup_removed,
                "llm": 0,
                "upstream_fallback": 0,
                "default": 0,
                "mergeutKept": 0,
                "mergeutFilteredOut": 0,
            }
            for _k, val in sorted_items:
                counts[val[7]] += 1

            fallback_count = counts["upstream_fallback"] + counts["default"]
            fallback_ratio = fallback_count / len(sorted_items)
            if fallback_ratio > max_fallback_ratio:
                raise ValueError(
                    f"Fallback ratio {fallback_ratio:.6f} ({fallback_count}/{len(sorted_items)}) "
                    f"for {source_id!r} exceeds --max-fallback-ratio={max_fallback_ratio:.6f}."
                )

            per_dict_counts[source_id] = counts
            src_assets: Dict[str, dict] = {}

            # F1: mozcdic-llmcost-<id>.txt.bz2
            f1_name = f"mozcdic-llmcost-{source_id}.txt.bz2"
            f1_path = os.path.join(out_dir, f1_name)
            f1_sha = ""
            if "f1" in enabled_formats:
                tmp_f1, f1_out = _open_dict_text_writer(f1_path)
                with f1_out as f:
                    for (reading, surface), val in sorted_items:
                        llm_cost, _raw, out_lid, out_rid, _nll, _ntok, _orig, _cs = val
                        f.write(f"{reading}\t{out_lid}\t{out_rid}\t{llm_cost}\t{surface}\n")
                os.replace(tmp_f1, f1_path)
                f1_sha = _sha256_file(f1_path)
                checksum_files.append(f1_name)
                src_assets["f1"] = {
                    "name": f1_name,
                    "sha256": f1_sha,
                    "sizeBytes": os.path.getsize(f1_path),
                    "entries": len(sorted_items),
                }

            # F2: mozc-llmcost-overlay-<id>.tsv.gz (run before .meta.json so counts include mergeut stats)
            if "f2" in enabled_formats:
                f2_name = f"mozc-llmcost-overlay-{source_id}.tsv.gz"
                f2_path = os.path.join(out_dir, f2_name)
                tmp_f2, f2_out = _open_dict_text_writer(f2_path)
                kept_cnt = 0
                filtered_cnt = 0
                with f2_out as f:
                    f.write(OVERLAY_HEADER + "\n")
                    for (reading, surface), val in sorted_items:
                        llm_cost, raw_cost, _lid, _rid, nll, n_tok, orig_cost, cost_source = val
                        surf_mu = normalize_mergeut_surface(surface)
                        if surf_mu:
                            kept_cnt += 1
                        else:
                            filtered_cnt += 1
                        nll_str = f"{nll:.6f}" if (nll is not None and math.isfinite(nll)) else ""
                        ntok_str = str(n_tok) if n_tok is not None else ""
                        orig_str = str(orig_cost) if orig_cost is not None else ""
                        f.write(
                            f"{reading}\t{surface}\t{surf_mu}\t{llm_cost}\t{raw_cost:.2f}\t"
                            f"{nll_str}\t{ntok_str}\t{orig_str}\t{cost_source}\n"
                        )
                os.replace(tmp_f2, f2_path)
                counts["mergeutKept"] = kept_cnt
                counts["mergeutFilteredOut"] = filtered_cnt
                checksum_files.append(f2_name)
                src_assets["f2"] = {
                    "name": f2_name,
                    "sha256": _sha256_file(f2_path),
                    "sizeBytes": os.path.getsize(f2_path),
                    "entries": len(sorted_items),
                }

            if "f1" in enabled_formats:
                meta_name = f"mozcdic-llmcost-{source_id}.meta.json"
                meta_path = os.path.join(out_dir, meta_name)
                _write_json_atomic(
                    meta_path,
                    {
                        "formatVersion": 1,
                        "channel": ch,
                        "sourceId": source_id,
                        "filename": f1_name,
                        "sha256": f1_sha,
                        "sizeBytes": os.path.getsize(f1_path),
                        "mozcCommit": mozc_commit or "",
                        "idDefSha256": id_def_sha,
                        "nounGeneralId": noun_general_id,
                        "idPolicy": id_policy,
                        "modelId": calibrator.model_id,
                        "scoringMethod": expected_method,
                        "contextPrefix": calibrator.context_prefix,
                        "costFloor": effective_floor,
                        "maxCostCeiling": effective_ceiling,
                        "costOffset": effective_offset,
                        "costBoundsOverridden": cost_bounds_overridden,
                        "counts": counts,
                        "upstream": upstream_manifest[source_id],
                        "licenseSpdx": spec.license_spdx,
                        "shareAlike": spec.share_alike,
                    },
                )
                checksum_files.append(meta_name)
                src_assets["f1Meta"] = {
                    "name": meta_name,
                    "sha256": _sha256_file(meta_path),
                    "sizeBytes": os.path.getsize(meta_path),
                }

            # F3 per-dict: scores_<id>.tsv.gz
            if "f3" in enabled_formats:
                f3_name = f"scores_{source_id}.tsv.gz"
                f3_path = os.path.join(out_dir, f3_name)
                if score_path.lower().endswith(".gz"):
                    if os.path.abspath(score_path) != os.path.abspath(f3_path):
                        tmp_s = f"{f3_path}.tmp"
                        shutil.copyfile(score_path, tmp_s)
                        os.replace(tmp_s, f3_path)
                else:
                    _write_deterministic_gzip(score_path, f3_path)
                f3_sha = _sha256_file(f3_path)
                score_cache_shas[source_id] = f3_sha
                checksum_files.append(f3_name)
                src_assets["scores"] = {
                    "name": f3_name,
                    "sha256": f3_sha,
                    "sizeBytes": os.path.getsize(f3_path),
                    "surfaceCount": len(scores_map),
                }
            else:
                score_cache_shas[source_id] = _sha256_file(score_path)

            # License file per dictionary
            lic_name = f"LICENSE_{source_id}.txt"
            lic_path = os.path.join(out_dir, lic_name)
            lic_text = build_dictionary_license_text(
                source_id=source_id,
                model_id=calibrator.model_id,
                model_license=calibrator.model_license,
                calibrated=True,
                output_format="mozc_llmcost",
            )
            _write_text_atomic(lic_path, lic_text)
            checksum_files.append(lic_name)
            license_manifest[source_id] = {
                "file": lic_name,
                "sha256": _sha256_file(lic_path),
                "spdx": spec.license_spdx,
                "shareAlike": spec.share_alike,
            }
            assets_manifest[source_id] = src_assets

            del sorted_items, scores_map
            gc.collect()

        cal_out_sha = ""
        schema_sha = ""
        if "f3" in enabled_formats:
            if ch == "jp":
                dst_cal = os.path.join(out_dir, "calibration_model.json")
                if os.path.abspath(resolved_cal_path) != os.path.abspath(dst_cal):
                    tmp_cal = f"{dst_cal}.tmp"
                    shutil.copyfile(resolved_cal_path, tmp_cal)
                    os.replace(tmp_cal, dst_cal)
                cal_out_sha = _sha256_file(dst_cal)
                checksum_files.append("calibration_model.json")
            schema_path = os.path.join(out_dir, "SCHEMA.md")
            _write_text_atomic(schema_path, _build_schema_markdown())
            schema_sha = _sha256_file(schema_path)
            checksum_files.append("SCHEMA.md")

        manifest = {
            "formatVersion": 1,
            "channel": ch,
            "dicts": ordered_dicts,
            "formats": list(enabled_formats),
            "releaseTag": release_tag or "",
            "calibrationFromTag": calibration_from or "",
            "mozcCommit": mozc_commit or "",
            "idDefSha256": id_def_sha,
            "nounGeneralId": noun_general_id,
            "idPolicy": id_policy,
            "mergeutNormalizeCommit": UPSTREAM_MERGEUT_COMMIT,
            "modelId": calibrator.model_id,
            "scoringMethod": expected_method,
            "contextPrefix": calibrator.context_prefix,
            "calibrationAnchorSourceId": calibrator.anchor_source_id,
            "calibrationModelSha256": cal_sha,
            "calibrationModelAssetSha256": cal_out_sha,
            "schemaMdSha256": schema_sha,
            "costFloor": effective_floor,
            "maxCostCeiling": effective_ceiling,
            "costOffset": effective_offset,
            "costBoundsOverridden": cost_bounds_overridden,
            "maxFallbackRatio": max_fallback_ratio,
            "scoreCacheSha256": score_cache_shas,
            "upstream": upstream_manifest,
            "counts": per_dict_counts,
            "assets": assets_manifest,
            "license": license_manifest,
        }
        manifest_path = os.path.join(out_dir, "manifest.json")
        _write_json_atomic(manifest_path, manifest)
        checksum_files.append("manifest.json")

        sums_path = os.path.join(out_dir, "SHA256SUMS.txt")
        lines = [f"{_sha256_file(os.path.join(out_dir, fn))}  {fn}\n" for fn in sorted(set(checksum_files))]
        _write_text_atomic(sums_path, "".join(lines))

        return manifest


# ==============================================================================
# Overlay Applicator (`apply-overlay`)
# ==============================================================================


def _load_overlay_map(
    overlay_paths: Sequence[str], key_column: str
) -> Tuple[Dict[Tuple[str, str], int], dict]:
    if key_column not in ("surface", "surface_mergeut"):
        raise ValueError(f"Unsupported overlay key {key_column!r}. Expected 'surface' or 'surface_mergeut'.")
    if not overlay_paths:
        raise ValueError("At least one --overlay path is required.")

    key_idx = 1 if key_column == "surface" else 2
    overlay_map: Dict[Tuple[str, str], int] = {}
    rows_read = 0
    for path in overlay_paths:
        if not os.path.isfile(path):
            raise FileNotFoundError(f"Missing overlay file: {path}")
        with _open_dict_text_reader(path) as f:
            header = f.readline()
            if not header:
                raise ValueError(f"Empty overlay file: {path}")
            if header.rstrip("\r\n") != OVERLAY_HEADER:
                raise ValueError(
                    f"Invalid overlay header in {path!r}: got {header.rstrip()!r}, expected {OVERLAY_HEADER!r}"
                )
            for lineno, raw_line in enumerate(f, 2):
                line = raw_line.rstrip("\r\n")
                if not line:
                    continue
                parts = line.split("\t")
                if len(parts) != len(OVERLAY_COLUMNS):
                    raise ValueError(
                        f"Expected {len(OVERLAY_COLUMNS)} columns at {path}:{lineno}, got {len(parts)}"
                    )
                reading = parts[0]
                key_val = parts[key_idx]
                if not key_val:
                    continue
                cost_i16 = int(parts[3])
                k = (reading, key_val)
                prev = overlay_map.get(k)
                if prev is None or cost_i16 < prev:
                    overlay_map[k] = cost_i16
                rows_read += 1
    return overlay_map, {"overlayFiles": len(overlay_paths), "indexedKeys": len(overlay_map), "rowsRead": rows_read}


def apply_overlay(
    mergeut_file: str,
    overlay_paths: Sequence[str],
    out_path: str,
    key_column: str = "surface_mergeut",
    on_miss: str = "keep",
    max_miss_ratio: Optional[float] = None,
    report_path: Optional[str] = None,
) -> dict:
    if on_miss not in ("keep", "fail"):
        raise ValueError(f"Unsupported --on-miss {on_miss!r}. Expected 'keep' or 'fail'.")
    if max_miss_ratio is not None and (max_miss_ratio < 0.0 or max_miss_ratio > 1.0):
        raise ValueError(f"--max-miss-ratio must be in [0, 1], got {max_miss_ratio}")
    if not os.path.isfile(mergeut_file):
        raise FileNotFoundError(f"Missing merge-ut input file: {mergeut_file}")

    overlay_map, overlay_stats = _load_overlay_map(overlay_paths, key_column=key_column)

    total_rows = 0
    matched_rows = 0
    missed_rows = 0
    sample_misses: List[dict] = []

    tmp_out, writer = _open_dict_text_writer(out_path)
    try:
        with _open_dict_text_reader(mergeut_file) as fin, writer as fout:
            for lineno, raw_line in enumerate(fin, 1):
                stripped = raw_line.rstrip("\r\n")
                if not stripped:
                    continue
                parts = stripped.split("\t")
                if len(parts) < 5:
                    raise ValueError(
                        f"Expected >= 5 tab-separated columns at {mergeut_file}:{lineno}, got {len(parts)}"
                    )
                yomi, id1, id2, orig_cost_str, hyouki = parts[0], parts[1], parts[2], parts[3], parts[4]
                total_rows += 1
                lookup_key = (normalize_reading(yomi), hyouki)
                matched_cost = overlay_map.get(lookup_key)
                if matched_cost is not None:
                    matched_rows += 1
                    rest = ("\t" + "\t".join(parts[5:])) if len(parts) > 5 else ""
                    fout.write(f"{yomi}\t{id1}\t{id2}\t{matched_cost}\t{hyouki}{rest}\n")
                else:
                    if on_miss == "fail":
                        raise ValueError(
                            f"Overlay miss at {mergeut_file}:{lineno} for key={lookup_key!r}"
                        )
                    missed_rows += 1
                    if len(sample_misses) < 20:
                        sample_misses.append(
                            {"line": lineno, "reading": yomi, "surface": hyouki, "origCost": orig_cost_str}
                        )
                    fout.write(stripped + "\n")
    except Exception:
        if os.path.exists(tmp_out):
            os.remove(tmp_out)
        raise

    os.replace(tmp_out, out_path)

    coverage_ratio = (matched_rows / total_rows) if total_rows else 1.0
    miss_ratio = (missed_rows / total_rows) if total_rows else 0.0
    if max_miss_ratio is not None and miss_ratio > max_miss_ratio:
        raise ValueError(
            f"Overlay miss ratio {miss_ratio:.6f} ({missed_rows}/{total_rows}) "
            f"exceeds --max-miss-ratio={max_miss_ratio:.6f}."
        )

    report = {
        "mergeutFile": mergeut_file,
        "outPath": out_path,
        "key": key_column,
        "onMiss": on_miss,
        "totalRows": total_rows,
        "matchedRows": matched_rows,
        "missedRows": missed_rows,
        "coverageRatio": round(coverage_ratio, 6),
        "missRatio": round(miss_ratio, 6),
        "overlayStats": overlay_stats,
        "sampleMisses": sample_misses,
    }
    if report_path:
        _write_json_atomic(report_path, report)
    return report


# ==============================================================================
# Fail-Closed Validator (`validate`) — V1 through V8
# ==============================================================================


def _read_checksums(sums_path: str) -> Dict[str, str]:
    if not os.path.isfile(sums_path):
        raise FileNotFoundError(f"Missing SHA256SUMS.txt: {sums_path}")
    out: Dict[str, str] = {}
    with open(sums_path, "r", encoding="utf-8") as f:
        for lineno, raw_line in enumerate(f, 1):
            line = raw_line.rstrip("\r\n")
            if not line:
                continue
            parts = line.split("  ", 1)
            if len(parts) != 2 or len(parts[0]) != 64:
                raise ValueError(f"Malformed SHA256SUMS line #{lineno}: {raw_line!r}")
            out[parts[1]] = parts[0].lower()
    return out


def validate_export_dir(
    export_dir: str,
    id_def_path: Optional[str] = None,
    upstream_dir: Optional[str] = None,
    binary_dir: Optional[str] = None,
    check_release_tag: Optional[str] = None,
    repo: str = "kenichikurihara/jotinput",
    offline: bool = False,
    metadata_downloader: Optional[Callable[[str], bytes]] = None,
) -> dict:
    if not os.path.isdir(export_dir):
        raise FileNotFoundError(f"Export directory does not exist: {export_dir}")
    manifest_path = os.path.join(export_dir, "manifest.json")
    if not os.path.isfile(manifest_path):
        raise FileNotFoundError(f"Missing manifest.json in {export_dir}")

    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest = json.load(f)

    ch = validate_channel_name(str(manifest.get("channel") or ""))
    dicts = validate_channel_export_dicts(ch, manifest.get("dicts"))
    enabled_formats = parse_formats_arg(manifest.get("formats"))
    id_policy = str(manifest.get("idPolicy") or "noun-general")
    if id_policy not in VALID_ID_POLICIES:
        raise ValueError(f"Invalid manifest idPolicy: {id_policy!r}")
    noun_general_id = int(manifest.get("nounGeneralId") or -1)
    max_fallback_ratio = float(manifest.get("maxFallbackRatio", 0.001))
    cost_bounds_overridden = bool(manifest.get("costBoundsOverridden", False))

    # V6: Strict channel & filesystem isolation inspection
    entries_in_dir = sorted(os.listdir(export_dir))
    if ch == "jp":
        for name in entries_in_dir:
            if "jawiki" in name.lower():
                raise LicenseIsolationError(
                    f"V6 violation: permissive 'jp' directory contains jawiki artifact {name!r}."
                )
        for key_bag in ("assets", "upstream", "scoreCacheSha256", "counts", "license"):
            bag = manifest.get(key_bag) or {}
            if any("jawiki" in k.lower() for k in bag.keys()):
                raise LicenseIsolationError(
                    f"V6 violation: permissive 'jp' manifest[{key_bag!r}] contains jawiki key."
                )
        cal_sha_field = str(manifest.get("calibrationModelSha256") or "")
        if cal_sha_field and "f3" in enabled_formats:
            cal_path = os.path.join(export_dir, "calibration_model.json")
            if os.path.isfile(cal_path):
                with open(cal_path, "r", encoding="utf-8") as fc:
                    MozcCostCalibrator.from_dict(json.load(fc))
    else:
        if "calibration_model.json" in entries_in_dir:
            raise LicenseIsolationError(
                "V6 violation: isolated 'jawiki' export directory must never contain calibration_model.json."
            )
        if manifest.get("calibrationModelAssetSha256"):
            raise LicenseIsolationError(
                "V6 violation: isolated 'jawiki' manifest must never reference calibrationModelAssetSha256."
            )
        allowed_prefixes = (
            "mozcdic-llmcost-jawiki.",
            "mozc-llmcost-overlay-jawiki.",
            "scores_jawiki.",
            "LICENSE_jawiki.",
            "SCHEMA.md",
            "manifest.json",
            "SHA256SUMS.txt",
        )
        for name in entries_in_dir:
            if not any(name.startswith(pref) for pref in allowed_prefixes):
                raise LicenseIsolationError(
                    f"V6 violation: unexpected/non-jawiki file {name!r} in isolated 'jawiki' export dir."
                )

    for sid in dicts:
        lic_path = os.path.join(export_dir, f"LICENSE_{sid}.txt")
        if not os.path.isfile(lic_path):
            raise FileNotFoundError(f"Missing license file {lic_path}")
        with open(lic_path, "r", encoding="utf-8") as fl:
            lic_text = fl.read()
        if sid == "jawiki" and ("CC BY-SA" not in lic_text or "Wikipedia" not in lic_text):
            raise LicenseIsolationError(
                f"V6 violation: {lic_path} must explicitly cite CC BY-SA and Wikipedia."
            )

    # Checksum verification against SHA256SUMS.txt
    sums_map = _read_checksums(os.path.join(export_dir, "SHA256SUMS.txt"))
    if "manifest.json" not in sums_map:
        raise ValueError("SHA256SUMS.txt missing manifest.json checksum.")
    for fn, expected_sha in sums_map.items():
        fp = os.path.join(export_dir, fn)
        if not os.path.isfile(fp):
            raise FileNotFoundError(f"File listed in SHA256SUMS.txt does not exist: {fp}")
        actual_sha = _sha256_file(fp)
        if actual_sha != expected_sha:
            raise ValueError(
                f"Checksum mismatch for {fn}: expected {expected_sha}, got {actual_sha}"
            )

    # Optional id.def verification
    id_to_pos: Optional[Dict[int, str]] = None
    if id_def_path:
        id_to_pos, parsed_ng_id, parsed_id_sha = parse_id_def(id_def_path)
        if manifest.get("idDefSha256") and parsed_id_sha != manifest["idDefSha256"]:
            raise ValueError(
                f"id.def SHA-256 mismatch: manifest={manifest['idDefSha256']}, actual={parsed_id_sha}"
            )
        if parsed_ng_id != noun_general_id:
            raise ValueError(
                f"nounGeneralId mismatch: manifest={noun_general_id}, parsed={parsed_ng_id}"
            )

    # Optional release metadata for V5 (--check-release)
    release_meta: Optional[dict] = None
    if check_release_tag:
        validate_release_tag_channel(ch, check_release_tag, purpose="--check-release tag")
        if not offline:
            release_meta = _fetch_release_tag_metadata(
                ch, check_release_tag, repo=repo, downloader=metadata_downloader
            )

    per_dict_results: Dict[str, dict] = {}
    with tempfile.TemporaryDirectory(prefix="mozc_validate_") as tmp_dir:
        for sid in dicts:
            assert_single_dictionary_binary_isolation([sid])
            f1_keys_in_order: List[Tuple[str, str]] = []
            f1_costs_in_order: List[int] = []
            f1_rows_meta: List[Tuple[str, int, int, str]] = []
            f1_key_to_cost: Dict[Tuple[str, str], int] = {}

            f1_name = f"mozcdic-llmcost-{sid}.txt.bz2"
            f1_path = os.path.join(export_dir, f1_name)
            f2_name = f"mozc-llmcost-overlay-{sid}.tsv.gz"
            f2_path = os.path.join(export_dir, f2_name)

            # V1 + V2: F1 inspection
            if "f1" in enabled_formats:
                if not os.path.isfile(f1_path):
                    raise FileNotFoundError(f"Missing expected F1 export: {f1_path}")
                if f1_name not in sums_map:
                    raise ValueError(f"{f1_name} missing from SHA256SUMS.txt")
                prev_sort_key: Optional[Tuple[bytes, bytes, int]] = None
                seen_f1_keys = set()
                with _open_dict_text_reader(f1_path) as f1:
                    for lineno, raw_line in enumerate(f1, 1):
                        if raw_line.endswith("\r\n"):
                            raise ValueError(f"CRLF detected in {f1_name}:{lineno}")
                        line = raw_line.rstrip("\n")
                        parts = line.split("\t")
                        if len(parts) != 5:
                            raise ValueError(
                                f"V1 failure in {f1_name}:{lineno}: expected 5 columns, got {len(parts)}"
                            )
                        reading, lid_str, rid_str, cost_str, surface = parts
                        if not is_valid_mozc_reading(reading):
                            raise ValueError(f"V2 invalid reading in {f1_name}:{lineno}: {reading!r}")
                        if not is_valid_mozc_surface(surface):
                            raise ValueError(f"V2 invalid surface in {f1_name}:{lineno}: {surface!r}")
                        try:
                            lid = int(lid_str)
                            rid = int(rid_str)
                            cost = int(cost_str)
                        except ValueError as exc:
                            raise ValueError(
                                f"V1 non-integer column in {f1_name}:{lineno}: {parts!r}"
                            ) from exc
                        if cost < -32768 or cost > 32767:
                            raise ValueError(f"V1 out-of-range i16 cost {cost} in {f1_name}:{lineno}")
                        if lid <= 0 or rid <= 0:
                            raise ValueError(f"V1 invalid POS IDs ({lid}, {rid}) in {f1_name}:{lineno}")
                        if id_policy == "noun-general" and (lid != noun_general_id or rid != noun_general_id):
                            raise ValueError(
                                f"V1 id-policy violation in {f1_name}:{lineno}: "
                                f"expected ({noun_general_id}, {noun_general_id}), got ({lid}, {rid})"
                            )
                        if id_to_pos is not None and (lid not in id_to_pos or rid not in id_to_pos):
                            raise ValueError(
                                f"V1 unknown POS ID ({lid}, {rid}) missing from id.def in {f1_name}:{lineno}"
                            )

                        rs_key = (reading, surface)
                        if rs_key in seen_f1_keys:
                            raise ValueError(f"V1 duplicate (reading, surface) key {rs_key!r} at {f1_name}:{lineno}")
                        seen_f1_keys.add(rs_key)

                        sort_key = (reading.encode("utf-8"), surface.encode("utf-8"), cost)
                        if prev_sort_key is not None and sort_key <= prev_sort_key:
                            raise ValueError(f"F1 sort order violation at {f1_name}:{lineno}: {rs_key!r}")
                        prev_sort_key = sort_key

                        f1_keys_in_order.append(rs_key)
                        f1_costs_in_order.append(cost)
                        f1_rows_meta.append((reading, lid, rid, surface))
                        f1_key_to_cost[rs_key] = cost

                expected_cnt = int((manifest.get("counts") or {}).get(sid, {}).get("entries", -1))
                if expected_cnt >= 0 and len(f1_keys_in_order) != expected_cnt:
                    raise ValueError(
                        f"Manifest entry count mismatch for {sid!r}: manifest={expected_cnt}, f1={len(f1_keys_in_order)}"
                    )

            # V8 + F2 consistency inspection
            f2_count = 0
            f2_fallback_count = 0
            if "f2" in enabled_formats:
                if not os.path.isfile(f2_path):
                    raise FileNotFoundError(f"Missing expected F2 export: {f2_path}")
                if f2_name not in sums_map:
                    raise ValueError(f"{f2_name} missing from SHA256SUMS.txt")
                idx = 0
                with _open_dict_text_reader(f2_path) as f2:
                    hdr = f2.readline()
                    if hdr.rstrip("\n") != OVERLAY_HEADER or hdr.endswith("\r\n"):
                        raise ValueError(f"Invalid F2 header in {f2_name}: {hdr!r}")
                    for lineno, raw_line in enumerate(f2, 2):
                        if raw_line.endswith("\r\n"):
                            raise ValueError(f"CRLF detected in {f2_name}:{lineno}")
                        parts = raw_line.rstrip("\n").split("\t")
                        if len(parts) != len(OVERLAY_COLUMNS):
                            raise ValueError(
                                f"Expected {len(OVERLAY_COLUMNS)} columns in {f2_name}:{lineno}, got {len(parts)}"
                            )
                        r_col, s_col, _smu, c_str, _craw, _nll, _ntok, _orig, cs_col = parts
                        if cs_col not in VALID_COST_SOURCES:
                            raise ValueError(f"Invalid cost_source {cs_col!r} in {f2_name}:{lineno}")
                        if cs_col != "llm":
                            f2_fallback_count += 1
                        c_val = int(c_str)
                        if "f1" in enabled_formats:
                            if idx >= len(f1_keys_in_order) or (r_col, s_col) != f1_keys_in_order[idx]:
                                raise ValueError(
                                    f"F1/F2 alignment mismatch at {f2_name}:{lineno}: {(r_col, s_col)!r}"
                                )
                            if c_val != f1_costs_in_order[idx]:
                                raise ValueError(
                                    f"F1/F2 cost mismatch at {f2_name}:{lineno}: f2={c_val}, f1={f1_costs_in_order[idx]}"
                                )
                        f2_count += 1
                        idx += 1

                if "f1" in enabled_formats and f2_count != len(f1_keys_in_order):
                    raise ValueError(f"F1 ({len(f1_keys_in_order)}) vs F2 ({f2_count}) count mismatch.")
                fb_ratio = (f2_fallback_count / f2_count) if f2_count else 0.0
                if fb_ratio > max_fallback_ratio:
                    raise ValueError(
                        f"V8 failure for {sid!r}: fallback ratio {fb_ratio:.6f} > {max_fallback_ratio:.6f}"
                    )

            # V3: Entry-set parity with upstream
            if upstream_dir and "f1" in enabled_formats:
                u_files = ensure_upstream_inputs(sid, upstream_dir, offline=True)
                upstream_keys = set()
                for fp, hint in u_files:
                    for rec in parse_dictionary_file(fp, source_id=sid, url_hint=hint):
                        upstream_keys.add((rec.reading, rec.surface))
                f1_key_set = set(f1_keys_in_order)
                if upstream_keys != f1_key_set:
                    missing = len(upstream_keys - f1_key_set)
                    extra = len(f1_key_set - upstream_keys)
                    raise ValueError(
                        f"V3 entry-set mismatch for {sid!r}: missing_from_f1={missing}, extra_in_f1={extra}"
                    )
                del upstream_keys, f1_key_set

            # V4: F2 -> F1 roundtrip byte parity via apply_overlay
            if "f1" in enabled_formats and "f2" in enabled_formats:
                dummy_tsv = os.path.join(tmp_dir, f"{sid}_dummy.txt")
                roundtrip_bz2 = os.path.join(tmp_dir, f"{sid}_roundtrip.txt.bz2")
                with open(dummy_tsv, "w", encoding="utf-8", newline="\n") as fd:
                    for r_v, l_v, ri_v, s_v in f1_rows_meta:
                        fd.write(f"{r_v}\t{l_v}\t{ri_v}\t0\t{s_v}\n")
                apply_overlay(
                    mergeut_file=dummy_tsv,
                    overlay_paths=[f2_path],
                    out_path=roundtrip_bz2,
                    key_column="surface",
                    on_miss="fail",
                )
                rt_sha = _sha256_file(roundtrip_bz2)
                f1_sha = _sha256_file(f1_path)
                if rt_sha != f1_sha:
                    raise ValueError(
                        f"V4 F2->F1 roundtrip SHA-256 mismatch for {sid!r}: f1={f1_sha}, roundtrip={rt_sha}"
                    )
                os.remove(dummy_tsv)
                os.remove(roundtrip_bz2)

            # V5: Parity with compiled MYASRDIC v1 binary (`--binary-dir` or `--check-release`)
            v5_checked = False
            bin_path_to_check: Optional[str] = None
            if binary_dir and "f1" in enabled_formats:
                cand_bin = os.path.join(binary_dir, f"dict_{sid}.bin")
                cand_gz = os.path.join(binary_dir, f"dict_{sid}.bin.gz")
                if os.path.isfile(cand_bin):
                    bin_path_to_check = cand_bin
                elif os.path.isfile(cand_gz):
                    bin_path_to_check = cand_gz
                else:
                    raise FileNotFoundError(
                        f"V5 missing dict_{sid}.bin(.gz) inside --binary-dir {binary_dir}"
                    )
            elif release_meta is not None and "f1" in enabled_formats:
                if cost_bounds_overridden:
                    v5_checked = False
                else:
                    asset_entry = (release_meta.get("assets") or {}).get(sid)
                    if not isinstance(asset_entry, dict):
                        raise FileNotFoundError(
                            f"V5 asset {sid!r} missing in release {check_release_tag!r}."
                        )
                    bin_path_to_check = _download_verified_release_asset(
                        asset_entry,
                        os.path.join(tmp_dir, f"dict_{sid}.bin.gz"),
                        f"dict_{sid}.bin.gz",
                        downloader=metadata_downloader,
                    )

            if bin_path_to_check:
                bin_costs = read_myasrdic_v1_min_costs(bin_path_to_check)
                mismatches = 0
                sample_diff: Optional[Tuple[Tuple[str, str], int, Optional[int]]] = None
                for rs_key, exp_cost in f1_key_to_cost.items():
                    bin_cost = bin_costs.get(rs_key)
                    if bin_cost != exp_cost:
                        mismatches += 1
                        if sample_diff is None:
                            sample_diff = (rs_key, exp_cost, bin_cost)
                if mismatches > 0:
                    raise ValueError(
                        f"V5 MYASRDIC v1 cost mismatch for {sid!r}: {mismatches} diffs, first={sample_diff!r}"
                    )
                v5_checked = True
                del bin_costs

            per_dict_results[sid] = {
                "f1Entries": len(f1_keys_in_order),
                "f2Entries": f2_count,
                "f2FallbackCount": f2_fallback_count,
                "v5BinaryParityChecked": v5_checked,
            }
            del f1_keys_in_order, f1_costs_in_order, f1_rows_meta, f1_key_to_cost
            gc.collect()

    return {
        "valid": True,
        "channel": ch,
        "dicts": dicts,
        "formats": list(enabled_formats),
        "perDict": per_dict_results,
    }


# ==============================================================================
# CLI Entrypoint
# ==============================================================================


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Export and validate Mozc-compatible LLM-calibrated Japanese dictionaries."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_exp = sub.add_parser("export", help="Export calibrated F1/F2/F3 Mozc bundles for a channel")
    p_exp.add_argument("--channel", required=True, choices=["jp", "jawiki"])
    p_exp.add_argument("--dicts", default=None, help="Comma-separated source_ids (defaults to channel dicts)")
    p_exp.add_argument("--release-tag", default=None, help="Hydrate caches/model from GitHub release tag")
    p_exp.add_argument(
        "--calibration-from",
        default=None,
        help="For jawiki channel: permissive jp release tag to read calibration_model.json from",
    )
    p_exp.add_argument("--repo", default="kenichikurihara/jotinput")
    p_exp.add_argument("--scores-dir", default=None, help="Local directory with scores_<id>.tsv(.gz)")
    p_exp.add_argument("--calibration-model", default=None, help="Local path to calibration_model.json")
    p_exp.add_argument("--upstream-dir", default=None, help="Local cache/input directory for upstream dicts")
    p_exp.add_argument("--offline", action="store_true", help="Disable all HTTPS downloads")
    p_exp.add_argument("--mozc-id-def", default=None, help="Local path to Mozc id.def")
    p_exp.add_argument("--mozc-commit", default=None, help="Mozc git commit SHA for id.def lookup/provenance")
    p_exp.add_argument("--formats", default="f1,f2,f3", help="Comma-separated subset of f1,f2,f3")
    p_exp.add_argument("--id-policy", default="noun-general", choices=list(VALID_ID_POLICIES))
    p_exp.add_argument("--cost-floor", type=int, default=None, help="Override calibration floor cost")
    p_exp.add_argument("--cost-ceiling", type=int, default=None, help="Override calibration ceiling cost")
    p_exp.add_argument(
        "--cost-offset",
        type=int,
        default=0,
        help="Global additive OOV prior cost offset applied before clamping (default: 0)",
    )
    p_exp.add_argument("--max-fallback-ratio", type=float, default=0.001)
    p_exp.add_argument("--allow-mixed-scoring", action="store_true")
    p_exp.add_argument("--out-dir", required=True, help="Output bundle directory")

    p_val = sub.add_parser("validate", help="Run fail-closed V1-V8 validation on an export directory")
    p_val.add_argument("--dir", required=True, help="Export directory to validate")
    p_val.add_argument("--id-def", default=None, help="Optional Mozc id.def for V1 POS verification")
    p_val.add_argument("--upstream-dir", default=None, help="Optional upstream dict dir for V3 set parity")
    p_val.add_argument("--binary-dir", default=None, help="Optional local MYASRDIC v1 dir for V5 parity")
    p_val.add_argument("--check-release", default=None, help="Optional GitHub release tag for V5 parity")
    p_val.add_argument("--repo", default="kenichikurihara/jotinput")
    p_val.add_argument("--offline", action="store_true")

    p_ov = sub.add_parser("apply-overlay", help="Apply F2 LLM cost overlay to a merge-ut 5-col TSV file")
    p_ov.add_argument("--mergeut-file", required=True, help="Input 5-col TSV (.txt, .bz2, or .gz)")
    p_ov.add_argument("--overlay", nargs="+", required=True, help="One or more F2 overlay .tsv(.gz) files")
    p_ov.add_argument("--key", default="surface_mergeut", choices=["surface", "surface_mergeut"])
    p_ov.add_argument("--on-miss", default="keep", choices=["keep", "fail"])
    p_ov.add_argument("--max-miss-ratio", type=float, default=None)
    p_ov.add_argument("--report", default=None, help="Optional JSON path for coverage report")
    p_ov.add_argument("--out", required=True, help="Output 5-col TSV (.txt, .bz2, or .gz)")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> None:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    if args.command == "export":
        dicts = [x.strip() for x in args.dicts.split(",")] if args.dicts else None
        res = export_channel(
            channel=args.channel,
            out_dir=args.out_dir,
            dicts=dicts,
            release_tag=args.release_tag,
            calibration_from=args.calibration_from,
            repo=args.repo,
            scores_dir=args.scores_dir,
            calibration_model_path=args.calibration_model,
            upstream_dir=args.upstream_dir,
            offline=args.offline,
            mozc_id_def_path=args.mozc_id_def,
            mozc_commit=args.mozc_commit,
            formats=args.formats,
            id_policy=args.id_policy,
            cost_floor=args.cost_floor,
            cost_ceiling=args.cost_ceiling,
            cost_offset=args.cost_offset,
            max_fallback_ratio=args.max_fallback_ratio,
            allow_mixed_scoring=args.allow_mixed_scoring,
        )
        print(json.dumps({"counts": res["counts"], "channel": res["channel"], "dicts": res["dicts"]}, indent=2))
    elif args.command == "validate":
        res = validate_export_dir(
            export_dir=args.dir,
            id_def_path=args.id_def,
            upstream_dir=args.upstream_dir,
            binary_dir=args.binary_dir,
            check_release_tag=args.check_release,
            repo=args.repo,
            offline=args.offline,
        )
        print(json.dumps(res, indent=2))
    elif args.command == "apply-overlay":
        res = apply_overlay(
            mergeut_file=args.mergeut_file,
            overlay_paths=args.overlay,
            out_path=args.out,
            key_column=args.key,
            on_miss=args.on_miss,
            max_miss_ratio=args.max_miss_ratio,
            report_path=args.report,
        )
        print(json.dumps(res, indent=2))


if __name__ == "__main__":
    main()
