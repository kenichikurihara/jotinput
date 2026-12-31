"""Adapters: turn evaluation outputs into per-item (chars, seconds) records per CUJ (EIS-v2).

Each adapter returns:
{
  "cuj": str,
  "bucket_weights": {bucket: share} | None,   # balanced independently PER SPLIT inside run_eis.py (zero leakage)
  "items": [{"id", "split", "bucket", "variants": {name: (chars, secs)}}],
  "status": str,
  "notes": [..],
}
"""
from __future__ import annotations

import hashlib
import json
import os
import random
from typing import Any

from klm import (
    CUJ4_VOICE_SHARE,
    KLM,
    PROD_SLM_EPSILON,
    PROD_SLM_GAMMA_USER,
    PROD_SLM_LAMBDA_OBS,
    PROD_SLM_WEIGHT_ALPHA,
    correction_cost,
    correction_cost_en,
    est_kana_keystrokes,
    voice_item_time,
    voice_item_time_en,
    voice_item_time_en_lexical,
)

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
EVAL = os.path.join(ROOT, "eval")

VOICE_TAIL_LATENCY_S = 0.25      # docs/streaming_voice_input_architecture_and_deliberation.md (200-250 ms)
SWIPE_LATENCY_S = 0.00419        # on-device ContextLM swipe latency (docs/futo_swipe_phase1_evaluation_report.md)
TEST_FRACTION_PERCENT = 30       # frozen test split = 30% of items (stable hash of id)
SWIPE_SHUFFLE_SEED = 20261115

CUJ2_BUCKET_WEIGHTS = {"live_corpus": 0.50, "live_slm_paired": 0.50}
CUJ3_BUCKET_WEIGHTS = {
    "jp_voice_dict": 0.40,
    "en_voice_dict": 0.20,
    "voice_correction": 0.20,
    "jp_flick_dict": 0.20,
}
CUJ4_BUCKET_WEIGHTS = {"en_voice": CUJ4_VOICE_SHARE, "en_swipe": 1.0 - CUJ4_VOICE_SHARE}


def split_of(item_id: str) -> str:
    h = int(hashlib.md5(item_id.encode("utf-8")).hexdigest(), 16) % 100
    return "test" if h < TEST_FRACTION_PERCENT else "dev"


def _load(rel: str) -> Any:
    with open(os.path.join(EVAL, rel), encoding="utf-8") as f:
        return json.load(f)


# ---------------------------------------------------------------- CUJ-1 / CUJ-3 voice (JP)
def _voice_inputs():
    ds = {x["id"]: x for x in _load("dataset.json")}
    preds = _load("eval_checkpoint.json")["test_predictions"]
    return ds, preds


def _load_eis_optional(name: str) -> Any | None:
    path = os.path.join(os.path.dirname(__file__), name)
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def _sanitize_jp_brackets(text: str) -> str:
    s = text.strip()
    pairs = (("〈", "〉"), ("《", "》"), ("［", "］"))
    for op, cl in pairs:
        if len(s) >= 2 and s.startswith(op) and s.endswith(cl) and s.count(op) == 1 and s.count(cl) == 1:
            s = s[1:-1].strip()
    while s:
        if any(s.startswith(op) and s.count(cl) < s.count(op) for op, cl in pairs):
            s = s[1:].strip()
        elif any(s.endswith(cl) and s.count(op) < s.count(cl) for op, cl in pairs):
            s = s[:-1].strip()
        else:
            break
    return s


