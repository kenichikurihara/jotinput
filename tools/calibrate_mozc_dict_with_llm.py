#!/usr/bin/env python3
"""
LLM-Calibrated Japanese Dictionary Weight Pipeline & MYASRDIC v1 Compiler (Option A).

Recalibrates unigram word costs for Japanese dictionaries (including unweighted
2-column reading/surface TSV dictionaries and heuristic-weighted Mozc-UT exports)
using an Apache-2.0 LLM (default: Qwen/Qwen3.5-2B) anchored strictly to Mozc OSS
CRF-trained unigram costs.

Mandatory License & CC BY-SA Isolation Guarantees:
1. Only `mozc_general` (Mozc OSS) may act as the calibration anchor.
   `jawiki` (Wikipedia / CC BY-SA 3.0 & 4.0) is NEVER permitted as a calibration anchor.
2. Every compiled MYASRDIC v1 binary (`dict_<id>.bin`) contains tokens from
   EXACTLY ONE dictionary source (`jawiki` is never merged with any other dict).
3. Score caches for `jawiki` are isolated from anchor score caches.
4. Every dictionary binary is accompanied by `LICENSE_dict_<id>.txt` with explicit
   attribution (including CC BY-SA 3.0/4.0 + Japanese Wikipedia notice for `jawiki`).
"""

import argparse
import bz2
import gzip
import hashlib
import http.client
import json
import math
import os
import shutil
import statistics
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

MAGIC_1 = 0x4D594153  # "MYAS"
MAGIC_2 = 0x52444943  # "RDIC"
VERSION = 1
HEADER_SIZE = 64
READING_ENTRY_SIZE = 12
TOKEN_ENTRY_SIZE = 12

POS_NOUN_GENERAL = 1851
POS_SYMBOL = 2632

DEFAULT_CONTEXT_PREFIX = "これは"
DEFAULT_MODEL_ID = "Qwen/Qwen3.5-2B"
DEFAULT_BIGRAM_MODEL_ID = "Qwen/Qwen3.5-2B (Q4_K_M bigram-factorized)"
DEFAULT_MODEL_LICENSE = "Apache-2.0"

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_GGUF_PATH = os.path.join(REPO_ROOT, "tools", "models", "Qwen3.5-2B-Q4_K_M.gguf")
DEFAULT_GGUF_URL = (
    "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf"
)
DEFAULT_GGUF_SHA256 = "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223"


def scoring_method_for_backend(backend: str) -> Optional[str]:
    b = (backend or "").strip()
    if b == "cached":
        return None
    if b == "llama_bigram":
        return "bigram_factorized"
    if b in ("hf", "llama_server", "llama_cpp"):
        return "exact_autoregressive"
    raise ValueError(f"Unsupported scoring backend: {backend!r}")


def infer_scoring_method_from_model_id(model_id: str) -> str:
    return "bigram_factorized" if "bigram" in (model_id or "").lower() else "exact_autoregressive"


class LicenseIsolationError(ValueError):
    """Raised whenever an operation would violate Wikipedia CC BY-SA isolation."""


@dataclass(frozen=True)
class DictionarySpec:
    source_id: str
    display_name: str
    share_alike: bool
    is_calibration_anchor: bool
    calibrate_by_default: bool
    release_channel: str
    license_spdx: str
    urls: Tuple[str, ...]
    compression: str  # "none", "bz2", "gz"
    is_special_emoji: bool = False


DICTIONARY_SPECS: Dict[str, DictionarySpec] = {
    "mozc_general": DictionarySpec(
        source_id="mozc_general",
        display_name="Mozc OSS General Vocabulary",
        share_alike=False,
        is_calibration_anchor=True,
        calibrate_by_default=False,
        release_channel="jp",
        license_spdx="BSD-3-Clause AND NAIST-2003 AND ICOT AND Public-Domain",
        urls=tuple(
            f"https://raw.githubusercontent.com/google/mozc/master/src/data/dictionary_oss/dictionary{i:02d}.txt"
            for i in range(10)
        ),
        compression="none",
    ),
    "sudachidict": DictionarySpec(
        source_id="sudachidict",
        display_name="SudachiDict Modern & Compound Vocabulary",
        share_alike=False,
        is_calibration_anchor=False,
        calibrate_by_default=True,
        release_channel="jp",
        license_spdx="Apache-2.0 AND BSD-3-Clause",
        urls=(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-sudachidict/master/mozcdic-ut-sudachidict.txt.bz2",
        ),
        compression="bz2",
    ),
    "place_names": DictionarySpec(
        source_id="place_names",
        display_name="Place Names, Stations & Postal Codes",
        share_alike=False,
        is_calibration_anchor=False,
        calibrate_by_default=True,
        release_channel="jp",
        license_spdx="Public-Domain AND Apache-2.0",
        urls=(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-place-names/master/mozcdic-ut-place-names.txt.bz2",
        ),
        compression="bz2",
    ),
    "personal_names": DictionarySpec(
        source_id="personal_names",
        display_name="Japanese Personal Names",
        share_alike=False,
        is_calibration_anchor=False,
        calibrate_by_default=True,
        release_channel="jp",
        license_spdx="Apache-2.0",
        urls=(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-personal-names/master/mozcdic-ut-personal-names.txt.bz2",
        ),
        compression="bz2",
    ),
    "emoji_symbols": DictionarySpec(
        source_id="emoji_symbols",
        display_name="Emoji, Emoticons, Symbols & Single Kanji",
        share_alike=False,
        is_calibration_anchor=False,
        calibrate_by_default=False,
        release_channel="jp",
        license_spdx="BSD-3-Clause",
        urls=(
            "https://raw.githubusercontent.com/google/mozc/master/src/data/emoji/emoji_data.tsv",
            "https://raw.githubusercontent.com/google/mozc/master/src/data/emoticon/emoticon.tsv",
            "https://raw.githubusercontent.com/google/mozc/master/src/data/single_kanji/single_kanji.tsv",
            "https://raw.githubusercontent.com/google/mozc/master/src/data/symbol/symbol.tsv",
        ),
        compression="none",
        is_special_emoji=True,
    ),
    "jawiki": DictionarySpec(
        source_id="jawiki",
        display_name="Japanese Wikipedia Entities",
        share_alike=True,
        is_calibration_anchor=False,
        calibrate_by_default=True,
        release_channel="jawiki",
        license_spdx="CC-BY-SA-3.0 OR CC-BY-SA-4.0",
        urls=(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-jawiki/master/mozcdic-ut-jawiki.txt.bz2",
        ),
        compression="bz2",
    ),
}


@dataclass
class TokenRecord:
    reading: str
    surface: str
    orig_cost: Optional[int]
    lid: int
    rid: int
    source_id: str
    cost: int = 8000


def get_dictionary_spec(source_id: str) -> DictionarySpec:
    spec = DICTIONARY_SPECS.get(source_id)
    if spec is None:
        raise ValueError(f"Unknown dictionary source_id {source_id!r}. Valid: {sorted(DICTIONARY_SPECS.keys())}")
    return spec


def assert_calibration_anchor_safe(source_id: str, share_alike: Optional[bool] = None) -> None:
    """Rejects any ShareAlike or non-Mozc-OSS dictionary from acting as a calibration anchor."""
    if share_alike is True:
        raise LicenseIsolationError(
            f"Refusing ShareAlike source {source_id!r} as calibration anchor to prevent CC BY-SA propagation."
        )
    spec = DICTIONARY_SPECS.get(source_id)
    if spec is not None and spec.share_alike:
        raise LicenseIsolationError(
            f"Refusing ShareAlike dictionary {source_id!r} ({spec.license_spdx}) as calibration anchor."
        )
    if source_id != "mozc_general":
        raise LicenseIsolationError(
            f"Only 'mozc_general' (Mozc OSS) is permitted as calibration anchor; got {source_id!r}."
        )


def assert_single_dictionary_binary_isolation(source_ids: Iterable[str]) -> str:
    """Ensures every compiled MYASRDIC binary originates from strictly one dictionary source."""
    unique = {s for s in source_ids if s}
    if not unique:
        raise LicenseIsolationError("Refusing to compile binary dictionary with empty source_id set.")
    if len(unique) > 1:
        has_sa = any((DICTIONARY_SPECS.get(s) and DICTIONARY_SPECS[s].share_alike) or s == "jawiki" for s in unique)
        detail = " (CC BY-SA ShareAlike contamination prevented)" if has_sa else ""
        raise LicenseIsolationError(
            f"Refusing to merge multiple dictionaries into one MYASRDIC binary{detail}: {sorted(unique)}"
        )
    return next(iter(unique))


def assert_score_cache_isolated(
    anchor_cache_path: str, target_cache_path: str, target_source_id: str
) -> None:
    """Prevents Wikipedia surface scores from sharing or polluting the anchor score cache."""
    spec = DICTIONARY_SPECS.get(target_source_id)
    is_sa = (target_source_id == "jawiki") or (spec is not None and spec.share_alike)
    if is_sa and os.path.abspath(anchor_cache_path) == os.path.abspath(target_cache_path):
        raise LicenseIsolationError(
            f"ShareAlike dictionary {target_source_id!r} must use an isolated score cache path "
            f"(cannot share {anchor_cache_path!r} with calibration anchor)."
        )


def build_dictionary_license_text(
    source_id: str,
    model_id: str = DEFAULT_MODEL_ID,
    model_license: str = DEFAULT_MODEL_LICENSE,
    calibrated: bool = False,
    output_format: str = "myasrdic_v1",
) -> str:
    if output_format not in ("myasrdic_v1", "mozc_llmcost"):
        raise ValueError(
            f"Unsupported output_format {output_format!r}. Expected 'myasrdic_v1' or 'mozc_llmcost'."
        )
    spec = get_dictionary_spec(source_id)
    cal_line = (
        f"Cost Calibration: Unigram costs recalibrated using {model_id} ({model_license}) "
        "anchored exclusively to Mozc OSS CRF costs (no ShareAlike data used during calibration).\n"
        if calibrated
        else "Cost Weights: Preserved from upstream dictionary / standard rule defaults.\n"
    )
    if output_format == "mozc_llmcost":
        file_line = (
            f"Exported Files: mozcdic-llmcost-{source_id}.txt.bz2, "
            f"mozc-llmcost-overlay-{source_id}.tsv.gz"
        )
        mod_desc = (
            "Replaced cost column with LLM-calibrated integer unigram costs (i16) "
            "in Mozc 5-column TSV / overlay format; normalized readings (Katakana -> Hiragana) "
            "and sorted deterministically in UTF-8 byte order."
        )
        if source_id == "jawiki":
            return (
                "JotInput Standalone Dictionary License & Attribution Notice (jawiki)\n"
                "=====================================================================\n\n"
                f"{file_line}\n"
                "License: Creative Commons Attribution-ShareAlike 3.0 Unported / 4.0 International (CC BY-SA 3.0 / 4.0)\n"
                f"{cal_line}\n"
                "Attribution & ShareAlike Notice:\n"
                "- Derived from Japanese Wikipedia (https://ja.wikipedia.org/) contributors via\n"
                "  utuhiro78/mozcdic-ut-jawiki (https://github.com/utuhiro78/mozcdic-ut-jawiki).\n"
                "- Because Japanese Wikipedia content is licensed under CC BY-SA 3.0/4.0, this export\n"
                "  is distributed strictly in isolation on the dedicated `mozc-llmcost-jawiki-*` channel\n"
                "  and MUST NOT be merged into permissive dictionary exports.\n"
                "- Modifications in this export relative to upstream `mozcdic-ut-jawiki.txt.bz2`:\n"
                f"  1. {mod_desc}\n"
            )
        if source_id == "sudachidict":
            return (
                "JotInput Dictionary License & Attribution Notice (sudachidict)\n"
                "==============================================================\n\n"
                f"{file_line}\n"
                f"License: {spec.license_spdx}\n"
                f"{cal_line}\n"
                "Upstream Attributions:\n"
                "- Converted from WorksApplications SudachiDict (Apache License 2.0)\n"
                "  via utuhiro78/mozcdic-ut-sudachidict (https://github.com/utuhiro78/mozcdic-ut-sudachidict).\n"
                "- Portions of SudachiDict include UniDic (Copyright 2011-2013 The UniDic Consortium, BSD-3-Clause)\n"
                "  and mecab-unidic-neologd (Copyright 2015-2019 Toshinori Sato, Apache License 2.0).\n"
                f"- Modifications: {mod_desc}\n"
            )
        if source_id == "place_names":
            return (
                "JotInput Dictionary License & Attribution Notice (place_names)\n"
                "==============================================================\n\n"
                f"{file_line}\n"
                f"License: {spec.license_spdx}\n"
                f"{cal_line}\n"
                "Upstream Attributions:\n"
                "- Postal/place entries derived from Japan Post ZIP code data (Public Domain)\n"
                "  via utuhiro78/mozcdic-ut-place-names (https://github.com/utuhiro78/mozcdic-ut-place-names).\n"
                f"- Modifications: {mod_desc}\n"
            )
        if source_id == "personal_names":
            return (
                "JotInput Dictionary License & Attribution Notice (personal_names)\n"
                "=================================================================\n\n"
                f"{file_line}\n"
                f"License: {spec.license_spdx}\n"
                f"{cal_line}\n"
                "Upstream Attributions:\n"
                "- utuhiro78/mozcdic-ut-personal-names (Apache License 2.0)\n"
                "  https://github.com/utuhiro78/mozcdic-ut-personal-names\n"
                f"- Modifications: {mod_desc}\n"
            )
        return (
            f"JotInput Dictionary License & Attribution Notice ({source_id})\n"
            "================================================================\n\n"
            f"{file_line}\n"
            f"License: {spec.license_spdx}\n"
            f"{cal_line}\n"
            "Upstream Attributions:\n"
            "- See upstream dictionary specification and manifest.\n"
            f"- Modifications: {mod_desc}\n"
        )

    if source_id == "jawiki":
        return (
            "JotInput Standalone Dictionary License & Attribution Notice (jawiki)\n"
            "=====================================================================\n\n"
            "Binary File: dict_jawiki.bin / dict_jawiki.bin.gz\n"
            "License: Creative Commons Attribution-ShareAlike 3.0 Unported / 4.0 International (CC BY-SA 3.0 / 4.0)\n"
            f"{cal_line}\n"
            "Attribution & ShareAlike Notice:\n"
            "- Derived from Japanese Wikipedia (https://ja.wikipedia.org/) contributors via\n"
            "  utuhiro78/mozcdic-ut-jawiki (https://github.com/utuhiro78/mozcdic-ut-jawiki).\n"
            "- Because Japanese Wikipedia content is licensed under CC BY-SA 3.0/4.0, this compiled\n"
            "  dictionary binary is distributed strictly in isolation on the dedicated\n"
            "  `lexicon-jawiki-*` channel and MUST NOT be merged into permissive dictionary binaries.\n"
            "- Modifications in this binary relative to upstream `mozcdic-ut-jawiki.txt.bz2`:\n"
            "  1. Recalibrated unigram integer token costs (i16) in MYASRDIC v1 format.\n"
            "  2. Normalized readings (Katakana -> Hiragana) and UTF-8 sorted index layout.\n"
        )
    if source_id == "mozc_general":
        return (
            "JotInput Dictionary License & Attribution Notice (mozc_general)\n"
            "===============================================================\n\n"
            "Binary File: dict_mozc_general.bin / dict_mozc_general.bin.gz\n"
            f"License: {spec.license_spdx}\n"
            f"{cal_line}\n"
            "Upstream Attributions:\n"
            "- Mozc: Copyright (c) 2010-2026 Google Inc. / Google LLC (3-Clause BSD License)\n"
            "  https://github.com/google/mozc\n"
            "- IPAdic: Copyright 2000-2003 Nara Institute of Science and Technology (NAIST). All Rights Reserved.\n"
            "- ICOT Free Software NO WARRANTY terms apply to portions derived from ICOT dictionaries.\n"
            "- Okinawa Dictionary: Public Domain Data.\n"
        )
    if source_id == "sudachidict":
        return (
            "JotInput Dictionary License & Attribution Notice (sudachidict)\n"
            "==============================================================\n\n"
            "Binary File: dict_sudachidict.bin / dict_sudachidict.bin.gz\n"
            f"License: {spec.license_spdx}\n"
            f"{cal_line}\n"
            "Upstream Attributions:\n"
            "- Converted from WorksApplications SudachiDict (Apache License 2.0)\n"
            "  via utuhiro78/mozcdic-ut-sudachidict (https://github.com/utuhiro78/mozcdic-ut-sudachidict).\n"
            "- Portions of SudachiDict include UniDic (Copyright 2011-2013 The UniDic Consortium, BSD-3-Clause)\n"
            "  and mecab-unidic-neologd (Copyright 2015-2019 Toshinori Sato, Apache License 2.0).\n"
            "- Modifications: Recalibrated unigram costs (i16) and compiled to MYASRDIC v1.\n"
        )
    if source_id == "place_names":
        return (
            "JotInput Dictionary License & Attribution Notice (place_names)\n"
            "==============================================================\n\n"
            "Binary File: dict_place_names.bin / dict_place_names.bin.gz\n"
            f"License: {spec.license_spdx}\n"
            f"{cal_line}\n"
            "Upstream Attributions:\n"
            "- Postal/place entries derived from Japan Post ZIP code data (Public Domain)\n"
            "  via utuhiro78/mozcdic-ut-place-names (https://github.com/utuhiro78/mozcdic-ut-place-names).\n"
            "- Modifications: Recalibrated unigram costs (i16) and compiled to MYASRDIC v1.\n"
        )
    if source_id == "personal_names":
        return (
            "JotInput Dictionary License & Attribution Notice (personal_names)\n"
            "=================================================================\n\n"
            "Binary File: dict_personal_names.bin / dict_personal_names.bin.gz\n"
            f"License: {spec.license_spdx}\n"
            f"{cal_line}\n"
            "Upstream Attributions:\n"
            "- utuhiro78/mozcdic-ut-personal-names (Apache License 2.0)\n"
            "  https://github.com/utuhiro78/mozcdic-ut-personal-names\n"
            "- Modifications: Recalibrated unigram costs (i16) and compiled to MYASRDIC v1.\n"
        )
    return (
        f"JotInput Dictionary License & Attribution Notice ({source_id})\n"
        "================================================================\n\n"
        f"Binary File: dict_{source_id}.bin / dict_{source_id}.bin.gz\n"
        f"License: {spec.license_spdx}\n"
        f"{cal_line}\n"
        "Upstream Attributions:\n"
        "- Mozc Emoji/Emoticon/SingleKanji/Symbol data: Copyright (c) 2010-2026 Google LLC (3-Clause BSD License)\n"
        "  https://github.com/google/mozc\n"
    )


