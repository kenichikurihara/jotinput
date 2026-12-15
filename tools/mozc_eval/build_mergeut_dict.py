#!/usr/bin/env python3
"""
Merge-UT compatible baseline dictionary builder for Mozc native evaluation (arms M1 & M3).

Reproduces `utuhiro78/merge-ut-dictionaries` (`src/merge/merge_dictionaries.py`)
against a target `google/mozc` checkout using pure Python 3.12 stdlib:
  1. Removes surfaces filtered by `remove_short_or_long_hyouki` (<2 or >25 chars) BEFORE NFKC.
  2. Applies `normalize_entry` (NFKC + `~` -> `〜`).
  3. Deduplicates against Mozc OSS `dictionary0*.txt` on `(yomi, hyouki)`.
  4. Recomputes costs via `apply_jawiki_hit` from `jawiki-latest-pages-articles-multistream-index.txt.bz2`.
  5. Replaces `left_id` / `right_id` with the unique `名詞,一般,*,*,*,*,*` ID from `id.def`.

Upstream Provenance (merge logic & jawiki hit scoring):
- Repository: https://github.com/utuhiro78/merge-ut-dictionaries
- Source file: `src/merge/merge_dictionaries.py`
- Author: UTUMI Hirosi
- License: Apache License, Version 2.0
- Commit SHA: 8c1cc74a9879c5bc63a3022c0a67f3b201a46c02
"""

import argparse
import bz2
import glob
import html
import json
import os
import re
import sys
import urllib.request
import xml.etree.ElementTree as ET
from typing import Dict, List, Optional, Sequence, Set, Tuple

MOZC_EVAL_DIR = os.path.dirname(os.path.abspath(__file__))
TOOLS_DIR = os.path.dirname(MOZC_EVAL_DIR)
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

from calibrate_mozc_dict_with_llm import _sha256_file  # noqa: E402
from export_mozc_llmcost import parse_id_def  # noqa: E402
from mozc_compat.mergeut_normalize import (  # noqa: E402
    UPSTREAM_MERGEUT_COMMIT,
    normalize_entry,
    remove_short_or_long_hyouki,
)

JAWIKI_INDEX_RSS_URL = (
    "https://dumps.wikimedia.org/jawiki/latest/"
    "jawiki-latest-pages-articles-multistream-index.txt.bz2-rss.xml"
)
JAWIKI_SKIP_PREFIXES = (
    "ファイル:",
    "Wikipedia:",
    "Template:",
    "Portal:",
    "Help:",
    "Category:",
    "プロジェクト:",
    "曖昧さ回避",
)


def _resolve_dictionary_oss_dir(mozc_dir: str) -> str:
    cand_repo = os.path.join(mozc_dir, "src", "data", "dictionary_oss")
    cand_src = os.path.join(mozc_dir, "data", "dictionary_oss")
    if os.path.isdir(cand_repo):
        return cand_repo
    if os.path.isdir(cand_src):
        return cand_src
    raise FileNotFoundError(
        f"Cannot locate data/dictionary_oss under {mozc_dir!r}."
    )


def _open_ut_reader(path: str):
    if path.lower().endswith(".bz2"):
        return bz2.open(path, "rt", encoding="utf-8")
    with open(path, "rb") as fb:
        is_bz2 = fb.read(3) == b"BZh"
    if is_bz2:
        return bz2.open(path, "rt", encoding="utf-8")
    return open(path, "r", encoding="utf-8")