def cuj1_voice() -> dict:
    ds, preds = _voice_inputs()
    jp_post = _load_eis_optional("live_jp_voice_post_results.json")
    jp_items = jp_post.get("items", {}) if jp_post else {}
    jp_dec = _load_eis_optional("live_jp_asr_decoding_results.json")
    jp_dec_items = jp_dec.get("items", {}) if jp_dec else {}
    items = []
    for iid, d in ds.items():
        if d["category"] not in ("homophones", "negative_control"):
            continue
        post_row = jp_items.get(iid)
        dec_row = jp_dec_items.get(iid)
        v = {}
        for name, key in (("shipped", "baseline"), ("with_dictionary", "hybrid")):
            if name == "shipped" and dec_row is not None:
                pred_text = _sanitize_jp_brackets(dec_row["greedy_raw"])
            elif post_row is not None:
                pred_text = post_row[f"{key}_processed"]
            else:
                pred_text = preds[key][iid]["text"]
            v[name] = voice_item_time(d["sentence"], pred_text, VOICE_TAIL_LATENCY_S)
        items.append({"id": iid, "split": split_of(iid), "bucket": "jp_voice", "variants": v})
    notes = [
        "Source: eval/dataset.json (homophones 250 + negative_control 150) x eval_checkpoint.json predictions.",
        "Audio is synthetic TTS (eval/audio); real-speech gap is unmeasured (manifest ready in eval/real_speech/manifest.json).",
        "Punctuation stripped before alignment; punctuation precision on 7,501 natural sentences is tracked in diagnostics and guardrail G2.",
        "VAD stress robustness across SNR 0-15dB and ambient controls is tracked in eval/acoustic_robustness_results.json.",
    ]
    if jp_post is not None:
        notes.append("Live JVM post-processing: JapaneseAsrArtifactSanitizer.sanitize (TV-caption bracket removal; isolates bracket cleanup from Arabic numeral normalization).")
    if jp_dec is not None:
        notes.append("No-hotwords shipped decoding: ReazonSpeech greedy_search via AsrDecodingPolicy (eval/eis/live_jp_asr_decoding_results.json; -33% latency, +5.71 cpm on frozen test vs modified_beam_search=8).")
    return {
        "cuj": "CUJ-1",
        "bucket_weights": None,
        "items": items,
        "status": "OK",
        "notes": notes,
    }


def _rank_any(surfs: list[str], targets: set[str] | str):
    if isinstance(targets, str):
        targets = {targets}
    for i, s in enumerate(surfs):
        if s in targets:
            return i + 1
    return None


def _flick_time(inp: str, target: str, rank, latency_s: float):
    t = KLM.K_f * est_kana_keystrokes(inp) + KLM.wait(latency_s, KLM.wait_free_key)
    t += KLM.select_cost(rank)
    if rank is None:
        t += KLM.K_f * est_kana_keystrokes(inp)
    return len(target), t


def _lm_first_score(c, nll, sys_best, a, lam, gam, eps=PROD_SLM_EPSILON):
    # Mirrors eval/tune_and_eval_lm_first.compute_lm_first_score (kept in sync by test_eis.py).
    if c.get("source") == "user":
        eff = min(sys_best, nll) - gam * c.get("priority", 0.0) + eps * nll
    else:
        eff = nll
    obs = lam * c.get("obs_penalty", 0.0) * 5.0
    return (1 - a) * (eff + obs) + a * (c.get("mozc_cost", 3000) / 1000.0)


def _lm_first_items(categories, bucket: str, with_user_counterfactual=False, reuse=None):
    # Production parity: KeyboardHeightManager.kt fixes alpha=0.00, lambda_obs=0.50, gamma_user=3.00.
    slm_lat = _load("slm_mandatory_rerank_eval_results.json")["suite_1_homophones"]["slm_rerank"]["latency_ms"] / 1000.0
    out = []
    for it in _load("lm_first_nll_cache.json"):
        if it["category"] not in categories:
            continue
        cands, nlls, tgt = it["candidates"], it["nlls"], it["target"]
        sys_best = min([n for c, n in zip(cands, nlls) if c.get("source") != "user"] or [15.0])
        scored = sorted(
            range(len(cands)),
            key=lambda i: _lm_first_score(
                cands[i],
                nlls[i],
                sys_best,
                PROD_SLM_WEIGHT_ALPHA,
                PROD_SLM_LAMBDA_OBS,
                PROD_SLM_GAMMA_USER,
                PROD_SLM_EPSILON,
            ),
        )
        slm_surfs = [cands[i]["surface"] for i in scored]
        target_rank = _rank_any(slm_surfs, tgt)
        # EIS-v2: NO fabricated half-prefix shortcut; measure real full-input conversion time.
        conv_time = _flick_time(it["input"], tgt, target_rank, slm_lat)

        v = {"shipped": conv_time, "no_prediction": conv_time, "no_slm": conv_time}
        if with_user_counterfactual:
            R = KLM.register_cost / (reuse or KLM.reuse_count)
            ch, t = conv_time
            non_user = [s for s, c in zip(slm_surfs, [cands[i] for i in scored]) if c.get("source") != "user"]
            v = {
                "shipped": (ch, t + R),
                "no_dictionary": _flick_time(it["input"], tgt, _rank_any(non_user, tgt), slm_lat),
            }
        out.append({"id": f"flick:{it['id']}", "split": split_of(it["id"]), "bucket": bucket, "variants": v})
    return out