def normalize_reading(text: str) -> str:
    """Matches JapaneseKanaUtils.normalizeReading (trim + full-width Katakana -> Hiragana)."""
    trimmed = text.strip()
    out = []
    for ch in trimmed:
        code = ord(ch)
        if 0x30A1 <= code <= 0x30F6:
            out.append(chr(code - 0x60))
        else:
            out.append(ch)
    return "".join(out)


def _open_text_lines(path: str) -> Iterable[str]:
    lower = path.lower()
    if lower.endswith(".bz2"):
        with bz2.open(path, "rt", encoding="utf-8", errors="replace") as f:
            for line in f:
                yield line
    elif lower.endswith(".gz"):
        with gzip.open(path, "rt", encoding="utf-8", errors="replace") as f:
            for line in f:
                yield line
    else:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                yield line


def _parse_int_or_none(raw: str) -> Optional[int]:
    s = raw.strip()
    if not s:
        return None
    try:
        return int(s)
    except ValueError:
        return None


def parse_dictionary_file(
    path: str, source_id: str, url_hint: Optional[str] = None
) -> List[TokenRecord]:
    """
    Parses weighted Mozc 5-column TSV, unweighted 2-column (reading\\tsurface) TSV,
    3-column TSV, or Mozc emoji/symbol special TSV files.
    """
    get_dictionary_spec(source_id)
    hint = (url_hint or path).lower()
    records: List[TokenRecord] = []

    for raw_line in _open_text_lines(path):
        trimmed = raw_line.strip()
        if not trimmed or trimmed.startswith("#"):
            continue
        parts = trimmed.split("\t")

        if source_id == "emoji_symbols":
            if "emoji_data.tsv" in hint:
                if len(parts) >= 3:
                    emoji = parts[1].strip()
                    for r in parts[2].split(" "):
                        norm = normalize_reading(r)
                        if norm and emoji:
                            records.append(
                                TokenRecord(norm, emoji, 5500, POS_SYMBOL, POS_SYMBOL, source_id, 5500)
                            )
                continue
            if "emoticon.tsv" in hint:
                if len(parts) >= 2:
                    emoticon = parts[0].strip()
                    for r in parts[1].split(" "):
                        norm = normalize_reading(r)
                        if norm and emoticon:
                            records.append(
                                TokenRecord(norm, emoticon, 4500, POS_SYMBOL, POS_SYMBOL, source_id, 4500)
                            )
                continue
            if "single_kanji.tsv" in hint:
                if len(parts) >= 2:
                    reading = normalize_reading(parts[0])
                    kanji_str = parts[1].strip()
                    if reading:
                        for idx, ch in enumerate(kanji_str):
                            kcost = min(14000, 7500 + idx * 120)
                            records.append(
                                TokenRecord(
                                    reading, ch, kcost, POS_NOUN_GENERAL, POS_NOUN_GENERAL, source_id, kcost
                                )
                            )
                continue
            if "symbol.tsv" in hint:
                if len(parts) >= 2:
                    reading = normalize_reading(parts[0])
                    symbol = parts[1].strip()
                    if reading and symbol:
                        records.append(
                            TokenRecord(reading, symbol, 4000, POS_SYMBOL, POS_SYMBOL, source_id, 4000)
                        )
                continue

        if len(parts) >= 5:
            reading = normalize_reading(parts[0])
            lid_raw = _parse_int_or_none(parts[1])
            rid_raw = _parse_int_or_none(parts[2])
            lid = lid_raw if (lid_raw is not None and lid_raw > 0) else POS_NOUN_GENERAL
            rid = rid_raw if (rid_raw is not None and rid_raw > 0) else POS_NOUN_GENERAL
            orig_cost = _parse_int_or_none(parts[3])
            surface = parts[4].strip()
            if reading and surface:
                eff_cost = orig_cost if orig_cost is not None else 8000
                records.append(TokenRecord(reading, surface, orig_cost, lid, rid, source_id, eff_cost))
        elif len(parts) >= 2:
            reading = normalize_reading(parts[0])
            surface = parts[1].strip()
            orig_cost = _parse_int_or_none(parts[2]) if len(parts) >= 3 else None
            if reading and surface:
                eff_cost = orig_cost if orig_cost is not None else 6000
                records.append(
                    TokenRecord(
                        reading, surface, orig_cost, POS_NOUN_GENERAL, POS_NOUN_GENERAL, source_id, eff_cost
                    )
                )

    return records


def _is_gzip_file(path: str) -> bool:
    if path.lower().endswith(".gz"):
        return True
    try:
        with open(path, "rb") as fb:
            return fb.read(2) == b"\x1f\x8b"
    except OSError:
        return False


def _open_cache_text(path: str):
    if _is_gzip_file(path):
        return gzip.open(path, "rt", encoding="utf-8", errors="replace")
    return open(path, "r", encoding="utf-8", errors="replace")


def parse_score_cache_lines(lines: Iterable[str]) -> Tuple[Dict[str, Tuple[float, int]], Dict[str, str]]:
    """Parses score TSV lines (`surface\\tnll\\tn_tokens`) along with `# key=value` headers."""
    scores: Dict[str, Tuple[float, int]] = {}
    meta: Dict[str, str] = {}
    for line in lines:
        stripped = line.rstrip("\r\n")
        if not stripped:
            continue
        if stripped.startswith("#"):
            body = stripped[1:].strip()
            if body.startswith("surface\t"):
                continue
            tab_parts = stripped.split("\t")
            if len(tab_parts) >= 2:
                try:
                    nll = float(tab_parts[1])
                except ValueError:
                    nll = math.nan
                if math.isfinite(nll):
                    n_tok = 1
                    if len(tab_parts) >= 3:
                        try:
                            n_tok = max(1, int(tab_parts[2]))
                        except ValueError:
                            n_tok = 1
                    scores[tab_parts[0]] = (max(0.0, nll), n_tok)
                    continue
            if "=" in body and "\t" not in body:
                k, v = body.split("=", 1)
                k_clean = k.strip()
                if k_clean and " " not in k_clean:
                    meta[k_clean] = v.strip()
            continue
        parts = stripped.split("\t")
        if len(parts) < 2:
            continue
        surface = parts[0]
        try:
            nll = float(parts[1])
        except ValueError:
            continue
        if not math.isfinite(nll):
            continue
        n_tok = 1
        if len(parts) >= 3:
            try:
                n_tok = max(1, int(parts[2]))
            except ValueError:
                n_tok = 1
        scores[surface] = (max(0.0, nll), n_tok)
    return scores, meta


def load_score_cache_with_meta(path: str) -> Tuple[Dict[str, Tuple[float, int]], Dict[str, str]]:
    """Loads cached LLM surface NLL scores and `# key=value` metadata from `.tsv` or `.tsv.gz`."""
    if not path or not os.path.isfile(path):
        return {}, {}
    with _open_cache_text(path) as f:
        return parse_score_cache_lines(f)


def load_score_cache(path: str) -> Dict[str, Tuple[float, int]]:
    """Loads cached LLM surface NLL scores (`surface\\tnll\\tn_tokens`) from `.tsv` or `.tsv.gz`."""
    scores, _ = load_score_cache_with_meta(path)
    return scores


def resolve_score_cache_path(scores_dir: str, source_id: str) -> str:
    """Prefers plain `.tsv` cache if present, else `.tsv.gz`, otherwise returns default `.tsv` path."""
    tsv_path = os.path.join(scores_dir, f"scores_{source_id}.tsv")
    gz_path = os.path.join(scores_dir, f"scores_{source_id}.tsv.gz")
    if os.path.isfile(tsv_path):
        return tsv_path
    if os.path.isfile(gz_path):
        return gz_path
    return tsv_path


def _format_score_header_lines(meta: Optional[Dict[str, str]]) -> List[str]:
    lines: List[str] = []
    if meta:
        ordered_keys = ["score_cache_version", "model_id", "scoring_method", "context_prefix"]
        seen = set()
        for k in ordered_keys + sorted(meta.keys()):
            if k in seen:
                continue
            seen.add(k)
            val = meta.get(k)
            if val is not None and str(val).strip() != "":
                clean_v = str(val).replace("\r", " ").replace("\n", " ").strip()
                lines.append(f"# {k}={clean_v}\n")
    lines.append("# surface\tnll\tn_tokens\n")
    return lines


def write_score_cache(
    path: str,
    scores: Dict[str, Tuple[float, int]],
    meta: Optional[Dict[str, str]] = None,
    active_surfaces: Optional[Iterable[str]] = None,
) -> dict:
    """
    Atomically writes deterministically UTF-8-sorted score cache (`.tsv` or deterministic `.tsv.gz`).
    If `active_surfaces` is supplied, deleted upstream surfaces are pruned on write.
    """
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    active_set = {s for s in active_surfaces if s} if active_surfaces is not None else None
    pruned = 0
    if active_set is not None:
        keys = []
        for s in scores.keys():
            if s in active_set:
                keys.append(s)
            else:
                pruned += 1
    else:
        keys = list(scores.keys())
    keys.sort(key=lambda s: s.encode("utf-8"))

    eff_meta = dict(meta or {})
    if eff_meta and "score_cache_version" not in eff_meta:
        eff_meta["score_cache_version"] = "1"
    header_lines = _format_score_header_lines(eff_meta if eff_meta else None)

    tmp_path = f"{path}.tmp"
    if path.lower().endswith(".gz"):
        with open(tmp_path, "wb") as raw_out:
            with gzip.GzipFile(filename="", mode="wb", compresslevel=9, fileobj=raw_out, mtime=0) as gz:
                for hline in header_lines:
                    gz.write(hline.encode("utf-8"))
                for surface in keys:
                    nll, n_tok = scores[surface]
                    safe_surf = surface.replace("\t", " ").replace("\n", " ").replace("\r", " ")
                    gz.write(f"{safe_surf}\t{float(nll):.6f}\t{max(1, int(n_tok))}\n".encode("utf-8"))
    else:
        with open(tmp_path, "w", encoding="utf-8") as f:
            for hline in header_lines:
                f.write(hline)
            for surface in keys:
                nll, n_tok = scores[surface]
                safe_surf = surface.replace("\t", " ").replace("\n", " ").replace("\r", " ")
                f.write(f"{safe_surf}\t{float(nll):.6f}\t{max(1, int(n_tok))}\n")
    os.replace(tmp_path, path)
    return {"written": len(keys), "pruned": pruned}


def append_score_cache(
    path: str,
    rows: Iterable[Tuple[str, float, int]],
    meta: Optional[Dict[str, str]] = None,
) -> None:
    row_list = list(rows)
    if path.lower().endswith(".gz"):
        existing, existing_meta = load_score_cache_with_meta(path)
        for surface, nll, n_tokens in row_list:
            existing[surface] = (max(0.0, float(nll)), max(1, int(n_tokens)))
        merged_meta = dict(meta or {})
        merged_meta.update(existing_meta)
        write_score_cache(path, existing, meta=merged_meta or None)
        return
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    need_header = not os.path.isfile(path) or os.path.getsize(path) == 0
    with open(path, "a", encoding="utf-8") as f:
        if need_header:
            for hline in _format_score_header_lines(meta):
                f.write(hline)
        for surface, nll, n_tokens in row_list:
            safe_surf = surface.replace("\t", " ").replace("\n", " ").replace("\r", " ")
            f.write(f"{safe_surf}\t{float(nll):.6f}\t{max(1, int(n_tokens))}\n")


