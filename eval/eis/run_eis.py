#!/usr/bin/env python3
"""EIS-v2 runner: computes the top-level North Star metric with zero dev->test leakage.

  python3 eval/eis/run_eis.py                 # print summary, write eval/eis/eis_results.json
  python3 eval/eis/run_eis.py --report        # also (re)generate docs/eis_baseline_report.md

See docs/prd_top_level.md for the definition. Pure stdlib, deterministic (seeded bootstrap).
"""
from __future__ import annotations

import argparse
import json
import os
import random
import sys

sys.path.insert(0, os.path.dirname(__file__))
from adapters import (  # noqa: E402
    ADAPTERS,
    ROOT,
    cuj3_vocabulary,
    english_voice_itn_diagnostic,
    jp_punctuation_diagnostic,
    slm_mandatory_legacy_diagnostic,
)
from klm import CUJ_WEIGHTS, EIS_VERSION  # noqa: E402

# (name, {cuj: variant}) -- everything else stays "shipped"
ABLATIONS = [
    ("予測候補なし (CUJ-2: 変換のみ)", {"CUJ-2": "no_prediction"}),
    ("予測/変換 SLM OFF (CUJ-2: Mozc 単体)", {"CUJ-2": "no_slm"}),
    ("ユーザー辞書・修正学習なし (CUJ-3)", {"CUJ-3": "no_dictionary"}),
    ("英語音声 ITN/PnC OFF (CUJ-4: Parakeet 生出力)", {"CUJ-4": "no_en_itn"}),
    ("Swipe ContextLM OFF (CUJ-4: 空間モデルのみ)", {"CUJ-4": "spatial_only"}),
    ("音声に辞書バイアス適用 (CUJ-1: hybrid)", {"CUJ-1": "with_dictionary"}),
]
BOOT = 1000
SEED = 20261115


def eis_c(chars: float, secs: float) -> float:
    return 60.0 * chars / secs if secs > 0 else float("nan")


def global_eis(per_cuj: dict[str, float]) -> float:
    return 1.0 / sum(CUJ_WEIGHTS[c] / v for c, v in per_cuj.items())


def bucket_scale_factors(items: list[dict], idx: list[int], bucket_weights: dict[str, float] | None) -> dict[str, float]:
    """Compute per-split scaling factors so bucket char shares match bucket_weights (zero cross-split leakage)."""
    if not bucket_weights:
        return {}
    raw_ch: dict[str, float] = {b: 0.0 for b in bucket_weights}
    for i in idx:
        b = items[i].get("bucket", "")
        if b in raw_ch:
            raw_ch[b] += items[i]["variants"]["shipped"][0]
    total_ref = sum(raw_ch.values())
    if total_ref <= 0:
        return {b: 1.0 for b in bucket_weights}
    return {
        b: (total_ref * w / raw_ch[b]) if raw_ch[b] > 0 else 0.0
        for b, w in bucket_weights.items()
    }


def sums(items: list[dict], variant: str, idx: list[int], scales: dict[str, float]):
    ch = 0.0
    se = 0.0
    for i in idx:
        it = items[i]
        sc = scales.get(it.get("bucket", ""), 1.0) if scales else 1.0
        c_i, s_i = it["variants"][variant]
        ch += c_i * sc
        se += s_i * sc
    return ch, se


def evaluate(data: dict, choice: dict[str, str], idx_map: dict[str, list[int]], scale_map: dict[str, dict[str, float]]):
    per = {}
    for cuj, d in data.items():
        per[cuj] = eis_c(*sums(d["items"], choice.get(cuj, "shipped"), idx_map[cuj], scale_map[cuj]))
    return per, global_eis(per)


def pct(xs, q):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, max(0, int(q * (len(xs) - 1) + 0.5)))]


