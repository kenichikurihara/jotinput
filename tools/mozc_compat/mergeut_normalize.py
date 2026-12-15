#!/usr/bin/env python3
"""
Surface normalization helpers ported from `utuhiro78/merge-ut-dictionaries`.

Upstream Provenance:
- Repository: https://github.com/utuhiro78/merge-ut-dictionaries
- Source file: `src/merge/merge_dictionaries.py` (`remove_short_or_long_hyouki`, `normalize_entry`)
- Upstream author: UTUMI Hirosi
- Upstream license: Apache License, Version 2.0
- Pinned upstream commit SHA: 8c1cc74a9879c5bc63a3022c0a67f3b201a46c02
"""

from typing import Optional
import unicodedata

UPSTREAM_MERGEUT_COMMIT = "8c1cc74a9879c5bc63a3022c0a67f3b201a46c02"
UPSTREAM_MERGEUT_REPO = "https://github.com/utuhiro78/merge-ut-dictionaries"


def remove_short_or_long_hyouki(hyouki: str) -> Optional[str]:
    """
    Mirrors `merge_dictionaries.py:remove_short_or_long_hyouki`:
    drops surfaces shorter than 2 characters or longer than 25 characters.
    """
    len_hyouki = len(hyouki)
    if len_hyouki < 2 or len_hyouki > 25:
        return None
    return hyouki


def normalize_entry(entry: str) -> str:
    """
    Mirrors `merge_dictionaries.py:normalize_entry`:
    applies NFKC normalization and replaces ASCII tilde '~' with wave dash '〜'.
    """
    entry = unicodedata.normalize("NFKC", entry)
    entry = entry.replace("~", "〜")
    return entry


def normalize_mergeut_surface(surface: str) -> str:
    """
    Applies `merge_dictionaries.py:get_ut_entry()` surface filtering and normalization
    in exact upstream order (length check BEFORE NFKC normalization).
    Returns empty string `""` when filtered out by length bounds.
    """
    kept = remove_short_or_long_hyouki(surface)
    if not kept:
        return ""
    return normalize_entry(kept)