def _slm_mandatory_items() -> list[dict]:
    """Legacy pre-Finding-37 paired Mozc vs SLM rerank items (99 valid cases), full order reconstructed."""
    sm = _load("slm_mandatory_rerank_eval_results.json")
    out = []
    for suite_key in ("suite_1_homophones", "suite_2_collocations"):
        for idx, det in enumerate(sm[suite_key]["details"]):
            iid = f"slm:{suite_key}:{idx:03d}"
            reading = det["reading"]
            targets = set(det["target"])
            tgt_surface = det["target"][0]
            base_cands = list(det.get("candidates_all", det["baseline"]["candidates"]))
            slm_trunc = list(det["slm_rerank"]["candidates"])
            if not base_cands or not slm_trunc:
                continue
            slm_full = det["slm_rerank"].get("candidates_full")
            lps = det.get("logprobs", [])
            if slm_full:
                slm_cands = list(slm_full)
            elif len(lps) == len(base_cands):
                # Reconstruct full SLM ranking aligned to candidates_all (avoids Top-3 truncation bug).
                slm_cands = [c for c, _ in sorted(zip(base_cands, lps), key=lambda pair: -pair[1])]
            else:
                slm_cands = slm_trunc + [c for c in base_cands if c not in slm_trunc]

            lat = det.get("latency_ms", {})
            base_lat_s = float(lat.get("viterbi", 0.5)) / 1000.0
            slm_lat_s = float(lat.get("slm", 20.0)) / 1000.0

            base_rank = _rank_any(base_cands, targets)
            slm_rank = _rank_any(slm_cands, targets)
            t_slm = _flick_time(reading, tgt_surface, slm_rank, slm_lat_s)
            t_base = _flick_time(reading, tgt_surface, base_rank, base_lat_s)
            out.append({
                "id": iid,
                "split": split_of(iid),
                "bucket": "slm_rerank",
                "suite": suite_key,
                "base_rank": base_rank,
                "slm_rank": slm_rank,
                "variants": {
                    "shipped": t_slm,
                    "no_prediction": t_slm,
                    "no_slm": t_base,
                },
            })
    return out


def _live_slm_paired_items() -> list[dict]:
    """Zero-leakage 227-case live JVM Mozc vs production SLM paired output."""
    path = os.path.join(os.path.dirname(__file__), "live_slm_paired_results.json")
    if not os.path.exists(path):
        return []
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    out = []
    for it in data["items"]:
        ch = float(it["target_chars"])
        mozc_sec = float(it["mozc_sec"])
        slm_sec = float(it["slm_sec"])
        out.append({
            "id": f"live_slm:{it['id']}",
            "split": it["split"],
            "bucket": "live_slm_paired",
            "variants": {
                "shipped": (ch, slm_sec),
                "no_prediction": (ch, slm_sec),
                "no_slm": (ch, mozc_sec),
            },
        })
    return out


