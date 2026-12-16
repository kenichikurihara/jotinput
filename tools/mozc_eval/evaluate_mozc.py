#!/usr/bin/env python3
"""
Mozc Native Evaluation Pipeline Harness (`prepare-inputs`, `prepare-anchor-dev`, `crosscheck`, `select-floor`, `select-params`, `analyze`).

Supports P1 of the Mozc community weight publication plan (`docs/plan_mozc_native_evaluation.md`):
  - `prepare-inputs`: generates deduplicated TSV inputs (`S2`, `S3-dev`, `S3-test`, `S4`, crosscheck)
  - `prepare-anchor-dev`: builds leakage-free conversion/prediction Top-K preservation probes from Mozc `mozc_general` anchors
  - `crosscheck`: asserts 100% Top-1 parity between `mozc_eval_batch_main` and unmodified `converter_main`
  - `select-floor`: picks optimal single scalar `cost_floor` strictly on `S3-dev` under §5.2 constraints
  - `select-params`: picks optimal `(cost_floor, cost_offset)` on `S3-dev` + anchor preservation dev probes
  - `analyze`: computes Top-1, MinCER, Top-3/5, MRR, latency percentiles, exact McNemar p-values,
    stratified bootstrap 95% CIs, S1 QR summary, top-30 regression lists, and G1-G5 Go/No-Go gates.
"""

import argparse
import glob
import hashlib
import json
import math
import os
import random
import re
import statistics
import subprocess
import sys
import tempfile
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Tuple

MOZC_EVAL_DIR = os.path.dirname(os.path.abspath(__file__))
TOOLS_DIR = os.path.dirname(MOZC_EVAL_DIR)
REPO_ROOT = os.path.dirname(TOOLS_DIR)
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

from calibrate_mozc_dict_with_llm import normalize_reading  # noqa: E402

DEFAULT_SPLITS_PATH = os.path.join(MOZC_EVAL_DIR, "splits.json")
DEFAULT_DATASET_10K_PATH = os.path.join(TOOLS_DIR, "eval_dataset_10000.jsonl")
DEFAULT_DIVERSITY_PATH = os.path.join(TOOLS_DIR, "eval_nbest_diversity_dataset.jsonl")
DEFAULT_FLICK_PATH = os.path.join(REPO_ROOT, "eval", "flick_headroom_dataset_100.json")


def _clean_tsv_field(val: str) -> str:
    return (val or "").replace("\t", " ").replace("\r", " ").replace("\n", " ")