def fetch_latest_jawiki_index(cache_dir: str, timeout: int = 120) -> str:
    """
    Fetches Wikimedia `jawiki-*-pages-articles-multistream-index.txt.bz2` URL from RSS
    and downloads the file atomically into `cache_dir` if not already cached.
    """
    os.makedirs(cache_dir, exist_ok=True)
    headers = {
        "User-Agent": (
            "JotInput-MozcEval/1.0 (merge_dictionaries.py compat; "
            "https://github.com/kenichikurihara/jotinput)"
        )
    }
    req = urllib.request.Request(JAWIKI_INDEX_RSS_URL, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        root = ET.fromstring(resp.read().decode("utf-8"))

    desc = root.find(".//item/description")
    if desc is None or not desc.text:
        raise RuntimeError(f"Missing <item><description> in RSS from {JAWIKI_INDEX_RSS_URL}")
    match = re.search(r'href="([^"]+)"', desc.text)
    if not match:
        raise RuntimeError(f"Cannot extract dump URL from RSS description: {desc.text!r}")

    dump_url = match.group(1).strip()
    if not dump_url.startswith("https://") and dump_url.startswith("http://"):
        dump_url = "https://" + dump_url[len("http://") :]
    if not dump_url.startswith("https://"):
        raise ValueError(f"Refusing non-HTTPS Wikimedia URL: {dump_url!r}")

    filename = dump_url.rsplit("/", 1)[-1]
    dest_path = os.path.join(cache_dir, filename)
    if os.path.isfile(dest_path) and os.path.getsize(dest_path) > 0:
        return dest_path

    tmp_path = f"{dest_path}.tmp"
    dl_req = urllib.request.Request(dump_url, headers=headers)
    try:
        with urllib.request.urlopen(dl_req, timeout=timeout) as resp, open(tmp_path, "wb") as out_f:
            while True:
                chunk = resp.read(1024 * 1024)
                if not chunk:
                    break
                out_f.write(chunk)
        os.replace(tmp_path, dest_path)
    except Exception:
        if os.path.exists(tmp_path):
            os.remove(tmp_path)
        raise
    return dest_path


def build_jawiki_hit_dict(jawiki_index_bz2: str) -> Dict[str, int]:
    """
    Exact port of `merge_dictionaries.py:generate_jawiki_hit_dict`:
    builds prefix-match frequency counts over normalized Wikipedia page titles.
    """
    titles: Set[str] = set()
    with _open_ut_reader(jawiki_index_bz2) as f:
        for raw_line in f:
            line = raw_line.rstrip("\r\n")
            if not line:
                continue
            parts = line.split(":", 2)
            if len(parts) < 3:
                continue
            entry = html.unescape(parts[2])
            entry = entry.split(" (")[-1]
            kept = remove_short_or_long_hyouki(entry)
            if not kept or kept.startswith(JAWIKI_SKIP_PREFIXES):
                continue
            titles.add(normalize_entry(kept))

    sorted_titles = sorted(titles)
    n_titles = len(sorted_titles)
    hit_dict: Dict[str, int] = {}
    i = 0
    while i < n_titles:
        base = sorted_titles[i]
        c = 1
        while i + c < n_titles and sorted_titles[i + c].startswith(base):
            c += 1
        hit_dict[base] = c
        i += 1
    return hit_dict


def _load_mozc_base_keys(dict_oss_dir: str) -> Set[Tuple[str, str]]:
    """
    Loads normalized `(yomi, hyouki)` keys from Mozc `dictionary0*.txt`,
    mirroring `merge_dictionaries.py:get_mozc_entry()`.
    """
    keys: Set[Tuple[str, str]] = set()
    dict_files = sorted(glob.glob(os.path.join(dict_oss_dir, "dictionary0*.txt")))
    if not dict_files:
        raise FileNotFoundError(f"No dictionary0*.txt files found under {dict_oss_dir!r}")

    for path in dict_files:
        with open(path, "r", encoding="utf-8") as f:
            for raw_line in f:
                line = raw_line.rstrip("\r\n")
                if not line:
                    continue
                parts = line.split("\t")
                if len(parts) < 5:
                    continue
                yomi = parts[0]
                hyouki = remove_short_or_long_hyouki(parts[4])
                if not hyouki:
                    continue
                hyouki = normalize_entry(hyouki)
                keys.add((yomi, hyouki))
    return keys


def build_mergeut_dictionary(
    ut_files: Sequence[str],
    mozc_dir: str,
    jawiki_index_path: str,
    out_path: str,
    meta_out: Optional[str] = None,
) -> dict:
    if not ut_files:
        raise ValueError("At least one UT dictionary file is required.")

    dict_oss_dir = _resolve_dictionary_oss_dir(mozc_dir)
    id_def_path = os.path.join(dict_oss_dir, "id.def")
    _, noun_general_id, id_def_sha = parse_id_def(id_def_path)
    noun_id_str = str(noun_general_id)

    mozc_keys = _load_mozc_base_keys(dict_oss_dir)
    jawiki_hit_dict = build_jawiki_hit_dict(jawiki_index_path)

    # Collect filtered/normalized UT entries
    raw_ut_count = 0
    ut_filtered_count = 0
    ut_entries: List[Tuple[str, str, int]] = []
    for path in ut_files:
        if not os.path.isfile(path):
            raise FileNotFoundError(f"Missing UT dictionary file: {path}")
        with _open_ut_reader(path) as f:
            for lineno, raw_line in enumerate(f, 1):
                line = raw_line.rstrip("\r\n")
                if not line:
                    continue
                parts = line.split("\t")
                if len(parts) < 5:
                    raise ValueError(f"Expected >=5 TSV columns at {path}:{lineno}, got {len(parts)}")
                raw_ut_count += 1
                yomi = parts[0]
                cost_int = int(parts[3])
                hyouki = remove_short_or_long_hyouki(parts[4])
                if not hyouki:
                    ut_filtered_count += 1
                    continue
                hyouki = normalize_entry(hyouki)
                ut_entries.append((yomi, hyouki, cost_int))

    # Exact upstream dedup semantics: keep non-Mozc unique (yomi, hyouki) retaining first after sort
    # Note: Python sort puts Mozc entries before 'id_ut' unless Mozc also has the exact (yomi, hyouki).
    ut_entries.sort(key=lambda item: (item[0], item[1], str(item[2])))
    dedup_ut: List[Tuple[str, str, int]] = []
    seen_ut: Set[Tuple[str, str]] = set()
    mozc_dup_removed = 0
    internal_dup_removed = 0
    for yomi, hyouki, cost_int in ut_entries:
        key = (yomi, hyouki)
        if key in mozc_keys:
            mozc_dup_removed += 1
            continue
        if key in seen_ut:
            internal_dup_removed += 1
            continue
        seen_ut.add(key)
        dedup_ut.append((yomi, hyouki, cost_int))

    # Apply exact merge_dictionaries.py:apply_jawiki_hit + final lexicographical sort
    final_rows: List[List[str]] = []
    ascii_dropped = 0
    for yomi, hyouki, orig_cost in dedup_ut:
        hit = min(jawiki_hit_dict.get(hyouki, 0), 30)
        if hyouki.isascii():
            if hit == 0:
                ascii_dropped += 1
                continue
            new_cost = 9000 + (orig_cost // 20)
        elif hit == 0:
            new_cost = 9000 + (orig_cost // 20)
        elif hit == 1:
            new_cost = 8000 + (orig_cost // 20)
        else:
            new_cost = 8000 - (hit * 10)
        final_rows.append([yomi, noun_id_str, noun_id_str, str(new_cost), hyouki])

    final_rows.sort()

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    tmp_out = f"{out_path}.tmp"
    with open(tmp_out, "w", encoding="utf-8", newline="\n") as fout:
        for row in final_rows:
            fout.write("\t".join(row) + "\n")
    os.replace(tmp_out, out_path)

    meta = {
        "upstreamMergeutCommit": UPSTREAM_MERGEUT_COMMIT,
        "idDefSha256": id_def_sha,
        "nounGeneralId": noun_general_id,
        "mozcBaseKeys": len(mozc_keys),
        "jawikiIndexFile": os.path.basename(jawiki_index_path),
        "jawikiIndexSha256": _sha256_file(jawiki_index_path),
        "jawikiHitTerms": len(jawiki_hit_dict),
        "rawUtRows": raw_ut_count,
        "utLengthFiltered": ut_filtered_count,
        "mozcDuplicateRemoved": mozc_dup_removed,
        "internalDuplicateRemoved": internal_dup_removed,
        "asciiHitZeroDropped": ascii_dropped,
        "entryCount": len(final_rows),
        "outPath": out_path,
        "outSha256": _sha256_file(out_path),
    }
    if meta_out:
        os.makedirs(os.path.dirname(os.path.abspath(meta_out)), exist_ok=True)
        tmp_m = f"{meta_out}.tmp"
        with open(tmp_m, "w", encoding="utf-8", newline="\n") as fm:
            json.dump(meta, fm, indent=2, sort_keys=True, ensure_ascii=False)
            fm.write("\n")
        os.replace(tmp_m, meta_out)
    return meta


def main(argv=None) -> None:
    parser = argparse.ArgumentParser(
        description="Build merge-ut-dictionaries compatible baseline TSV against a Mozc tree."
    )
    parser.add_argument("--ut-files", nargs="+", required=True, help="Input UT dictionary files (.txt or .bz2)")
    parser.add_argument("--mozc-dir", required=True, help="Path to google/mozc root or src/ directory")
    parser.add_argument("--jawiki-index", default=None, help="Cached Wikimedia jawiki multistream index .bz2")
    parser.add_argument("--cache-dir", default="/tmp/jawiki_index_cache", help="Directory to cache downloaded index")
    parser.add_argument("--out", required=True, help="Output 5-col TSV path")
    parser.add_argument("--meta-out", default=None, help="Optional JSON metadata output path")
    args = parser.parse_args(argv)

    idx_path = args.jawiki_index or fetch_latest_jawiki_index(args.cache_dir)
    meta = build_mergeut_dictionary(
        ut_files=args.ut_files,
        mozc_dir=args.mozc_dir,
        jawiki_index_path=idx_path,
        out_path=args.out,
        meta_out=args.meta_out,
    )
    print(json.dumps(meta, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