def assert_score_cache_compatible(
    cache_meta: Dict[str, str],
    backend: str,
    context_prefix: str,
    allow_mixed: bool = False,
) -> None:
    """
    Fail-closed guard preventing mixing incompatible scoring methods (e.g., bigram_factorized
    vs exact_autoregressive) or context prefixes unless explicitly permitted.
    """
    if allow_mixed or backend == "cached" or not cache_meta:
        return
    expected_method = scoring_method_for_backend(backend)
    existing_method = (cache_meta.get("scoring_method") or "").strip()
    if expected_method and existing_method and existing_method != expected_method:
        raise ValueError(
            f"Incompatible score cache scoring_method={existing_method!r} for backend={backend!r} "
            f"(expected {expected_method!r}); pass allow_mixed_scoring=True to override."
        )
    existing_prefix = cache_meta.get("context_prefix")
    if existing_prefix is not None and existing_prefix != "" and existing_prefix != context_prefix:
        raise ValueError(
            f"Incompatible score cache context_prefix={existing_prefix!r} "
            f"(expected {context_prefix!r}); pass allow_mixed_scoring=True to override."
        )


def compute_surface_diff(
    surfaces: Sequence[str], cached: Dict[str, Tuple[float, int]]
) -> dict:
    """Computes added, unchanged/cached, and removed unique surface sets for differential scoring."""
    unique_surfaces = sorted({s for s in surfaces if s})
    unique_set = set(unique_surfaces)
    added = [s for s in unique_surfaces if s not in cached]
    removed = sorted(s for s in cached.keys() if s not in unique_set)
    cached_hits = len(unique_surfaces) - len(added)
    hit_rate = (cached_hits / len(unique_surfaces)) if unique_surfaces else 1.0
    return {
        "totalUniqueSurfaces": len(unique_surfaces),
        "cachedHits": cached_hits,
        "addedCount": len(added),
        "removedCount": len(removed),
        "cacheHitRate": round(hit_rate, 6),
        "needsScoring": bool(added),
        "addedSurfaces": added,
        "removedSurfaces": removed,
    }


def _shard_slice(items: List[str], shard_index: int, shard_count: int) -> List[str]:
    if shard_count <= 1:
        return items
    if shard_index < 0 or shard_index >= shard_count:
        raise ValueError(f"Invalid shard {shard_index}/{shard_count}")
    return [item for idx, item in enumerate(items) if (idx % shard_count) == shard_index]


