#!/usr/bin/env python3
"""
Deterministic domain-stratified 20/80 dev/test split generator for `tools/eval_dataset_10000.jsonl`.

Uses `sha256("mozc-eval-v1:" + id)` per item within each `domain` stratum so the
2,000-item `dev` split (for single-scalar `cost_floor` selection) and 8,000-item
frozen `test` split are reproducible and strictly disjoint.
"""

import argparse
import hashlib
import json
import os
import sys
from typing import Dict, List

TOOLS_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(TOOLS_DIR)
DEFAULT_DATASET_PATH = os.path.join(TOOLS_DIR, "eval_dataset_10000.jsonl")
DEFAULT_OUT_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "splits.json")
SEED_TAG = "mozc-eval-v1"


def _sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _hash_key(item_id: str, seed_tag: str = SEED_TAG) -> str:
    return hashlib.sha256(f"{seed_tag}:{item_id}".encode("utf-8")).hexdigest()


def generate_splits(
    dataset_path: str = DEFAULT_DATASET_PATH,
    dev_ratio: float = 0.20,
    seed_tag: str = SEED_TAG,
) -> dict:
    if not os.path.isfile(dataset_path):
        raise FileNotFoundError(f"Missing dataset file: {dataset_path}")
    if dev_ratio <= 0.0 or dev_ratio >= 1.0:
        raise ValueError(f"dev_ratio must be in (0, 1), got {dev_ratio}")

    by_domain: Dict[str, List[str]] = {}
    seen_ids = set()
    with open(dataset_path, "r", encoding="utf-8") as f:
        for lineno, raw_line in enumerate(f, 1):
            line = raw_line.strip()
            if not line:
                continue
            row = json.loads(line)
            item_id = str(row["id"])
            domain = str(row.get("domain") or "unknown")
            if item_id in seen_ids:
                raise ValueError(f"Duplicate id {item_id!r} at {dataset_path}:{lineno}")
            seen_ids.add(item_id)
            by_domain.setdefault(domain, []).append(item_id)

    dev_ids: List[str] = []
    test_ids: List[str] = []
    domain_stats: Dict[str, dict] = {}

    for domain in sorted(by_domain.keys()):
        ids = sorted(by_domain[domain], key=lambda item_id: (_hash_key(item_id, seed_tag), item_id))
        n_dev = int(round(dev_ratio * len(ids)))
        d_dev = ids[:n_dev]
        d_test = ids[n_dev:]
        dev_ids.extend(d_dev)
        test_ids.extend(d_test)
        domain_stats[domain] = {
            "total": len(ids),
            "dev": len(d_dev),
            "test": len(d_test),
        }

    dev_set = set(dev_ids)
    test_set = set(test_ids)
    if not dev_set.isdisjoint(test_set):
        raise AssertionError("Dev and test sets overlap!")
    if len(dev_ids) + len(test_ids) != len(seen_ids):
        raise AssertionError("Split sizes do not sum to total records!")
    if os.path.abspath(dataset_path) == os.path.abspath(DEFAULT_DATASET_PATH):
        assert len(dev_ids) == 2000, f"Expected 2000 dev items, got {len(dev_ids)}"
        assert len(test_ids) == 8000, f"Expected 8000 test items, got {len(test_ids)}"

    rel_dataset = os.path.relpath(dataset_path, REPO_ROOT).replace(os.sep, "/")
    return {
        "version": 1,
        "seedTag": seed_tag,
        "devRatio": dev_ratio,
        "datasetPath": rel_dataset if not rel_dataset.startswith("..") else os.path.basename(dataset_path),
        "datasetSha256": _sha256_file(dataset_path),
        "devCount": len(dev_ids),
        "testCount": len(test_ids),
        "byDomain": domain_stats,
        "devIds": sorted(dev_ids),
        "testIds": sorted(test_ids),
    }


def write_splits(out_path: str = DEFAULT_OUT_PATH, dataset_path: str = DEFAULT_DATASET_PATH) -> dict:
    payload = generate_splits(dataset_path=dataset_path)
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    tmp_path = f"{out_path}.tmp"
    with open(tmp_path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(payload, f, indent=2, sort_keys=True, ensure_ascii=False)
        f.write("\n")
    os.replace(tmp_path, out_path)
    return payload


def main(argv=None) -> None:
    parser = argparse.ArgumentParser(description="Generate stratified dev/test splits for Mozc eval.")
    parser.add_argument("--dataset", default=DEFAULT_DATASET_PATH)
    parser.add_argument("--out", default=DEFAULT_OUT_PATH)
    args = parser.parse_args(argv)
    payload = write_splits(out_path=args.out, dataset_path=args.dataset)
    print(
        json.dumps(
            {
                "out": args.out,
                "devCount": payload["devCount"],
                "testCount": payload["testCount"],
                "byDomain": payload["byDomain"],
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