def _write_json_atomic(path: str, obj: Any) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    tmp_path = f"{path}.tmp"
    with open(tmp_path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(obj, f, indent=2, ensure_ascii=False)
        f.write("\n")
    os.replace(tmp_path, path)


def _write_tsv_rows(path: str, rows: Sequence[Tuple[str, str, str]]) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    tmp_path = f"{path}.tmp"
    with open(tmp_path, "w", encoding="utf-8", newline="\n") as f:
        for item_id, ctx, reading in rows:
            f.write(
                f"{_clean_tsv_field(item_id)}\t{_clean_tsv_field(ctx)}\t{_clean_tsv_field(reading)}\n"
            )
    os.replace(tmp_path, path)


def _read_jsonl_results(path: str) -> Dict[str, dict]:
    out: Dict[str, dict] = {}
    with open(path, "r", encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line:
                continue
            obj = json.loads(line)
            out[str(obj["id"])] = obj
    return out


# ==============================================================================
# 1. Input Preparation (`prepare-inputs`)
# ==============================================================================


def prepare_inputs(
    out_dir: str,
    splits_path: str = DEFAULT_SPLITS_PATH,
    dataset_10k_path: str = DEFAULT_DATASET_10K_PATH,
    diversity_path: str = DEFAULT_DIVERSITY_PATH,
    flick_path: str = DEFAULT_FLICK_PATH,
    ajimee_json_path: Optional[str] = None,
) -> dict:
    with open(splits_path, "r", encoding="utf-8") as fs:
        splits = json.load(fs)
    dev_ids = set(splits["devIds"])
    test_ids = set(splits["testIds"])

    s3_dev_rows: List[Tuple[str, str, str]] = []
    s3_test_rows: List[Tuple[str, str, str]] = []
    s3_crosscheck_rows: List[Tuple[str, str, str]] = []
    refs: Dict[str, Dict[str, dict]] = {
        "s3_dev": {},
        "s3_test": {},
        "s2_ajimee": {},
        "s4_diversity": {},
        "s4_flick": {},
    }

    with open(dataset_10k_path, "r", encoding="utf-8") as fd:
        for raw in fd:
            line = raw.strip()
            if not line:
                continue
            row = json.loads(line)
            item_id = str(row["id"])
            ctx = str(row.get("context_prev") or "")
            reading = normalize_reading(str(row["input_yomi"]))
            gt = str(row["ground_truth"])
            meta = {
                "id": item_id,
                "domain": str(row.get("domain") or "unknown"),
                "category": str(row.get("category") or "unknown"),
                "has_context": bool(ctx),
                "context_prev": ctx,
                "reading": reading,
                "refs": [gt],
            }
            if item_id in dev_ids:
                s3_dev_rows.append((item_id, ctx, reading))
                refs["s3_dev"][item_id] = meta
                if not ctx and len(s3_crosscheck_rows) < 100:
                    s3_crosscheck_rows.append((item_id, "", reading))
            elif item_id in test_ids:
                s3_test_rows.append((item_id, ctx, reading))
                refs["s3_test"][item_id] = meta
            else:
                raise ValueError(f"Item {item_id!r} missing from dev/test splits in {splits_path}")

    s2_rows: List[Tuple[str, str, str]] = []
    if ajimee_json_path and os.path.isfile(ajimee_json_path):
        with open(ajimee_json_path, "r", encoding="utf-8") as fa:
            ajimee_items = json.load(fa)
        for idx, item in enumerate(ajimee_items):
            item_id = f"ajimee_{item.get('index', idx)}"
            ctx = str(item.get("context_text") or "")
            reading = normalize_reading(str(item["input"]))
            expected_list = [str(x) for x in (item.get("expected_output") or []) if str(x)]
            if not expected_list:
                raise ValueError(f"AJIMEE item {item_id!r} has empty expected_output")
            s2_rows.append((item_id, ctx, reading))
            refs["s2_ajimee"][item_id] = {
                "id": item_id,
                "domain": "with_ctx" if ctx else "no_ctx",
                "has_context": bool(ctx),
                "context_prev": ctx,
                "reading": reading,
                "refs": expected_list,
            }

    s4_div_rows: List[Tuple[str, str, str]] = []
    if diversity_path and os.path.isfile(diversity_path):
        with open(diversity_path, "r", encoding="utf-8") as fdiv:
            for raw in fdiv:
                line = raw.strip()
                if not line:
                    continue
                item = json.loads(line)
                item_id = str(item["id"])
                reading = normalize_reading(str(item["reading"]))
                expected_full = str(item["expected_full"])
                acc_full = [str(x) for x in (item.get("acceptable_full") or [expected_full])]
                if expected_full not in acc_full:
                    acc_full.insert(0, expected_full)
                acc_prefixes = [
                    str(x) for x in (item.get("acceptable_prefixes") or [item.get("expected_prefix", "")]) if str(x)
                ]
                forbidden = [str(x) for x in (item.get("forbidden_substrings") or []) if str(x)]
                s4_div_rows.append((item_id, "", reading))
                refs["s4_diversity"][item_id] = {
                    "id": item_id,
                    "domain": str(item.get("category") or "unknown"),
                    "has_context": False,
                    "context_prev": "",
                    "reading": reading,
                    "refs": acc_full,
                    "acceptable_prefixes": acc_prefixes,
                    "forbidden_substrings": forbidden,
                }

    s4_flick_rows: List[Tuple[str, str, str]] = []
    if flick_path and os.path.isfile(flick_path):
        with open(flick_path, "r", encoding="utf-8") as ff:
            flick_data = json.load(ff)
        for item in flick_data.get("cases", []):
            item_id = str(item["id"])
            ctx = str(item.get("context") or "")
            reading = normalize_reading(str(item["input"]))
            target = str(item["target"])
            cat = str(item.get("category") or "unknown")
            s4_flick_rows.append((item_id, ctx, reading))
            refs["s4_flick"][item_id] = {
                "id": item_id,
                "domain": cat,
                "has_context": bool(ctx),
                "context_prev": ctx,
                "reading": reading,
                "refs": [target],
                "is_normal_kana_subset": cat != "skeleton_input",
            }

    os.makedirs(out_dir, exist_ok=True)
    _write_tsv_rows(os.path.join(out_dir, "s3_dev.tsv"), s3_dev_rows)
    _write_tsv_rows(os.path.join(out_dir, "s3_test.tsv"), s3_test_rows)
    _write_tsv_rows(os.path.join(out_dir, "s3_crosscheck_100.tsv"), s3_crosscheck_rows)
    if s2_rows:
        _write_tsv_rows(os.path.join(out_dir, "s2_ajimee.tsv"), s2_rows)
    if s4_div_rows:
        _write_tsv_rows(os.path.join(out_dir, "s4_diversity.tsv"), s4_div_rows)
    if s4_flick_rows:
        _write_tsv_rows(os.path.join(out_dir, "s4_flick.tsv"), s4_flick_rows)
    refs_path = os.path.join(out_dir, "references.json")
    _write_json_atomic(refs_path, refs)

    return {
        "outDir": out_dir,
        "counts": {
            "s3_dev": len(s3_dev_rows),
            "s3_test": len(s3_test_rows),
            "s3_crosscheck_100": len(s3_crosscheck_rows),
            "s2_ajimee": len(s2_rows),
            "s4_diversity": len(s4_div_rows),
            "s4_flick": len(s4_flick_rows),
        },
        "referencesJson": refs_path,
    }


def prepare_anchor_dev(
    mozc_dict_dir: str,
    out_dir: str,
    n_conv: int = 500,
    n_pred: int = 500,
) -> dict:
    """
    Builds leakage-free core-preservation dev probes strictly from Mozc's own OSS
    training anchor (`dictionary0*.txt`), completely independent of S1-S4 holdouts.
    """
    dict_files = sorted(glob.glob(os.path.join(mozc_dict_dir, "dictionary0*.txt")))
    if not dict_files:
        raise FileNotFoundError(f"No dictionary0*.txt files found under {mozc_dict_dir!r}")

    conv_pool: Dict[str, set] = {}
    pred_pool: Dict[str, set] = {}
    for fp in dict_files:
        with open(fp, "r", encoding="utf-8") as f:
            for raw_line in f:
                line = raw_line.rstrip("\r\n")
                if not line:
                    continue
                parts = line.split("\t")
                if len(parts) < 5:
                    continue
                reading = parts[0]
                if not (2 <= len(reading) <= 6):
                    continue
                try:
                    lid = int(parts[1])
                except ValueError:
                    continue
                surface = parts[4]
                if not surface:
                    continue
                if lid == 1851:
                    conv_pool.setdefault(reading, set()).add(surface)
                elif 1917 <= lid <= 1940:
                    pred_pool.setdefault(reading, set()).add(surface)

    eligible_conv = [r for r, ss in conv_pool.items() if len(ss) >= 3]
    eligible_pred = [r for r, ss in pred_pool.items() if len(ss) >= 3]

    eligible_conv.sort(
        key=lambda r: hashlib.sha256(f"mozc-anchor-dev-conv-v1:{r}".encode("utf-8")).hexdigest()
    )
    eligible_pred.sort(
        key=lambda r: hashlib.sha256(f"mozc-anchor-dev-pred-v1:{r}".encode("utf-8")).hexdigest()
    )

    chosen_conv = eligible_conv[: max(0, int(n_conv))]
    chosen_pred = eligible_pred[: max(0, int(n_pred))]

    conv_rows: List[Tuple[str, str, str]] = []
    pred_rows: List[Tuple[str, str, str]] = []
    anchor_refs: Dict[str, Dict[str, dict]] = {"conv": {}, "pred": {}}

    for idx, r in enumerate(chosen_conv, 1):
        item_id = f"ac_{idx:04d}"
        conv_rows.append((item_id, "", r))
        anchor_refs["conv"][item_id] = {"reading": r, "surfaces": sorted(conv_pool[r])}

    for idx, r in enumerate(chosen_pred, 1):
        item_id = f"ap_{idx:04d}"
        pred_rows.append((item_id, "", r))
        anchor_refs["pred"][item_id] = {"reading": r, "surfaces": sorted(pred_pool[r])}

    os.makedirs(out_dir, exist_ok=True)
    _write_tsv_rows(os.path.join(out_dir, "anchor_dev_conv.tsv"), conv_rows)
    _write_tsv_rows(os.path.join(out_dir, "anchor_dev_pred.tsv"), pred_rows)
    refs_path = os.path.join(out_dir, "anchor_dev_refs.json")
    _write_json_atomic(refs_path, anchor_refs)

    return {
        "outDir": out_dir,
        "eligibleConvReadings": len(eligible_conv),
        "eligiblePredReadings": len(eligible_pred),
        "convCount": len(conv_rows),
        "predCount": len(pred_rows),
        "anchorRefsJson": refs_path,
    }


# ==============================================================================
# 2. Unmodified `converter_main` Cross-Check (`crosscheck`)
# ==============================================================================

_SEG_HEADER_RE = re.compile(r"^---------- Segment (\d+)/(\d+) \[([^\]]+)\] ----------$")
_CAND_LINE_RE = re.compile(r"^  (-?\d+)/(\d+) (.*)$")


def parse_converter_main_transcript(text: str) -> List[str]:
    """
    Parses `converter_main` stdout where each query was bracketed by `reset` -> `start <key>` -> `__END_QUERY__`
    (unknown command emitting `ExecCommand() return false`). Returns concatenated Top-1 string per query.
    """
    results: List[str] = []
    blocks = text.split("ExecCommand() return false")
    # Last trailing piece after final sentinel has no query
    for block in blocks[:-1]:
        current_seg_type = ""
        current_seg_top1: Optional[str] = None
        top1_parts: List[str] = []
        in_seg = False
        for line in block.splitlines():
            m_seg = _SEG_HEADER_RE.match(line)
            if m_seg:
                if in_seg and current_seg_type != "HISTORY" and current_seg_top1 is not None:
                    top1_parts.append(current_seg_top1)
                current_seg_type = m_seg.group(3)
                current_seg_top1 = None
                in_seg = True
                continue
            if in_seg:
                m_cand = _CAND_LINE_RE.match(line)
                if m_cand and int(m_cand.group(1)) == 0 and current_seg_top1 is None:
                    current_seg_top1 = m_cand.group(3)
        if in_seg and current_seg_type != "HISTORY" and current_seg_top1 is not None:
            top1_parts.append(current_seg_top1)
        results.append("".join(top1_parts))
    return results


def run_crosscheck(
    converter_main_bin: str,
    data_file: str,
    input_tsv: str,
    batch_jsonl: str,
    engine_type: str = "desktop",
) -> dict:
    if not os.path.isfile(converter_main_bin):
        raise FileNotFoundError(f"Missing converter_main binary: {converter_main_bin}")
    if not os.path.isfile(data_file):
        raise FileNotFoundError(f"Missing data_file: {data_file}")

    rows: List[Tuple[str, str, str]] = []
    with open(input_tsv, "r", encoding="utf-8") as f:
        for raw in f:
            line = raw.rstrip("\r\n")
            if not line:
                continue
            parts = line.split("\t")
            rows.append((parts[0], parts[1], parts[2]))

    if not rows:
        raise ValueError(f"Empty crosscheck input TSV: {input_tsv}")
    for r_id, ctx, _rd in rows:
        if ctx:
            raise ValueError(f"Crosscheck expects context-empty rows; found context in {r_id!r}")

    batch_map = _read_jsonl_results(batch_jsonl)

    stdin_lines = ["disableuserhistory"]
    for _r_id, _ctx, reading in rows:
        stdin_lines.append("reset")
        if engine_type == "mobile":
            stdin_lines.append(f"predict {reading}")
        else:
            stdin_lines.append(f"start {reading}")
        stdin_lines.append("__END_QUERY__")
    stdin_payload = "\n".join(stdin_lines) + "\n"

    engine_name = "" if engine_type == "mobile" else "oss"
    with tempfile.TemporaryDirectory(prefix="mozc_crosscheck_") as prof_dir:
        cmd = [
            converter_main_bin,
            f"--engine_data_path={data_file}",
            f"--engine_name={engine_name}",
            f"--engine_type={engine_type}",
            f"--user_profile_dir={prof_dir}",
            "--max_candidates_to_show=3",
        ]
        proc = subprocess.run(
            cmd,
            input=stdin_payload,
            text=True,
            capture_output=True,
            check=True,
        )

    cm_top1s = parse_converter_main_transcript(proc.stdout)
    if len(cm_top1s) != len(rows):
        raise AssertionError(
            f"Crosscheck parsed {len(cm_top1s)} blocks from converter_main, expected {len(rows)}"
        )

    mismatches = []
    for (r_id, _ctx, reading), cm_top1 in zip(rows, cm_top1s):
        if r_id not in batch_map:
            raise KeyError(f"Query {r_id!r} missing from batch_jsonl {batch_jsonl}")
        batch_top1 = str(batch_map[r_id]["top1"])
        if cm_top1 != batch_top1:
            mismatches.append(
                {
                    "id": r_id,
                    "reading": reading,
                    "converter_main": cm_top1,
                    "batch_main": batch_top1,
                }
            )

    if mismatches:
        raise AssertionError(
            f"Crosscheck failed with {len(mismatches)}/{len(rows)} Top-1 mismatches; "
            f"first={mismatches[0]!r}"
        )

    return {
        "crosscheckPassed": True,
        "engineType": engine_type,
        "checkedCount": len(rows),
        "matches": len(rows),
        "mismatches": 0,
    }


# ==============================================================================
# 3. Core Metrics & Exact Statistical Tests
# ==============================================================================


def get_rank(target: str, segments: Sequence[dict], current_segment: int = 0) -> int:
    """
    Exact Python port of Mozc `QualityRegressionUtil::GetRank`.
    Returns 0-indexed rank or -1 if `target` is unreachable via candidate paths.
    """
    if current_segment >= len(segments):
        return 0 if target == "" else -1

    seg = segments[current_segment]
    rank = 0
    seen = set()
    for cand in seg.get("candidates") or []:
        cand_val = str(cand["value"])
        if cand_val in seen:
            continue
        seen.add(cand_val)

        if not target.startswith(cand_val):
            rank += 1
            continue
        eff = max(1, int(cand.get("eff", 1)))
        rest = get_rank(target[len(cand_val) :], segments, current_segment + eff)
        if rest == -1:
            rank += 1
            continue
        return rank + rest
    return -1


def best_rank_for_refs(refs: Sequence[str], segments: Sequence[dict]) -> int:
    best = -1
    for ref in refs:
        r = get_rank(ref, segments, 0)
        if r >= 0 and (best == -1 or r < best):
            best = r
    return best


def levenshtein_distance(a: str, b: str) -> int:
    if a == b:
        return 0
    if len(a) < len(b):
        a, b = b, a
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        curr = [i]
        for j, cb in enumerate(b, 1):
            cost = 0 if ca == cb else 1
            curr.append(min(curr[-1] + 1, prev[j] + 1, prev[j - 1] + cost))
        prev = curr
    return prev[-1]


def min_cer(refs: Sequence[str], hyp: str) -> float:
    cers = [
        (levenshtein_distance(ref, hyp) / len(ref)) if len(ref) > 0 else float(len(hyp) > 0)
        for ref in refs
    ]
    return min(cers) if cers else 1.0


def mcnemar_exact_p(wins: int, losses: int) -> float:
    """Two-sided exact binomial McNemar p-value computed safely in log-space."""
    n = wins + losses
    if n <= 0:
        return 1.0
    k = min(wins, losses)
    if k * 2 == n:
        return 1.0
    log_half_n = -n * math.log(2.0)
    lg_n1 = math.lgamma(n + 1)
    tail = 0.0
    for i in range(k + 1):
        log_p = lg_n1 - math.lgamma(i + 1) - math.lgamma(n - i + 1) + log_half_n
        tail += math.exp(log_p)
    return min(1.0, 2.0 * tail)


def _draw_binomial(rng: random.Random, n: int, p: float) -> int:
    """Exact Binomial(n, p) draw using Python 3.12 stdlib (or exact geometric skip fallback)."""
    if n <= 0 or p <= 0.0:
        return 0
    if p >= 1.0:
        return n
    if hasattr(rng, "binomialvariate"):
        return rng.binomialvariate(n, p)
    if n <= 64 or n * min(p, 1.0 - p) >= 20.0:
        return sum(1 for _ in range(n) if rng.random() < p)
    flip = False
    if p > 0.5:
        p = 1.0 - p
        flip = True
    log_q = math.log1p(-p)
    k = 0
    pos = 0
    while True:
        u = rng.random()
        if u <= 0.0:
            continue
        pos += int(math.floor(math.log(u) / log_q)) + 1
        if pos > n:
            break
        k += 1
    return (n - k) if flip else k


def stratified_binary_bootstrap_ci(
    hits_base: Sequence[int],
    hits_treat: Sequence[int],
    strata: Sequence[str],
    n_resamples: int = 10000,
    seed: int = 20261215,
    scale: float = 100.0,
) -> dict:
    """
    Exact domain-stratified bootstrap 95% CI for `(mean(treat) - mean(base)) * scale`.
    Uses Multinomial(+1, 0, -1) per stratum for O(strata * R) speed with identical distribution.
    """
    n_total = len(hits_base)
    if n_total == 0:
        return {"delta": 0.0, "ciLow": 0.0, "ciHigh": 0.0, "n": 0, "wins": 0, "losses": 0}

    by_stratum: Dict[str, List[int]] = {}
    wins = 0
    losses = 0
    sum_diff = 0
    for hb, ht, st in zip(hits_base, hits_treat, strata):
        d = int(ht) - int(hb)
        if d > 0:
            wins += 1
        elif d < 0:
            losses += 1
        sum_diff += d
        counts = by_stratum.get(st)
        if counts is None:
            counts = [0, 0, 0]  # [n_total_s, n_pos, n_neg]
            by_stratum[st] = counts
        counts[0] += 1
        if d > 0:
            counts[1] += 1
        elif d < 0:
            counts[2] += 1

    obs_delta = (sum_diff / n_total) * scale
    if wins == 0 and losses == 0:
        return {
            "delta": round(obs_delta, 4),
            "ciLow": round(obs_delta, 4),
            "ciHigh": round(obs_delta, 4),
            "n": n_total,
            "wins": 0,
            "losses": 0,
        }

    stratum_specs = list(by_stratum.values())
    rng = random.Random(seed)
    boot_deltas: List[float] = []
    for _ in range(n_resamples):
        acc = 0
        for n_s, n_pos, n_neg in stratum_specs:
            n_nz = n_pos + n_neg
            if n_nz == 0:
                continue
            k_nz = _draw_binomial(rng, n_s, n_nz / n_s)
            if k_nz == 0:
                continue
            k_pos = _draw_binomial(rng, k_nz, n_pos / n_nz)
            k_neg = k_nz - k_pos
            acc += k_pos - k_neg
        boot_deltas.append((acc / n_total) * scale)

    boot_deltas.sort()
    lo = boot_deltas[int(0.025 * n_resamples)]
    hi = boot_deltas[min(n_resamples - 1, int(0.975 * n_resamples))]
    return {
        "delta": round(obs_delta, 4),
        "ciLow": round(lo, 4),
        "ciHigh": round(hi, 4),
        "n": n_total,
        "wins": wins,
        "losses": losses,
    }


def stratified_continuous_bootstrap_ci(
    vals_base: Sequence[float],
    vals_treat: Sequence[float],
    strata: Sequence[str],
    n_resamples: int = 10000,
    seed: int = 20261215,
) -> dict:
    """Exact domain-stratified bootstrap 95% CI for `mean(treat - base)` exploiting sparsity."""
    n_total = len(vals_base)
    if n_total == 0:
        return {"delta": 0.0, "ciLow": 0.0, "ciHigh": 0.0, "n": 0}

    by_stratum: Dict[str, List[Any]] = {}
    sum_diff = 0.0
    for vb, vt, st in zip(vals_base, vals_treat, strata):
        d = float(vt) - float(vb)
        sum_diff += d
        entry = by_stratum.get(st)
        if entry is None:
            entry = [0, []]
            by_stratum[st] = entry
        entry[0] += 1
        if d != 0.0:
            entry[1].append(d)

    obs_delta = sum_diff / n_total
    if all(len(entry[1]) == 0 for entry in by_stratum.values()):
        return {
            "delta": round(obs_delta, 6),
            "ciLow": round(obs_delta, 6),
            "ciHigh": round(obs_delta, 6),
            "n": n_total,
        }

    stratum_specs = list(by_stratum.values())
    rng = random.Random(seed + 1)
    boot_deltas: List[float] = []
    for _ in range(n_resamples):
        acc = 0.0
        for n_s, nz_list in stratum_specs:
            if not nz_list:
                continue
            k_nz = _draw_binomial(rng, n_s, len(nz_list) / n_s)
            if k_nz:
                acc += math.fsum(rng.choices(nz_list, k=k_nz))
        boot_deltas.append(acc / n_total)

    boot_deltas.sort()
    lo = boot_deltas[int(0.025 * n_resamples)]
    hi = boot_deltas[min(n_resamples - 1, int(0.975 * n_resamples))]
    return {
        "delta": round(obs_delta, 6),
        "ciLow": round(lo, 6),
        "ciHigh": round(hi, 6),
        "n": n_total,
    }


def _percentile(sorted_vals: Sequence[float], q: float) -> float:
    if not sorted_vals:
        return 0.0
    pos = (len(sorted_vals) - 1) * q
    lo = int(math.floor(pos))
    hi = int(math.ceil(pos))
    if lo == hi:
        return float(sorted_vals[lo])
    frac = pos - lo
    return float(sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac)


def score_suite_arm(
    item_metas: Dict[str, dict],
    results_map: Dict[str, dict],
    item_ids: Optional[Iterable[str]] = None,
) -> dict:
    ids = list(item_ids) if item_ids is not None else sorted(item_metas.keys())
    n = len(ids)
    if n == 0:
        return {
            "n": 0,
            "top1": 0.0,
            "top3": 0.0,
            "top5": 0.0,
            "mrr": 0.0,
            "minCer": 0.0,
            "latP50Ms": 0.0,
            "latP95Ms": 0.0,
            "latP99Ms": 0.0,
        }

    top1_hits = 0
    top3_hits = 0
    top5_hits = 0
    mrr_sum = 0.0
    cer_sum = 0.0
    lat_ms: List[float] = []
    per_item: Dict[str, dict] = {}

    for item_id in ids:
        meta = item_metas[item_id]
        if item_id not in results_map:
            raise KeyError(f"Missing result for item {item_id!r}")
        res = results_map[item_id]
        top1 = str(res["top1"])
        refs = meta["refs"]
        segs = res.get("segments") or []

        is_top1 = int(any(top1 == r for r in refs))
        rank = best_rank_for_refs(refs, segs)
        # Keep top1 strict match even if candidate list truncated beyond max_candidates
        if is_top1 and rank != 0:
            rank = 0
        is_top3 = int(is_top1 or (0 <= rank < 3))
        is_top5 = int(is_top1 or (0 <= rank < 5))
        rr = (1.0 / (rank + 1)) if rank >= 0 else 0.0
        cer = min_cer(refs, top1)
        dt_ms = float(res.get("elapsed_us", 0)) / 1000.0

        top1_hits += is_top1
        top3_hits += is_top3
        top5_hits += is_top5
        mrr_sum += rr
        cer_sum += cer
        lat_ms.append(dt_ms)
        per_item[item_id] = {
            "top1_str": top1,
            "hit1": is_top1,
            "rank": rank,
            "cer": cer,
        }

    lat_ms.sort()
    return {
        "n": n,
        "top1Count": top1_hits,
        "top1": round(100.0 * top1_hits / n, 4),
        "top3": round(100.0 * top3_hits / n, 4),
        "top5": round(100.0 * top5_hits / n, 4),
        "mrr": round(mrr_sum / n, 6),
        "minCer": round(cer_sum / n, 6),
        "latP50Ms": round(_percentile(lat_ms, 0.50), 3),
        "latP95Ms": round(_percentile(lat_ms, 0.95), 3),
        "latP99Ms": round(_percentile(lat_ms, 0.99), 3),
        "_perItem": per_item,
    }


def _strip_internal(metrics: dict) -> dict:
    return {k: v for k, v in metrics.items() if not k.startswith("_")}


# ==============================================================================
# 4. `select-floor` Subcommand (§5.2 Single-Scalar Dev Sweep)
# ==============================================================================


def select_cost_floor(
    m0_jsonl: str,
    m1_jsonl: str,
    m2_floor_jsonls: Dict[int, str],
    references_json: str,
    out_json: str,
) -> dict:
    with open(references_json, "r", encoding="utf-8") as fr:
        refs = json.load(fr)
    dev_metas = refs["s3_dev"]
    dev_ids = sorted(dev_metas.keys())

    m0_res = _read_jsonl_results(m0_jsonl)
    m1_res = _read_jsonl_results(m1_jsonl)
    m0_metrics = score_suite_arm(dev_metas, m0_res, dev_ids)
    m1_metrics = score_suite_arm(dev_metas, m1_res, dev_ids)

    m0_hits = {i: m0_metrics["_perItem"][i]["hit1"] for i in dev_ids}
    m0_hit_total = sum(m0_hits.values())

    def _iv_reg_rate(metrics: dict) -> Tuple[int, float]:
        if m0_hit_total == 0:
            return 0, 0.0
        regs = sum(
            1
            for i in dev_ids
            if m0_hits[i] == 1 and metrics["_perItem"][i]["hit1"] == 0
        )
        return regs, regs / m0_hit_total

    m1_iv_regs, m1_iv_rate = _iv_reg_rate(m1_metrics)

    sweep_rows: List[dict] = []
    feasible: List[dict] = []
    for floor in sorted(m2_floor_jsonls.keys()):
        res_map = _read_jsonl_results(m2_floor_jsonls[floor])
        met = score_suite_arm(dev_metas, res_map, dev_ids)
        iv_regs, iv_rate = _iv_reg_rate(met)
        ok_iv = iv_rate <= m1_iv_rate
        ok_top1 = met["top1"] >= m1_metrics["top1"]
        row = {
            "costFloor": int(floor),
            **_strip_internal(met),
            "ivRegressionsVsM0": iv_regs,
            "ivRegressionRateVsM0": round(iv_rate, 6),
            "satisfiesIvConstraint": ok_iv,
            "satisfiesTop1Constraint": ok_top1,
            "satisfiesAll": ok_iv and ok_top1,
        }
        sweep_rows.append(row)
        if row["satisfiesAll"]:
            feasible.append(row)

    constraints_satisfied = len(feasible) > 0
    if feasible:
        chosen = max(
            feasible,
            key=lambda r: (r["top1"], r["mrr"], -r["ivRegressionRateVsM0"], r["costFloor"]),
        )
    else:
        iv_only = [r for r in sweep_rows if r["satisfiesIvConstraint"]]
        pool = iv_only if iv_only else sweep_rows
        chosen = max(
            pool,
            key=lambda r: (r["top1"], r["mrr"], -r["ivRegressionRateVsM0"], r["costFloor"]),
        )

    out_payload = {
        "selectedFloor": int(chosen["costFloor"]),
        "constraintsSatisfied": constraints_satisfied,
        "m0": _strip_internal(m0_metrics),
        "m1": {
            **_strip_internal(m1_metrics),
            "ivRegressionsVsM0": m1_iv_regs,
            "ivRegressionRateVsM0": round(m1_iv_rate, 6),
        },
        "sweep": sweep_rows,
    }
    _write_json_atomic(out_json, out_payload)
    return out_payload


def _score_anchor_preservation(
    anchor_bucket: Dict[str, dict],
    m0_res: Dict[str, dict],
    arm_res: Dict[str, dict],
    top_k: int,
) -> dict:
    baseline_pairs = 0
    preserved_pairs = 0
    dropped_pairs = 0
    for item_id, meta in sorted(anchor_bucket.items()):
        if item_id not in m0_res or item_id not in arm_res:
            raise KeyError(f"Missing anchor result for {item_id!r}")
        m0_segs = m0_res[item_id].get("segments") or []
        arm_segs = arm_res[item_id].get("segments") or []
        for surf in meta.get("surfaces") or []:
            r0 = get_rank(str(surf), m0_segs, 0)
            if 0 <= r0 < top_k:
                baseline_pairs += 1
                ra = get_rank(str(surf), arm_segs, 0)
                if 0 <= ra < top_k:
                    preserved_pairs += 1
                else:
                    dropped_pairs += 1
    return {
        "baselinePairs": baseline_pairs,
        "preservedPairs": preserved_pairs,
        "droppedPairs": dropped_pairs,
        "dropRate": round(dropped_pairs / baseline_pairs, 6) if baseline_pairs else 0.0,
    }


def select_cost_params(
    m0_jsonl: str,
    m1_jsonl: str,
    m2_candidates: Sequence[dict],
    references_json: str,
    out_json: str,
    m0_anchor_conv_jsonl: Optional[str] = None,
    m1_anchor_conv_jsonl: Optional[str] = None,
    m0_anchor_pred_jsonl: Optional[str] = None,
    m1_anchor_pred_jsonl: Optional[str] = None,
    anchor_refs_json: Optional[str] = None,
) -> dict:
    if not m2_candidates:
        raise ValueError("m2_candidates must not be empty.")
    with open(references_json, "r", encoding="utf-8") as fr:
        refs = json.load(fr)
    dev_metas = refs["s3_dev"]
    dev_ids = sorted(dev_metas.keys())

    m0_res = _read_jsonl_results(m0_jsonl)
    m1_res = _read_jsonl_results(m1_jsonl)
    m0_metrics = score_suite_arm(dev_metas, m0_res, dev_ids)
    m1_metrics = score_suite_arm(dev_metas, m1_res, dev_ids)

    m0_hits = {i: m0_metrics["_perItem"][i]["hit1"] for i in dev_ids}
    m0_hit_total = sum(m0_hits.values())

    def _iv_reg_rate(metrics: dict) -> Tuple[int, float]:
        if m0_hit_total == 0:
            return 0, 0.0
        regs = sum(
            1
            for i in dev_ids
            if m0_hits[i] == 1 and metrics["_perItem"][i]["hit1"] == 0
        )
        return regs, regs / m0_hit_total

    m1_iv_regs, m1_iv_rate = _iv_reg_rate(m1_metrics)

    anchor_refs = None
    m0_conv_res = m1_conv_res = m0_pred_res = m1_pred_res = None
    m1_conv_stats = {"baselinePairs": 0, "preservedPairs": 0, "droppedPairs": 0, "dropRate": 0.0}
    m1_pred_stats = {"baselinePairs": 0, "preservedPairs": 0, "droppedPairs": 0, "dropRate": 0.0}
    if anchor_refs_json:
        with open(anchor_refs_json, "r", encoding="utf-8") as fa:
            anchor_refs = json.load(fa)
        if m0_anchor_conv_jsonl and m1_anchor_conv_jsonl and anchor_refs.get("conv"):
            m0_conv_res = _read_jsonl_results(m0_anchor_conv_jsonl)
            m1_conv_res = _read_jsonl_results(m1_anchor_conv_jsonl)
            m1_conv_stats = _score_anchor_preservation(anchor_refs["conv"], m0_conv_res, m1_conv_res, top_k=9)
        if m0_anchor_pred_jsonl and m1_anchor_pred_jsonl and anchor_refs.get("pred"):
            m0_pred_res = _read_jsonl_results(m0_anchor_pred_jsonl)
            m1_pred_res = _read_jsonl_results(m1_anchor_pred_jsonl)
            m1_pred_stats = _score_anchor_preservation(anchor_refs["pred"], m0_pred_res, m1_pred_res, top_k=30)

    sweep_rows: List[dict] = []
    sorted_cands = sorted(m2_candidates, key=lambda c: (int(c["floor"]), int(c["offset"])))
    for cand in sorted_cands:
        floor = int(cand["floor"])
        offset = int(cand["offset"])
        res_map = _read_jsonl_results(cand["s3Jsonl"])
        met = score_suite_arm(dev_metas, res_map, dev_ids)
        iv_regs, iv_rate = _iv_reg_rate(met)
        ok_iv = iv_rate <= m1_iv_rate
        ok_top1 = met["top1"] >= m1_metrics["top1"]

        if anchor_refs and m0_conv_res is not None and cand.get("anchorConvJsonl"):
            conv_res = _read_jsonl_results(cand["anchorConvJsonl"])
            conv_stats = _score_anchor_preservation(anchor_refs["conv"], m0_conv_res, conv_res, top_k=9)
            ok_conv = conv_stats["dropRate"] <= m1_conv_stats["dropRate"]
        else:
            conv_stats = {"baselinePairs": 0, "preservedPairs": 0, "droppedPairs": 0, "dropRate": 0.0}
            ok_conv = True

        if anchor_refs and m0_pred_res is not None and cand.get("anchorPredJsonl"):
            pred_res = _read_jsonl_results(cand["anchorPredJsonl"])
            pred_stats = _score_anchor_preservation(anchor_refs["pred"], m0_pred_res, pred_res, top_k=30)
            ok_pred = pred_stats["dropRate"] <= m1_pred_stats["dropRate"]
        else:
            pred_stats = {"baselinePairs": 0, "preservedPairs": 0, "droppedPairs": 0, "dropRate": 0.0}
            ok_pred = True

        row = {
            "costFloor": floor,
            "costOffset": offset,
            **_strip_internal(met),
            "ivRegressionsVsM0": iv_regs,
            "ivRegressionRateVsM0": round(iv_rate, 6),
            "anchorConvBaselinePairs": conv_stats["baselinePairs"],
            "anchorConvDroppedPairs": conv_stats["droppedPairs"],
            "anchorConvDropRate": conv_stats["dropRate"],
            "anchorPredBaselinePairs": pred_stats["baselinePairs"],
            "anchorPredDroppedPairs": pred_stats["droppedPairs"],
            "anchorPredDropRate": pred_stats["dropRate"],
            "satisfiesIvConstraint": ok_iv,
            "satisfiesTop1Constraint": ok_top1,
            "satisfiesAnchorConvConstraint": ok_conv,
            "satisfiesAnchorPredConstraint": ok_pred,
            "satisfiesAll": ok_iv and ok_top1 and ok_conv and ok_pred,
        }
        sweep_rows.append(row)

    all_ok = [r for r in sweep_rows if r["satisfiesAll"]]
    safety_ok = [
        r
        for r in sweep_rows
        if r["satisfiesIvConstraint"]
        and r["satisfiesAnchorConvConstraint"]
        and r["satisfiesAnchorPredConstraint"]
    ]
    anchor_ok = [
        r
        for r in sweep_rows
        if r["satisfiesAnchorConvConstraint"] and r["satisfiesAnchorPredConstraint"]
    ]

    if all_ok:
        selection_tier = "all_constraints"
        chosen = max(
            all_ok,
            key=lambda r: (
                r["top1"],
                r["mrr"],
                -r["ivRegressionRateVsM0"],
                -r["anchorPredDropRate"],
                -r["anchorConvDropRate"],
                r["costOffset"],
                r["costFloor"],
            ),
        )
    elif safety_ok:
        selection_tier = "safety_constraints"
        chosen = max(
            safety_ok,
            key=lambda r: (
                r["top1"],
                r["mrr"],
                -r["anchorPredDropRate"],
                -r["anchorConvDropRate"],
                r["costOffset"],
                r["costFloor"],
            ),
        )
    elif anchor_ok:
        selection_tier = "anchor_preservation"
        chosen = max(
            anchor_ok,
            key=lambda r: (
                r["top1"],
                r["mrr"],
                -r["ivRegressionRateVsM0"],
                -r["anchorPredDropRate"],
                -r["anchorConvDropRate"],
                r["costOffset"],
                r["costFloor"],
            ),
        )
    else:
        selection_tier = "fallback_min_crowding"
        chosen = max(
            sweep_rows,
            key=lambda r: (
                -(r["anchorPredDropRate"] + r["anchorConvDropRate"]),
                r["top1"],
                r["mrr"],
                -r["ivRegressionRateVsM0"],
                r["costOffset"],
                r["costFloor"],
            ),
        )

    out_payload = {
        "selectedFloor": int(chosen["costFloor"]),
        "selectedOffset": int(chosen["costOffset"]),
        "constraintsSatisfied": len(all_ok) > 0,
        "selectionTier": selection_tier,
        "m0": _strip_internal(m0_metrics),
        "m1": {
            **_strip_internal(m1_metrics),
            "ivRegressionsVsM0": m1_iv_regs,
            "ivRegressionRateVsM0": round(m1_iv_rate, 6),
            "anchorConvBaselinePairs": m1_conv_stats["baselinePairs"],
            "anchorConvDroppedPairs": m1_conv_stats["droppedPairs"],
            "anchorConvDropRate": m1_conv_stats["dropRate"],
            "anchorPredBaselinePairs": m1_pred_stats["baselinePairs"],
            "anchorPredDroppedPairs": m1_pred_stats["droppedPairs"],
            "anchorPredDropRate": m1_pred_stats["dropRate"],
        },
        "sweep": sweep_rows,
    }
    _write_json_atomic(out_json, out_payload)
    return out_payload


# ==============================================================================
# 5. Full Holdout Analysis & Go/No-Go Evaluation (`analyze`)
# ==============================================================================


def parse_quality_regression_tsv(path: str) -> List[dict]:
    """Parses `quality_regression_main` output lines (`OK:`/`FAILED:\\t<key>\\t<actual>\\t<command>\\t<expected>`)."""
    rows: List[dict] = []
    with open(path, "r", encoding="utf-8") as f:
        for idx, raw_line in enumerate(f):
            line = raw_line.rstrip("\r\n")
            if not line:
                continue
            parts = line.split("\t")
            status = parts[0].rstrip(":").strip()
            ok = status == "OK"
            rows.append(
                {
                    "idx": idx,
                    "ok": ok,
                    "status": status,
                    "key": parts[1] if len(parts) > 1 else "",
                    "actual": parts[2] if len(parts) > 2 else "",
                    "command": parts[3] if len(parts) > 3 else "",
                    "expected": parts[4] if len(parts) > 4 else "",
                }
            )
    return rows


def _compare_pair(
    metas: Dict[str, dict],
    ids: Sequence[str],
    base_metrics: dict,
    treat_metrics: dict,
    n_resamples: int = 10000,
) -> dict:
    strata = [str(metas[i].get("domain") or "unknown") for i in ids]
    hb = [base_metrics["_perItem"][i]["hit1"] for i in ids]
    ht = [treat_metrics["_perItem"][i]["hit1"] for i in ids]
    cb = [base_metrics["_perItem"][i]["cer"] for i in ids]
    ct = [treat_metrics["_perItem"][i]["cer"] for i in ids]

    top1_ci = stratified_binary_bootstrap_ci(hb, ht, strata, n_resamples=n_resamples, scale=100.0)
    cer_ci = stratified_continuous_bootstrap_ci(cb, ct, strata, n_resamples=n_resamples)
    p_val = mcnemar_exact_p(top1_ci["wins"], top1_ci["losses"])
    return {
        "n": len(ids),
        "baseTop1": round(100.0 * sum(hb) / len(ids), 4) if ids else 0.0,
        "treatTop1": round(100.0 * sum(ht) / len(ids), 4) if ids else 0.0,
        "deltaTop1Pt": top1_ci["delta"],
        "ci95Top1Pt": [top1_ci["ciLow"], top1_ci["ciHigh"]],
        "wins": top1_ci["wins"],
        "losses": top1_ci["losses"],
        "mcnemarP": round(p_val, 8),
        "baseMinCer": round(sum(cb) / len(ids), 6) if ids else 0.0,
        "treatMinCer": round(sum(ct) / len(ids), 6) if ids else 0.0,
        "deltaMinCer": cer_ci["delta"],
        "ci95MinCer": [cer_ci["ciLow"], cer_ci["ciHigh"]],
    }


def _score_diversity_arm(metas: Dict[str, dict], results_map: Dict[str, dict]) -> dict:
    ids = sorted(metas.keys())
    n = len(ids)
    full_hits = 0
    prefix_hits = 0
    forbidden_hits = 0
    for item_id in ids:
        meta = metas[item_id]
        top1 = str(results_map[item_id]["top1"])
        if any(top1 == r for r in meta["refs"]):
            full_hits += 1
        prefixes = meta.get("acceptable_prefixes") or []
        if any(top1.startswith(p) for p in prefixes):
            prefix_hits += 1
        if any(bad in top1 for bad in (meta.get("forbidden_substrings") or [])):
            forbidden_hits += 1
    return {
        "n": n,
        "acceptableFullAcc": round(100.0 * full_hits / n, 4) if n else 0.0,
        "prefixAcc": round(100.0 * prefix_hits / n, 4) if n else 0.0,
        "forbiddenHitCount": forbidden_hits,
        "forbiddenRate": round(100.0 * forbidden_hits / n, 4) if n else 0.0,
    }


def _collect_top_regressions(
    metas: Dict[str, dict],
    ids: Sequence[str],
    base_arm: str,
    treat_arm: str,
    arm_results: Dict[str, Dict[str, dict]],
    base_metrics: dict,
    treat_metrics: dict,
    limit: int = 30,
) -> List[dict]:
    regs: List[dict] = []
    for item_id in ids:
        hb = base_metrics["_perItem"][item_id]["hit1"]
        ht = treat_metrics["_perItem"][item_id]["hit1"]
        if hb == 1 and ht == 0:
            meta = metas[item_id]
            cer_diff = treat_metrics["_perItem"][item_id]["cer"] - base_metrics["_perItem"][item_id]["cer"]
            regs.append(
                {
                    "id": item_id,
                    "domain": meta.get("domain"),
                    "hasContext": meta.get("has_context"),
                    "context": meta.get("context_prev", ""),
                    "reading": meta.get("reading", ""),
                    "refs": meta.get("refs", []),
                    f"{base_arm}_top1": base_metrics["_perItem"][item_id]["top1_str"],
                    f"{treat_arm}_top1": treat_metrics["_perItem"][item_id]["top1_str"],
                    "m0_top1": str(arm_results["M0"][item_id]["top1"]) if "M0" in arm_results else "",
                    "cerPenalty": round(cer_diff, 4),
                    "treatRank": treat_metrics["_perItem"][item_id]["rank"],
                }
            )
    regs.sort(key=lambda r: (-r["cerPenalty"], r["id"]))
    return regs[:limit]


def run_analysis(config: dict, out_dir: str, n_resamples: int = 10000) -> dict:
    with open(config["referencesJson"], "r", encoding="utf-8") as fr:
        refs = json.load(fr)

    arms_order: List[str] = list(config["arms"])
    # Load optional S1 QR TSVs: config["s1"] = {arm: {"oss": path, "regression": path, "myoji": optional_path}}
    s1_summary: Dict[str, Dict[str, dict]] = {}
    s1_raw: Dict[str, Dict[str, List[dict]]] = {}
    for arm, files_dict in (config.get("s1") or {}).items():
        s1_summary[arm] = {}
        s1_raw[arm] = {}
        for suite_name, path in files_dict.items():
            if path and os.path.isfile(path):
                parsed = parse_quality_regression_tsv(path)
                s1_raw[arm][suite_name] = parsed
                ok_cnt = sum(1 for r in parsed if r["ok"])
                s1_summary[arm][suite_name] = {
                    "total": len(parsed),
                    "ok": ok_cnt,
                    "failed": len(parsed) - ok_cnt,
                    "passRate": round(100.0 * ok_cnt / len(parsed), 4) if parsed else 0.0,
                }

    def _qr_pair(base_arm: str, treat_arm: str, suites: Sequence[str]) -> dict:
        wins = 0
        losses = 0
        total = 0
        new_fails_sample: List[dict] = []
        for su in suites:
            rb = (s1_raw.get(base_arm) or {}).get(su)
            rt = (s1_raw.get(treat_arm) or {}).get(su)
            if not rb or not rt:
                continue
            for row_b, row_t in zip(rb, rt):
                total += 1
                if not row_b["ok"] and row_t["ok"]:
                    wins += 1
                elif row_b["ok"] and not row_t["ok"]:
                    losses += 1
                    if len(new_fails_sample) < 20:
                        new_fails_sample.append({"suite": su, **row_t, "baseActual": row_b["actual"]})
        return {
            "total": total,
            "wins": wins,
            "losses": losses,
            "net": wins - losses,
            "newFailuresSample": new_fails_sample,
        }

    s1_comparisons = {
        "M2_vs_M1_core": _qr_pair("M1", "M2", ("oss", "regression")),
        "M2_vs_M0_core": _qr_pair("M0", "M2", ("oss", "regression")),
        "M1_vs_M0_core": _qr_pair("M0", "M1", ("oss", "regression")),
        "M4_vs_M3_core": _qr_pair("M3", "M4", ("oss", "regression")),
        "M2_direct_vs_M0_core": _qr_pair("M0", "M2-direct", ("oss", "regression")),
        "M2_vs_M1_myoji": _qr_pair("M1", "M2", ("myoji",)),
        "M4_vs_M3_myoji": _qr_pair("M3", "M4", ("myoji",)),
    }

    # Desktop S3-test, S2 AJIMEE, S4
    desktop_paths: Dict[str, Dict[str, str]] = config.get("desktop") or {}

    def _eval_batch_suite(suite_key: str, metas: Dict[str, dict]) -> dict:
        if not metas:
            return {"present": False}
        ids = sorted(metas.keys())
        raw_results: Dict[str, Dict[str, dict]] = {}
        arm_metrics: Dict[str, dict] = {}
        for arm in arms_order:
            p = (desktop_paths.get(arm) or {}).get(suite_key)
            if not p or not os.path.isfile(p):
                continue
            raw_results[arm] = _read_jsonl_results(p)
            arm_metrics[arm] = score_suite_arm(metas, raw_results[arm], ids)

        comparisons = {}
        for b_arm, t_arm in (("M1", "M2"), ("M3", "M4"), ("M0", "M2"), ("M0", "M4"), ("M0", "M1"), ("M0", "M3"), ("M2", "M2-direct")):
            if b_arm in arm_metrics and t_arm in arm_metrics:
                comparisons[f"{t_arm}_vs_{b_arm}"] = _compare_pair(
                    metas, ids, arm_metrics[b_arm], arm_metrics[t_arm], n_resamples=n_resamples
                )
        return {
            "present": True,
            "n": len(ids),
            "arms": {a: _strip_internal(m) for a, m in arm_metrics.items()},
            "comparisons": comparisons,
            "_raw": raw_results,
            "_metrics": arm_metrics,
        }

    s3_res = _eval_batch_suite("s3_test", refs.get("s3_test") or {})
    s2_res = _eval_batch_suite("s2_ajimee", refs.get("s2_ajimee") or {})
    s4_flick_res = _eval_batch_suite("s4_flick", refs.get("s4_flick") or {})

    # Diagnostic slices for S3-test
    s3_slices: Dict[str, dict] = {}
    if s3_res.get("present"):
        s3_metas = refs["s3_test"]
        s3_ids = sorted(s3_metas.keys())
        m0_per = s3_res["_metrics"]["M0"]["_perItem"] if "M0" in s3_res["_metrics"] else {}
        slice_defs: Dict[str, List[str]] = {
            "m0_miss_oov": [i for i in s3_ids if m0_per and m0_per[i]["hit1"] == 0],
            "m0_iv": [i for i in s3_ids if m0_per and m0_per[i]["hit1"] == 1],
            "with_ctx": [i for i in s3_ids if s3_metas[i]["has_context"]],
            "no_ctx": [i for i in s3_ids if not s3_metas[i]["has_context"]],
        }
        for dom in sorted({s3_metas[i]["domain"] for i in s3_ids}):
            slice_defs[f"domain_{dom}"] = [i for i in s3_ids if s3_metas[i]["domain"] == dom]

        for sname, sids in slice_defs.items():
            if not sids:
                continue
            per_a = {
                a: _strip_internal(score_suite_arm(s3_metas, s3_res["_raw"][a], sids))
                for a in arms_order
                if a in s3_res["_raw"]
            }
            pairs = {}
            for b_arm, t_arm in (("M1", "M2"), ("M3", "M4"), ("M0", "M2"), ("M0", "M4")):
                if b_arm in s3_res["_metrics"] and t_arm in s3_res["_metrics"]:
                    pairs[f"{t_arm}_vs_{b_arm}"] = _compare_pair(
                        s3_metas, sids, s3_res["_metrics"][b_arm], s3_res["_metrics"][t_arm], n_resamples=min(2000, n_resamples)
                    )
            s3_slices[sname] = {"n": len(sids), "arms": per_a, "comparisons": pairs}

    # Diagnostic slices for S2 AJIMEE
    s2_slices: Dict[str, dict] = {}
    if s2_res.get("present"):
        s2_metas = refs["s2_ajimee"]
        for sname, flag in (("with_ctx", True), ("no_ctx", False)):
            sids = [i for i in sorted(s2_metas.keys()) if s2_metas[i]["has_context"] is flag]
            if sids:
                s2_slices[sname] = {
                    "n": len(sids),
                    "arms": {
                        a: _strip_internal(score_suite_arm(s2_metas, s2_res["_raw"][a], sids))
                        for a in arms_order
                        if a in s2_res["_raw"]
                    },
                    "comparisons": {
                        f"{t_arm}_vs_{b_arm}": _compare_pair(
                            s2_metas, sids, s2_res["_metrics"][b_arm], s2_res["_metrics"][t_arm], n_resamples=n_resamples
                        )
                        for b_arm, t_arm in (("M1", "M2"), ("M3", "M4"))
                        if b_arm in s2_res["_metrics"] and t_arm in s2_res["_metrics"]
                    },
                }

    # S4 diversity
    s4_div_summary: Dict[str, dict] = {}
    div_metas = refs.get("s4_diversity") or {}
    if div_metas:
        for arm in arms_order:
            p = (desktop_paths.get(arm) or {}).get("s4_diversity")
            if p and os.path.isfile(p):
                s4_div_summary[arm] = _score_diversity_arm(div_metas, _read_jsonl_results(p))

    # S4 normal-kana subset of flick
    s4_flick_normal: Dict[str, dict] = {}
    if s4_flick_res.get("present"):
        fmetas = refs["s4_flick"]
        normal_ids = [i for i in sorted(fmetas.keys()) if fmetas[i].get("is_normal_kana_subset")]
        if normal_ids:
            s4_flick_normal = {
                a: _strip_internal(score_suite_arm(fmetas, s4_flick_res["_raw"][a], normal_ids))
                for a in arms_order
                if a in s4_flick_res["_raw"]
            }

    # Optional Mobile secondary suites
    mobile_paths: Dict[str, Dict[str, str]] = config.get("mobile") or {}
    mobile_summary: Dict[str, dict] = {}
    for skey in ("s3_test", "s2_ajimee"):
        metas = refs.get(skey) or {}
        if not metas or not mobile_paths:
            continue
        ids = sorted(metas.keys())
        m_arms = {}
        m_raw = {}
        m_met = {}
        for arm in arms_order:
            p = (mobile_paths.get(arm) or {}).get(skey)
            if p and os.path.isfile(p):
                m_raw[arm] = _read_jsonl_results(p)
                m_met[arm] = score_suite_arm(metas, m_raw[arm], ids)
                m_arms[arm] = _strip_internal(m_met[arm])
        if m_arms:
            mobile_summary[skey] = {
                "n": len(ids),
                "arms": m_arms,
                "comparisons": {
                    f"{t_arm}_vs_{b_arm}": _compare_pair(
                        metas, ids, m_met[b_arm], m_met[t_arm], n_resamples=n_resamples
                    )
                    for b_arm, t_arm in (("M1", "M2"), ("M3", "M4"))
                    if b_arm in m_met and t_arm in m_met
                },
            }

    # Top 30 regressions
    regressions_out = {}
    if s3_res.get("present"):
        s3_metas = refs["s3_test"]
        s3_ids = sorted(s3_metas.keys())
        if "M1" in s3_res["_metrics"] and "M2" in s3_res["_metrics"]:
            regressions_out["s3_M2_losses_vs_M1"] = _collect_top_regressions(
                s3_metas, s3_ids, "M1", "M2", s3_res["_raw"], s3_res["_metrics"]["M1"], s3_res["_metrics"]["M2"], limit=30
            )
        if "M3" in s3_res["_metrics"] and "M4" in s3_res["_metrics"]:
            regressions_out["s3_M4_losses_vs_M3"] = _collect_top_regressions(
                s3_metas, s3_ids, "M3", "M4", s3_res["_raw"], s3_res["_metrics"]["M3"], s3_res["_metrics"]["M4"], limit=30
            )

    # Hard Go / No-Go Gates G1-G5 (plan §7)
    gates: Dict[str, dict] = {}

    # G1: S1 official QR
    c_m2_m1 = s1_comparisons["M2_vs_M1_core"]
    c_m2_m0 = s1_comparisons["M2_vs_M0_core"]
    c_m1_m0 = s1_comparisons["M1_vs_M0_core"]
    c_myoji = s1_comparisons["M2_vs_M1_myoji"]
    g1_myoji_ok = (c_myoji["losses"] <= c_myoji["wins"]) if c_myoji["total"] > 0 else True
    g1_pass = (
        c_m2_m1["total"] > 0
        and c_m2_m1["net"] >= 0
        and c_m2_m0["losses"] <= c_m1_m0["losses"]
        and g1_myoji_ok
    )
    gates["G1"] = {
        "pass": bool(g1_pass),
        "m2_vs_m1_core_net": c_m2_m1["net"],
        "m2_new_fails_vs_m0": c_m2_m0["losses"],
        "m1_new_fails_vs_m0": c_m1_m0["losses"],
        "myoji_ok": g1_myoji_ok,
    }

    # G2: S3-test M2 vs M1
    p_m2_m1 = (s3_res.get("comparisons") or {}).get("M2_vs_M1")
    if p_m2_m1:
        g2_pass = (
            p_m2_m1["deltaTop1Pt"] >= -0.10
            and p_m2_m1["ci95Top1Pt"][0] > -0.20
            and p_m2_m1["ci95MinCer"][1] <= 0.0020
            and p_m2_m1["deltaMinCer"] <= 0.0010
        )
    else:
        g2_pass = False
    gates["G2"] = {"pass": bool(g2_pass), "metrics": p_m2_m1}

    # G3: S3-test M4 vs M3
    p_m4_m3 = (s3_res.get("comparisons") or {}).get("M4_vs_M3")
    if p_m4_m3:
        g3_pass = (
            p_m4_m3["deltaTop1Pt"] >= -0.10
            and p_m4_m3["ci95Top1Pt"][0] > -0.20
            and p_m4_m3["ci95MinCer"][1] <= 0.0020
            and p_m4_m3["deltaMinCer"] <= 0.0010
        )
    else:
        g3_pass = False
    gates["G3"] = {"pass": bool(g3_pass), "metrics": p_m4_m3}

    # G4: S2 AJIMEE-Bench M2 vs M1 and M4 vs M3
    s2_m2_m1 = (s2_res.get("comparisons") or {}).get("M2_vs_M1")
    s2_m4_m3 = (s2_res.get("comparisons") or {}).get("M4_vs_M3")
    if s2_m2_m1 and s2_m4_m3:
        def _no_sig_worse(comp: dict) -> bool:
            acc_sig_worse = comp["deltaTop1Pt"] < 0 and comp["mcnemarP"] < 0.05
            cer_sig_worse = comp["ci95MinCer"][0] > 0.0
            return not acc_sig_worse and not cer_sig_worse

        g4_pass = _no_sig_worse(s2_m2_m1) and _no_sig_worse(s2_m4_m3)
    else:
        g4_pass = False
    gates["G4"] = {"pass": bool(g4_pass), "M2_vs_M1": s2_m2_m1, "M4_vs_M3": s2_m4_m3}

    # G5: Latency p95 <= +5% & M2-direct sanity build
    s3_arms = s3_res.get("arms") or {}
    lat_m1 = (s3_arms.get("M1") or {}).get("latP95Ms", 0.0)
    lat_m2 = (s3_arms.get("M2") or {}).get("latP95Ms", 0.0)
    lat_m3 = (s3_arms.get("M3") or {}).get("latP95Ms", 0.0)
    lat_m4 = (s3_arms.get("M4") or {}).get("latP95Ms", 0.0)
    lat_ratio_jp = ((lat_m2 - lat_m1) / lat_m1) if lat_m1 > 0 else 0.0
    lat_ratio_full = ((lat_m4 - lat_m3) / lat_m3) if lat_m3 > 0 else 0.0
    m2d_qr = s1_comparisons["M2_direct_vs_M0_core"]
    m2d_present = "M2-direct" in s3_arms and m2d_qr["total"] > 0
    g5_pass = (
        len(s3_arms) == len(arms_order)
        and lat_ratio_jp <= 0.05
        and lat_ratio_full <= 0.05
        and m2d_present
    )
    gates["G5"] = {
        "pass": bool(g5_pass),
        "latP95DeltaRatio_M2_vs_M1": round(lat_ratio_jp, 4),
        "latP95DeltaRatio_M4_vs_M3": round(lat_ratio_full, 4),
        "m2DirectBuiltAndEvaluated": m2d_present,
        "m2DirectQrNetVsM0": m2d_qr["net"],
    }

    overall_go = all(g["pass"] for g in gates.values())
    summary = {
        "overallVerdict": "GO" if overall_go else "NO_GO",
        "gates": gates,
        "selectedFloor": config.get("selectedFloor"),
        "selectedOffset": config.get("selectedOffset", 0),
        "mozcCommit": config.get("mozcCommit", ""),
        "dataArtifacts": config.get("dataArtifacts") or {},
        "s1": {"arms": s1_summary, "comparisons": s1_comparisons},
        "s2": {k: v for k, v in s2_res.items() if not k.startswith("_")},
        "s2Slices": s2_slices,
        "s3Test": {k: v for k, v in s3_res.items() if not k.startswith("_")},
        "s3TestSlices": s3_slices,
        "s4Diversity": s4_div_summary,
        "s4Flick": {k: v for k, v in s4_flick_res.items() if not k.startswith("_")},
        "s4FlickNormalSubset": s4_flick_normal,
        "mobile": mobile_summary,
    }

    _write_json_atomic(os.path.join(out_dir, "summary.json"), summary)
    _write_json_atomic(os.path.join(out_dir, "regressions.json"), regressions_out)
    return summary


# ==============================================================================
# CLI Entrypoint
# ==============================================================================


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Mozc native evaluation harness & analyzer (P1).")
    sub = parser.add_subparsers(dest="command", required=True)

    p_prep = sub.add_parser("prepare-inputs", help="Generate deduplicated evaluation TSVs & references.json")
    p_prep.add_argument("--out-dir", required=True)
    p_prep.add_argument("--splits", default=DEFAULT_SPLITS_PATH)
    p_prep.add_argument("--dataset-10k", default=DEFAULT_DATASET_10K_PATH)
    p_prep.add_argument("--diversity", default=DEFAULT_DIVERSITY_PATH)
    p_prep.add_argument("--flick", default=DEFAULT_FLICK_PATH)
    p_prep.add_argument("--ajimee-json", default=None)

    p_anc = sub.add_parser("prepare-anchor-dev", help="Generate Mozc anchor core-preservation dev probes")
    p_anc.add_argument("--mozc-dict-dir", required=True)
    p_anc.add_argument("--out-dir", required=True)
    p_anc.add_argument("--n-conv", type=int, default=500)
    p_anc.add_argument("--n-pred", type=int, default=500)

    p_cc = sub.add_parser("crosscheck", help="Cross-check mozc_eval_batch_main vs unmodified converter_main")
    p_cc.add_argument("--converter-main-bin", required=True)
    p_cc.add_argument("--data-file", required=True)
    p_cc.add_argument("--input-tsv", required=True)
    p_cc.add_argument("--batch-jsonl", required=True)
    p_cc.add_argument("--engine-type", default="desktop", choices=["desktop", "mobile"])

    p_sel = sub.add_parser("select-floor", help="Select single scalar cost_floor on S3-dev")
    p_sel.add_argument("--m0-jsonl", required=True)
    p_sel.add_argument("--m1-jsonl", required=True)
    p_sel.add_argument("--m2-floor-jsonls", nargs="+", required=True, help="Entries formatted as FLOOR=PATH")
    p_sel.add_argument("--references-json", required=True)
    p_sel.add_argument("--out-json", required=True)

    p_spar = sub.add_parser(
        "select-params",
        help="Select (cost_floor, cost_offset) on S3-dev + anchor preservation probes",
    )
    p_spar.add_argument("--m0-jsonl", required=True)
    p_spar.add_argument("--m1-jsonl", required=True)
    p_spar.add_argument(
        "--m2-candidates",
        nargs="+",
        required=True,
        help="Entries formatted as FLOOR:OFFSET=S3_JSONL or FLOOR:OFFSET=S3_JSONL|CONV_JSONL|PRED_JSONL",
    )
    p_spar.add_argument("--references-json", required=True)
    p_spar.add_argument("--m0-anchor-conv-jsonl", default=None)
    p_spar.add_argument("--m1-anchor-conv-jsonl", default=None)
    p_spar.add_argument("--m0-anchor-pred-jsonl", default=None)
    p_spar.add_argument("--m1-anchor-pred-jsonl", default=None)
    p_spar.add_argument("--anchor-refs-json", default=None)
    p_spar.add_argument("--out-json", required=True)

    p_ana = sub.add_parser("analyze", help="Compute full metrics, stats, gates, and regressions JSON")
    p_ana.add_argument("--config-json", required=True)
    p_ana.add_argument("--out-dir", required=True)
    p_ana.add_argument("--bootstrap-resamples", type=int, default=10000)

    return parser


def main(argv=None) -> None:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    if args.command == "prepare-inputs":
        res = prepare_inputs(
            out_dir=args.out_dir,
            splits_path=args.splits,
            dataset_10k_path=args.dataset_10k,
            diversity_path=args.diversity,
            flick_path=args.flick,
            ajimee_json_path=args.ajimee_json,
        )
        print(json.dumps(res, indent=2))
    elif args.command == "prepare-anchor-dev":
        res = prepare_anchor_dev(
            mozc_dict_dir=args.mozc_dict_dir,
            out_dir=args.out_dir,
            n_conv=args.n_conv,
            n_pred=args.n_pred,
        )
        print(json.dumps(res, indent=2))
    elif args.command == "crosscheck":
        res = run_crosscheck(
            converter_main_bin=args.converter_main_bin,
            data_file=args.data_file,
            input_tsv=args.input_tsv,
            batch_jsonl=args.batch_jsonl,
            engine_type=args.engine_type,
        )
        print(json.dumps(res, indent=2))
    elif args.command == "select-floor":
        floor_map: Dict[int, str] = {}
        for spec in args.m2_floor_jsonls:
            fl_str, path = spec.split("=", 1)
            floor_map[int(fl_str)] = path
        res = select_cost_floor(
            m0_jsonl=args.m0_jsonl,
            m1_jsonl=args.m1_jsonl,
            m2_floor_jsonls=floor_map,
            references_json=args.references_json,
            out_json=args.out_json,
        )
        print(json.dumps(res, indent=2))
    elif args.command == "select-params":
        cands: List[dict] = []
        for spec in args.m2_candidates:
            param_part, paths_part = spec.split("=", 1)
            fl_str, off_str = param_part.split(":", 1)
            parts = paths_part.split("|")
            cands.append(
                {
                    "floor": int(fl_str),
                    "offset": int(off_str),
                    "s3Jsonl": parts[0],
                    "anchorConvJsonl": parts[1] if len(parts) > 1 and parts[1] else None,
                    "anchorPredJsonl": parts[2] if len(parts) > 2 and parts[2] else None,
                }
            )
        res = select_cost_params(
            m0_jsonl=args.m0_jsonl,
            m1_jsonl=args.m1_jsonl,
            m2_candidates=cands,
            references_json=args.references_json,
            out_json=args.out_json,
            m0_anchor_conv_jsonl=args.m0_anchor_conv_jsonl,
            m1_anchor_conv_jsonl=args.m1_anchor_conv_jsonl,
            m0_anchor_pred_jsonl=args.m0_anchor_pred_jsonl,
            m1_anchor_pred_jsonl=args.m1_anchor_pred_jsonl,
            anchor_refs_json=args.anchor_refs_json,
        )
        print(json.dumps(res, indent=2))
    elif args.command == "analyze":
        with open(args.config_json, "r", encoding="utf-8") as fc:
            cfg = json.load(fc)
        res = run_analysis(cfg, out_dir=args.out_dir, n_resamples=args.bootstrap_resamples)
        print(json.dumps({"overallVerdict": res["overallVerdict"], "gates": res["gates"]}, indent=2))


if __name__ == "__main__":
    main()