def _live_cuj2_items() -> list[dict]:
    """Zero-leakage 400-case (200 dev / 200 test) live JVM KanaKanjiEngine + NextPhrasePredictor output."""
    path = os.path.join(os.path.dirname(__file__), "live_cuj2_corpus_results.json")
    if not os.path.exists(path):
        return []
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    out = []
    for it in data["items"]:
        ch = float(it["target_chars"])
        pred_sec = float(it["pred_sec"])
        full_sec = float(it["full_sec"])
        out.append({
            "id": f"live:{it['id']}",
            "split": it["split"],  # Official frozen split from tools/mozc_eval/splits.json
            "bucket": "live_corpus",
            "variants": {
                "shipped": (ch, pred_sec),
                "no_prediction": (ch, full_sec),
                "no_slm": (ch, pred_sec),
            },
        })
    return out


def cuj2_flick() -> dict:
    live_items = _live_cuj2_items()
    live_slm_items = _live_slm_paired_items()
    if live_items and live_slm_items:
        return {
            "cuj": "CUJ-2",
            "bucket_weights": CUJ2_BUCKET_WEIGHTS,
            "items": live_items + live_slm_items,
            "status": "OK",
            "notes": [
                f"live_corpus: {len(live_items)} zero-leakage stratified items (200 dev / 200 test) from tools/eval_dataset_10000.jsonl x tools/mozc_eval/splits.json via live JVM KanaKanjiEngine + NextPhrasePredictor (50% char share per split; powers no_prediction ablation).",
                f"live_slm_paired: {len(live_slm_items)} zero-leakage paired items (non-user_dict) from eval/lm_first_nll_cache.json scored via live JVM KanaKanjiEngine + ConnectionMatrix + DMN SlmInvocationGate + LlmReranker.scoreAndRankPool (alpha={PROD_SLM_WEIGHT_ALPHA:.2f}, lambda_obs={PROD_SLM_LAMBDA_OBS:.2f}, gamma_user={PROD_SLM_GAMMA_USER:.2f}; 50% char share per split; powers no_slm ablation).",
                "Legacy 2026-10-27 pre-Finding-37 slm_mandatory_rerank_eval_results.json (length-normalized NLL/L, alpha=0.05) retired from headline CUJ-2 and retained under diagnostics with full-8 reconstruction.",
                "All sub-bucket character shares are balanced independently within each split (zero dev->test leakage).",
            ],
        }
    slm_items = _slm_mandatory_items()
    lm_first_items = _lm_first_items(["homophone", "phrase", "diagnostic", "observation", "natural"], bucket="lm_first")
    combined = live_items + slm_items + lm_first_items
    weights = {"live_corpus": 0.50, "slm_rerank": 0.30, "lm_first": 0.20} if live_items else {"slm_rerank": 0.60, "lm_first": 0.40}
    return {
        "cuj": "CUJ-2",
        "bucket_weights": weights,
        "items": combined,
        "status": "DEGRADED (missing live_slm_paired_results.json or live_cuj2_corpus_results.json)",
        "notes": [
            f"live_corpus: {len(live_items)} items.",
            f"slm_rerank (legacy fallback, full-8 reconstructed): {len(slm_items)} items.",
            f"lm_first (fallback): {len(lm_first_items)} items.",
        ],
    }


def _en_voice_user_dict_items(reuse: int) -> list[dict]:
    res = _load("english_voice/user_dict_eval_results.json")
    ds = _load("english_voice/user_dict_dataset.json")
    expected_map = {x["id"]: x["expected"] for x in ds["positive_cases"] + ds["adversarial_negatives"]}
    R = KLM.register_cost / reuse
    lat_s = 0.032  # avg latency from summaries Improved (SLM-ON)
    out = []
    for it in res["pos_slm_on"]:
        iid = it["id"]
        gt = expected_map.get(iid, it["out"])
        reg = voice_item_time_en(gt, it["out"], VOICE_TAIL_LATENCY_S + lat_s)
        unreg = voice_item_time_en(gt, it["raw"], VOICE_TAIL_LATENCY_S)
        out.append({
            "id": f"en_ud:{iid}",
            "split": split_of(iid),
            "bucket": "en_voice_dict",
            "variants": {"shipped": (reg[0], reg[1] + R), "no_dictionary": unreg},
        })
    for it in res["neg_slm_on_all"]:
        iid = it["id"]
        gt = expected_map.get(iid, it["out"])
        reg = voice_item_time_en(gt, it["out"], VOICE_TAIL_LATENCY_S + lat_s)
        unreg = voice_item_time_en(gt, it["raw"], VOICE_TAIL_LATENCY_S)
        out.append({
            "id": f"en_ud:{iid}",
            "split": split_of(iid),
            "bucket": "en_voice_dict",
            "variants": {"shipped": reg, "no_dictionary": unreg},
        })
    return out