def _score_with_llama_server(
    surfaces: Sequence[str],
    context_prefix: str,
    server_url: str,
) -> Iterable[Tuple[str, float, int]]:
    parsed = urllib.parse.urlparse(server_url)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise ValueError(f"Invalid llama.cpp server URL: {server_url!r}")

    base = server_url.rstrip("/")
    # Measure token count of context prefix once via /tokenize
    req_tok = urllib.request.Request(
        f"{base}/tokenize",
        data=json.dumps({"content": context_prefix}).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    prefix_token_count = 0
    try:
        with urllib.request.urlopen(req_tok, timeout=30) as resp:
            tok_data = json.loads(resp.read().decode("utf-8"))
            prefix_token_count = len(tok_data.get("tokens") or [])
    except Exception:
        prefix_token_count = 0

    for surface in surfaces:
        payload = {
            "prompt": f"{context_prefix}{surface}",
            "n_predict": 0,
            "cache_prompt": True,
            "n_probs": 1,
            "echo": True,
        }
        req = urllib.request.Request(
            f"{base}/completion",
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=60) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        probs = data.get("completion_probabilities") or data.get("probs") or []
        suffix_probs = probs[prefix_token_count:] if prefix_token_count < len(probs) else probs[-1:]
        nll = 0.0
        n_tok = 0
        for entry in suffix_probs:
            logprob = entry.get("logprob")
            if logprob is None and isinstance(entry.get("probs"), list) and entry["probs"]:
                logprob = entry["probs"][0].get("logprob")
                if logprob is None and entry["probs"][0].get("prob", 0.0) > 0.0:
                    logprob = math.log(entry["probs"][0]["prob"])
            if logprob is not None:
                nll += max(0.0, -float(logprob))
                n_tok += 1
        if n_tok > 0:
            yield (surface, nll, n_tok)


def _score_with_hf(
    surfaces: Sequence[str],
    model_id: str,
    context_prefix: str,
    batch_size: int = 128,
    dtype_str: str = "auto",
) -> Iterable[Tuple[str, float, int]]:
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    if torch.cuda.is_available():
        device = "cuda"
        torch_dtype = torch.bfloat16 if dtype_str == "auto" else getattr(torch, dtype_str)
    else:
        device = "cpu"
        torch_dtype = torch.float32 if dtype_str == "auto" else getattr(torch, dtype_str)

    tokenizer = AutoTokenizer.from_pretrained(model_id, trust_remote_code=False)
    if tokenizer.pad_token_id is None:
        tokenizer.pad_token_id = tokenizer.eos_token_id
    model = AutoModelForCausalLM.from_pretrained(
        model_id,
        torch_dtype=torch_dtype,
        trust_remote_code=False,
    ).to(device)
    model.eval()

    prefix_ids = tokenizer.encode(context_prefix, add_special_tokens=True)
    prefix_len = len(prefix_ids)
    prefix_tensor = torch.tensor([prefix_ids], dtype=torch.long, device=device)

    with torch.no_grad():
        prefix_out = model(input_ids=prefix_tensor, use_cache=True)
        prefix_last_log_probs = torch.log_softmax(prefix_out.logits[:, -1, :].float(), dim=-1)
        prefix_past = prefix_out.past_key_values

    for start in range(0, len(surfaces), max(1, batch_size)):
        batch_surfaces = list(surfaces[start : start + max(1, batch_size)])
        tok_seqs = [tokenizer.encode(s, add_special_tokens=False) for s in batch_surfaces]
        non_empty = [(s, seq) for s, seq in zip(batch_surfaces, tok_seqs) if len(seq) > 0]
        if not non_empty:
            continue

        max_len = max(len(seq) for _, seq in non_empty)
        bsz = len(non_empty)
        pad_id = tokenizer.pad_token_id or 0

        if max_len == 1:
            # 1-token surfaces can be scored directly from cached prefix logits with 0 forward passes!
            for s, seq in non_empty:
                lp = float(prefix_last_log_probs[0, seq[0]].item())
                yield (s, max(0.0, -lp), 1)
            continue

        # Multi-token surfaces: score full sequence [prefix + suffix] in batched forward pass
        full_len = prefix_len + max_len
        input_ids = torch.full((bsz, full_len), pad_id, dtype=torch.long, device=device)
        attn_mask = torch.zeros((bsz, full_len), dtype=torch.long, device=device)
        for row_idx, (_, seq) in enumerate(non_empty):
            full = prefix_ids + seq
            input_ids[row_idx, : len(full)] = torch.tensor(full, dtype=torch.long, device=device)
            attn_mask[row_idx, : len(full)] = 1

        with torch.no_grad():
            outputs = model(input_ids=input_ids, attention_mask=attn_mask, use_cache=False)
            logits = outputs.logits.float()
            # Logit at position (prefix_len - 1 + j) predicts token seq[j]
            for row_idx, (s, seq) in enumerate(non_empty):
                nll = 0.0
                for j, tok_id in enumerate(seq):
                    pos = prefix_len - 1 + j
                    row_lp = torch.log_softmax(logits[row_idx, pos, :], dim=-1)[tok_id]
                    nll += max(0.0, -float(row_lp.item()))
                yield (s, nll, len(seq))


def _score_with_llama_cpp(
    surfaces: Sequence[str],
    model_path: str,
    context_prefix: str,
    n_threads: int = 4,
) -> Iterable[Tuple[str, float, int]]:
    from llama_cpp import Llama

    llm = Llama(model_path=model_path, n_ctx=256, n_threads=n_threads, logits_all=True, verbose=False)
    prefix_tokens = llm.tokenize(context_prefix.encode("utf-8"), add_bos=True)
    prefix_len = len(prefix_tokens)

    for surface in surfaces:
        surf_tokens = llm.tokenize(surface.encode("utf-8"), add_bos=False)
        if not surf_tokens:
            continue
        llm.reset()
        llm.eval(prefix_tokens + surf_tokens)
        nll = 0.0
        for j, tok_id in enumerate(surf_tokens):
            logits = llm.scores[prefix_len - 1 + j]
            max_l = max(logits)
            log_denom = max_l + math.log(sum(math.exp(v - max_l) for v in logits))
            nll += max(0.0, -(float(logits[tok_id]) - log_denom))
        yield (surface, nll, len(surf_tokens))


def _resolve_llama_bigram_bin(scorer_bin: Optional[str] = None) -> str:
    candidates = [
        scorer_bin,
        os.path.join(REPO_ROOT, "tools", "qwen_bigram_scorer"),
        "/tmp/llama_host_build/qwen_bigram_scorer",
    ]
    for cand in candidates:
        if cand and os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    raise FileNotFoundError(
        "Compiled C++ bigram scorer `tools/qwen_bigram_scorer` not found or not executable. "
        "Build it with `./tools/build_qwen_bigram_scorer.sh` or pass `--scorer-bin`."
    )


def _score_with_llama_bigram(
    surfaces: Sequence[str],
    gguf_path: str = DEFAULT_GGUF_PATH,
    context_prefix: str = DEFAULT_CONTEXT_PREFIX,
    scorer_bin: Optional[str] = None,
    threads: Optional[int] = None,
    pair_cache_path: Optional[str] = None,
    label: str = "DIFF",
) -> Iterable[Tuple[str, float, int]]:
    clean_surfaces = [s for s in surfaces if s]
    if not clean_surfaces:
        return
    resolved_bin = _resolve_llama_bigram_bin(scorer_bin)
    if not gguf_path or not os.path.isfile(gguf_path):
        raise FileNotFoundError(
            f"Missing Qwen3.5-2B GGUF model at {gguf_path!r}; download Qwen3.5-2B-Q4_K_M.gguf or pass --gguf-path."
        )

    with tempfile.TemporaryDirectory(prefix="qwen_bigram_diff_") as tmpdir:
        in_txt = os.path.join(tmpdir, "missing_surfaces.txt")
        out_tsv = os.path.join(tmpdir, "scored_surfaces.tsv")
        with open(in_txt, "w", encoding="utf-8") as f_in:
            for s in clean_surfaces:
                safe = s.replace("\r", " ").replace("\n", " ").strip()
                if safe:
                    f_in.write(safe + "\n")

        cmd = [
            resolved_bin,
            "--model",
            gguf_path,
            "--prefix",
            context_prefix,
            "--label",
            label,
            "--dict",
            f"{label}:{in_txt}:{out_tsv}",
        ]
        if threads is not None:
            cmd.extend(["--threads", str(max(1, int(threads)))])
        if pair_cache_path:
            os.makedirs(os.path.dirname(os.path.abspath(pair_cache_path)), exist_ok=True)
            cmd.extend(["--checkpoint", pair_cache_path])

        proc = subprocess.run(cmd, stdout=sys.stderr, stderr=sys.stderr, text=True)
        if proc.returncode != 0:
            raise RuntimeError(f"qwen_bigram_scorer exited with code {proc.returncode}")

        scored_map, _ = load_score_cache_with_meta(out_tsv)
        for s in clean_surfaces:
            key = s.replace("\r", " ").replace("\n", " ").strip()
            entry = scored_map.get(key)
            if entry is not None:
                yield (s, entry[0], entry[1])


def _score_channel_batch_with_llama_bigram(
    dict_surfaces: Dict[str, Sequence[str]],
    gguf_path: str = DEFAULT_GGUF_PATH,
    context_prefix: str = DEFAULT_CONTEXT_PREFIX,
    scorer_bin: Optional[str] = None,
    threads: Optional[int] = None,
    pair_cache_path: Optional[str] = None,
    label: str = "JP",
) -> Dict[str, List[Tuple[str, float, int]]]:
    """
    Runs a single qwen_bigram_scorer invocation across multiple permissive dictionary
    surface lists (--dict <id>:<in_txt>:<out_tsv>) so GGUF loading and KV prefix seeding
    happen only once per run. Strictly forbids CC BY-SA 'jawiki' in a permissive batch.
    """
    clean_by_dict: Dict[str, List[str]] = {}
    for sid, surfaces in dict_surfaces.items():
        spec = DICTIONARY_SPECS.get(sid)
        if sid == "jawiki" or (spec and spec.share_alike):
            raise LicenseIsolationError(
                f"ShareAlike dictionary {sid!r} cannot be batched into permissive channel {label!r}."
            )
        clean = [s for s in surfaces if s]
        if clean:
            clean_by_dict[sid] = clean

    if not clean_by_dict:
        return {}
    if pair_cache_path and "jawiki" in os.path.basename(pair_cache_path).lower():
        raise LicenseIsolationError(
            f"Permissive channel batch {label!r} cannot write to ShareAlike checkpoint {pair_cache_path!r}."
        )

    resolved_bin = _resolve_llama_bigram_bin(scorer_bin)
    if not gguf_path or not os.path.isfile(gguf_path):
        raise FileNotFoundError(
            f"Missing Qwen3.5-2B GGUF model at {gguf_path!r}; download Qwen3.5-2B-Q4_K_M.gguf or pass --gguf-path."
        )

    with tempfile.TemporaryDirectory(prefix="qwen_bigram_batch_") as tmpdir:
        cmd = [
            resolved_bin,
            "--model",
            gguf_path,
            "--prefix",
            context_prefix,
            "--label",
            label,
        ]
        out_paths: Dict[str, str] = {}
        for sid, clean in clean_by_dict.items():
            in_txt = os.path.join(tmpdir, f"uniq_{sid}.txt")
            out_tsv = os.path.join(tmpdir, f"scored_{sid}.tsv")
            with open(in_txt, "w", encoding="utf-8") as f_in:
                for s in clean:
                    safe = s.replace("\r", " ").replace("\n", " ").strip()
                    if safe:
                        f_in.write(safe + "\n")
            cmd.extend(["--dict", f"{sid}:{in_txt}:{out_tsv}"])
            out_paths[sid] = out_tsv

        if threads is not None:
            cmd.extend(["--threads", str(max(1, int(threads)))])
        if pair_cache_path:
            os.makedirs(os.path.dirname(os.path.abspath(pair_cache_path)), exist_ok=True)
            cmd.extend(["--checkpoint", pair_cache_path])

        proc = subprocess.run(cmd, stdout=sys.stderr, stderr=sys.stderr, text=True)
        if proc.returncode != 0:
            raise RuntimeError(f"qwen_bigram_scorer batch exited with code {proc.returncode}")

        results: Dict[str, List[Tuple[str, float, int]]] = {}
        for sid, out_tsv in out_paths.items():
            scored_map, _ = load_score_cache_with_meta(out_tsv)
            rows: List[Tuple[str, float, int]] = []
            seen_keys = set()
            for s in clean_by_dict[sid]:
                key = s.replace("\r", " ").replace("\n", " ").strip()
                if key in seen_keys:
                    continue
                seen_keys.add(key)
                entry = scored_map.get(key)
                if entry is not None:
                    rows.append((s, entry[0], entry[1]))
            results[sid] = rows
        return results


def score_surfaces(
    surfaces: Sequence[str],
    cache_path: str,
    backend: str = "cached",
    model_id: str = DEFAULT_MODEL_ID,
    context_prefix: str = DEFAULT_CONTEXT_PREFIX,
    server_url: str = "http://127.0.0.1:8080",
    batch_size: int = 128,
    flush_every: int = 2000,
    shard_index: int = 0,
    shard_count: int = 1,
    source_id: Optional[str] = None,
    anchor_cache_path: Optional[str] = None,
    gguf_path: str = DEFAULT_GGUF_PATH,
    scorer_bin: Optional[str] = None,
    threads: Optional[int] = None,
    pair_cache_path: Optional[str] = None,
    allow_mixed_scoring: bool = False,
    prune_removed: bool = False,
) -> Dict[str, Tuple[float, int]]:
    """
    Scores unique surface strings incrementally with an LLM backend (or loads cached scores)
    while enforcing CC BY-SA score cache isolation when source_id == 'jawiki'.
    """
    if source_id and anchor_cache_path:
        assert_score_cache_isolated(anchor_cache_path, cache_path, source_id)
        if pair_cache_path:
            assert_score_cache_isolated(anchor_cache_path, pair_cache_path, source_id)
            spec = DICTIONARY_SPECS.get(source_id)
            if (source_id == "jawiki" or (spec and spec.share_alike)) and "jp_" in os.path.basename(pair_cache_path).lower():
                raise LicenseIsolationError(
                    f"ShareAlike dictionary {source_id!r} cannot use permissive pair cache {pair_cache_path!r}."
                )

    cached, cache_meta = load_score_cache_with_meta(cache_path)
    diff = compute_surface_diff(surfaces, cached)

    if backend == "cached":
        if prune_removed and diff["removedCount"] > 0 and cache_path:
            unique_surfaces = sorted({s for s in surfaces if s})
            write_score_cache(cache_path, cached, meta=cache_meta or None, active_surfaces=unique_surfaces)
            return load_score_cache(cache_path)
        return cached

    assert_score_cache_compatible(
        cache_meta=cache_meta,
        backend=backend,
        context_prefix=context_prefix,
        allow_mixed=allow_mixed_scoring,
    )

    missing = _shard_slice(diff["addedSurfaces"], shard_index, shard_count)
    if not missing:
        if prune_removed and diff["removedCount"] > 0 and cache_path:
            unique_surfaces = sorted({s for s in surfaces if s})
            write_score_cache(cache_path, cached, meta=cache_meta or None, active_surfaces=unique_surfaces)
            return load_score_cache(cache_path)
        return cached

    eff_model_id = (
        DEFAULT_BIGRAM_MODEL_ID
        if backend == "llama_bigram" and model_id == DEFAULT_MODEL_ID
        else model_id
    )
    cache_header_meta = {
        "score_cache_version": "1",
        "model_id": eff_model_id,
        "scoring_method": scoring_method_for_backend(backend) or "exact_autoregressive",
        "context_prefix": context_prefix,
    }

    if backend == "hf":
        gen = _score_with_hf(missing, model_id=eff_model_id, context_prefix=context_prefix, batch_size=batch_size)
    elif backend == "llama_server":
        gen = _score_with_llama_server(missing, context_prefix=context_prefix, server_url=server_url)
    elif backend == "llama_cpp":
        gen = _score_with_llama_cpp(missing, model_path=eff_model_id, context_prefix=context_prefix)
    elif backend == "llama_bigram":
        gen = _score_with_llama_bigram(
            missing,
            gguf_path=gguf_path,
            context_prefix=context_prefix,
            scorer_bin=scorer_bin,
            threads=threads,
            pair_cache_path=pair_cache_path,
            label=(source_id or "DIFF").upper(),
        )
    else:
        raise ValueError(f"Unsupported scoring backend: {backend!r}")

    pending: List[Tuple[str, float, int]] = []
    for surface, nll, n_tok in gen:
        cached[surface] = (nll, n_tok)
        pending.append((surface, nll, n_tok))
        if len(pending) >= max(1, flush_every):
            append_score_cache(cache_path, pending, meta=cache_header_meta)
            pending.clear()
    if pending:
        append_score_cache(cache_path, pending, meta=cache_header_meta)

    if prune_removed and diff["removedCount"] > 0 and cache_path:
        unique_surfaces = sorted({s for s in surfaces if s})
        merged_meta = dict(cache_header_meta)
        merged_meta.update(cache_meta)
        write_score_cache(cache_path, cached, meta=merged_meta, active_surfaces=unique_surfaces)
        cached, _ = load_score_cache_with_meta(cache_path)

    return cached


def _default_fetch_release_metadata(channel: str, repo: str, timeout: int = 60) -> Optional[dict]:
    meta_filename = "jawiki-lexicon-metadata.json" if channel == "jawiki" else "jp-lexicon-metadata.json"
    url = f"https://github.com/{repo}/releases/download/lexicon-{channel}-latest/{meta_filename}"
    if not url.startswith("https://"):
        raise ValueError(f"Refusing non-HTTPS URL: {url!r}")
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "JotInput-LexiconBuilder/1.0", "Accept": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return None
        raise RuntimeError(f"HTTP {exc.code} fetching {url}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"Network error fetching {url}: {exc.reason}") from exc


def _default_download_https_bytes(url: str, timeout: int = 60) -> bytes:
    if not (url or "").startswith("https://"):
        raise ValueError(f"Refusing non-HTTPS asset URL: {url!r}")
    req = urllib.request.Request(url, headers={"User-Agent": "JotInput-LexiconBuilder/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def hydrate_score_caches(
    dicts: Sequence[str],
    scores_dir: str,
    repo: str = "kenichikurihara/jotinput",
    calibration_model_out: Optional[str] = None,
    force: bool = False,
    timeout: int = 60,
    metadata_fetcher: Optional[Any] = None,
    downloader: Optional[Any] = None,
) -> dict:
    """
    Hydrates compressed baseline score caches (`scores_<id>.tsv.gz`) and optional Mozc-anchored
    `calibration_model.json` from published channel-isolated GitHub Releases (`lexicon-jp-latest`
    and `lexicon-jawiki-latest`), preserving CC BY-SA isolation and local scores.
    """
    ordered: List[str] = []
    seen = set()
    for d in dicts:
        get_dictionary_spec(d)
        if d not in seen:
            seen.add(d)
            ordered.append(d)

    os.makedirs(scores_dir, exist_ok=True)
    fetch_meta = metadata_fetcher or (lambda ch: _default_fetch_release_metadata(ch, repo=repo, timeout=timeout))
    fetch_bytes = downloader or (lambda url: _default_download_https_bytes(url, timeout=timeout))

    jp_requested = [d for d in ordered if not DICTIONARY_SPECS[d].share_alike]
    jawiki_requested = [d for d in ordered if DICTIONARY_SPECS[d].share_alike]
    anchor_cache_path = os.path.join(scores_dir, "scores_mozc_general.tsv")

    hydrated_sources: Dict[str, dict] = {}
    missing_sources: List[str] = []
    calibration_model_hydrated = False

    def _hydrate_entry(source_id: str, entry: dict) -> None:
        url = str(entry.get("downloadUrl") or "").strip()
        expected_sha = str(entry.get("sha256") or "").strip().lower()
        if not url.startswith("https://"):
            raise ValueError(f"Invalid HTTPS downloadUrl for score cache {source_id!r}: {url!r}")
        if not expected_sha or len(expected_sha) != 64:
            raise ValueError(f"Missing/invalid sha256 for score cache {source_id!r}")

        raw_bytes = fetch_bytes(url)
        actual_sha = hashlib.sha256(raw_bytes).hexdigest().lower()
        if actual_sha != expected_sha:
            raise ValueError(
                f"SHA-256 mismatch hydrating score cache {source_id!r}: expected {expected_sha}, got {actual_sha}"
            )

        raw_text = (
            gzip.decompress(raw_bytes).decode("utf-8", errors="replace")
            if url.lower().endswith(".gz") or raw_bytes[:2] == b"\x1f\x8b"
            else raw_bytes.decode("utf-8", errors="replace")
        )
        remote_scores, remote_meta = parse_score_cache_lines(raw_text.splitlines())

        target_path = os.path.join(scores_dir, f"scores_{source_id}.tsv")
        assert_score_cache_isolated(anchor_cache_path, target_path, source_id)

        if not force and os.path.isfile(target_path):
            local_scores, local_meta = load_score_cache_with_meta(target_path)
            if (
                local_meta.get("scoring_method")
                and remote_meta.get("scoring_method")
                and local_meta["scoring_method"] != remote_meta["scoring_method"]
            ):
                raise ValueError(
                    f"Incompatible local/remote scoring_method for {source_id!r}: "
                    f"local={local_meta['scoring_method']!r}, remote={remote_meta['scoring_method']!r}"
                )
            if (
                local_meta.get("context_prefix")
                and remote_meta.get("context_prefix")
                and local_meta["context_prefix"] != remote_meta["context_prefix"]
            ):
                raise ValueError(
                    f"Incompatible local/remote context_prefix for {source_id!r}: "
                    f"local={local_meta['context_prefix']!r}, remote={remote_meta['context_prefix']!r}"
                )
            merged_scores = dict(remote_scores)
            merged_scores.update(local_scores)  # Preserve unpushed local work on top
            eff_meta = dict(remote_meta)
            eff_meta.update(local_meta)
        else:
            merged_scores = remote_scores
            eff_meta = dict(remote_meta)

        if not eff_meta.get("scoring_method") and entry.get("scoringMethod"):
            eff_meta["scoring_method"] = str(entry["scoringMethod"])
        if not eff_meta.get("model_id") and entry.get("modelId"):
            eff_meta["model_id"] = str(entry["modelId"])
        if not eff_meta.get("context_prefix"):
            eff_meta["context_prefix"] = DEFAULT_CONTEXT_PREFIX

        write_score_cache(target_path, merged_scores, meta=eff_meta)
        hydrated_sources[source_id] = {
            "path": target_path,
            "remoteCount": len(remote_scores),
            "mergedCount": len(merged_scores),
            "sha256": actual_sha,
        }

    # 1. Permissive `jp` channel (+ calibration_model.json fitted strictly on Mozc OSS)
    if jp_requested or calibration_model_out:
        jp_meta = fetch_meta("jp")
        if jp_meta is not None:
            jp_caches = jp_meta.get("scoreCaches") or {}
            if not isinstance(jp_caches, dict):
                raise ValueError("Invalid scoreCaches field in jp-lexicon-metadata.json")
            for k in jp_caches.keys():
                kspec = DICTIONARY_SPECS.get(k)
                if k == "jawiki" or (kspec and kspec.share_alike):
                    raise LicenseIsolationError(
                        f"Refusing ShareAlike score cache {k!r} inside permissive 'jp' metadata."
                    )

            for src in jp_requested:
                if src == "emoji_symbols":
                    continue
                if src in jp_caches:
                    _hydrate_entry(src, jp_caches[src])
                else:
                    missing_sources.append(src)

            cal_asset = jp_meta.get("calibrationModelAsset")
            if calibration_model_out and isinstance(cal_asset, dict) and cal_asset.get("downloadUrl"):
                if force or not os.path.isfile(calibration_model_out):
                    cal_url = str(cal_asset.get("downloadUrl") or "").strip()
                    cal_sha = str(cal_asset.get("sha256") or "").strip().lower()
                    cal_bytes = fetch_bytes(cal_url)
                    actual_cal_sha = hashlib.sha256(cal_bytes).hexdigest().lower()
                    if not cal_sha or actual_cal_sha != cal_sha:
                        raise ValueError(
                            f"SHA-256 mismatch hydrating calibration_model.json: expected {cal_sha}, got {actual_cal_sha}"
                        )
                    cal_data = json.loads(cal_bytes.decode("utf-8"))
                    # Enforces anchorSourceId == 'mozc_general'
                    MozcCostCalibrator.from_dict(cal_data)
                    os.makedirs(os.path.dirname(os.path.abspath(calibration_model_out)), exist_ok=True)
                    tmp_cal = f"{calibration_model_out}.tmp"
                    with open(tmp_cal, "wb") as f_cal:
                        f_cal.write(cal_bytes)
                    os.replace(tmp_cal, calibration_model_out)
                    calibration_model_hydrated = True
        else:
            for src in jp_requested:
                if src != "emoji_symbols":
                    missing_sources.append(src)

    # 2. Strictly isolated Wikipedia CC BY-SA `jawiki` channel
    if jawiki_requested:
        wiki_meta = fetch_meta("jawiki")
        if wiki_meta is not None:
            wiki_caches = wiki_meta.get("scoreCaches") or {}
            if not isinstance(wiki_caches, dict):
                raise ValueError("Invalid scoreCaches field in jawiki-lexicon-metadata.json")
            if "calibrationModelAsset" in wiki_meta and wiki_meta["calibrationModelAsset"]:
                raise LicenseIsolationError(
                    "jawiki channel metadata must never host calibrationModelAsset."
                )
            for k in wiki_caches.keys():
                if k != "jawiki":
                    raise LicenseIsolationError(
                        f"Refusing non-jawiki score cache {k!r} inside isolated 'jawiki' metadata."
                    )
            if "jawiki" in wiki_caches:
                _hydrate_entry("jawiki", wiki_caches["jawiki"])
            else:
                missing_sources.append("jawiki")
        else:
            missing_sources.append("jawiki")

    return {
        "hydratedSources": hydrated_sources,
        "missingSources": sorted(set(missing_sources)),
        "calibrationModelHydrated": calibration_model_hydrated,
    }


# ==============================================================================
# POS-Stratified Monotone Calibration (Pure Python Stdlib)
# ==============================================================================


def pos_bucket_for_lid(lid: int) -> str:
    if lid == 1851:
        return "noun_general"
    if 1917 <= lid <= 1940:
        return "proper_noun"
    if lid == 1841 or (2035 <= lid <= 2150):
        return "sahen_noun"
    if 1841 <= lid <= 2195:
        return "noun_other"
    return "global"


def _make_features(reading: str, surface: str, nll: float) -> List[float]:
    s_len = float(max(1, len(surface)))
    r_len = float(max(1, len(reading)))
    return [1.0, float(nll), float(nll) / s_len, s_len, r_len]


def _solve_linear_system(a: List[List[float]], b: List[float]) -> Optional[List[float]]:
    n = len(b)
    aug = [list(a[i]) + [b[i]] for i in range(n)]
    for col in range(n):
        pivot_row = max(range(col, n), key=lambda r: abs(aug[r][col]))
        if abs(aug[pivot_row][col]) < 1e-12:
            return None
        if pivot_row != col:
            aug[col], aug[pivot_row] = aug[pivot_row], aug[col]
        pivot = aug[col][col]
        for j in range(col, n + 1):
            aug[col][j] /= pivot
        for r in range(n):
            if r == col:
                continue
            factor = aug[r][col]
            if factor == 0.0:
                continue
            for j in range(col, n + 1):
                aug[r][j] -= factor * aug[col][j]
    return [aug[i][n] for i in range(n)]


def fit_ridge_5x5(
    features: Sequence[Sequence[float]],
    targets: Sequence[float],
    ridge_lambda: float = 1e-2,
) -> List[float]:
    """
    Fits 5-feature Ridge regression [1, nll, nll/len_s, len_s, len_r] using pure stdlib,
    enforcing non-negative NLL slopes (w[1] >= 1e-4, w[2] >= 0.0) so lower LLM probability
    never reduces projected cost.
    """
    if not features:
        return [4000.0, 400.0, 0.0, 0.0, 0.0]

    def _fit_indices(active_cols: Sequence[int]) -> List[float]:
        d = len(active_cols)
        xtx = [[0.0] * d for _ in range(d)]
        xty = [0.0] * d
        for row, y in zip(features, targets):
            vals = [row[c] for c in active_cols]
            for i in range(d):
                xty[i] += vals[i] * y
                vi = vals[i]
                for j in range(i, d):
                    xtx[i][j] += vi * vals[j]
        for i in range(d):
            for j in range(i):
                xtx[i][j] = xtx[j][i]
            if active_cols[i] != 0:
                xtx[i][i] += ridge_lambda
        sol = _solve_linear_system(xtx, xty)
        weights = [0.0] * 5
        if sol is not None:
            for col_idx, val in zip(active_cols, sol):
                weights[col_idx] = float(val)
        return weights

    w = _fit_indices((0, 1, 2, 3, 4))
    if w[1] >= 1e-4 and w[2] >= 0.0:
        return w

    w_no_norm = _fit_indices((0, 1, 3, 4))
    if w_no_norm[1] >= 1e-4:
        return w_no_norm

    # Fallback: fit non-NLL covariates + positive univariate NLL slope centered on mean
    n = len(targets)
    mean_nll = sum(r[1] for r in features) / n
    mean_y = sum(targets) / n
    var_nll = sum((r[1] - mean_nll) ** 2 for r in features)
    cov_nll = sum((r[1] - mean_nll) * (y - mean_y) for r, y in zip(features, targets))
    slope_nll = max(1e-4, cov_nll / var_nll) if var_nll > 1e-12 else 400.0
    resid_targets = [y - slope_nll * r[1] for r, y in zip(features, targets)]
    w_base = _fit_indices((0, 3, 4))
    # Refit intercept/length on residuals
    d = 3
    cols = (0, 3, 4)
    xtx = [[0.0] * d for _ in range(d)]
    xty = [0.0] * d
    for row, ry in zip(features, resid_targets):
        vals = [row[c] for c in cols]
        for i in range(d):
            xty[i] += vals[i] * ry
            for j in range(i, d):
                xtx[i][j] += vals[i] * vals[j]
    for i in range(d):
        for j in range(i):
            xtx[i][j] = xtx[j][i]
        if cols[i] != 0:
            xtx[i][i] += ridge_lambda
    sol = _solve_linear_system(xtx, xty)
    if sol is not None:
        w_base[0], w_base[3], w_base[4] = float(sol[0]), float(sol[1]), float(sol[2])
    else:
        w_base[0] = mean_y - slope_nll * mean_nll
    w_base[1] = slope_nll
    w_base[2] = 0.0
    return w_base


def fit_pava_isotonic(
    xs: Sequence[float], ys: Sequence[float], max_knots: int = 256
) -> Tuple[List[float], List[float]]:
    """
    Pure-Python Pool Adjacent Violators Algorithm (PAVA) for 1D monotonically
    non-decreasing regression. Ties in x are pooled first, then blocks violating
    monotonicity are merged in O(N log N) time.
    """
    if not xs:
        return [0.0, 1.0], [6000.0, 6000.0]
    pairs = sorted(zip(xs, ys), key=lambda p: p[0])

    # Aggregate exact ties in x into initial blocks: [sum_y, count, x_min, x_max]
    blocks: List[List[float]] = []
    for x, y in pairs:
        if blocks and x == blocks[-1][3]:
            blocks[-1][0] += y
            blocks[-1][1] += 1.0
        else:
            blocks.append([float(y), 1.0, float(x), float(x)])

        while len(blocks) >= 2:
            mean_prev = blocks[-2][0] / blocks[-2][1]
            mean_curr = blocks[-1][0] / blocks[-1][1]
            if mean_prev > mean_curr:
                last = blocks.pop()
                blocks[-1][0] += last[0]
                blocks[-1][1] += last[1]
                blocks[-1][3] = last[3]
            else:
                break

    raw_x = [0.5 * (b[2] + b[3]) for b in blocks]
    raw_y = [b[0] / b[1] for b in blocks]

    if len(raw_x) <= max_knots:
        return raw_x, raw_y

    # Downsample preserving endpoints and strictly non-decreasing monotonicity
    sampled_x: List[float] = []
    sampled_y: List[float] = []
    n = len(raw_x)
    for k in range(max_knots):
        idx = int(round(k * (n - 1) / (max_knots - 1)))
        if not sampled_x or raw_x[idx] > sampled_x[-1]:
            sampled_x.append(raw_x[idx])
            sampled_y.append(max(sampled_y[-1] if sampled_y else raw_y[idx], raw_y[idx]))
    return sampled_x, sampled_y


def eval_piecewise_linear(x: float, x_knots: Sequence[float], y_knots: Sequence[float]) -> float:
    if not x_knots:
        return x
    if len(x_knots) == 1 or x <= x_knots[0]:
        return y_knots[0]
    if x >= x_knots[-1]:
        return y_knots[-1]
    lo = 0
    hi = len(x_knots) - 1
    while lo + 1 < hi:
        mid = (lo + hi) // 2
        if x_knots[mid] <= x:
            lo = mid
        else:
            hi = mid
    x0, x1 = x_knots[lo], x_knots[hi]
    y0, y1 = y_knots[lo], y_knots[hi]
    if x1 <= x0:
        return y0
    t = (x - x0) / (x1 - x0)
    return y0 + t * (y1 - y0)


def _is_train_split(reading: str, surface: str) -> bool:
    digest = hashlib.sha256(f"{reading}\t{surface}".encode("utf-8")).digest()
    return digest[0] < 230  # ~90% train, ~10% held-out validation


def _percentile(sorted_vals: Sequence[float], q: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return float(sorted_vals[0])
    pos = max(0.0, min(1.0, q)) * (len(sorted_vals) - 1)
    lo = int(math.floor(pos))
    hi = int(math.ceil(pos))
    if lo == hi:
        return float(sorted_vals[lo])
    frac = pos - lo
    return float(sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac)


def _rank_average_ties(values: Sequence[float]) -> List[float]:
    n = len(values)
    indexed = sorted(enumerate(values), key=lambda p: p[1])
    ranks = [0.0] * n
    i = 0
    while i < n:
        j = i + 1
        while j < n and indexed[j][1] == indexed[i][1]:
            j += 1
        avg_rank = 0.5 * (i + j - 1) + 1.0
        for k in range(i, j):
            ranks[indexed[k][0]] = avg_rank
        i = j
    return ranks


def _pearson(xs: Sequence[float], ys: Sequence[float]) -> float:
    n = len(xs)
    if n < 2:
        return 0.0
    mx = sum(xs) / n
    my = sum(ys) / n
    num = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    dx = math.sqrt(sum((x - mx) ** 2 for x in xs))
    dy = math.sqrt(sum((y - my) ** 2 for y in ys))
    if dx < 1e-12 or dy < 1e-12:
        return 0.0
    return num / (dx * dy)


def _spearman(xs: Sequence[float], ys: Sequence[float]) -> float:
    if len(xs) < 2:
        return 0.0
    return _pearson(_rank_average_ties(xs), _rank_average_ties(ys))


@dataclass
class BucketModel:
    weights: List[float]
    x_knots: List[float]
    y_knots: List[float]
    median_cost: float
    sample_count: int

    def predict(self, reading: str, surface: str, nll: float) -> float:
        feats = _make_features(reading, surface, nll)
        z = sum(w * f for w, f in zip(self.weights, feats))
        return eval_piecewise_linear(z, self.x_knots, self.y_knots)

    def to_dict(self) -> dict:
        return {
            "weights": list(self.weights),
            "x_knots": list(self.x_knots),
            "y_knots": list(self.y_knots),
            "median_cost": float(self.median_cost),
            "sample_count": int(self.sample_count),
        }

    @classmethod
    def from_dict(cls, data: dict) -> "BucketModel":
        return cls(
            weights=[float(v) for v in data["weights"]],
            x_knots=[float(v) for v in data["x_knots"]],
            y_knots=[float(v) for v in data["y_knots"]],
            median_cost=float(data["median_cost"]),
            sample_count=int(data["sample_count"]),
        )


class MozcCostCalibrator:
    """
    Two-stage monotone calibrator mapping (LLM NLL, surface length, reading length)
    within each POS bucket onto the Mozc OSS unigram cost scale.
    """

    def __init__(
        self,
        buckets: Dict[str, BucketModel],
        cost_floor: int,
        max_cost_ceiling: int,
        anchor_source_id: str,
        model_id: str,
        model_license: str,
        context_prefix: str,
        metrics: dict,
    ):
        assert_calibration_anchor_safe(anchor_source_id)
        self.buckets = buckets
        self.cost_floor = int(cost_floor)
        self.max_cost_ceiling = int(max_cost_ceiling)
        self.anchor_source_id = anchor_source_id
        self.model_id = model_id
        self.model_license = model_license
        self.context_prefix = context_prefix
        self.metrics = metrics

    @classmethod
    def fit_from_anchors(
        cls,
        anchor_records: Sequence[TokenRecord],
        scores: Dict[str, Tuple[float, int]],
        anchor_source_id: str = "mozc_general",
        model_id: str = DEFAULT_MODEL_ID,
        model_license: str = DEFAULT_MODEL_LICENSE,
        context_prefix: str = DEFAULT_CONTEXT_PREFIX,
        min_cost_floor: int = 3000,
        max_cost_ceiling: int = 14000,
        min_bucket_samples: int = 200,
    ) -> "MozcCostCalibrator":
        assert_calibration_anchor_safe(anchor_source_id)

        train_rows: List[Tuple[TokenRecord, float]] = []
        val_rows: List[Tuple[TokenRecord, float]] = []

        for rec in anchor_records:
            if rec.source_id != anchor_source_id:
                assert_calibration_anchor_safe(rec.source_id)
            if rec.orig_cost is None:
                continue
            sc = scores.get(rec.surface)
            if sc is None:
                continue
            nll = sc[0]
            if _is_train_split(rec.reading, rec.surface):
                train_rows.append((rec, nll))
            else:
                val_rows.append((rec, nll))

        if not train_rows and val_rows:
            train_rows = list(val_rows)
        if not train_rows:
            raise ValueError("Cannot fit MozcCostCalibrator: zero matched anchor training records.")
        if not val_rows:
            val_rows = list(train_rows)

        def _fit_bucket(rows: Sequence[Tuple[TokenRecord, float]]) -> BucketModel:
            feats = [_make_features(r.reading, r.surface, nll) for r, nll in rows]
            targets = [float(r.orig_cost) for r, _ in rows]
            w = fit_ridge_5x5(feats, targets)
            zs = [sum(wi * fi for wi, fi in zip(w, f)) for f in feats]
            xk, yk = fit_pava_isotonic(zs, targets)
            med = float(statistics.median(targets))
            return BucketModel(
                weights=w,
                x_knots=xk,
                y_knots=yk,
                median_cost=med,
                sample_count=len(rows),
            )

        buckets: Dict[str, BucketModel] = {"global": _fit_bucket(train_rows)}
        by_bucket: Dict[str, List[Tuple[TokenRecord, float]]] = {}
        for rec, nll in train_rows:
            bname = pos_bucket_for_lid(rec.lid)
            if bname != "global":
                by_bucket.setdefault(bname, []).append((rec, nll))

        for bname, rows in by_bucket.items():
            if len(rows) >= min_bucket_samples:
                buckets[bname] = _fit_bucket(rows)

        anchor_costs = sorted(float(r.orig_cost) for r, _ in train_rows)
        p05 = _percentile(anchor_costs, 0.05)
        p50 = _percentile(anchor_costs, 0.50)
        p95 = _percentile(anchor_costs, 0.95)
        effective_floor = max(int(min_cost_floor), int(round(p05)))
        if effective_floor >= max_cost_ceiling:
            effective_floor = min(int(min_cost_floor), max_cost_ceiling - 100)

        preds: List[float] = []
        actuals: List[float] = []
        for rec, nll in val_rows:
            b = buckets.get(pos_bucket_for_lid(rec.lid)) or buckets["global"]
            pred = max(float(effective_floor), min(float(max_cost_ceiling), b.predict(rec.reading, rec.surface, nll)))
            preds.append(pred)
            actuals.append(float(rec.orig_cost))

        errs = [p - a for p, a in zip(preds, actuals)]
        mae = sum(abs(e) for e in errs) / len(errs)
        rmse = math.sqrt(sum(e * e for e in errs) / len(errs))
        metrics = {
            "n_train": len(train_rows),
            "n_val": len(val_rows),
            "pearson_r": round(_pearson(preds, actuals), 6),
            "spearman_rho": round(_spearman(preds, actuals), 6),
            "mae": round(mae, 3),
            "rmse": round(rmse, 3),
            "anchor_p05": round(p05, 2),
            "anchor_p50": round(p50, 2),
            "anchor_p95": round(p95, 2),
        }
        return cls(
            buckets=buckets,
            cost_floor=effective_floor,
            max_cost_ceiling=max_cost_ceiling,
            anchor_source_id=anchor_source_id,
            model_id=model_id,
            model_license=model_license,
            context_prefix=context_prefix,
            metrics=metrics,
        )

    def predict_cost_raw(
        self,
        reading: str,
        surface: str,
        lid: int,
        nll: Optional[float],
        orig_cost: Optional[int] = None,
        blend_alpha: float = 0.0,
    ) -> float:
        b = self.buckets.get(pos_bucket_for_lid(lid)) or self.buckets["global"]
        if nll is None or not math.isfinite(nll):
            if orig_cost is not None:
                return float(orig_cost)
            return b.median_cost + 1500.0
        cal = b.predict(reading, surface, float(nll))
        if orig_cost is not None and blend_alpha > 0.0:
            alpha = max(0.0, min(1.0, float(blend_alpha)))
            return (1.0 - alpha) * cal + alpha * float(orig_cost)
        return cal

    def predict_cost(
        self,
        reading: str,
        surface: str,
        lid: int,
        nll: Optional[float],
        orig_cost: Optional[int] = None,
        blend_alpha: float = 0.0,
        cost_floor_override: Optional[int] = None,
    ) -> int:
        floor = int(cost_floor_override if cost_floor_override is not None else self.cost_floor)
        ceiling = int(self.max_cost_ceiling)
        raw = self.predict_cost_raw(
            reading=reading,
            surface=surface,
            lid=lid,
            nll=nll,
            orig_cost=orig_cost,
            blend_alpha=blend_alpha,
        )
        clamped = max(float(floor), min(float(ceiling), raw))
        clamped = max(-32768.0, min(32767.0, clamped))
        return int(round(clamped))

    def to_dict(self) -> dict:
        return {
            "schemaVersion": 1,
            "anchorSourceId": self.anchor_source_id,
            "modelId": self.model_id,
            "modelLicense": self.model_license,
            "contextPrefix": self.context_prefix,
            "costFloor": self.cost_floor,
            "maxCostCeiling": self.max_cost_ceiling,
            "metrics": dict(self.metrics),
            "buckets": {k: v.to_dict() for k, v in self.buckets.items()},
        }

    @classmethod
    def from_dict(cls, data: dict) -> "MozcCostCalibrator":
        anchor = str(data.get("anchorSourceId", ""))
        assert_calibration_anchor_safe(anchor)
        buckets = {k: BucketModel.from_dict(v) for k, v in data["buckets"].items()}
        return cls(
            buckets=buckets,
            cost_floor=int(data["costFloor"]),
            max_cost_ceiling=int(data["maxCostCeiling"]),
            anchor_source_id=anchor,
            model_id=str(data.get("modelId", DEFAULT_MODEL_ID)),
            model_license=str(data.get("modelLicense", DEFAULT_MODEL_LICENSE)),
            context_prefix=str(data.get("contextPrefix", DEFAULT_CONTEXT_PREFIX)),
            metrics=dict(data.get("metrics") or {}),
        )


def classify_cost_source(nll: Optional[float], orig_cost: Optional[int]) -> str:
    """Classifies how an exported entry's raw cost is derived."""
    if nll is not None and math.isfinite(nll):
        return "llm"
    if orig_cost is not None:
        return "upstream_fallback"
    return "default"


def apply_calibration(
    records: Sequence[TokenRecord],
    source_id: str,
    calibrator: Optional[MozcCostCalibrator],
    scores: Optional[Dict[str, Tuple[float, int]]] = None,
    blend_alpha: float = 0.0,
    cost_floor_override: Optional[int] = None,
) -> List[TokenRecord]:
    """
    Applies calibrated costs to a single dictionary's records while strictly preserving
    single-dictionary isolation and POS IDs.
    """
    assert_single_dictionary_binary_isolation([source_id] + [r.source_id for r in records])
    out: List[TokenRecord] = []
    score_map = scores or {}

    for rec in records:
        if calibrator is None:
            eff_cost = rec.orig_cost if rec.orig_cost is not None else rec.cost
        else:
            sc = score_map.get(rec.surface)
            nll = sc[0] if sc is not None else None
            eff_cost = calibrator.predict_cost(
                reading=rec.reading,
                surface=rec.surface,
                lid=rec.lid,
                nll=nll,
                orig_cost=rec.orig_cost,
                blend_alpha=blend_alpha,
                cost_floor_override=cost_floor_override,
            )
        eff_cost = max(-32768, min(32767, int(eff_cost)))
        out.append(
            TokenRecord(
                reading=rec.reading,
                surface=rec.surface,
                orig_cost=rec.orig_cost,
                lid=rec.lid,
                rid=rec.rid,
                source_id=source_id,
                cost=eff_cost,
            )
        )
    return out


# ==============================================================================
# Exact MYASRDIC v1 Compiler & Verifier (Matches MmapDictionary.kt)
# ==============================================================================


def _sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _write_deterministic_gzip(src_path: str, dst_gz_path: str) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(dst_gz_path)), exist_ok=True)
    tmp_gz = f"{dst_gz_path}.tmp"
    with open(src_path, "rb") as f_in, open(tmp_gz, "wb") as raw_out:
        with gzip.GzipFile(filename="", mode="wb", compresslevel=9, fileobj=raw_out, mtime=0) as gz_out:
            shutil.copyfileobj(f_in, gz_out, length=65536)
    os.replace(tmp_gz, dst_gz_path)


def verify_myasrdic_v1_file(bin_path: str) -> dict:
    """Verifies header, bounds, reading UTF-8 sort order, and token string offsets."""
    if not os.path.isfile(bin_path):
        raise FileNotFoundError(f"Missing binary file: {bin_path}")
    file_size = os.path.getsize(bin_path)
    if file_size < HEADER_SIZE or file_size > 0x7FFFFFFF:
        raise ValueError(f"Invalid MYASRDIC file size {file_size} for {bin_path}")

    with open(bin_path, "rb") as f:
        data = f.read()

    magic1, magic2, version, flags, num_readings, num_tokens, r_off, t_off, s_off, s_bytes = (
        struct.unpack_from("<IIHHIIIIII", data, 0)
    )
    if magic1 != MAGIC_1 or magic2 != MAGIC_2 or version != VERSION:
        raise ValueError(
            f"Invalid MYASRDIC header in {bin_path}: magic=({hex(magic1)}, {hex(magic2)}), ver={version}"
        )
    if (
        num_readings < 0
        or num_tokens < 0
        or s_bytes < 0
        or r_off < HEADER_SIZE
        or t_off < HEADER_SIZE
        or s_off < HEADER_SIZE
        or r_off + num_readings * READING_ENTRY_SIZE > file_size
        or t_off + num_tokens * TOKEN_ENTRY_SIZE > file_size
        or s_off + s_bytes > file_size
    ):
        raise ValueError(f"Out-of-bounds MYASRDIC header offsets in {bin_path}")

    prev_r_bytes: Optional[bytes] = None
    for idx in range(num_readings):
        r_str_off, r_len, t_count, t_start = struct.unpack_from(
            "<IHHI", data, r_off + idx * READING_ENTRY_SIZE
        )
        if r_str_off + r_len > s_bytes or t_start + t_count > num_tokens:
            raise ValueError(f"Out-of-bounds reading entry #{idx} in {bin_path}")
        r_bytes = data[s_off + r_str_off : s_off + r_str_off + r_len]
        if prev_r_bytes is not None and r_bytes <= prev_r_bytes:
            raise ValueError(f"Unsorted or duplicate reading at #{idx} in {bin_path}")
        prev_r_bytes = r_bytes

    for idx in range(num_tokens):
        s_str_off, s_len, _cost, _lid, _rid = struct.unpack_from(
            "<IHhHH", data, t_off + idx * TOKEN_ENTRY_SIZE
        )
        if s_str_off + s_len > s_bytes:
            raise ValueError(f"Out-of-bounds token entry #{idx} in {bin_path}")

    return {
        "numReadings": num_readings,
        "numTokens": num_tokens,
        "sizeBytes": file_size,
        "stringPoolBytes": s_bytes,
    }


def compile_myasrdic_v1(
    records: Sequence[TokenRecord],
    source_id: str,
    output_bin_path: str,
    output_gz_path: Optional[str] = None,
) -> dict:
    """
    Compiles a single dictionary source into an immutable MYASRDIC v1.0 binary
    (byte-compatible with MmapDictionary.kt and MmapDictionaryCompiler.kt).
    """
    assert_single_dictionary_binary_isolation([source_id] + [r.source_id for r in records])

    # Deduplicate (reading, surface, lid, rid) retaining lowest cost
    deduped: Dict[Tuple[str, str, int, int], TokenRecord] = {}
    for rec in records:
        if not rec.reading or not rec.surface:
            continue
        r_bytes_len = len(rec.reading.encode("utf-8"))
        s_bytes_len = len(rec.surface.encode("utf-8"))
        if r_bytes_len <= 0 or r_bytes_len > 65535 or s_bytes_len <= 0 or s_bytes_len > 65535:
            continue
        key = (rec.reading, rec.surface, rec.lid & 0xFFFF, rec.rid & 0xFFFF)
        prev = deduped.get(key)
        if prev is None or rec.cost < prev.cost:
            deduped[key] = rec

    by_reading: Dict[str, List[TokenRecord]] = {}
    for rec in deduped.values():
        by_reading.setdefault(rec.reading, []).append(rec)

    sorted_readings = sorted(by_reading.keys(), key=lambda r: r.encode("utf-8"))
    if not sorted_readings:
        raise ValueError(f"No valid tokens to compile for {source_id!r}")

    string_pool = bytearray()
    reading_records = bytearray()
    token_records = bytearray()

    token_counter = 0
    for reading in sorted_readings:
        r_bytes = reading.encode("utf-8")
        r_offset = len(string_pool)
        string_pool.extend(r_bytes)

        toks = by_reading[reading]
        toks.sort(key=lambda t: (t.cost, t.surface.encode("utf-8"), t.lid, t.rid))
        if len(toks) > 65535:
            toks = toks[:65535]

        t_count = len(toks)
        t_start = token_counter
        reading_records.extend(struct.pack("<IHHI", r_offset, len(r_bytes), t_count, t_start))

        for tok in toks:
            s_bytes = tok.surface.encode("utf-8")
            s_offset = len(string_pool)
            string_pool.extend(s_bytes)
            cost_i16 = max(-32768, min(32767, int(tok.cost)))
            token_records.extend(
                struct.pack("<IHhHH", s_offset, len(s_bytes), cost_i16, tok.lid & 0xFFFF, tok.rid & 0xFFFF)
            )
            token_counter += 1

    reading_table_offset = HEADER_SIZE
    token_table_offset = reading_table_offset + len(reading_records)
    string_pool_offset = token_table_offset + len(token_records)
    total_size = string_pool_offset + len(string_pool)
    if total_size > 0x7FFFFFFF:
        raise ValueError(f"Compiled binary size {total_size} exceeds Int32 mmap limit.")

    header = bytearray(HEADER_SIZE)
    struct.pack_into(
        "<IIHHIIIIII",
        header,
        0,
        MAGIC_1,
        MAGIC_2,
        VERSION,
        0,
        len(sorted_readings),
        token_counter,
        reading_table_offset,
        token_table_offset,
        string_pool_offset,
        len(string_pool),
    )

    os.makedirs(os.path.dirname(os.path.abspath(output_bin_path)), exist_ok=True)
    tmp_bin = f"{output_bin_path}.tmp"
    with open(tmp_bin, "wb") as f:
        f.write(header)
        f.write(reading_records)
        f.write(token_records)
        f.write(string_pool)
    os.replace(tmp_bin, output_bin_path)

    verified = verify_myasrdic_v1_file(output_bin_path)
    result = {
        "sourceId": source_id,
        "binPath": output_bin_path,
        "numReadings": verified["numReadings"],
        "numTokens": verified["numTokens"],
        "sizeBytes": verified["sizeBytes"],
        "sha256": _sha256_file(output_bin_path),
    }

    if output_gz_path:
        _write_deterministic_gzip(output_bin_path, output_gz_path)
        result["gzPath"] = output_gz_path
        result["gzSizeBytes"] = os.path.getsize(output_gz_path)
        result["gzSha256"] = _sha256_file(output_gz_path)

    return result


# ==============================================================================
# Upstream Download & CLI Subcommands
# ==============================================================================


def ensure_upstream_inputs(
    source_id: str,
    input_dir: str,
    offline: bool = False,
    refresh: bool = False,
) -> List[Tuple[str, str]]:
    """
    Returns list of `(local_file_path, url_hint)` for the specified dictionary source,
    downloading missing (or refreshed) files over HTTPS unless `offline=True`.
    """
    spec = get_dictionary_spec(source_id)
    src_dir = os.path.join(input_dir, source_id)
    os.makedirs(src_dir, exist_ok=True)
    results: List[Tuple[str, str]] = []

    for url in spec.urls:
        fname = os.path.basename(urllib.parse.urlparse(url).path)
        local_path = os.path.join(src_dir, fname)
        missing = not os.path.isfile(local_path) or os.path.getsize(local_path) == 0
        if missing or (refresh and not offline):
            if offline:
                raise FileNotFoundError(
                    f"Missing local dictionary file in offline mode: {local_path}"
                )
            if not url.startswith("https://"):
                raise ValueError(f"Refusing non-HTTPS URL: {url}")
            tmp_path = f"{local_path}.tmp"
            req = urllib.request.Request(url, headers={"User-Agent": "JotInput-LexiconBuilder/1.0"})
            with urllib.request.urlopen(req, timeout=120) as resp, open(tmp_path, "wb") as out_f:
                shutil.copyfileobj(resp, out_f, length=65536)
            os.replace(tmp_path, local_path)
        results.append((local_path, url))
    return results


def _load_records_for_source(source_id: str, file_paths_with_hints: Sequence[Tuple[str, str]]) -> List[TokenRecord]:
    all_records: List[TokenRecord] = []
    for path, hint in file_paths_with_hints:
        all_records.extend(parse_dictionary_file(path, source_id=source_id, url_hint=hint))
    return all_records


def compute_corpus_diff(
    dicts: Sequence[str],
    input_dir: str,
    scores_dir: str,
    refresh_inputs: bool = False,
    offline: bool = False,
    explicit_inputs: Optional[Dict[str, List[str]]] = None,
) -> dict:
    """Computes per-dictionary surface diffs against cached scores without running inference."""
    ordered: List[str] = []
    seen = set()
    for d in dicts:
        get_dictionary_spec(d)
        if d not in seen:
            seen.add(d)
            ordered.append(d)

    per_dict: Dict[str, dict] = {}
    total_unique = 0
    total_hits = 0
    total_missing = 0
    total_removed = 0

    for source_id in ordered:
        spec = get_dictionary_spec(source_id)
        files = (
            [(p, p) for p in explicit_inputs[source_id]]
            if explicit_inputs and source_id in explicit_inputs
            else ensure_upstream_inputs(source_id, input_dir, offline=offline, refresh=refresh_inputs)
        )
        if not spec.calibrate_by_default and source_id != "mozc_general":
            per_dict[source_id] = {
                "channel": spec.release_channel,
                "shareAlike": spec.share_alike,
                "calibrateByDefault": False,
                "totalUniqueSurfaces": 0,
                "cachedHits": 0,
                "addedCount": 0,
                "removedCount": 0,
                "cacheHitRate": 1.0,
                "needsScoring": False,
                "sampleAdded": [],
            }
            continue
        records = _load_records_for_source(source_id, files)
        cache_path = resolve_score_cache_path(scores_dir, source_id)
        cached, cache_meta = load_score_cache_with_meta(cache_path)
        diff = compute_surface_diff([r.surface for r in records], cached)

        total_unique += diff["totalUniqueSurfaces"]
        total_hits += diff["cachedHits"]
        total_missing += diff["addedCount"]
        total_removed += diff["removedCount"]

        per_dict[source_id] = {
            "channel": spec.release_channel,
            "shareAlike": spec.share_alike,
            "calibrateByDefault": spec.calibrate_by_default,
            "cachePath": cache_path if os.path.isfile(cache_path) else "",
            "cacheScoringMethod": cache_meta.get("scoring_method", ""),
            "totalUniqueSurfaces": diff["totalUniqueSurfaces"],
            "cachedHits": diff["cachedHits"],
            "addedCount": diff["addedCount"],
            "removedCount": diff["removedCount"],
            "cacheHitRate": diff["cacheHitRate"],
            "needsScoring": diff["needsScoring"],
            "sampleAdded": diff["addedSurfaces"][:10],
        }

    overall_hit_rate = (total_hits / total_unique) if total_unique else 1.0
    return {
        "schemaVersion": 1,
        "totalUniqueSurfaces": total_unique,
        "totalCachedHits": total_hits,
        "totalMissing": total_missing,
        "totalRemoved": total_removed,
        "overallCacheHitRate": round(overall_hit_rate, 6),
        "needsScoring": total_missing > 0,
        "dictionaries": per_dict,
    }


def _cmd_score(args: argparse.Namespace) -> None:
    files = (
        [(p, p) for p in args.input]
        if args.input
        else ensure_upstream_inputs(
            args.source_id, args.input_dir, offline=args.offline, refresh=args.refresh_inputs
        )
    )
    records = _load_records_for_source(args.source_id, files)
    surfaces = [r.surface for r in records]
    scores = score_surfaces(
        surfaces=surfaces,
        cache_path=args.scores_out,
        backend=args.backend,
        model_id=args.model_id,
        context_prefix=args.context_prefix,
        server_url=args.server_url,
        batch_size=args.batch_size,
        flush_every=args.flush_every,
        shard_index=args.shard_index,
        shard_count=args.shard_count,
        source_id=args.source_id,
        anchor_cache_path=args.anchor_cache,
        gguf_path=args.gguf_path,
        scorer_bin=args.scorer_bin,
        threads=args.threads,
        pair_cache_path=args.pair_cache,
        allow_mixed_scoring=args.allow_mixed_scoring,
    )
    print(f"Scored {len(scores)} unique surfaces for {args.source_id} -> {args.scores_out}")


def _cmd_calibrate(args: argparse.Namespace) -> None:
    assert_calibration_anchor_safe(args.anchor_source_id)
    files = (
        [(p, p) for p in args.anchor_input]
        if args.anchor_input
        else ensure_upstream_inputs(args.anchor_source_id, args.input_dir, offline=args.offline)
    )
    records = _load_records_for_source(args.anchor_source_id, files)
    scores = load_score_cache(args.scores)
    calibrator = MozcCostCalibrator.fit_from_anchors(
        anchor_records=records,
        scores=scores,
        anchor_source_id=args.anchor_source_id,
        model_id=args.model_id,
        model_license=args.model_license,
        context_prefix=args.context_prefix,
        min_cost_floor=args.min_cost_floor,
        max_cost_ceiling=args.max_cost_ceiling,
        min_bucket_samples=args.min_bucket_samples,
    )
    os.makedirs(os.path.dirname(os.path.abspath(args.out_model)), exist_ok=True)
    with open(args.out_model, "w", encoding="utf-8") as f:
        json.dump(calibrator.to_dict(), f, indent=2, ensure_ascii=False)
        f.write("\n")
    print(json.dumps(calibrator.metrics, indent=2))


def _cmd_compile(args: argparse.Namespace) -> None:
    spec = get_dictionary_spec(args.source_id)
    files = (
        [(p, p) for p in args.input]
        if args.input
        else ensure_upstream_inputs(args.source_id, args.input_dir, offline=args.offline)
    )
    records = _load_records_for_source(args.source_id, files)

    calibrator: Optional[MozcCostCalibrator] = None
    scores: Dict[str, Tuple[float, int]] = {}
    if args.calibration_model:
        with open(args.calibration_model, "r", encoding="utf-8") as f:
            calibrator = MozcCostCalibrator.from_dict(json.load(f))
        if args.scores:
            if args.anchor_cache:
                assert_score_cache_isolated(args.anchor_cache, args.scores, args.source_id)
            scores = load_score_cache(args.scores)

    calibrated_flag = calibrator is not None and bool(scores)
    calibrated_records = apply_calibration(
        records=records,
        source_id=args.source_id,
        calibrator=calibrator if calibrated_flag else None,
        scores=scores,
        blend_alpha=args.blend_alpha,
        cost_floor_override=args.cost_floor,
    )

    out_dir = os.path.abspath(args.out_dir)
    os.makedirs(out_dir, exist_ok=True)
    bin_path = os.path.join(out_dir, f"dict_{args.source_id}.bin")
    gz_path = os.path.join(out_dir, f"dict_{args.source_id}.bin.gz") if args.gzip else None

    stats = compile_myasrdic_v1(
        records=calibrated_records,
        source_id=args.source_id,
        output_bin_path=bin_path,
        output_gz_path=gz_path,
    )
    lic_path = os.path.join(out_dir, f"LICENSE_dict_{args.source_id}.txt")
    with open(lic_path, "w", encoding="utf-8") as f_lic:
        f_lic.write(
            build_dictionary_license_text(
                source_id=args.source_id,
                model_id=calibrator.model_id if calibrator else DEFAULT_MODEL_ID,
                model_license=calibrator.model_license if calibrator else DEFAULT_MODEL_LICENSE,
                calibrated=calibrated_flag,
            )
        )
    print(f"Compiled {spec.source_id}: {stats['numReadings']} readings, {stats['numTokens']} tokens -> {bin_path}")


def run_pipeline(
    dicts: Sequence[str],
    input_dir: str,
    scores_dir: str,
    out_dir: str,
    backend: str = "cached",
    model_id: str = DEFAULT_MODEL_ID,
    model_license: str = DEFAULT_MODEL_LICENSE,
    context_prefix: str = DEFAULT_CONTEXT_PREFIX,
    server_url: str = "http://127.0.0.1:8080",
    blend_alpha: float = 0.0,
    min_cost_floor: int = 3000,
    max_cost_ceiling: int = 14000,
    min_bucket_samples: int = 200,
    offline: bool = False,
    explicit_inputs: Optional[Dict[str, List[str]]] = None,
    hydrate_from_release: bool = False,
    repo: str = "kenichikurihara/jotinput",
    refresh_inputs: bool = False,
    calibration_model_path: Optional[str] = None,
    refit_calibrator: bool = False,
    fail_on_missing_scores: bool = False,
    gguf_path: str = DEFAULT_GGUF_PATH,
    scorer_bin: Optional[str] = None,
    threads: Optional[int] = None,
    pair_cache_dir: Optional[str] = None,
    allow_mixed_scoring: bool = False,
) -> dict:
    """
    End-to-end orchestration building strictly channel-separated outputs:
      - `<out_dir>/jp/` for permissive dictionaries (`calibration_model.json`, `scores_*.tsv.gz`)
      - `<out_dir>/jawiki/` for CC BY-SA Wikipedia dictionary (`scores_jawiki.tsv.gz` ONLY)
    Supports differential-only LLM scoring over newly added/changed surfaces.
    """
    ordered_dicts: List[str] = []
    seen = set()
    for d in dicts:
        get_dictionary_spec(d)
        if d not in seen:
            seen.add(d)
            ordered_dicts.append(d)

    os.makedirs(scores_dir, exist_ok=True)
    jp_out = os.path.join(out_dir, "jp")
    jawiki_out = os.path.join(out_dir, "jawiki")
    os.makedirs(jp_out, exist_ok=True)
    os.makedirs(jawiki_out, exist_ok=True)

    hydrated_cal_path = os.path.join(scores_dir, "calibration_model.json")
    hydration_info = None
    if hydrate_from_release:
        hydration_info = hydrate_score_caches(
            dicts=ordered_dicts,
            scores_dir=scores_dir,
            repo=repo,
            calibration_model_out=hydrated_cal_path,
            force=False,
        )

    eff_model_id = (
        DEFAULT_BIGRAM_MODEL_ID
        if backend == "llama_bigram" and model_id == DEFAULT_MODEL_ID
        else model_id
    )
    eff_scoring_method = scoring_method_for_backend(backend)

    def _pair_cache_for_channel(release_channel: str) -> Optional[str]:
        if not pair_cache_dir:
            return None
        fname = "jawiki_pair_lp.bin" if release_channel == "jawiki" else "jp_pair_lp.bin"
        return os.path.join(pair_cache_dir, fname)

    anchor_cache_path = resolve_score_cache_path(scores_dir, "mozc_general")
    calibrator: Optional[MozcCostCalibrator] = None
    anchor_records: Optional[List[TokenRecord]] = None
    anchor_scores: Optional[Dict[str, Tuple[float, int]]] = None
    anchor_diff_before: Optional[dict] = None
    anchor_newly_scored = 0

    preloaded_records: Dict[str, List[TokenRecord]] = {}
    preloaded_diff_before: Dict[str, dict] = {}
    preloaded_newly_scored: Dict[str, int] = {}

    if backend == "llama_bigram":
        jp_scoring_ids = [
            sid
            for sid in ordered_dicts
            if not get_dictionary_spec(sid).share_alike
            and (get_dictionary_spec(sid).calibrate_by_default or sid == "mozc_general")
        ]
        if len(jp_scoring_ids) >= 2:
            missing_by_dict: Dict[str, Sequence[str]] = {}
            preloaded_cache_paths: Dict[str, str] = {}
            for sid in jp_scoring_ids:
                files = (
                    [(p, p) for p in explicit_inputs[sid]]
                    if explicit_inputs and sid in explicit_inputs
                    else ensure_upstream_inputs(sid, input_dir, offline=offline, refresh=refresh_inputs)
                )
                recs = _load_records_for_source(sid, files)
                cpath = anchor_cache_path if sid == "mozc_general" else resolve_score_cache_path(scores_dir, sid)
                assert_score_cache_isolated(anchor_cache_path, cpath, sid)
                cached_map, cached_meta = load_score_cache_with_meta(cpath)
                assert_score_cache_compatible(
                    cache_meta=cached_meta,
                    backend=backend,
                    context_prefix=context_prefix,
                    allow_mixed=allow_mixed_scoring,
                )
                surfs = [r.surface for r in recs]
                diff_before = compute_surface_diff(surfs, cached_map)
                preloaded_records[sid] = recs
                preloaded_diff_before[sid] = diff_before
                preloaded_cache_paths[sid] = cpath
                if diff_before["addedSurfaces"]:
                    missing_by_dict[sid] = diff_before["addedSurfaces"]

            if missing_by_dict:
                batch_rows = _score_channel_batch_with_llama_bigram(
                    missing_by_dict,
                    gguf_path=gguf_path,
                    context_prefix=context_prefix,
                    scorer_bin=scorer_bin,
                    threads=threads,
                    pair_cache_path=_pair_cache_for_channel("jp"),
                    label="JP",
                )
                cache_header_meta = {
                    "score_cache_version": "1",
                    "model_id": eff_model_id,
                    "scoring_method": eff_scoring_method or "bigram_factorized",
                    "context_prefix": context_prefix,
                }
                for sid, rows in batch_rows.items():
                    if rows:
                        append_score_cache(preloaded_cache_paths[sid], rows, meta=cache_header_meta)
                    preloaded_newly_scored[sid] = len(rows)

    def _load_and_score_anchor() -> Tuple[List[TokenRecord], Dict[str, Tuple[float, int]], dict, int]:
        if "mozc_general" in preloaded_records:
            recs = preloaded_records["mozc_general"]
            scored, _ = load_score_cache_with_meta(anchor_cache_path)
            diff_before = preloaded_diff_before["mozc_general"]
            newly = preloaded_newly_scored.get("mozc_general", 0)
            surfs = [r.surface for r in recs]
        else:
            files = (
                [(p, p) for p in explicit_inputs["mozc_general"]]
                if explicit_inputs and "mozc_general" in explicit_inputs
                else ensure_upstream_inputs("mozc_general", input_dir, offline=offline, refresh=refresh_inputs)
            )
            recs = _load_records_for_source("mozc_general", files)
            surfs = [r.surface for r in recs]
            pre_cached, _ = load_score_cache_with_meta(anchor_cache_path)
            diff_before = compute_surface_diff(surfs, pre_cached)
            scored = score_surfaces(
                surfaces=surfs,
                cache_path=anchor_cache_path,
                backend=backend,
                model_id=eff_model_id,
                context_prefix=context_prefix,
                server_url=server_url,
                source_id="mozc_general",
                anchor_cache_path=anchor_cache_path,
                gguf_path=gguf_path,
                scorer_bin=scorer_bin,
                threads=threads,
                pair_cache_path=_pair_cache_for_channel("jp"),
                allow_mixed_scoring=allow_mixed_scoring,
            )
            newly = sum(1 for s in diff_before["addedSurfaces"] if s in scored)
        unique_set = {s for s in surfs if s}
        missing_after = len([s for s in unique_set if s not in scored])
        if fail_on_missing_scores and missing_after > 0:
            raise RuntimeError(
                f"Fail-closed: {missing_after} unique anchor surfaces in 'mozc_general' are missing scores after backend={backend!r}."
            )
        return recs, scored, diff_before, newly

    needs_calibration = any(get_dictionary_spec(d).calibrate_by_default for d in ordered_dicts)
    candidate_cal = calibration_model_path or (
        hydrated_cal_path if os.path.isfile(hydrated_cal_path) else None
    )

    if "mozc_general" in ordered_dicts:
        anchor_records, anchor_scores, anchor_diff_before, anchor_newly_scored = _load_and_score_anchor()

    reused_calibrator = False
    if needs_calibration:
        can_reuse = (
            not refit_calibrator
            and candidate_cal is not None
            and os.path.isfile(candidate_cal)
            and ("mozc_general" not in ordered_dicts or (anchor_diff_before is not None and anchor_diff_before["addedCount"] == 0))
        )
        if can_reuse:
            with open(candidate_cal, "r", encoding="utf-8") as f_cal:
                loaded_cal = MozcCostCalibrator.from_dict(json.load(f_cal))
            # Reuse only when context/scoring method matches (or backend == 'cached')
            cal_method = infer_scoring_method_from_model_id(loaded_cal.model_id)
            method_ok = (
                allow_mixed_scoring
                or backend == "cached"
                or eff_scoring_method == cal_method
            )
            prefix_ok = (loaded_cal.context_prefix == context_prefix) or allow_mixed_scoring
            if method_ok and prefix_ok:
                calibrator = loaded_cal
                reused_calibrator = True

        if calibrator is None:
            if anchor_records is None or anchor_scores is None:
                if hydrate_from_release and not os.path.isfile(anchor_cache_path):
                    hydrate_score_caches(
                        dicts=["mozc_general"],
                        scores_dir=scores_dir,
                        repo=repo,
                        force=False,
                    )
                anchor_records, anchor_scores, anchor_diff_before, anchor_newly_scored = _load_and_score_anchor()
            if anchor_scores:
                calibrator = MozcCostCalibrator.fit_from_anchors(
                    anchor_records=anchor_records,
                    scores=anchor_scores,
                    anchor_source_id="mozc_general",
                    model_id=eff_model_id,
                    model_license=model_license,
                    context_prefix=context_prefix,
                    min_cost_floor=min_cost_floor,
                    max_cost_ceiling=max_cost_ceiling,
                    min_bucket_samples=min_bucket_samples,
                )
            elif fail_on_missing_scores:
                raise RuntimeError(
                    "Fail-closed: no 'mozc_general' anchor scores available to fit MozcCostCalibrator."
                )

    has_jp_dicts = any(not get_dictionary_spec(d).share_alike for d in ordered_dicts)
    if calibrator is not None and (has_jp_dicts or not reused_calibrator):
        cal_path = os.path.join(jp_out, "calibration_model.json")
        with open(cal_path, "w", encoding="utf-8") as f_cal:
            json.dump(calibrator.to_dict(), f_cal, indent=2, ensure_ascii=False)
            f_cal.write("\n")

    summary: Dict[str, Any] = {
        "jp": {},
        "jawiki": {},
        "calibration": calibrator.metrics if calibrator else None,
        "calibratorReused": reused_calibrator,
        "hydration": hydration_info,
    }

    for source_id in ordered_dicts:
        spec = get_dictionary_spec(source_id)
        target_dir = jawiki_out if spec.share_alike else jp_out

        if source_id == "mozc_general" and anchor_records is not None:
            records = anchor_records
        elif source_id in preloaded_records:
            records = preloaded_records[source_id]
        else:
            files = (
                [(p, p) for p in explicit_inputs[source_id]]
                if explicit_inputs and source_id in explicit_inputs
                else ensure_upstream_inputs(source_id, input_dir, offline=offline, refresh=refresh_inputs)
            )
            records = _load_records_for_source(source_id, files)

        scores: Dict[str, Tuple[float, int]] = {}
        diff_stats: Optional[dict] = None
        should_maintain_scores = spec.calibrate_by_default or source_id == "mozc_general"

        if should_maintain_scores:
            if source_id == "mozc_general" and anchor_scores is not None:
                scores = anchor_scores
                cache_path_used = anchor_cache_path
                diff_before = anchor_diff_before or compute_surface_diff([r.surface for r in records], scores)
                newly_scored = anchor_newly_scored
            elif source_id in preloaded_diff_before:
                cache_path_used = resolve_score_cache_path(scores_dir, source_id)
                assert_score_cache_isolated(anchor_cache_path, cache_path_used, source_id)
                scores, _ = load_score_cache_with_meta(cache_path_used)
                diff_before = preloaded_diff_before[source_id]
                newly_scored = preloaded_newly_scored.get(source_id, 0)
            else:
                cache_path_used = resolve_score_cache_path(scores_dir, source_id)
                assert_score_cache_isolated(anchor_cache_path, cache_path_used, source_id)
                pre_cached, _ = load_score_cache_with_meta(cache_path_used)
                surfs = [r.surface for r in records]
                diff_before = compute_surface_diff(surfs, pre_cached)
                scores = score_surfaces(
                    surfaces=surfs,
                    cache_path=cache_path_used,
                    backend=backend,
                    model_id=eff_model_id,
                    context_prefix=context_prefix,
                    server_url=server_url,
                    source_id=source_id,
                    anchor_cache_path=anchor_cache_path,
                    gguf_path=gguf_path,
                    scorer_bin=scorer_bin,
                    threads=threads,
                    pair_cache_path=_pair_cache_for_channel(spec.release_channel),
                    allow_mixed_scoring=allow_mixed_scoring,
                )
                newly_scored = sum(1 for s in diff_before["addedSurfaces"] if s in scores)

            unique_surfaces = sorted({r.surface for r in records if r.surface})
            missing_after = len([s for s in unique_surfaces if s not in scores])
            if fail_on_missing_scores and missing_after > 0:
                raise RuntimeError(
                    f"Fail-closed: {missing_after} unique surfaces in {source_id!r} remain unscored "
                    f"(backend={backend!r})."
                )

            _, cache_meta_now = load_score_cache_with_meta(cache_path_used)
            export_meta = {
                "score_cache_version": "1",
                "model_id": cache_meta_now.get("model_id")
                or (calibrator.model_id if calibrator else eff_model_id),
                "scoring_method": cache_meta_now.get("scoring_method")
                or eff_scoring_method
                or infer_scoring_method_from_model_id(calibrator.model_id if calibrator else eff_model_id),
                "context_prefix": cache_meta_now.get("context_prefix") or context_prefix,
            }
            export_gz_path = os.path.join(target_dir, f"scores_{source_id}.tsv.gz")
            export_info = write_score_cache(
                export_gz_path,
                scores,
                meta=export_meta,
                active_surfaces=unique_surfaces,
            )
            diff_stats = {
                "totalUniqueSurfaces": diff_before["totalUniqueSurfaces"],
                "cachedHits": diff_before["cachedHits"],
                "newlyScored": newly_scored,
                "missingAfterScoring": missing_after,
                "prunedCount": export_info["pruned"],
                "exportedScoreCacheGz": export_gz_path,
            }

        use_calibration = spec.calibrate_by_default and calibrator is not None
        calibrated_flag = use_calibration and bool(scores)
        final_records = apply_calibration(
            records=records,
            source_id=source_id,
            calibrator=calibrator if calibrated_flag else None,
            scores=scores,
            blend_alpha=blend_alpha,
        )

        bin_path = os.path.join(target_dir, f"dict_{source_id}.bin")
        gz_path = os.path.join(target_dir, f"dict_{source_id}.bin.gz")
        stats = compile_myasrdic_v1(
            records=final_records,
            source_id=source_id,
            output_bin_path=bin_path,
            output_gz_path=gz_path,
        )
        stats["calibrated"] = calibrated_flag
        stats["shareAlike"] = spec.share_alike
        if diff_stats is not None:
            stats["diffStats"] = diff_stats

        lic_path = os.path.join(target_dir, f"LICENSE_dict_{source_id}.txt")
        with open(lic_path, "w", encoding="utf-8") as f_lic:
            f_lic.write(
                build_dictionary_license_text(
                    source_id=source_id,
                    model_id=(calibrator.model_id if calibrator else eff_model_id),
                    model_license=(calibrator.model_license if calibrator else model_license),
                    calibrated=calibrated_flag,
                )
            )
        summary[spec.release_channel][source_id] = stats

    return summary


def _cmd_hydrate_cache(args: argparse.Namespace) -> None:
    dicts = [d.strip() for d in args.dicts.split(",") if d.strip()]
    result = hydrate_score_caches(
        dicts=dicts,
        scores_dir=args.scores_dir,
        repo=args.repo,
        calibration_model_out=args.calibration_model_out,
        force=args.force,
        timeout=args.timeout,
    )
    if args.json:
        print(json.dumps(result, indent=2, ensure_ascii=False))
    else:
        for sid, info in sorted(result["hydratedSources"].items()):
            print(f"Hydrated {sid}: remote={info['remoteCount']} merged={info['mergedCount']} -> {info['path']}")
        if result["calibrationModelHydrated"]:
            print(f"Hydrated calibration model -> {args.calibration_model_out}")
        if result["missingSources"]:
            print(f"Missing remote score caches: {result['missingSources']}")


def _cmd_diff(args: argparse.Namespace) -> None:
    dicts = [d.strip() for d in args.dicts.split(",") if d.strip()]
    if args.hydrate_from_release:
        hydrate_score_caches(
            dicts=dicts,
            scores_dir=args.scores_dir,
            repo=args.repo,
            calibration_model_out=os.path.join(args.scores_dir, "calibration_model.json"),
            force=False,
            timeout=args.timeout,
        )
    report = compute_corpus_diff(
        dicts=dicts,
        input_dir=args.input_dir,
        scores_dir=args.scores_dir,
        refresh_inputs=args.refresh_inputs,
        offline=args.offline,
    )
    if args.json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        print(
            f"needsScoring={report['needsScoring']} "
            f"totalUnique={report['totalUniqueSurfaces']} "
            f"cachedHits={report['totalCachedHits']} "
            f"totalMissing={report['totalMissing']} "
            f"hitRate={report['overallCacheHitRate']:.4f}"
        )
        for sid, info in report["dictionaries"].items():
            print(
                f"  - {sid} [{info['channel']}]: unique={info['totalUniqueSurfaces']} "
                f"hits={info['cachedHits']} missing={info['addedCount']} removed={info['removedCount']}"
            )
    if args.exit_code_on_missing and report["needsScoring"]:
        sys.exit(10)


def _cmd_pipeline(args: argparse.Namespace) -> None:
    dicts = [d.strip() for d in args.dicts.split(",") if d.strip()]
    summary = run_pipeline(
        dicts=dicts,
        input_dir=args.input_dir,
        scores_dir=args.scores_dir,
        out_dir=args.out_dir,
        backend=args.backend,
        model_id=args.model_id,
        model_license=args.model_license,
        context_prefix=args.context_prefix,
        server_url=args.server_url,
        blend_alpha=args.blend_alpha,
        min_cost_floor=args.min_cost_floor,
        max_cost_ceiling=args.max_cost_ceiling,
        min_bucket_samples=args.min_bucket_samples,
        offline=args.offline,
        hydrate_from_release=args.hydrate_from_release,
        repo=args.repo,
        refresh_inputs=args.refresh_inputs,
        calibration_model_path=args.calibration_model,
        refit_calibrator=args.refit_calibrator,
        fail_on_missing_scores=args.fail_on_missing_scores,
        gguf_path=args.gguf_path,
        scorer_bin=args.scorer_bin,
        threads=args.threads,
        pair_cache_dir=args.pair_cache_dir,
        allow_mixed_scoring=args.allow_mixed_scoring,
    )
    print(json.dumps(summary, indent=2, ensure_ascii=False))


def main() -> None:
    parser = argparse.ArgumentParser(
        description="LLM-Calibrated Japanese Dictionary Pipeline & MYASRDIC v1 Compiler"
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_score = sub.add_parser("score", help="Score unique dictionary surfaces incrementally using an LLM backend")
    p_score.add_argument("--source-id", required=True, choices=sorted(DICTIONARY_SPECS.keys()))
    p_score.add_argument("--input", action="append", default=None, help="Explicit input TSV/bz2 path (repeatable)")
    p_score.add_argument("--input-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_dicts"))
    p_score.add_argument("--refresh-inputs", action="store_true")
    p_score.add_argument("--offline", action="store_true")
    p_score.add_argument("--scores-out", required=True)
    p_score.add_argument("--anchor-cache", default=None)
    p_score.add_argument(
        "--backend",
        default="hf",
        choices=("hf", "llama_server", "llama_cpp", "llama_bigram", "cached"),
    )
    p_score.add_argument("--model-id", default=DEFAULT_MODEL_ID)
    p_score.add_argument("--context-prefix", default=DEFAULT_CONTEXT_PREFIX)
    p_score.add_argument("--server-url", default="http://127.0.0.1:8080")
    p_score.add_argument("--gguf-path", default=DEFAULT_GGUF_PATH)
    p_score.add_argument("--scorer-bin", default=None)
    p_score.add_argument("--threads", type=int, default=None)
    p_score.add_argument("--pair-cache", default=None)
    p_score.add_argument("--allow-mixed-scoring", action="store_true")
    p_score.add_argument("--batch-size", type=int, default=128)
    p_score.add_argument("--flush-every", type=int, default=2000)
    p_score.add_argument("--shard-index", type=int, default=0)
    p_score.add_argument("--shard-count", type=int, default=1)

    p_hyd = sub.add_parser(
        "hydrate-cache",
        help="Hydrate baseline score caches (.tsv.gz) and calibration_model.json from GitHub Releases",
    )
    p_hyd.add_argument(
        "--dicts",
        default="mozc_general,sudachidict,place_names,personal_names,emoji_symbols,jawiki",
    )
    p_hyd.add_argument("--scores-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_scores"))
    p_hyd.add_argument("--calibration-model-out", default=None)
    p_hyd.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "kenichikurihara/jotinput"))
    p_hyd.add_argument("--force", action="store_true")
    p_hyd.add_argument("--timeout", type=int, default=60)
    p_hyd.add_argument("--json", action="store_true")

    p_diff = sub.add_parser(
        "diff",
        help="Compute surface diff between upstream dictionary corpora and cached LLM scores",
    )
    p_diff.add_argument(
        "--dicts",
        default="mozc_general,sudachidict,place_names,personal_names,emoji_symbols,jawiki",
    )
    p_diff.add_argument("--input-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_dicts"))
    p_diff.add_argument("--scores-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_scores"))
    p_diff.add_argument("--hydrate-from-release", action="store_true")
    p_diff.add_argument("--refresh-inputs", action="store_true")
    p_diff.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "kenichikurihara/jotinput"))
    p_diff.add_argument("--offline", action="store_true")
    p_diff.add_argument("--timeout", type=int, default=60)
    p_diff.add_argument("--json", action="store_true")
    p_diff.add_argument("--exit-code-on-missing", action="store_true")

    p_cal = sub.add_parser("calibrate", help="Fit POS-stratified monotone calibrator from Mozc OSS anchors")
    p_cal.add_argument("--anchor-source-id", default="mozc_general")
    p_cal.add_argument("--anchor-input", action="append", default=None)
    p_cal.add_argument("--input-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_dicts"))
    p_cal.add_argument("--offline", action="store_true")
    p_cal.add_argument("--scores", required=True)
    p_cal.add_argument("--out-model", required=True)
    p_cal.add_argument("--model-id", default=DEFAULT_MODEL_ID)
    p_cal.add_argument("--model-license", default=DEFAULT_MODEL_LICENSE)
    p_cal.add_argument("--context-prefix", default=DEFAULT_CONTEXT_PREFIX)
    p_cal.add_argument("--min-cost-floor", type=int, default=3000)
    p_cal.add_argument("--max-cost-ceiling", type=int, default=14000)
    p_cal.add_argument("--min-bucket-samples", type=int, default=200)

    p_comp = sub.add_parser("compile", help="Compile a single dictionary source to MYASRDIC v1 binary")
    p_comp.add_argument("--source-id", required=True, choices=sorted(DICTIONARY_SPECS.keys()))
    p_comp.add_argument("--input", action="append", default=None)
    p_comp.add_argument("--input-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_dicts"))
    p_comp.add_argument("--offline", action="store_true")
    p_comp.add_argument("--calibration-model", default=None)
    p_comp.add_argument("--scores", default=None)
    p_comp.add_argument("--anchor-cache", default=None)
    p_comp.add_argument("--blend-alpha", type=float, default=0.0)
    p_comp.add_argument("--cost-floor", type=int, default=None)
    p_comp.add_argument("--out-dir", required=True)
    p_comp.add_argument("--gzip", action="store_true", default=True)

    p_pipe = sub.add_parser("pipeline", help="Run full incremental calibration & channel-isolated compilation pipeline")
    p_pipe.add_argument(
        "--dicts",
        default="mozc_general,sudachidict,place_names,personal_names,emoji_symbols,jawiki",
    )
    p_pipe.add_argument("--input-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_dicts"))
    p_pipe.add_argument("--scores-dir", default=os.path.join(REPO_ROOT, "tools", "data_sources", "jp_scores"))
    p_pipe.add_argument("--out-dir", required=True)
    p_pipe.add_argument(
        "--backend",
        default="cached",
        choices=("hf", "llama_server", "llama_cpp", "llama_bigram", "cached"),
    )
    p_pipe.add_argument("--model-id", default=DEFAULT_MODEL_ID)
    p_pipe.add_argument("--model-license", default=DEFAULT_MODEL_LICENSE)
    p_pipe.add_argument("--context-prefix", default=DEFAULT_CONTEXT_PREFIX)
    p_pipe.add_argument("--server-url", default="http://127.0.0.1:8080")
    p_pipe.add_argument("--gguf-path", default=DEFAULT_GGUF_PATH)
    p_pipe.add_argument("--scorer-bin", default=None)
    p_pipe.add_argument("--threads", type=int, default=None)
    p_pipe.add_argument("--pair-cache-dir", default=None)
    p_pipe.add_argument("--hydrate-from-release", action="store_true")
    p_pipe.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "kenichikurihara/jotinput"))
    p_pipe.add_argument("--refresh-inputs", action="store_true")
    p_pipe.add_argument("--calibration-model", default=None)
    p_pipe.add_argument("--refit-calibrator", action="store_true")
    p_pipe.add_argument("--fail-on-missing-scores", action="store_true")
    p_pipe.add_argument("--allow-mixed-scoring", action="store_true")
    p_pipe.add_argument("--blend-alpha", type=float, default=0.0)
    p_pipe.add_argument("--min-cost-floor", type=int, default=3000)
    p_pipe.add_argument("--max-cost-ceiling", type=int, default=14000)
    p_pipe.add_argument("--min-bucket-samples", type=int, default=200)
    p_pipe.add_argument("--offline", action="store_true")

    args = parser.parse_args()
    try:
        if args.command == "score":
            _cmd_score(args)
        elif args.command == "hydrate-cache":
            _cmd_hydrate_cache(args)
        elif args.command == "diff":
            _cmd_diff(args)
        elif args.command == "calibrate":
            _cmd_calibrate(args)
        elif args.command == "compile":
            _cmd_compile(args)
        elif args.command == "pipeline":
            _cmd_pipeline(args)
    except LicenseIsolationError as exc:
        sys.stderr.write(f"LICENSE ISOLATION VIOLATION: {exc}\n")
        sys.exit(2)
    except Exception as exc:
        sys.stderr.write(f"ERROR: {exc}\n")
        sys.exit(1)


if __name__ == "__main__":
    main()
