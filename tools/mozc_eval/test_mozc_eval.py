#!/usr/bin/env python3
"""
Unit tests for `tools/mozc_eval/` (splits, merge-ut baseline builder, Mozc patcher,
metrics, exact McNemar & stratified bootstrap CIs, floor sweep, crosscheck, Go/No-Go gates).
"""

import bz2
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

MOZC_EVAL_DIR = os.path.dirname(os.path.abspath(__file__))
TOOLS_DIR = os.path.dirname(MOZC_EVAL_DIR)
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

from mozc_eval import build_mergeut_dict as bmu  # noqa: E402
from mozc_eval import evaluate_mozc as em  # noqa: E402
from mozc_eval import patch_mozc_tree as pmt  # noqa: E402
from mozc_eval import splits as sp  # noqa: E402


class TestMozcEvalHarness(unittest.TestCase):
    def test_splits_stratification_determinism_and_disjointness(self):
        p1 = sp.generate_splits()
        p2 = sp.generate_splits()
        self.assertEqual(p1, p2)
        self.assertEqual(p1["devCount"], 2000)
        self.assertEqual(p1["testCount"], 8000)
        self.assertEqual(len(set(p1["devIds"]) & set(p1["testIds"])), 0)
        # Verify committed splits.json stays synchronized with eval_dataset_10000.jsonl
        with open(sp.DEFAULT_OUT_PATH, "r", encoding="utf-8") as f:
            committed = json.load(f)
        self.assertEqual(committed, p1)

    def test_build_mergeut_dict_exact_upstream_parity(self):
        with tempfile.TemporaryDirectory() as tmp:
            mozc_root = os.path.join(tmp, "mozc")
            oss_dir = os.path.join(mozc_root, "src", "data", "dictionary_oss")
            os.makedirs(oss_dir, exist_ok=True)
            with open(os.path.join(oss_dir, "id.def"), "w", encoding="utf-8", newline="\n") as f:
                f.write("0 BOS/EOS,*,*,*,*,*,*\n1851 名詞,一般,*,*,*,*,*\n1852 名詞,一般,*,*,*,*,あと\n")
            with open(os.path.join(oss_dir, "dictionary00.txt"), "w", encoding="utf-8", newline="\n") as f:
                # Duplicate surface with unescaped quote & normalized form should both be skipped from UT
                f.write('とうきょう\t1917\t1917\t3500\t東京\n')
                f.write('てすと\t1851\t1851\t5000\tABC\n')

            idx_bz2 = os.path.join(tmp, "jawiki-index.txt.bz2")
            with bz2.open(idx_bz2, "wt", encoding="utf-8", newline="\n") as f:
                # Skip prefixes should be ignored
                f.write("10:1:Wikipedia:東京駅\n")
                # Hit 1 -> 人工知能
                f.write("20:2:人工知能\n")
                # Hits >= 2 -> 新技術, 新技術研究所 (both start with 新技術 -> c=2)
                f.write("30:3:新技術\n")
                f.write("31:4:新技術研究所\n")
                # ASCII title -> GIT
                f.write("40:5:GIT\n")

            ut_path = os.path.join(tmp, "ut.txt.bz2")
            with bz2.open(ut_path, "wt", encoding="utf-8", newline="\n") as f:
                f.write("とうきょう\t0000\t0000\t8000\t東京\n")  # Dup with Mozc -> dropped
                f.write("てすと\t0000\t0000\t8000\tＡＢＣ\n")  # NFKC -> ABC, dup with Mozc -> dropped
                f.write("あ\t0000\t0000\t8000\tあ\n")  # len 1 -> dropped
                f.write("あ\t0000\t0000\t8000\t" + "あ" * 26 + "\n")  # len 26 -> dropped
                f.write("あ\t0000\t0000\t8000\t㈱\n")  # len 1 BEFORE NFKC -> dropped
                f.write("あい\t0000\t0000\t8000\tNOHIT\n")  # ASCII hit=0 -> dropped
                f.write("ぎっと\t0000\t0000\t4000\tＧＩＴ\n")  # ASCII normalized GIT, hit=1 -> 9000 + 200 = 9200
                f.write("みとうろく\t0000\t0000\t4000\t未登録語\n")  # non-ASCII hit=0 -> 9000 + 200 = 9200
                f.write("じんこうちのう\t0000\t0000\t4000\t人工知能\n")  # hit=1 -> 8000 + 200 = 8200
                f.write("しんぎじゅつ\t0000\t0000\t4000\t新技術\n")  # hit=2 -> 8000 - 20 = 7980
                f.write("ちるだ\t0000\t0000\t4000\tA~B\n")  # tilde normalized -> A〜B, hit=0 -> 9200

            out_tsv = os.path.join(tmp, "mozcdic-ut.txt")
            meta = bmu.build_mergeut_dictionary([ut_path], mozc_root, idx_bz2, out_tsv)
            self.assertEqual(meta["nounGeneralId"], 1851)
            self.assertEqual(meta["asciiHitZeroDropped"], 1)
            self.assertEqual(meta["entryCount"], 5)

            with open(out_tsv, "r", encoding="utf-8") as f:
                rows = [l.rstrip("\n").split("\t") for l in f]
            by_surf = {r[4]: r for r in rows}
            self.assertEqual(by_surf["GIT"], ["ぎっと", "1851", "1851", "9200", "GIT"])
            self.assertEqual(by_surf["未登録語"], ["みとうろく", "1851", "1851", "9200", "未登録語"])
            self.assertEqual(by_surf["人工知能"], ["じんこうちのう", "1851", "1851", "8200", "人工知能"])
            self.assertEqual(by_surf["新技術"], ["しんぎじゅつ", "1851", "1851", "7980", "新技術"])
            self.assertEqual(by_surf["A〜B"], ["ちるだ", "1851", "1851", "9200", "A〜B"])

    def test_patch_mozc_tree_idempotent(self):
        with tempfile.TemporaryDirectory() as tmp:
            dict_dir = os.path.join(tmp, "src", "data", "dictionary_oss")
            conv_dir = os.path.join(tmp, "src", "converter")
            os.makedirs(dict_dir, exist_ok=True)
            os.makedirs(conv_dir, exist_ok=True)
            dict_build = os.path.join(dict_dir, "BUILD.bazel")
            conv_build = os.path.join(conv_dir, "BUILD.bazel")
            with open(dict_build, "w", encoding="utf-8") as f:
                f.write('filegroup(name = "base_dictionary_data", srcs = ["dictionary09.txt",])\n')
            with open(conv_build, "w", encoding="utf-8") as f:
                f.write('mozc_cc_binary(name = "converter_main")\n')

            r1 = pmt.patch_mozc_tree(tmp)
            self.assertTrue(r1["createdExtPlaceholder"])
            self.assertTrue(r1["patchedDictBuild"])
            self.assertTrue(r1["patchedConverterBuild"])
            self.assertTrue(os.path.isfile(os.path.join(conv_dir, "mozc_eval_batch_main.cc")))

            r2 = pmt.patch_mozc_tree(tmp)
            self.assertFalse(r2["createdExtPlaceholder"])
            self.assertFalse(r2["patchedDictBuild"])
            self.assertFalse(r2["patchedConverterBuild"])

    def test_get_rank_and_min_cer_accuracy(self):
        # 2 segments where candidate 0 on seg0 + candidate 1 on seg1 -> rank = 0 + 1 = 1
        segs = [
            {"key": "きしゃの", "candidates": [{"value": "記者の", "eff": 1}, {"value": "汽車の", "eff": 1}]},
            {"key": "きしゃ", "candidates": [{"value": "記者", "eff": 1}, {"value": "帰社", "eff": 1}]},
        ]
        self.assertEqual(em.get_rank("記者の記者", segs), 0)
        self.assertEqual(em.get_rank("記者の帰社", segs), 1)
        self.assertEqual(em.get_rank("汽車の記者", segs), 1)
        self.assertEqual(em.get_rank("貴社の帰社", segs), -1)

        # Multi-segment consuming candidate (eff=2)
        segs_multi = [
            {
                "key": "きょう",
                "candidates": [
                    {"value": "今日", "eff": 1},
                    {"value": "今日という日", "eff": 2},
                ],
            },
            {"key": "というひ", "candidates": [{"value": "という日", "eff": 1}]},
        ]
        self.assertEqual(em.get_rank("今日という日", segs_multi), 0)
        self.assertAlmostEqual(em.min_cer(["今日", "きょう"], "昨日"), 0.5)

    def test_mcnemar_exact_p_and_stratified_bootstrap_ci(self):
        # Known exact analytical values:
        # wins=10, losses=0 -> 2 * (0.5 ** 10) = 0.001953125
        self.assertAlmostEqual(em.mcnemar_exact_p(10, 0), 2.0 * (0.5**10), places=9)
        self.assertEqual(em.mcnemar_exact_p(5, 5), 1.0)
        self.assertEqual(em.mcnemar_exact_p(0, 0), 1.0)

        # Stratified bootstrap with deterministic gain in one stratum
        hb = [1, 0, 0, 0, 1, 0] * 100
        ht = [1, 1, 1, 0, 1, 0] * 100
        strata = ["a", "a", "a", "b", "b", "b"] * 100
        ci = em.stratified_binary_bootstrap_ci(hb, ht, strata, n_resamples=2000, seed=42)
        self.assertAlmostEqual(ci["delta"], 100.0 * 200 / 600, places=2)
        self.assertLess(ci["ciLow"], ci["delta"])
        self.assertGreater(ci["ciHigh"], ci["delta"])
        self.assertGreater(ci["ciLow"], 20.0)

    def test_select_floor_constraints_and_tie_breakers(self):
        with tempfile.TemporaryDirectory() as tmp:
            refs_path = os.path.join(tmp, "refs.json")
            with open(refs_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "s3_dev": {
                            "d1": {"id": "d1", "domain": "a", "has_context": False, "refs": ["A"]},
                            "d2": {"id": "d2", "domain": "a", "has_context": False, "refs": ["B"]},
                            "d3": {"id": "d3", "domain": "a", "has_context": False, "refs": ["C"]},
                            "d4": {"id": "d4", "domain": "a", "has_context": False, "refs": ["D"]},
                        }
                    },
                    f,
                )

            def _write_res(name, top1s):
                p = os.path.join(tmp, name)
                with open(p, "w", encoding="utf-8") as f:
                    for did, val in zip(("d1", "d2", "d3", "d4"), top1s):
                        segs = [{"key": did, "candidates": [{"value": val, "eff": 1}]}]
                        f.write(json.dumps({"id": did, "top1": val, "elapsed_us": 100, "segments": segs}) + "\n")
                return p

            m0_p = _write_res("m0.jsonl", ["A", "B", "x", "x"])  # hits d1, d2
            m1_p = _write_res("m1.jsonl", ["A", "x", "C", "x"])  # 1 IV reg (d2), top1=50%
            # floor 3000: hits d3, d4, loses BOTH d1 & d2 -> 2 IV regs -> violates IV constraint
            f3000_p = _write_res("m2_3000.jsonl", ["x", "x", "C", "D"])
            # floor 6000: keeps d1, loses d2, gains d3 & d4 -> 1 IV reg (<= m1), top1=75% (>= m1) -> WINNER
            f6000_p = _write_res("m2_6000.jsonl", ["A", "x", "C", "D"])
            # floor 7000: keeps d1 & d2 -> 0 IV reg, top1=50% -> lower Top-1 than 6000
            f7000_p = _write_res("m2_7000.jsonl", ["A", "B", "x", "x"])

            out_json = os.path.join(tmp, "selected.json")
            sel = em.select_cost_floor(
                m0_p, m1_p, {3000: f3000_p, 6000: f6000_p, 7000: f7000_p}, refs_path, out_json
            )
            self.assertTrue(sel["constraintsSatisfied"])
            self.assertEqual(sel["selectedFloor"], 6000)

            # Tied candidates on all primary metrics must prefer conservative higher costFloor
            f7500_p = _write_res("m2_7500.jsonl", ["A", "x", "C", "D"])
            sel_tie = em.select_cost_floor(
                m0_p, m1_p, {6000: f6000_p, 7500: f7500_p}, refs_path, out_json
            )
            self.assertEqual(sel_tie["selectedFloor"], 7500)

    def test_prepare_anchor_dev_deterministic_and_pos_filtered(self):
        with tempfile.TemporaryDirectory() as tmp:
            dict_dir = os.path.join(tmp, "dictionary_oss")
            os.makedirs(dict_dir, exist_ok=True)
            dict_path = os.path.join(dict_dir, "dictionary00.txt")
            rows = [
                # noun_general (1851), len=3, 3 surfaces -> eligible for conv
                ("さくら", "1851", "1851", "5000", "桜"),
                ("さくら", "1851", "1851", "6000", "佐倉"),
                ("さくら", "1851", "1851", "7000", "櫻"),
                # noun_general (1851), len=2, 2 surfaces -> filtered out (<3)
                ("あめ", "1851", "1851", "5000", "雨"),
                ("あめ", "1851", "1851", "6000", "飴"),
                # noun_general (1851), len=1 -> filtered out (<2)
                ("あ", "1851", "1851", "5000", "亜"),
                ("あ", "1851", "1851", "6000", "唖"),
                ("あ", "1851", "1851", "7000", "阿"),
                # noun_general (1851), len=7 -> filtered out (>6)
                ("あいうえおかき", "1851", "1851", "5000", "S1"),
                ("あいうえおかき", "1851", "1851", "6000", "S2"),
                ("あいうえおかき", "1851", "1851", "7000", "S3"),
                # proper_noun (1923), len=4, 3 surfaces -> eligible for pred
                ("あいはら", "1923", "1923", "5000", "相原"),
                ("あいはら", "1923", "1923", "6000", "合原"),
                ("あいはら", "1923", "1923", "6500", "愛原"),
                # non-noun/other POS (2000) -> excluded from both pools
                ("はしる", "2000", "2000", "4000", "走る"),
                ("はしる", "2000", "2000", "5000", "奔る"),
                ("はしる", "2000", "2000", "6000", "馳る"),
            ]
            with open(dict_path, "w", encoding="utf-8") as f:
                for row in rows:
                    f.write("\t".join(row) + "\n")

            out_a = os.path.join(tmp, "out_a")
            out_b = os.path.join(tmp, "out_b")
            res_a = em.prepare_anchor_dev(dict_dir, out_a, n_conv=10, n_pred=10)
            res_b = em.prepare_anchor_dev(dict_dir, out_b, n_conv=10, n_pred=10)
            self.assertEqual(res_a["convCount"], 1)
            self.assertEqual(res_a["predCount"], 1)
            self.assertEqual(res_a["eligibleConvReadings"], 1)
            self.assertEqual(res_a["eligiblePredReadings"], 1)

            with open(res_a["anchorRefsJson"], "r", encoding="utf-8") as fa, open(
                res_b["anchorRefsJson"], "r", encoding="utf-8"
            ) as fb:
                refs_a = json.load(fa)
                refs_b = json.load(fb)
            self.assertEqual(refs_a, refs_b)
            self.assertEqual(refs_a["conv"]["ac_0001"]["reading"], "さくら")
            self.assertEqual(refs_a["conv"]["ac_0001"]["surfaces"], ["佐倉", "桜", "櫻"])
            self.assertEqual(refs_a["pred"]["ap_0001"]["reading"], "あいはら")
            self.assertEqual(refs_a["pred"]["ap_0001"]["surfaces"], ["合原", "愛原", "相原"])

    def test_select_cost_params_enforces_anchor_crowding_and_pareto_min_offset(self):
        with tempfile.TemporaryDirectory() as tmp:
            refs_path = os.path.join(tmp, "refs.json")
            with open(refs_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "s3_dev": {
                            "d1": {"id": "d1", "domain": "a", "has_context": False, "refs": ["A"]},
                            "d2": {"id": "d2", "domain": "a", "has_context": False, "refs": ["B"]},
                        }
                    },
                    f,
                )
            anchor_refs_path = os.path.join(tmp, "anchor_refs.json")
            with open(anchor_refs_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "conv": {"ac_1": {"reading": "r1", "surfaces": ["C1", "C2"]}},
                        "pred": {"ap_1": {"reading": "r2", "surfaces": ["P1", "P2", "P3", "P4"]}},
                    },
                    f,
                )

            def _mk_simple(name, mapping, topk_cands=None):
                p = os.path.join(tmp, name)
                with open(p, "w", encoding="utf-8") as f:
                    for item_id, val in mapping.items():
                        cands = topk_cands[item_id] if topk_cands else [{"value": val, "eff": 1}]
                        segs = [{"key": item_id, "candidates": cands}]
                        f.write(json.dumps({"id": item_id, "top1": val, "elapsed_us": 100, "segments": segs}) + "\n")
                return p

            m0_s3 = _mk_simple("m0_s3.jsonl", {"d1": "A", "d2": "x"})
            m1_s3 = _mk_simple("m1_s3.jsonl", {"d1": "A", "d2": "B"})

            # Anchor baseline conv (C1, C2 present) & pred (M0 has P1..P4; M1 drops P4 -> dropRate = 0.25)
            m0_conv = _mk_simple("m0_conv.jsonl", {"ac_1": "C1"}, {"ac_1": [{"value": "C1", "eff": 1}, {"value": "C2", "eff": 1}]})
            m1_conv = _mk_simple("m1_conv.jsonl", {"ac_1": "C1"}, {"ac_1": [{"value": "C1", "eff": 1}, {"value": "C2", "eff": 1}]})
            all4_preds = [{"value": f"P{i}", "eff": 1} for i in range(1, 5)]
            dropped1_pred = [{"value": f"P{i}", "eff": 1} for i in range(1, 4)]  # dropRate = 0.25
            dropped2_pred = [{"value": f"P{i}", "eff": 1} for i in range(1, 3)]  # dropRate = 0.50
            m0_pred = _mk_simple("m0_pred.jsonl", {"ap_1": "P1"}, {"ap_1": all4_preds})
            m1_pred = _mk_simple("m1_pred.jsonl", {"ap_1": "P1"}, {"ap_1": dropped1_pred})

            # Candidate 7700:600 ties on S3-dev (100%, 0 IV reg) but drops P3 & P4 (0.50 > M1 0.25) -> MUST be rejected!
            s3_600 = _mk_simple("s3_600.jsonl", {"d1": "A", "d2": "B"})
            pred_600 = _mk_simple("pred_600.jsonl", {"ap_1": "P1"}, {"ap_1": dropped2_pred})

            # Candidates 7700:1200 (dropRate = 0.25 <= M1) and 7700:1500 (dropRate = 0.0 <= M1) both satisfy all 4
            # constraints and tie on S3-dev -> Pareto minimum feasible offset 1200 wins (avoiding overshoot to 1500)!
            s3_1200 = _mk_simple("s3_1200.jsonl", {"d1": "A", "d2": "B"})
            pred_1200 = _mk_simple("pred_1200.jsonl", {"ap_1": "P1"}, {"ap_1": dropped1_pred})
            s3_1500 = _mk_simple("s3_1500.jsonl", {"d1": "A", "d2": "B"})
            pred_1500 = m0_pred

            out_json = os.path.join(tmp, "selected_params.json")
            res = em.select_cost_params(
                m0_jsonl=m0_s3,
                m1_jsonl=m1_s3,
                m2_candidates=[
                    {"floor": 7700, "offset": 600, "s3Jsonl": s3_600, "anchorConvJsonl": m1_conv, "anchorPredJsonl": pred_600},
                    {"floor": 7700, "offset": 1200, "s3Jsonl": s3_1200, "anchorConvJsonl": m1_conv, "anchorPredJsonl": pred_1200},
                    {"floor": 7700, "offset": 1500, "s3Jsonl": s3_1500, "anchorConvJsonl": m1_conv, "anchorPredJsonl": pred_1500},
                ],
                references_json=refs_path,
                out_json=out_json,
                m0_anchor_conv_jsonl=m0_conv,
                m1_anchor_conv_jsonl=m1_conv,
                m0_anchor_pred_jsonl=m0_pred,
                m1_anchor_pred_jsonl=m1_pred,
                anchor_refs_json=anchor_refs_path,
            )
            self.assertTrue(res["constraintsSatisfied"])
            self.assertEqual(res["selectionTier"], "all_constraints")
            self.assertEqual(res["selectedFloor"], 7700)
            self.assertEqual(res["selectedOffset"], 1200)
            self.assertFalse(res["sweep"][0]["satisfiesAnchorPredConstraint"])
            self.assertFalse(res["sweep"][0]["satisfiesAll"])
            self.assertTrue(res["sweep"][1]["satisfiesAll"])
            self.assertTrue(res["sweep"][2]["satisfiesAll"])

    def test_select_cost_params_fallback_min_crowding(self):
        with tempfile.TemporaryDirectory() as tmp:
            refs_path = os.path.join(tmp, "refs.json")
            with open(refs_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "s3_dev": {
                            "d1": {"id": "d1", "domain": "a", "has_context": False, "refs": ["A"]},
                            "d2": {"id": "d2", "domain": "a", "has_context": False, "refs": ["B"]},
                        }
                    },
                    f,
                )
            anchor_refs_path = os.path.join(tmp, "anchor_refs.json")
            with open(anchor_refs_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "conv": {"ac_1": {"reading": "r1", "surfaces": ["C1", "C2"]}},
                        "pred": {"ap_1": {"reading": "r2", "surfaces": ["P1", "P2", "P3", "P4"]}},
                    },
                    f,
                )

            def _mk_simple(name, mapping, topk_cands=None):
                p = os.path.join(tmp, name)
                with open(p, "w", encoding="utf-8") as f:
                    for item_id, val in mapping.items():
                        cands = topk_cands[item_id] if topk_cands else [{"value": val, "eff": 1}]
                        segs = [{"key": item_id, "candidates": cands}]
                        f.write(json.dumps({"id": item_id, "top1": val, "elapsed_us": 100, "segments": segs}) + "\n")
                return p

            m0_s3 = _mk_simple("m0_s3.jsonl", {"d1": "A", "d2": "x"})
            m1_s3 = _mk_simple("m1_s3.jsonl", {"d1": "A", "d2": "B"})
            m0_conv = _mk_simple("m0_conv.jsonl", {"ac_1": "C1"}, {"ac_1": [{"value": "C1", "eff": 1}, {"value": "C2", "eff": 1}]})
            m1_conv = m0_conv
            all4_preds = [{"value": f"P{i}", "eff": 1} for i in range(1, 5)]
            dropped1_pred = [{"value": f"P{i}", "eff": 1} for i in range(1, 4)]  # dropRate = 0.25
            dropped2_pred = [{"value": f"P{i}", "eff": 1} for i in range(1, 3)]  # dropRate = 0.50
            m0_pred = _mk_simple("m0_pred.jsonl", {"ap_1": "P1"}, {"ap_1": all4_preds})
            m1_pred = m0_pred  # M1 drops nothing -> dropRate = 0.0

            s3_600 = m1_s3
            pred_600 = _mk_simple("pred_600.jsonl", {"ap_1": "P1"}, {"ap_1": dropped2_pred})
            s3_1200 = m1_s3
            pred_1200 = _mk_simple("pred_1200.jsonl", {"ap_1": "P1"}, {"ap_1": dropped1_pred})

            out_json = os.path.join(tmp, "selected_params_fallback.json")
            res = em.select_cost_params(
                m0_jsonl=m0_s3,
                m1_jsonl=m1_s3,
                m2_candidates=[
                    {"floor": 7700, "offset": 600, "s3Jsonl": s3_600, "anchorConvJsonl": m1_conv, "anchorPredJsonl": pred_600},
                    {"floor": 7700, "offset": 1200, "s3Jsonl": s3_1200, "anchorConvJsonl": m1_conv, "anchorPredJsonl": pred_1200},
                ],
                references_json=refs_path,
                out_json=out_json,
                m0_anchor_conv_jsonl=m0_conv,
                m1_anchor_conv_jsonl=m1_conv,
                m0_anchor_pred_jsonl=m0_pred,
                m1_anchor_pred_jsonl=m1_pred,
                anchor_refs_json=anchor_refs_path,
            )
            self.assertFalse(res["constraintsSatisfied"])
            self.assertEqual(res["selectionTier"], "fallback_min_crowding")
            self.assertEqual(res["selectedOffset"], 1200)

    def test_converter_main_output_parser_and_crosscheck(self):
        fake_stdout = "\n".join(
            [
                "",
                "---------- Segment 0/2 [FREE] ----------",
                "きょうは",
                "  0/5 今日は",
                "       cost: 100",
                "---------- Segment 1/2 [FREE] ----------",
                "いいてんき",
                "  0/5 いい天気",
                "ExecCommand() return false",
                "",
                "---------- Segment 0/1 [FREE] ----------",
                "とうきょう",
                "  0/3 東京",
                "ExecCommand() return false",
            ]
        )
        parsed = em.parse_converter_main_transcript(fake_stdout)
        self.assertEqual(parsed, ["今日はいい天気", "東京"])

        with tempfile.TemporaryDirectory() as tmp:
            cm_bin = os.path.join(tmp, "converter_main")
            data_f = os.path.join(tmp, "mozc.data")
            with open(cm_bin, "w", encoding="utf-8") as f:
                f.write("#!/bin/sh\n")
            with open(data_f, "w", encoding="utf-8") as f:
                f.write("data")
            in_tsv = os.path.join(tmp, "cc.tsv")
            em._write_tsv_rows(in_tsv, [("q1", "", "きょうはいいてんき"), ("q2", "", "とうきょう")])
            batch_jsonl = os.path.join(tmp, "batch.jsonl")
            with open(batch_jsonl, "w", encoding="utf-8") as f:
                f.write(json.dumps({"id": "q1", "top1": "今日はいい天気"}) + "\n")
                f.write(json.dumps({"id": "q2", "top1": "東京"}) + "\n")

            fake_proc = subprocess.CompletedProcess([], 0, stdout=fake_stdout, stderr="")
            with patch("subprocess.run", return_value=fake_proc):
                res = em.run_crosscheck(cm_bin, data_f, in_tsv, batch_jsonl)
            self.assertTrue(res["crosscheckPassed"])

            # Introduce mismatch -> must fail closed
            with open(batch_jsonl, "w", encoding="utf-8") as f:
                f.write(json.dumps({"id": "q1", "top1": "今日はいい天気"}) + "\n")
                f.write(json.dumps({"id": "q2", "top1": "特許"}) + "\n")
            with patch("subprocess.run", return_value=fake_proc):
                with self.assertRaises(AssertionError):
                    em.run_crosscheck(cm_bin, data_f, in_tsv, batch_jsonl)

    def test_go_no_go_gates_g1_to_g5(self):
        with tempfile.TemporaryDirectory() as tmp:
            refs_path = os.path.join(tmp, "refs.json")
            with open(refs_path, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "s3_test": {
                            "i1": {"id": "i1", "domain": "web", "has_context": False, "refs": ["A"]},
                            "i2": {"id": "i2", "domain": "web", "has_context": True, "refs": ["B"]},
                        },
                        "s2_ajimee": {
                            "a1": {"id": "a1", "domain": "no_ctx", "has_context": False, "refs": ["C"]},
                        },
                        "s4_diversity": {},
                        "s4_flick": {},
                    },
                    f,
                )

            def _mk_qr(path, oks):
                with open(path, "w", encoding="utf-8") as f:
                    for k, ok in enumerate(oks):
                        f.write(f"{'OK' if ok else 'FAILED'}:\tk{k}\tV\tConversion Expected\tV\t\n")

            def _mk_batch(path, mapping, dt=1000):
                with open(path, "w", encoding="utf-8") as f:
                    for item_id, val in mapping.items():
                        f.write(
                            json.dumps(
                                {
                                    "id": item_id,
                                    "top1": val,
                                    "elapsed_us": dt,
                                    "segments": [{"key": "x", "candidates": [{"value": val, "eff": 1}]}],
                                }
                            )
                            + "\n"
                        )

            arms = ["M0", "M1", "M2", "M3", "M4", "M2-direct"]
            s1_cfg = {}
            desktop_cfg = {}
            for a in arms:
                oss_p = os.path.join(tmp, f"qr_oss_{a}.tsv")
                reg_p = os.path.join(tmp, f"qr_reg_{a}.tsv")
                _mk_qr(oss_p, [True, True])
                _mk_qr(reg_p, [True])
                s1_cfg[a] = {"oss": oss_p, "regression": reg_p}

                s3_p = os.path.join(tmp, f"s3_{a}.jsonl")
                s2_p = os.path.join(tmp, f"s2_{a}.jsonl")
                _mk_batch(s3_p, {"i1": "A", "i2": "B"})
                _mk_batch(s2_p, {"a1": "C"})
                desktop_cfg[a] = {"s3_test": s3_p, "s2_ajimee": s2_p}

            out_dir = os.path.join(tmp, "analysis_go")
            go_sum = em.run_analysis(
                {"referencesJson": refs_path, "arms": arms, "s1": s1_cfg, "desktop": desktop_cfg},
                out_dir=out_dir,
                n_resamples=200,
            )
            self.assertEqual(go_sum["overallVerdict"], "GO")

            # Degrade M2 in S1 -> G1 fails -> NO_GO
            _mk_qr(s1_cfg["M2"]["oss"], [True, False])
            nogo_sum = em.run_analysis(
                {"referencesJson": refs_path, "arms": arms, "s1": s1_cfg, "desktop": desktop_cfg},
                out_dir=os.path.join(tmp, "analysis_nogo"),
                n_resamples=200,
            )
            self.assertFalse(nogo_sum["gates"]["G1"]["pass"])
            self.assertEqual(nogo_sum["overallVerdict"], "NO_GO")


if __name__ == "__main__":
    unittest.main()