def _voice_correction_items() -> list[dict]:
    """Rate-reconstructed repeat-occurrence benefit for passive Voice Correction Learning (0s reg cost)."""
    vc = _load("voice_correction_eval_results.json")
    out = []
    for lang, key, sample_gt, sample_wrong in (
        ("jp", "layer2_adaptation_200_jp", "高橋さんと会議", "高はしさんと会議"),
        ("en", "layer2_adaptation_200_en", "We updated Mozc config", "We updated Mosque config"),
    ):
        m_ship = vc[key]["Method_D_FullHybrid"]
        m_base = vc[key]["Baseline"]
        n = 40
        n_hit_ship = round(m_ship["twrr_1shot"] / 100.0 * n)
        n_hit_base = round(m_base["twrr_1shot"] / 100.0 * n)
        for i in range(n):
            iid = f"vcorr:{lang}:{i:03d}"
            pred_ship = sample_gt if i < n_hit_ship else sample_wrong
            pred_base = sample_gt if i < n_hit_base else sample_wrong
            if lang == "jp":
                t_ship = voice_item_time(sample_gt, pred_ship, VOICE_TAIL_LATENCY_S)
                t_base = voice_item_time(sample_gt, pred_base, VOICE_TAIL_LATENCY_S)
            else:
                t_ship = voice_item_time_en(sample_gt, pred_ship, VOICE_TAIL_LATENCY_S)
                t_base = voice_item_time_en(sample_gt, pred_base, VOICE_TAIL_LATENCY_S)
            # Zero registration cost: correction was learned passively from the user's normal edit.
            out.append({
                "id": iid,
                "split": split_of(iid),
                "bucket": "voice_correction",
                "variants": {"shipped": t_ship, "no_dictionary": t_base},
            })
    return out


def cuj3_vocabulary(reuse: int | None = None) -> dict:
    reuse = reuse or KLM.reuse_count
    ds, preds = _voice_inputs()
    jp_post = _load_eis_optional("live_jp_voice_post_results.json")
    jp_items = jp_post.get("items", {}) if jp_post else {}
    R = KLM.register_cost / reuse
    jp_voice = []
    for iid, d in ds.items():
        if d["category"] not in ("people_names", "place_names", "tech_terms"):
            continue
        post_row = jp_items.get(iid)
        hyb_text = post_row["hybrid_processed"] if post_row is not None else preds["hybrid"][iid]["text"]
        base_text = post_row["baseline_processed"] if post_row is not None else preds["baseline"][iid]["text"]
        reg = voice_item_time(d["sentence"], hyb_text, VOICE_TAIL_LATENCY_S)
        unreg = voice_item_time(d["sentence"], base_text, VOICE_TAIL_LATENCY_S)
        jp_voice.append({
            "id": iid,
            "split": split_of(iid),
            "bucket": "jp_voice_dict",
            "variants": {"shipped": (reg[0], reg[1] + R), "no_dictionary": unreg},
        })
    en_voice = _en_voice_user_dict_items(reuse=reuse)
    vcorr = _voice_correction_items()
    jp_flick = _lm_first_items(["user_dict"], bucket="jp_flick_dict", with_user_counterfactual=True, reuse=reuse)

    notes = [
        "Balanced per-split character shares: jp_voice_dict=40%, en_voice_dict=20%, voice_correction=20%, jp_flick_dict=20% (replaces EIS-v1 99.3% voice / 0.7% flick skew).",
        f"Explicit dictionary registration cost {KLM.register_cost:.0f}s amortised over {reuse} uses (jp_voice_dict, en_voice_dict positives, jp_flick_dict).",
        "voice_correction (0s registration cost; passive learning from user edits) is rate-reconstructed from eval/voice_correction_eval_results.json Method_D_FullHybrid vs Baseline.",
        "jp_flick_dict scored with production constants (alpha=0.00, lambda_obs=0.50, gamma_user=3.00, eps=0.05).",
    ]
    if jp_post is not None:
        notes.append("jp_voice_dict includes live JVM JapaneseAsrArtifactSanitizer.sanitize TV-caption bracket removal.")
    return {
        "cuj": "CUJ-3",
        "bucket_weights": CUJ3_BUCKET_WEIGHTS,
        "items": jp_voice + en_voice + vcorr + jp_flick,
        "status": "OK",
        "notes": notes,
    }


