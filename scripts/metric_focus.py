#!/usr/bin/env python3
"""Mechanically determine which metrics, CUJs, and guardrails to focus on per feature or changed files.

Usage:
  python3 scripts/metric_focus.py --list
  python3 scripts/metric_focus.py --feature kanakanji
  python3 scripts/metric_focus.py --files app/src/main/java/com/example/myasr/context/speech/Foo.kt
  python3 scripts/metric_focus.py --check
  python3 scripts/metric_focus.py --feature reranking --json
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import pathlib
import sys
from typing import Any

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
HIERARCHY_PATH = REPO_ROOT / "docs" / "metrics_hierarchy.json"
VALID_TIME_TERMS = {"T_produce", "T_wait", "T_select", "T_correct"}
VALID_EIS_STATUS = {"cached", "live_jvm", "standalone", "guardrail"}


def _normalize_rel_path(raw: str) -> str:
    norm = raw.replace("\\", "/")
    while norm.startswith("./"):
        norm = norm[2:]
    return norm.lstrip("/")


def _load_klm_constants(repo_root: pathlib.Path) -> tuple[str, dict[str, float]] | None:
    klm_path = repo_root / "eval" / "eis" / "klm.py"
    if not klm_path.is_file():
        return None
    spec = importlib.util.spec_from_file_location("_jotinput_eis_klm", klm_path)
    if spec is None or spec.loader is None:
        return None
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    try:
        spec.loader.exec_module(mod)
        return str(mod.EIS_VERSION), dict(mod.CUJ_WEIGHTS)
    finally:
        sys.modules.pop(spec.name, None)


def load_hierarchy(path: pathlib.Path = HIERARCHY_PATH) -> dict[str, Any]:
    with path.open("r", encoding="utf-8") as f:
        return json.load(f)


def validate_hierarchy(data: dict[str, Any], repo_root: pathlib.Path = REPO_ROOT) -> list[str]:
    """Validate structural integrity, cross-references, weight sum, klm.py sync, and referenced file paths."""
    errors: list[str] = []

    for key in ("l0", "guardrails", "l1_cujs", "l2_metrics", "features"):
        if key not in data:
            errors.append(f"Missing top-level key: {key}")
    if errors:
        return errors

    l1 = data["l1_cujs"]
    l2 = data["l2_metrics"]
    guardrails = data["guardrails"]
    features = data["features"]

    # CUJ weights (non-gate) must sum to 1.0
    non_gate_weights = {cid: c["weight"] for cid, c in l1.items() if not c.get("is_gate")}
    weight_sum = sum(non_gate_weights.values())
    if abs(weight_sum - 1.0) > 1e-6:
        errors.append(f"Non-gate CUJ weights must sum to 1.0, got {weight_sum:.6f}")

    # Single source of truth check against eval/eis/klm.py
    klm_constants = _load_klm_constants(repo_root)
    if klm_constants is None:
        errors.append("Missing EIS KLM source of truth: eval/eis/klm.py")
    else:
        klm_version, klm_weights = klm_constants
        if data.get("eis_version") != klm_version:
            errors.append(
                f"eis_version mismatch with eval/eis/klm.py: "
                f"hierarchy={data.get('eis_version')!r}, klm.py={klm_version!r}"
            )
        if set(non_gate_weights.keys()) != set(klm_weights.keys()):
            errors.append(
                f"Non-gate CUJ keys mismatch with eval/eis/klm.py: "
                f"hierarchy={sorted(non_gate_weights.keys())}, klm.py={sorted(klm_weights.keys())}"
            )
        else:
            for cid, expected in sorted(klm_weights.items()):
                actual = non_gate_weights[cid]
                if abs(actual - expected) > 1e-9:
                    errors.append(
                        f"CUJ weight mismatch for '{cid}' vs eval/eis/klm.py: "
                        f"hierarchy={actual}, klm.py={expected}"
                    )

    # Validate L0 paths
    for pkey in ("live_jvm_test", "baseline_report", "cached_results"):
        rel = data["l0"].get(pkey)
        if rel and not (repo_root / rel).exists():
            errors.append(f"Broken L0 path '{pkey}': {rel}")

    # Validate L2 metrics
    for mid, m in l2.items():
        parents = m.get("parent_l1", [])
        if not parents:
            errors.append(f"L2 metric '{mid}' has no parent_l1")
        for p in parents:
            if p not in l1:
                errors.append(f"L2 metric '{mid}' references unknown L1 CUJ '{p}'")
        if m.get("time_term") not in VALID_TIME_TERMS:
            errors.append(f"L2 metric '{mid}' has invalid time_term '{m.get('time_term')}'")
        if m.get("eis_status") not in VALID_EIS_STATUS:
            errors.append(f"L2 metric '{mid}' has invalid eis_status '{m.get('eis_status')}'")
        if "guardrail" in m and m["guardrail"] not in guardrails:
            errors.append(f"L2 metric '{mid}' references unknown guardrail '{m['guardrail']}'")
        for pkey in ("dataset", "runner"):
            rel = m.get(pkey)
            if rel and not (repo_root / rel).exists():
                errors.append(f"Broken L2 path '{mid}.{pkey}': {rel}")

    # Validate features & track orphan L2 metrics
    referenced_l2: set[str] = set()
    for fid, feat in features.items():
        if feat.get("primary_cuj") not in l1:
            errors.append(f"Feature '{fid}' references unknown primary_cuj '{feat.get('primary_cuj')}'")
        for sc in feat.get("secondary_cujs", []):
            if sc not in l1:
                errors.append(f"Feature '{fid}' references unknown secondary_cuj '{sc}'")
        for t in feat.get("primary_time_terms", []):
            if t not in VALID_TIME_TERMS:
                errors.append(f"Feature '{fid}' has invalid primary_time_term '{t}'")
        for mid in feat.get("focus_l2", []):
            if mid not in l2:
                errors.append(f"Feature '{fid}' references unknown L2 metric '{mid}'")
            else:
                referenced_l2.add(mid)
        for gid in feat.get("mandatory_guardrails", []):
            if gid not in guardrails:
                errors.append(f"Feature '{fid}' references unknown guardrail '{gid}'")
        for rel in feat.get("paths", []):
            target = repo_root / rel
            if not target.exists():
                errors.append(f"Broken feature path '{fid}': {rel}")
            elif target.is_dir() and not rel.endswith("/"):
                errors.append(f"Directory feature path '{fid}' must end with '/': {rel}")
            elif target.is_file() and rel.endswith("/"):
                errors.append(f"File feature path '{fid}' must not end with '/': {rel}")

    orphans = sorted(set(l2.keys()) - referenced_l2)
    for oid in orphans:
        errors.append(f"Orphan L2 metric (not referenced by any feature): '{oid}'")

    return errors


def match_files_to_features(data: dict[str, Any], files: list[str]) -> list[str]:
    """Return sorted feature IDs matching any of the given file paths (dir prefix or exact file)."""
    matched: set[str] = set()
    for raw in files:
        norm = _normalize_rel_path(raw)
        for fid, feat in data["features"].items():
            for prefix in feat.get("paths", []):
                pnorm = _normalize_rel_path(prefix)
                if pnorm.endswith("/"):
                    if norm == pnorm.rstrip("/") or norm.startswith(pnorm):
                        matched.add(fid)
                elif norm == pnorm:
                    matched.add(fid)
    return sorted(matched)


def resolve_focus(data: dict[str, Any], feature_ids: list[str]) -> dict[str, Any]:
    """Aggregate L0, L1, L2, guardrails, and commands for one or more feature IDs."""
    l1 = data["l1_cujs"]
    l2 = data["l2_metrics"]
    guardrails = data["guardrails"]

    primary_cujs: list[str] = []
    secondary_cujs: list[str] = []
    time_terms: list[str] = []
    focus_l2_ids: list[str] = []
    guardrail_ids: list[str] = []
    commands: list[str] = []
    anti_patterns: list[str] = []

    def _add_unique(lst: list[str], item: str) -> None:
        if item not in lst:
            lst.append(item)

    for fid in feature_ids:
        feat = data["features"][fid]
        _add_unique(primary_cujs, feat["primary_cuj"])
        for sc in feat.get("secondary_cujs", []):
            _add_unique(secondary_cujs, sc)
        for t in feat.get("primary_time_terms", []):
            _add_unique(time_terms, t)
        for mid in feat.get("focus_l2", []):
            _add_unique(focus_l2_ids, mid)
        for gid in feat.get("mandatory_guardrails", []):
            _add_unique(guardrail_ids, gid)
        for cmd in feat.get("verify_commands", []):
            _add_unique(commands, cmd)
        if feat.get("anti_pattern"):
            _add_unique(anti_patterns, f"[{fid}] {feat['anti_pattern']}")

    # Sort primary CUJs by weight descending (gates last or shown clearly)
    primary_cujs.sort(key=lambda c: (-l1[c]["weight"], c))
    guardrail_ids.sort()

    return {
        "features": feature_ids,
        "l0": data["l0"]["id"],
        "eis_version": data["eis_version"],
        "primary_cujs": [{"id": c, **l1[c]} for c in primary_cujs],
        "secondary_cujs": [{"id": c, **l1[c]} for c in secondary_cujs if c not in primary_cujs],
        "primary_time_terms": time_terms,
        "focus_l2": [{"id": m, **l2[m]} for m in focus_l2_ids],
        "mandatory_guardrails": [{"id": g, **guardrails[g]} for g in guardrail_ids],
        "verify_commands": commands,
        "anti_patterns": anti_patterns,
    }


def format_focus(res: dict[str, Any]) -> str:
    lines: list[str] = []
    lines.append(f"Features: {', '.join(res['features'])}")
    lines.append(f"L0 North Star: {res['l0']} ({res['eis_version']})")
    lines.append("Primary L1 CUJ(s):")
    for c in res["primary_cujs"]:
        w = "Gate" if c.get("is_gate") else f"w={c['weight']:.2f}"
        lines.append(f"  - {c['id']} ({w}, {c['priority']}): {c['name']}")
    if res["secondary_cujs"]:
        lines.append("Secondary L1 CUJ(s):")
        for c in res["secondary_cujs"]:
            w = "Gate" if c.get("is_gate") else f"w={c['weight']:.2f}"
            lines.append(f"  - {c['id']} ({w}, {c['priority']}): {c['name']}")
    lines.append(f"Target Time Term(s): {', '.join(res['primary_time_terms'])}")
    lines.append("Focus L2 Diagnostic Metrics:")
    for m in res["focus_l2"]:
        wired = "EIS-wired" if m["wired_into_eis"] else f"unwired:{m['eis_status']}"
        lines.append(f"  - {m['id']} [{m['time_term']}, {wired}] -> {m['name']} ({', '.join(m['metrics'])})")
    lines.append("Mandatory Guardrails:")
    for g in res["mandatory_guardrails"]:
        lines.append(f"  - {g['id']}: {g['name']} — {g['criteria']}")
    lines.append("Verify Commands:")
    for cmd in res["verify_commands"]:
        lines.append(f"  $ {cmd}")
    if res["anti_patterns"]:
        lines.append("Avoid (Anti-Patterns):")
        for ap in res["anti_patterns"]:
            lines.append(f"  ! {ap}")
    return "\n".join(lines)


def format_list(data: dict[str, Any]) -> str:
    lines: list[str] = []
    l2 = data["l2_metrics"]
    total = len(l2)
    wired = sum(1 for m in l2.values() if m["wired_into_eis"])
    live = sum(1 for m in l2.values() if m["eis_status"] == "live_jvm")
    standalone = sum(1 for m in l2.values() if m["eis_status"] == "standalone")
    lines.append(f"JotInput Metrics Hierarchy ({data['eis_version']})")
    lines.append(f"L2 Coverage: {wired}/{total} wired into EIS ({live} live_jvm, {wired - live} cached), {standalone} standalone")
    lines.append("")
    lines.append("Features / Bounded Contexts:")
    for fid, feat in data["features"].items():
        pc = feat["primary_cuj"]
        w = data["l1_cujs"][pc]["weight"]
        lines.append(f"  - {fid:<13} -> {pc} (w={w:.2f}) | terms={','.join(feat['primary_time_terms'])} | {feat['summary']}")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Resolve JotInput metric focus from feature or file paths.")
    ap.add_argument("--feature", action="append", default=[], help="Feature/context ID (repeatable)")
    ap.add_argument("--files", nargs="*", default=[], help="Changed file paths to map to features")
    ap.add_argument("--list", action="store_true", help="List all features and EIS coverage summary")
    ap.add_argument("--check", action="store_true", help="Validate docs/metrics_hierarchy.json integrity")
    ap.add_argument("--json", action="store_true", help="Output JSON")
    args = ap.parse_args(argv)

    data = load_hierarchy()

    if args.check:
        errors = validate_hierarchy(data)
        if errors:
            print("Metrics hierarchy check FAILED:", file=sys.stderr)
            for err in errors:
                print(f"  - {err}", file=sys.stderr)
            return 1
        print(f"Metrics hierarchy OK: {len(data['l1_cujs'])} CUJs, {len(data['l2_metrics'])} L2 metrics, {len(data['features'])} features.")
        return 0

    if args.list:
        print(json.dumps(data, ensure_ascii=False, indent=2) if args.json else format_list(data))
        return 0

    feature_ids = list(args.feature)
    if args.files:
        for fid in match_files_to_features(data, args.files):
            if fid not in feature_ids:
                feature_ids.append(fid)

    if not feature_ids:
        ap.print_help()
        return 2

    unknown = [fid for fid in feature_ids if fid not in data["features"]]
    if unknown:
        print(f"Unknown feature(s): {', '.join(unknown)}. Use --list to see valid IDs.", file=sys.stderr)
        return 1

    res = resolve_focus(data, feature_ids)
    if args.json:
        print(json.dumps(res, ensure_ascii=False, indent=2))
    else:
        print(format_focus(res))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
