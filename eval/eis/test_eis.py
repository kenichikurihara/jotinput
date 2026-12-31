"""Sanity and validity regression tests for EIS-v2.

Run: python3 -m unittest discover -s eval/eis -p 'test_*.py'
"""
from __future__ import annotations

import os
import pathlib
import re
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = pathlib.Path(HERE).resolve().parent.parent
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, ".."))

import adapters  # noqa: E402
from klm import (  # noqa: E402
    CUJ_WEIGHTS,
    EIS_VERSION,
    KLM,
    PROD_SLM_GAMMA_USER,
    PROD_SLM_LAMBDA_OBS,
    PROD_SLM_WEIGHT_ALPHA,
    correction_cost,
    error_spans,
    est_kana_keystrokes,
    voice_item_time,
)
from run_eis import bucket_scale_factors, global_eis  # noqa: E402


class KlmTests(unittest.TestCase):
    def test_eis_version_is_v2(self):
        self.assertEqual(EIS_VERSION, "EIS-v2")

    def test_weights_sum_to_one(self):
        self.assertAlmostEqual(sum(CUJ_WEIGHTS.values()), 1.0)

    def test_production_slm_constants_match_kotlin(self):
        khm = (
            REPO_ROOT
            / "app/src/main/java/com/example/myasr/context/ime/presentation/KeyboardHeightManager.kt"
        ).read_text(encoding="utf-8")
        checks = {
            "DEFAULT_SLM_WEIGHT_ALPHA": PROD_SLM_WEIGHT_ALPHA,
            "DEFAULT_SLM_LAMBDA_OBS": PROD_SLM_LAMBDA_OBS,
            "DEFAULT_SLM_GAMMA_USER": PROD_SLM_GAMMA_USER,
        }
        for name, py_val in checks.items():
            m = re.search(rf"const val {name} = ([0-9.]+)f", khm)
            self.assertIsNotNone(m, f"{name} not found in KeyboardHeightManager.kt")
            self.assertAlmostEqual(float(m.group(1)), py_val, places=6, msg=f"Mismatch for {name}")

    def test_est_kana_keystrokes_counts_modifiers_as_two(self):
        self.assertEqual(est_kana_keystrokes("か"), 1.0)
        self.assertEqual(est_kana_keystrokes("が"), 2.0)
        self.assertEqual(est_kana_keystrokes("ぱ"), 2.0)
        self.assertEqual(est_kana_keystrokes("ゃ"), 2.0)
        self.assertEqual(est_kana_keystrokes("っ"), 2.0)
        self.assertEqual(est_kana_keystrokes("ガ"), 2.0)
        self.assertEqual(est_kana_keystrokes("ャ"), 2.0)

    def test_perfect_output_has_zero_correction(self):
        self.assertEqual(correction_cost("今日は晴れです", "今日は晴れです"), 0.0)

    def test_errors_cost_time_monotonically(self):
        one = correction_cost("渡邊さんが来ます", "渡辺さんが来ます")
        two = correction_cost("渡邊さんが来ます", "渡辺さんが来まず")
        self.assertGreater(one, 0)
        self.assertGreater(two, one)

    def test_adjacent_errors_merge_into_one_span(self):
        self.assertEqual(len(error_spans("ABCDEF", "AXCYEF", merge_gap=1)), 1)
        self.assertEqual(len(error_spans("ABCDEFGH", "AXCDEFGY", merge_gap=1)), 2)

    def test_select_cost_monotonic_in_rank(self):
        costs = [KLM.select_cost(k) for k in range(1, 9)]
        self.assertEqual(costs, sorted(costs))
        self.assertEqual(len(set(costs)), len(costs))
        self.assertGreater(KLM.select_cost(None) + KLM.K_f * 4, KLM.select_cost(8))

    def test_latency_below_threshold_is_free(self):
        self.assertEqual(KLM.wait(0.09, KLM.wait_free_key), 0.0)
        self.assertGreater(KLM.wait(0.3, KLM.wait_free_key), 0.0)

    def test_voice_error_slows_eis(self):
        ok = voice_item_time("明日は雨が降ります。", "明日は雨が降ります", 0.25)
        bad = voice_item_time("明日は雨が降ります。", "明日は飴が降ります", 0.25)
        self.assertEqual(ok[0], bad[0])
        self.assertGreater(bad[1], ok[1])