# ---------------------------------------------------------------- CUJ-4 English
def _swipe_paired_ranks(r: dict) -> list[tuple[int | None, int | None]]:
    """Return paired (context_rank, spatial_rank) preserving exact improvements & degradations."""
    if "items" in r and r["items"]:
        return [(it.get("context_rank"), it.get("spatial_rank")) for it in r["items"]]

    n = r["metadata"]["total_samples"]
    sp_s = r["spatial_baseline"]
    cx_s = r["context_aware"]
    comp = r["comparison"]

    sp1 = round(sp_s["top1_accuracy"] / 100 * n)
    sp3 = round(sp_s["top3_accuracy"] / 100 * n)
    sp5 = round(sp_s["top5_accuracy"] / 100 * n)
    cx1 = round(cx_s["top1_accuracy"] / 100 * n)
    cx3 = round(cx_s["top3_accuracy"] / 100 * n)
    cx5 = round(cx_s["top5_accuracy"] / 100 * n)

    improved = int(comp["improved_count"])   # sp != 1, cx == 1
    degraded = int(comp["degraded_count"])   # sp == 1, cx != 1
    both1 = sp1 - degraded
    assert both1 + improved == cx1, f"Inconsistent swipe top-1 contingency: {both1}+{improved}!={cx1}"

    pairs: list[tuple[int | None, int | None]] = [(1, 1)] * both1
    sp_pool_non1 = [2] * (sp3 - sp1) + [4] * (sp5 - sp3) + [None] * (n - sp5)
    cx_pool_non1 = [2] * (cx3 - cx1) + [4] * (cx5 - cx3) + [None] * (n - cx5)

    for _ in range(improved):
        pairs.append((1, sp_pool_non1.pop(0) if sp_pool_non1 else 2))
    for _ in range(degraded):
        pairs.append((cx_pool_non1.pop(0) if cx_pool_non1 else 2, 1))

    # Pair remaining non-1 items tail-aligned (keeps misses correlated while preserving exact marginals)
    pairs.extend(zip(reversed(cx_pool_non1), reversed(sp_pool_non1)))
    rng = random.Random(SWIPE_SHUFFLE_SEED)
    rng.shuffle(pairs)
    return pairs