def run(split: str):
    data = {c: f() for c, f in ADAPTERS.items()}
    sel: dict[str, list[int]] = {}
    scales: dict[str, dict[str, float]] = {}
    bucket_counts: dict[str, dict[str, int]] = {}
    for c, d in data.items():
        sel[c] = [i for i, it in enumerate(d["items"]) if split == "all" or it["split"] == split]
        scales[c] = bucket_scale_factors(d["items"], sel[c], d.get("bucket_weights"))
        bc: dict[str, int] = {}
        for i in sel[c]:
            b = d["items"][i].get("bucket", "default")
            bc[b] = bc.get(b, 0) + 1
        bucket_counts[c] = bc

    base_per, base_g = evaluate(data, {}, sel, scales)
    rng = random.Random(SEED)
    boots = {"global": [], **{c: [] for c in data}}
    abl_boots = {n: [] for n, _ in ABLATIONS}
    for _ in range(BOOT):
        resample = {c: [rng.choice(sel[c]) for _ in sel[c]] for c in data}  # paired across variants
        per, g = evaluate(data, {}, resample, scales)
        boots["global"].append(g)
        for c in data:
            boots[c].append(per[c])
        for name, ch in ABLATIONS:
            _, ga = evaluate(data, ch, resample, scales)
            abl_boots[name].append(ga - g)

    # Sensitivity of the dictionary benefit to the assumed reuse count (v2 assumption).
    sens = []
    for n in (1, 3, 5, 7, 10, 20):
        d3 = cuj3_vocabulary(reuse=n)
        alt = dict(data)
        alt["CUJ-3"] = d3
        alt_scales = dict(scales)
        alt_scales["CUJ-3"] = bucket_scale_factors(d3["items"], sel["CUJ-3"], d3.get("bucket_weights"))
        per_s, g_s = evaluate(alt, {}, sel, alt_scales)
        per_nd, g_nd = evaluate(alt, {"CUJ-3": "no_dictionary"}, sel, alt_scales)
        sens.append({
            "reuse": n,
            "eis_with_dictionary": g_s,
            "eis_without": g_nd,
            "delta": g_nd - g_s,
            "eis3_with": per_s["CUJ-3"],
            "eis3_without": per_nd["CUJ-3"],
        })

    out = {
        "reuse_sensitivity": sens,
        "version": EIS_VERSION,
        "split": split,
        "bootstrap": {"B": BOOT, "seed": SEED},
        "n_items": {c: len(sel[c]) for c in data},
        "bucket_counts": bucket_counts,
        "eis": {"value": base_g, "ci95": [pct(boots["global"], .025), pct(boots["global"], .975)]},
        "cuj": {
            c: {
                "weight": CUJ_WEIGHTS[c],
                "eis": base_per[c],
                "ci95": [pct(boots[c], .025), pct(boots[c], .975)],
                "status": data[c]["status"],
                "notes": data[c]["notes"],
            }
            for c in data
        },
        "ablations": [],
        "diagnostics": {
            "english_voice_itn": english_voice_itn_diagnostic(split),
            "jp_punctuation": jp_punctuation_diagnostic(),
            "slm_mandatory_legacy_2026_10_27": slm_mandatory_legacy_diagnostic(split),
        },
    }
    for name, ch in ABLATIONS:
        _, g = evaluate(data, ch, sel, scales)
        out["ablations"].append({
            "name": name,
            "eis": g,
            "delta": g - base_g,
            "delta_ci95": [pct(abl_boots[name], .025), pct(abl_boots[name], .975)],
        })
    return out


GUARDRAILS = [
    ("G1 完全オフライン & ログ非露出", "ImePrivacyDecisionModelTest + log_output_privacy.als + コードレビュー"),
    ("G2 音声句読点の非回帰 & 自然文 Precision", "JapanesePunctuationEvaluationTest + eval_corpus_7501"),
    ("G3 テキストを壊さない & 遅着スワップ 0%", "VoiceInputArbitratorTest + AntiJitterMistapEvaluationTest + Alloy"),
    ("G4 ユーザーデータ永続性", "辞書永続性テスト"),
    ("G5 クラッシュ/ANR 0", "deploy.sh + logcat (両ターゲット)"),
    ("G6 CUJ-0 完走", "オンボーディング DMN/Alloy + 実機"),
    ("G7 応答性上限", "just bench-strict (ImeLatencyAndAsyncTest ほか)"),
    ("G8 APK ≤ 110MB / 電力", "CI / ODPM"),
    ("G9 DDD 境界", "DddArchitectureKonsistTest"),
]