class AdapterValidityTests(unittest.TestCase):
    def test_slm_mandatory_items_reconstructs_full_candidate_order_from_logprobs(self):
        slm_items = adapters._slm_mandatory_items()
        self.assertEqual(len(slm_items), 99)
        suite1 = [it for it in slm_items if it["suite"] == "suite_1_homophones"]
        self.assertEqual(len(suite1), 49)
        # Reconstructing full order from logprobs must yield 0 false misses (matching baseline miss_base = 0)
        self.assertEqual(sum(1 for it in suite1 if it["base_rank"] is None), 0)
        self.assertEqual(sum(1 for it in suite1 if it["slm_rank"] is None), 0)
        suite2 = [it for it in slm_items if it["suite"] == "suite_2_collocations"]
        self.assertEqual(
            sum(1 for it in suite2 if it["slm_rank"] is None),
            sum(1 for it in suite2 if it["base_rank"] is None),
        )

    def test_cuj2_no_half_prefix_fabrication_and_real_slm_delta(self):
        import run_eis

        d2 = adapters.cuj2_flick()
        self.assertEqual(d2["status"], "OK")
        live_corpus = [it for it in d2["items"] if it["bucket"] == "live_corpus"]
        live_slm = [it for it in d2["items"] if it["bucket"] == "live_slm_paired"]
        self.assertEqual(len(live_corpus), 400)
        self.assertEqual(len(live_slm), 227)
        for it in live_slm:
            self.assertEqual(it["variants"]["shipped"], it["variants"]["no_prediction"])
        diffs = sum(1 for it in live_slm if abs(it["variants"]["shipped"][1] - it["variants"]["no_slm"][1]) > 1e-6)
        self.assertGreater(diffs, 0, "no_slm ablation must differ from shipped on real paired cases")

        # Turning SLM OFF must strictly degrade EIS on both test and dev splits
        for split in ("test", "dev"):
            res = run_eis.run(split)
            slm_off = next(a for a in res["ablations"] if "SLM OFF" in a["name"])
            self.assertLess(
                slm_off["delta"],
                0.0,
                f"Expected SLM OFF to degrade EIS on {split}, got {slm_off}",
            )

    def test_cuj3_balanced_four_buckets_per_split(self):
        d3 = adapters.cuj3_vocabulary()
        test_idx = [i for i, it in enumerate(d3["items"]) if it["split"] == "test"]
        scales = bucket_scale_factors(d3["items"], test_idx, d3["bucket_weights"])
        shares: dict[str, float] = {}
        for i in test_idx:
            it = d3["items"][i]
            b = it["bucket"]
            shares[b] = shares.get(b, 0.0) + it["variants"]["shipped"][0] * scales[b]
        total = sum(shares.values())
        self.assertEqual(set(shares.keys()), {"jp_voice_dict", "en_voice_dict", "voice_correction", "jp_flick_dict"})
        for b, ch in shares.items():
            frac = ch / total
            self.assertTrue(0.05 <= frac <= 0.70, f"Unbalanced CUJ-3 bucket {b}: {frac:.3f}")

    def test_cuj4_swipe_preserves_improvements_and_degradations(self):
        r = adapters._load("futo_swipe/swipe_eval_results_1000.json")
        paired = adapters._swipe_paired_ranks(r)
        self.assertEqual(len(paired), r["metadata"]["total_samples"])
        improved = sum(1 for cx, sp in paired if sp != 1 and cx == 1)
        degraded = sum(1 for cx, sp in paired if sp == 1 and cx != 1)
        self.assertEqual(improved, r["comparison"]["improved_count"])
        self.assertEqual(degraded, r["comparison"]["degraded_count"])
        self.assertGreater(improved, 0)
        self.assertGreater(degraded, 0)

    def test_cuj4_en_itn_improves_eis_and_has_300_items(self):
        import run_eis

        en_post = adapters._load_eis_optional("live_en_voice_itn_results.json")
        self.assertIsNotNone(en_post, "live_en_voice_itn_results.json must be exported")
        self.assertEqual(len(en_post["items"]), 300)

        for split in ("test", "dev"):
            res = run_eis.run(split)
            no_itn = next(a for a in res["ablations"] if "ITN/PnC OFF" in a["name"])
            self.assertLess(
                no_itn["delta"],
                0.0,
                f"Expected disabling English ITN/PnC to degrade EIS on {split}, got {no_itn}",
            )


class AggregationTests(unittest.TestCase):
    def test_global_is_total_chars_over_total_time_when_weights_are_char_shares(self):
        eis_c = {"CUJ-1": 100.0, "CUJ-2": 200.0, "CUJ-3": 50.0, "CUJ-4": 150.0}
        total_chars = 1000.0
        total_time = sum(total_chars * w / eis_c[c] for c, w in CUJ_WEIGHTS.items())
        self.assertAlmostEqual(global_eis(eis_c), 60 * total_chars / total_time * 1.0 / 60 * 1.0, places=6)

    def test_split_is_deterministic_and_roughly_30_percent(self):
        ids = [f"item_{i:04d}" for i in range(2000)]
        s1 = [adapters.split_of(i) for i in ids]
        self.assertEqual(s1, [adapters.split_of(i) for i in ids])
        frac = s1.count("test") / len(s1)
        self.assertTrue(0.25 < frac < 0.35, frac)


class ScoringSyncTests(unittest.TestCase):
    def test_lm_first_score_matches_reference_implementation(self):
        import tune_and_eval_lm_first as ref

        cases = [
            ({"source": "system", "mozc_cost": 3500, "obs_penalty": 0.4}, 7.0, 6.0),
            ({"source": "user", "priority": 1.0, "mozc_cost": 3000, "obs_penalty": 0.0}, 12.0, 6.0),
        ]
        for cand, nll, sys_best in cases:
            a = ref.compute_lm_first_score(cand, nll, sys_best, 0.0, 0.5, 3.0)
            b = adapters._lm_first_score(cand, nll, sys_best, 0.0, 0.5, 3.0)
            self.assertAlmostEqual(a, b, places=9)


if __name__ == "__main__":
    unittest.main()