def cuj4_english() -> dict:
    items = []

    # 1. English Voice (NVIDIA Parakeet TDT-CTC 110M across 300 benchmark samples)
    v_res = _load("english_voice/english_voice_eval_results.json")
    en_post = _load_eis_optional("live_en_voice_itn_results.json")
    en_post_items = en_post.get("items", {}) if en_post else {}
    for iid, it in v_res["items"].items():
        post_row = en_post_items.get(iid)
        raw_pred = post_row["raw_prediction"] if post_row is not None else it["prediction"]
        shipped_pred = post_row["formatted_prediction"] if post_row is not None else it["prediction"]
        ch_ship, sec_ship = voice_item_time_en(it["ground_truth"], shipped_pred, it["latency_s"])
        ch_raw, sec_raw = voice_item_time_en(it["ground_truth"], raw_pred, it["latency_s"])
        items.append({
            "id": f"voice:{iid}",
            "split": split_of(iid),
            "bucket": "en_voice",
            "variants": {
                "shipped": (ch_ship, sec_ship),
                "spatial_only": (ch_ship, sec_ship),
                "no_en_itn": (ch_raw, sec_raw),
            },
        })

    # 2. English Touch (FUTO Swipe + ContextLM across 1,000 samples, discordance-preserving pairing)
    r = _load("futo_swipe/swipe_eval_results_1000.json")
    chars = KLM.avg_en_word_len + 1  # + auto space

    def word_time(rank):
        t = KLM.G_s + KLM.wait(SWIPE_LATENCY_S, KLM.wait_free_key)
        if rank == 1:
            return t
        if rank is None:
            return t + KLM.L + KLM.D * KLM.avg_en_word_len + KLM.K_q * KLM.avg_en_word_len + KLM.select_cost(1)
        return t + KLM.select_cost(rank)

    paired = _swipe_paired_ranks(r)
    for i, (cx_rank, sp_rank) in enumerate(paired):
        iid = f"swipe:{i:04d}"
        cx_pair = (chars, word_time(cx_rank))
        items.append({
            "id": iid,
            "split": split_of(iid),
            "bucket": "en_swipe",
            "variants": {
                "shipped": cx_pair,
                "spatial_only": (chars, word_time(sp_rank)),
                "no_en_itn": cx_pair,
            },
        })

    mode = "per-item" if r.get("items") else "discordance-preserving contingency"
    voice_note = (
        f"English VOICE: 300 benchmark samples evaluated on NVIDIA Parakeet TDT-CTC 110M "
        f"(raw WER {v_res['summary']['avg_wer_pct']}%, RTF {v_res['summary']['overall_rtf']}); "
        f"ITN-separated diagnostic reported separately."
    )
    if en_post is not None:
        s_test = en_post["summary"]["test"]
        voice_note = (
            f"English VOICE: 300 benchmark samples evaluated on NVIDIA Parakeet TDT-CTC 110M + "
            f"live JVM EnglishVoicePostProcessor ITN/PnC (test WER {s_test['wer_raw_pct']}% -> "
            f"{s_test['wer_formatted_pct']}%, numbers_dates WER {s_test['numbers_dates_wer_raw_pct']}% -> "
            f"{s_test['numbers_dates_wer_formatted_pct']}%, RTF {v_res['summary']['overall_rtf']})."
        )
    return {
        "cuj": "CUJ-4",
        "bucket_weights": CUJ4_BUCKET_WEIGHTS,
        "items": items,
        "status": "OK",
        "notes": [
            voice_note,
            f"English TOUCH: 1,000 FUTO Swipe samples ({mode}; improved={r['comparison']['improved_count']}, degraded={r['comparison']['degraded_count']}).",
            "Voice and swipe are balanced 50:50 by character share independently inside each split (zero dev->test leakage).",
            "Gap noted: QWERTY normal tap typing, spell correction, and bilingual code-switching are not yet inside EIS-v2.",
        ],
    }