def render_report(test: dict, dev: dict) -> str:
    L = []
    a = L.append
    a(f"# {EIS_VERSION} ベースラインレポート")
    a("")
    a("> 自動生成: `python3 eval/eis/run_eis.py --report`。定義は [`prd_top_level.md`](prd_top_level.md)。")
    a("> **EIS-v1 からの主要改善**: CUJ-2 ハードコード予測水増しの撤廃・実エンジン 400 件ゼロリーク統合・")
    a("> 本番固定パラメータ (`alpha=0.00`) への一致・実 JVM ペアード SLM OFF アブレーション（`LiveSlmPairedEvaluationTest`）・")
    a("> CUJ-3 4バケット均衡化・Swipe 改善/劣化ペア保持・分割内スケーリング（dev→test リーク排除）。**EIS-v1 の数値とは直接比較不可。**")
    a("")
    a(f"## 1. ヘッドライン（凍結 test 分割, bootstrap B={test['bootstrap']['B']}）")
    a("")
    e = test["eis"]
    a(f"**EIS = {e['value']:.1f} 文字/分**（95% CI {e['ci95'][0]:.1f} – {e['ci95'][1]:.1f}）")
    a("")
    a("| CUJ | 重み | EIS_c (文字/分) | 95% CI | dev EIS_c | n (test) | 状態 |")
    a("| :--- | :---: | :---: | :---: | :---: | :---: | :--- |")
    for c, v in test["cuj"].items():
        a(
            f"| {c} | {v['weight']:.2f} | {v['eis']:.1f} | {v['ci95'][0]:.1f} – {v['ci95'][1]:.1f} | "
            f"{dev['cuj'][c]['eis']:.1f} | {test['n_items'][c]} | {v['status']} |"
        )
    a("")
    a(f"dev 分割の全体 EIS = {dev['eis']['value']:.1f}（参考。チューニングは dev のみで行う）。")
    a("")
    a("## 2. アブレーション（EIS の感度確認）")
    a("")
    a("| 変更 | 全体 EIS | Δ | Δ 95% CI |")
    a("| :--- | :---: | :---: | :---: |")
    for ab in test["ablations"]:
        a(f"| {ab['name']} | {ab['eis']:.1f} | {ab['delta']:+.2f} | {ab['delta_ci95'][0]:+.2f} … {ab['delta_ci95'][1]:+.2f} |")
    a("")
    a("### 2.1 辞書登録の効果は「登録語の再利用回数」の仮定に依存する")
    a("")
    a("| 再利用回数 n | EIS_3 辞書あり | EIS_3 辞書なし | 全体 EIS 辞書あり | 全体 EIS 辞書なし | delta |")
    a("| :---: | :---: | :---: | :---: | :---: | :---: |")
    for s_ in test["reuse_sensitivity"]:
        a(
            f"| {s_['reuse']} | {s_['eis3_with']:.1f} | {s_['eis3_without']:.1f} | "
            f"{s_['eis_with_dictionary']:.1f} | {s_['eis_without']:.1f} | {s_['delta']:+.2f} |"
        )
    a("")
    a("## 3. 診断内訳（ITN / 句読点 / レガシー SLM キャッシュ）")
    a("")
    itn = test["diagnostics"]["english_voice_itn"]
    a("### 3.1 英語音声 ITN 分離診断（test 分割）")
    a("")
    a("| サブセット | n | EIS (文字/分) |")
    a("| :--- | :---: | :---: |")
    for k, label in (
        ("all", "全体（PnC+ITN 込み）"),
        ("excl_numbers_dates", "numbers_dates 除外"),
        ("numbers_dates", "numbers_dates のみ（ITN 後）"),
        ("raw_all", "全体（Parakeet 生出力）"),
        ("raw_numbers_dates", "numbers_dates のみ（Parakeet 生出力）"),
        ("lexical_all", "全体（小文字・記号除去・対称比較）"),
    ):
        if k in itn:
            a(f"| {label} | {itn[k]['n']} | {itn[k]['eis_cpm']:.1f} |")
    a("")
    jp = test["diagnostics"]["jp_punctuation"]
    a("### 3.2 日本語音声句読点 自然コーパス診断")
    a("")
    a(f"- 診断 166 件: **{jp['diagnostic_166_pct']:.1f}%**")
    a(f"- 自然コーパス 7,501 文 読点 Precision: **{jp['corpus_7501_precision_pct']:.2f}%**（FP {jp['corpus_7501_fp']} 件）")
    a(f"- `eval/dataset.json` 1,000 文 過剰読点: **{jp['dataset_1000_extra_commas']} 件**")
    a("")
    leg = test["diagnostics"]["slm_mandatory_legacy_2026_10_27"]
    a("### 3.3 レガシー SLM キャッシュ診断（2026-10-27 pre-Finding-37, 全8候補復元済み, test 分割）")
    a("")
    a("> `eval/slm_mandatory_rerank_eval_results.json` は Finding 37 以前（長さ正規化 `NLL/L`, `alpha=0.05`, `dictCostPenalty` 未適用）の")
    a("> 古いキャッシュであり、Top-3 切り詰めバグ修正（`logprobs` から全8候補復元）後も `suite_2_collocations` の品質が現行本番と乖離するため、")
    a("> CUJ-2 ヘッドラインから退役させ実 JVM ペアード評価（`LiveSlmPairedEvaluationTest` / `eval/eis/live_slm_paired_results.json`）へ置換済み。")
    a("")
    a("| スイート | n | Mozc Top-1 | Legacy SLM Top-1 | Mozc EIS | Legacy SLM EIS | miss (base/slm) |")
    a("| :--- | :---: | :---: | :---: | :---: | :---: | :---: |")
    for sk in ("suite_1_homophones", "suite_2_collocations"):
        lv = leg[sk]
        a(
            f"| `{sk}` | {lv['n']} | {lv.get('base_top1_pct', 0.0):.1f}% | {lv.get('slm_top1_pct', 0.0):.1f}% | "
            f"{lv['mozc_eis_cpm']:.1f} | {lv['slm_eis_cpm']:.1f} | {lv['miss_base']}/{lv['miss_slm']} |"
        )
    a("")
    a("## 4. ガードレール（本実行では未検証）")
    a("")
    a("| ガードレール | 検証手段 | 本実行 |")
    a("| :--- | :--- | :---: |")
    for g, m in GUARDRAILS:
        a(f"| {g} | {m} | UNVERIFIED |")
    a("")
    a("## 5. 既知の限界（解釈時に必ず読むこと）")
    a("")
    for c, v in test["cuj"].items():
        for n in v["notes"]:
            a(f"- **{c}**: {n}")
    a("- 全 CUJ 共通: KLM 定数は仮定値（PRD §5.3）。重み $w_c$ は PO 承認済みの方針値。")
    a("")
    return "\n".join(L)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--report", action="store_true")
    args = ap.parse_args()
    test, dev = run("test"), run("dev")
    res = {"test": test, "dev": dev}
    path = os.path.join(os.path.dirname(__file__), "eis_results.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)
    e = test["eis"]
    print(f"{EIS_VERSION} test: EIS={e['value']:.1f} chars/min  CI95=[{e['ci95'][0]:.1f}, {e['ci95'][1]:.1f}]  (dev {dev['eis']['value']:.1f})")
    for c, v in test["cuj"].items():
        print(f"  {c} w={v['weight']:.2f} EIS_c={v['eis']:.1f} CI=[{v['ci95'][0]:.1f},{v['ci95'][1]:.1f}] n={test['n_items'][c]} buckets={test['bucket_counts'][c]}")
    for ab in test["ablations"]:
        print(f"  ablation {ab['name']}: delta={ab['delta']:+.2f} CI=[{ab['delta_ci95'][0]:+.2f},{ab['delta_ci95'][1]:+.2f}]")
    if args.report:
        rp = os.path.join(ROOT, "docs", "eis_baseline_report.md")
        with open(rp, "w", encoding="utf-8") as f:
            f.write(render_report(test, dev))
        print("wrote", rp)


if __name__ == "__main__":
    main()
