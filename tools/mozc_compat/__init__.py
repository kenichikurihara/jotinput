"""Mozc and merge-ut-dictionaries compatibility helpers (Apache-2.0 upstream provenance)."""

from .mergeut_normalize import (
    UPSTREAM_MERGEUT_COMMIT,
    normalize_entry,
    normalize_mergeut_surface,
    remove_short_or_long_hyouki,
)

__all__ = [
    "UPSTREAM_MERGEUT_COMMIT",
    "normalize_entry",
    "normalize_mergeut_surface",
    "remove_short_or_long_hyouki",
]