def english_voice_itn_diagnostic(split: str = "all") -> dict[str, Any]:
    """Separate English ASR lexical accuracy from ITN/PnC formatting cost on numbers_dates."""
    v_res = _load("english_voice/english_voice_eval_results.json")
    en_post = _load_eis_optional("live_en_voice_itn_results.json")
    en_post_items = en_post.get("items", {}) if en_post else {}
    eds = {x["id"]: x for x in _load("english_voice/dataset.json")}
    buckets = {
        "all": [0.0, 0.0, 0],
        "numbers_dates": [0.0, 0.0, 0],
        "excl_numbers_dates": [0.0, 0.0, 0],
        "raw_all": [0.0, 0.0, 0],
        "raw_numbers_dates": [0.0, 0.0, 0],
        "lexical_all": [0.0, 0.0, 0],
    }
    for iid, it in v_res["items"].items():
        if split != "all" and split_of(iid) != split:
            continue
        cat = eds.get(iid, {}).get("category", "other")
        post_row = en_post_items.get(iid)
        raw_pred = post_row["raw_prediction"] if post_row is not None else it["prediction"]
        shipped_pred = post_row["formatted_prediction"] if post_row is not None else it["prediction"]

        ch, sec = voice_item_time_en(it["ground_truth"], shipped_pred, it["latency_s"])
        buckets["all"][0] += ch
        buckets["all"][1] += sec
        buckets["all"][2] += 1
        key = "numbers_dates" if cat == "numbers_dates" else "excl_numbers_dates"
        buckets[key][0] += ch
        buckets[key][1] += sec
        buckets[key][2] += 1

        rch, rsec = voice_item_time_en(it["ground_truth"], raw_pred, it["latency_s"])
        buckets["raw_all"][0] += rch
        buckets["raw_all"][1] += rsec
        buckets["raw_all"][2] += 1
        if cat == "numbers_dates":
            buckets["raw_numbers_dates"][0] += rch
            buckets["raw_numbers_dates"][1] += rsec
            buckets["raw_numbers_dates"][2] += 1

        lch, lsec = voice_item_time_en_lexical(it["ground_truth"], shipped_pred, it["latency_s"])
        buckets["lexical_all"][0] += lch
        buckets["lexical_all"][1] += lsec
        buckets["lexical_all"][2] += 1
    out = {}
    for k, (ch, sec, n) in buckets.items():
        out[k] = {"n": n, "eis_cpm": round(60.0 * ch / sec, 2) if sec > 0 else 0.0}
    return out


def jp_punctuation_diagnostic() -> dict[str, Any]:
    p = _load("japanese_punctuation_eval_results.json")
    return {
        "diagnostic_166_pct": p["diagnostic_166"]["morphological_accuracy_pct"],
        "corpus_7501_precision_pct": p["eval_corpus_7501"]["morphological_precision_pct"],
        "corpus_7501_fp": p["eval_corpus_7501"]["morphological_fp"],
        "dataset_1000_extra_commas": p["eval_dataset_1000"]["morphological_extra_commas"],
    }


def slm_mandatory_legacy_diagnostic(split: str = "all") -> dict[str, Any]:
    """Summarize the legacy 2026-10-27 pre-Finding-37 cache with full-8 candidate order reconstructed."""
    items = _slm_mandatory_items()
    out: dict[str, Any] = {}
    for sk in ("suite_1_homophones", "suite_2_collocations"):
        sub = [it for it in items if it["suite"] == sk and (split == "all" or it["split"] == split)]
        if not sub:
            out[sk] = {"n": 0, "mozc_eis_cpm": 0.0, "slm_eis_cpm": 0.0, "miss_base": 0, "miss_slm": 0}
            continue
        b_ch = sum(it["variants"]["no_slm"][0] for it in sub)
        b_s = sum(it["variants"]["no_slm"][1] for it in sub)
        s_ch = sum(it["variants"]["shipped"][0] for it in sub)
        s_s = sum(it["variants"]["shipped"][1] for it in sub)
        out[sk] = {
            "n": len(sub),
            "mozc_eis_cpm": round(60.0 * b_ch / b_s, 2) if b_s > 0 else 0.0,
            "slm_eis_cpm": round(60.0 * s_ch / s_s, 2) if s_s > 0 else 0.0,
            "base_top1_pct": round(100.0 * sum(1 for it in sub if it["base_rank"] == 1) / len(sub), 2),
            "slm_top1_pct": round(100.0 * sum(1 for it in sub if it["slm_rank"] == 1) / len(sub), 2),
            "miss_base": sum(1 for it in sub if it["base_rank"] is None),
            "miss_slm": sum(1 for it in sub if it["slm_rank"] is None),
        }
    return out


def compute_correction_error_check() -> dict[str, float]:
    # Kept minimal for sanity imports
    return {"jp_sample": correction_cost("明日", "今日"), "en_sample": correction_cost_en("hello", "hallo")}


ADAPTERS = {"CUJ-1": cuj1_voice, "CUJ-2": cuj2_flick, "CUJ-3": cuj3_vocabulary, "CUJ-4": cuj4_english}
