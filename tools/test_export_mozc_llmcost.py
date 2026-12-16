#!/usr/bin/env python3
"""
Unit tests for `tools/export_mozc_llmcost.py` and `tools/mozc_compat/mergeut_normalize.py` (T1-T11).
"""

import bz2
import gzip
import hashlib
import json
import os
import sys
import tempfile
import unittest
from unittest.mock import patch

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

import calibrate_mozc_dict_with_llm as cal  # noqa: E402
import export_mozc_llmcost as exp  # noqa: E402
from mozc_compat.mergeut_normalize import (  # noqa: E402
    UPSTREAM_MERGEUT_COMMIT,
    normalize_entry,
    normalize_mergeut_surface,
    remove_short_or_long_hyouki,
)


def _sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _write_synthetic_id_def(path: str) -> None:
    lines = [
        "0 BOS/EOS,*,*,*,*,*,*\n",
        "1851 名詞,一般,*,*,*,*,*\n",
        "1852 名詞,一般,*,*,*,*,あと\n",
        "1917 名詞,固有名詞,一般,*,*,*,*\n",
        "2632 記号,一般,*,*,*,*,*\n",
    ]
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.writelines(lines)


def _fit_synthetic_calibrator(min_cost_floor: int = 3000) -> cal.MozcCostCalibrator:
    anchors = []
    anchor_scores = {}
    for i in range(60):
        surf = f"単語{i:02d}"
        reading = f"たんご{chr(0x3042 + (i % 20))}"
        cost = 3500 + i * 110
        nll = 12.0 + i * 0.45
        anchors.append(
            cal.TokenRecord(
                reading=reading,
                surface=surf,
                orig_cost=cost,
                lid=1851 if i % 2 == 0 else 1917,
                rid=1851 if i % 2 == 0 else 1917,
                source_id="mozc_general",
                cost=cost,
            )
        )
        anchor_scores[surf] = (nll, 2 + (i % 3))
    return cal.MozcCostCalibrator.fit_from_anchors(
        anchor_records=anchors,
        scores=anchor_scores,
        anchor_source_id="mozc_general",
        model_id=cal.DEFAULT_BIGRAM_MODEL_ID,
        context_prefix=cal.DEFAULT_CONTEXT_PREFIX,
        min_cost_floor=min_cost_floor,
        max_cost_ceiling=14000,
        min_bucket_samples=10,
    )


def _write_calibrator_json(calibrator: cal.MozcCostCalibrator, path: str) -> None:
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(calibrator.to_dict(), f, indent=2, ensure_ascii=False)
        f.write("\n")


def _write_score_cache(path: str, scores: dict, model_id: str = cal.DEFAULT_BIGRAM_MODEL_ID) -> None:
    cal.write_score_cache(
        path,
        scores,
        meta={
            "score_cache_version": "1",
            "model_id": model_id,
            "scoring_method": "bigram_factorized",
            "context_prefix": cal.DEFAULT_CONTEXT_PREFIX,
        },
    )


class TestExportMozcLlmcost(unittest.TestCase):
    def test_t1_export_and_validate_end_to_end(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)

            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            suda_dir = os.path.join(upstream_dir, "sudachidict")
            os.makedirs(suda_dir, exist_ok=True)
            suda_bz2 = os.path.join(suda_dir, "mozcdic-ut-sudachidict.txt.bz2")
            with bz2.open(suda_bz2, "wt", encoding="utf-8", newline="\n") as f:
                f.write("とうきょう\t0000\t0000\t8000\t東京特許\n")
                f.write("しんご\t0000\t0000\t8500\t新語テスト\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            scores_map = {"東京特許": (13.0, 2), "新語テスト": (22.0, 3)}
            _write_score_cache(os.path.join(scores_dir, "scores_sudachidict.tsv.gz"), scores_map)

            out_dir = os.path.join(tmp, "out_jp")
            manifest = exp.export_channel(
                channel="jp",
                dicts=["sudachidict"],
                out_dir=out_dir,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
                mozc_commit="2b9916deb8204f121a91e6ddad7bf88f0567d706",
            )
            self.assertEqual(manifest["nounGeneralId"], 1851)
            self.assertEqual(manifest["counts"]["sudachidict"]["entries"], 2)

            # Verify F1 5-column TSV format (no headers/comments) and exact sort
            f1_path = os.path.join(out_dir, "mozcdic-llmcost-sudachidict.txt.bz2")
            with bz2.open(f1_path, "rt", encoding="utf-8") as f:
                f1_lines = [l.rstrip("\n") for l in f]
            self.assertEqual(len(f1_lines), 2)
            # "しんご" (e3 81 97 ...) sorts before "とうきょう" (e3 81 a8 ...)
            r0, l0, ri0, c0, s0 = f1_lines[0].split("\t")
            r1, l1, ri1, c1, s1 = f1_lines[1].split("\t")
            self.assertEqual((r0, l0, ri0, s0), ("しんご", "1851", "1851", "新語テスト"))
            self.assertEqual((r1, l1, ri1, s1), ("とうきょう", "1851", "1851", "東京特許"))
            self.assertLess(int(c1), int(c0))

            # Verify F1 meta matches manifest counts
            with open(os.path.join(out_dir, "mozcdic-llmcost-sudachidict.meta.json"), "r", encoding="utf-8") as fm:
                meta_f1 = json.load(fm)
            self.assertEqual(meta_f1["counts"], manifest["counts"]["sudachidict"])

            # Verify V1-V8 validator passes with id.def & upstream-dir
            val_res = exp.validate_export_dir(
                out_dir, id_def_path=id_def_path, upstream_dir=upstream_dir
            )
            self.assertTrue(val_res["valid"])
            self.assertEqual(val_res["perDict"]["sudachidict"]["f1Entries"], 2)
            self.assertEqual(val_res["perDict"]["sudachidict"]["f2Entries"], 2)

            # Verify preserve policy fails on unknown POS ID in id.def
            with bz2.open(suda_bz2, "wt", encoding="utf-8", newline="\n") as f:
                f.write("しんご\t9999\t9999\t8500\t新語テスト\n")
            with self.assertRaises(ValueError):
                exp.export_channel(
                    channel="jp",
                    dicts=["sudachidict"],
                    out_dir=os.path.join(tmp, "out_fail"),
                    scores_dir=scores_dir,
                    calibration_model_path=cal_path,
                    upstream_dir=upstream_dir,
                    offline=True,
                    mozc_id_def_path=id_def_path,
                    id_policy="preserve",
                )

    def test_t2_hash_prefixed_surfaces_preserved_across_pipeline(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            suda_dir = os.path.join(upstream_dir, "sudachidict")
            os.makedirs(suda_dir, exist_ok=True)
            with bz2.open(
                os.path.join(suda_dir, "mozcdic-ut-sudachidict.txt.bz2"),
                "wt",
                encoding="utf-8",
                newline="\n",
            ) as f:
                f.write("すりーぷまいすたー\t0000\t0000\t8500\t#SleepMeister\n")
                f.write("けーてぃーちゃん\t0000\t0000\t8500\t#KTちゃん\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            _write_score_cache(
                os.path.join(scores_dir, "scores_sudachidict.tsv.gz"),
                {"#SleepMeister": (24.0, 4), "#KTちゃん": (19.5, 3)},
            )

            out_dir = os.path.join(tmp, "out")
            manifest = exp.export_channel(
                channel="jp",
                dicts=["sudachidict"],
                out_dir=out_dir,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
            )
            self.assertEqual(manifest["counts"]["sudachidict"]["entries"], 2)

            val_res = exp.validate_export_dir(
                out_dir, id_def_path=id_def_path, upstream_dir=upstream_dir
            )
            self.assertTrue(val_res["valid"])

            # Verify apply-overlay handles #-prefixed rows cleanly
            mu_in = os.path.join(tmp, "mozcdic-ut.txt")
            mu_out = os.path.join(tmp, "mozcdic-ut.out.txt")
            with open(mu_in, "w", encoding="utf-8", newline="\n") as fm:
                fm.write("すりーぷまいすたー\t1851\t1851\t9425\t#SleepMeister\n")
                fm.write("けーてぃーちゃん\t1851\t1851\t9425\t#KTちゃん\n")
            rep = exp.apply_overlay(
                mergeut_file=mu_in,
                overlay_paths=[os.path.join(out_dir, "mozc-llmcost-overlay-sudachidict.tsv.gz")],
                out_path=mu_out,
                key_column="surface_mergeut",
                on_miss="fail",
            )
            self.assertEqual(rep["matchedRows"], 2)
            with open(mu_out, "r", encoding="utf-8") as fo:
                surfaces = [line.rstrip("\n").split("\t")[4] for line in fo]
            self.assertEqual(surfaces, ["#SleepMeister", "#KTちゃん"])

    def test_t3_katakana_normalization_and_lowest_cost_dedup(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            suda_dir = os.path.join(upstream_dir, "sudachidict")
            os.makedirs(suda_dir, exist_ok=True)
            with bz2.open(
                os.path.join(suda_dir, "mozcdic-ut-sudachidict.txt.bz2"),
                "wt",
                encoding="utf-8",
                newline="\n",
            ) as f:
                # Duplicate reading after Katakana->Hiragana normalization; different POS buckets
                f.write("トウキョウ\t1917\t1917\t8000\t東京\n")
                f.write("とうきょう\t1851\t1851\t9000\t東京\n")
                f.write("カタカナ\t0000\t0000\t7500\t片仮名\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            _write_score_cache(
                os.path.join(scores_dir, "scores_sudachidict.tsv.gz"),
                {"東京": (12.5, 1), "片仮名": (18.0, 2)},
            )

            expected_min = min(
                calibrator.predict_cost("とうきょう", "東京", 1917, 12.5, orig_cost=8000),
                calibrator.predict_cost("とうきょう", "東京", 1851, 12.5, orig_cost=9000),
            )
            out_dir = os.path.join(tmp, "out")
            manifest = exp.export_channel(
                channel="jp",
                dicts=["sudachidict"],
                out_dir=out_dir,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
            )
            self.assertEqual(manifest["counts"]["sudachidict"]["rawRecords"], 3)
            self.assertEqual(manifest["counts"]["sudachidict"]["entries"], 2)
            self.assertEqual(manifest["counts"]["sudachidict"]["dedupRemoved"], 1)

            with bz2.open(
                os.path.join(out_dir, "mozcdic-llmcost-sudachidict.txt.bz2"),
                "rt",
                encoding="utf-8",
            ) as f:
                rows = [l.rstrip("\n").split("\t") for l in f]
            self.assertEqual([(r[0], r[4]) for r in rows], [("かたかな", "片仮名"), ("とうきょう", "東京")])
            self.assertEqual(int(rows[1][3]), expected_min)

    def test_t4_missing_nll_cost_source_and_fallback_ratio_gate(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            suda_dir = os.path.join(upstream_dir, "sudachidict")
            os.makedirs(suda_dir, exist_ok=True)
            with bz2.open(
                os.path.join(suda_dir, "mozcdic-ut-sudachidict.txt.bz2"),
                "wt",
                encoding="utf-8",
                newline="\n",
            ) as f:
                f.write("あるたんご\t0000\t0000\t8000\t有単語\n")
                f.write("ぬけたご\t0000\t0000\t7777\t欠損重み\n")
                f.write("むじゅうりょう\t無重量\n")  # 2-col unweighted -> orig_cost is None -> default

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            _write_score_cache(
                os.path.join(scores_dir, "scores_sudachidict.tsv.gz"),
                {"有単語": (15.0, 2)},
            )

            # Default --max-fallback-ratio=0.001 fails loudly (2/3 missing)
            with self.assertRaises(ValueError):
                exp.export_channel(
                    channel="jp",
                    dicts=["sudachidict"],
                    out_dir=os.path.join(tmp, "out_strict"),
                    scores_dir=scores_dir,
                    calibration_model_path=cal_path,
                    upstream_dir=upstream_dir,
                    offline=True,
                    mozc_id_def_path=id_def_path,
                )

            # With --max-fallback-ratio=0.70 succeeds and records exact cost_source
            out_ok = os.path.join(tmp, "out_ok")
            manifest = exp.export_channel(
                channel="jp",
                dicts=["sudachidict"],
                out_dir=out_ok,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
                max_fallback_ratio=0.70,
            )
            c = manifest["counts"]["sudachidict"]
            self.assertEqual((c["llm"], c["upstream_fallback"], c["default"]), (1, 1, 1))

            with gzip.open(
                os.path.join(out_ok, "mozc-llmcost-overlay-sudachidict.tsv.gz"),
                "rt",
                encoding="utf-8",
            ) as f2:
                lines = [l.rstrip("\n").split("\t") for l in f2][1:]
            by_surface = {cols[1]: cols for cols in lines}
            self.assertEqual(by_surface["有単語"][8], "llm")
            self.assertEqual(by_surface["欠損重み"][8], "upstream_fallback")
            self.assertEqual(by_surface["欠損重み"][4], "7777.00")
            self.assertEqual(by_surface["無重量"][8], "default")

            # Tamper maxFallbackRatio down in manifest -> validate fails V8
            manifest["maxFallbackRatio"] = 0.001
            exp._write_json_atomic(os.path.join(out_ok, "manifest.json"), manifest)
            # Re-sign SHA256SUMS so checksum doesn't mask V8 failure
            sums = sorted(
                fn for fn in os.listdir(out_ok) if fn != "SHA256SUMS.txt"
            )
            exp._write_text_atomic(
                os.path.join(out_ok, "SHA256SUMS.txt"),
                "".join(f"{_sha256(os.path.join(out_ok, fn))}  {fn}\n" for fn in sums),
            )
            with self.assertRaises(ValueError):
                exp.validate_export_dir(out_ok)

    def test_t5_predict_cost_raw_split_bit_exact_parity(self):
        # Independent reference matching original pre-split predict_cost logic
        def legacy_predict_cost(calibrator, reading, surface, lid, nll, orig_cost=None, blend_alpha=0.0, cost_floor_override=None):
            floor = int(cost_floor_override if cost_floor_override is not None else calibrator.cost_floor)
            ceiling = int(calibrator.max_cost_ceiling)
            b = calibrator.buckets.get(cal.pos_bucket_for_lid(lid)) or calibrator.buckets["global"]
            if nll is None or not (isinstance(nll, (int, float)) and nll == nll and abs(nll) != float("inf")):
                raw = float(orig_cost) if orig_cost is not None else b.median_cost + 1500.0
            else:
                pred = b.predict(reading, surface, float(nll))
                if orig_cost is not None and blend_alpha > 0.0:
                    alpha = max(0.0, min(1.0, float(blend_alpha)))
                    raw = (1.0 - alpha) * pred + alpha * float(orig_cost)
                else:
                    raw = pred
            clamped = max(float(floor), min(float(ceiling), raw))
            clamped = max(-32768.0, min(32767.0, clamped))
            return int(round(clamped))

        calibrators = [_fit_synthetic_calibrator()]
        real_cal = "/tmp/jp_build/jp/calibration_model.json"
        if os.path.isfile(real_cal):
            with open(real_cal, "r", encoding="utf-8") as f:
                calibrators.append(cal.MozcCostCalibrator.from_dict(json.load(f)))

        probe_cases = [
            ("とうきょう", "東京", 1851, 14.23, 4500),
            ("しんご", "新語", 1917, 29.8, 8500),
            ("する", "為る", 1841, 8.5, 3200),
            ("ほげ", "ホゲ", 2040, None, 7777),
            ("ふが", "フガ", 1851, float("nan"), None),
            ("あい", "AI", 1851, 3.1, None),
        ]
        for calibrator in calibrators:
            for floor_ov in (None, 3000, 6000, 7500):
                for alpha in (0.0, 0.25, 0.5):
                    for r, s, lid, nll, orig in probe_cases:
                        self.assertEqual(
                            calibrator.predict_cost(r, s, lid, nll, orig_cost=orig, blend_alpha=alpha, cost_floor_override=floor_ov),
                            legacy_predict_cost(calibrator, r, s, lid, nll, orig_cost=orig, blend_alpha=alpha, cost_floor_override=floor_ov),
                        )

    def test_t6_v5_myasrdic_binary_cost_parity(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            place_dir = os.path.join(upstream_dir, "place_names")
            os.makedirs(place_dir, exist_ok=True)
            place_bz2 = os.path.join(place_dir, "mozcdic-ut-place-names.txt.bz2")
            with bz2.open(place_bz2, "wt", encoding="utf-8", newline="\n") as f:
                f.write("しぶや\t1917\t1917\t8000\t渋谷区\n")
                f.write("しんじゅく\t1851\t1851\t8500\t新宿駅\n")
                f.write("はらじゅく\t0000\t0000\t8800\t原宿\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            scores_map = {"渋谷区": (14.5, 2), "新宿駅": (16.2, 2), "原宿": (18.9, 2)}
            _write_score_cache(os.path.join(scores_dir, "scores_place_names.tsv.gz"), scores_map)

            # Compile MYASRDIC v1 binary with calibrate_mozc_dict_with_llm
            bin_dir = os.path.join(tmp, "bins")
            os.makedirs(bin_dir, exist_ok=True)
            records = cal.parse_dictionary_file(place_bz2, source_id="place_names")
            calibrated = cal.apply_calibration(records, "place_names", calibrator, scores=scores_map)
            cal.compile_myasrdic_v1(
                calibrated,
                "place_names",
                os.path.join(bin_dir, "dict_place_names.bin"),
                os.path.join(bin_dir, "dict_place_names.bin.gz"),
            )

            out_dir = os.path.join(tmp, "out")
            exp.export_channel(
                channel="jp",
                dicts=["place_names"],
                out_dir=out_dir,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
            )

            # V5 check passes with un-tampered binary
            res = exp.validate_export_dir(out_dir, binary_dir=bin_dir)
            self.assertTrue(res["perDict"]["place_names"]["v5BinaryParityChecked"])

            # Tamper a single cost in compiled binary -> V5 must fail loudly
            tampered_bin = os.path.join(bin_dir, "dict_place_names.bin")
            calibrated[0].cost = 9999 if calibrated[0].cost != 9999 else 9998
            cal.compile_myasrdic_v1(
                calibrated,
                "place_names",
                tampered_bin,
                os.path.join(bin_dir, "dict_place_names.bin.gz"),
            )
            with self.assertRaises(ValueError):
                exp.validate_export_dir(out_dir, binary_dir=bin_dir)

    def test_t7_v6_cc_by_sa_jawiki_isolation_guards(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            wiki_dir = os.path.join(upstream_dir, "jawiki")
            os.makedirs(wiki_dir, exist_ok=True)
            with bz2.open(
                os.path.join(wiki_dir, "mozcdic-ut-jawiki.txt.bz2"),
                "wt",
                encoding="utf-8",
                newline="\n",
            ) as f:
                f.write("うぃき\t0000\t0000\t8000\tウィキ項目\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            _write_score_cache(os.path.join(scores_dir, "scores_jawiki.tsv.gz"), {"ウィキ項目": (17.5, 3)})

            # Channel isolation rejections at entry points
            with self.assertRaises(cal.LicenseIsolationError):
                exp.export_channel(
                    channel="jp",
                    dicts=["sudachidict", "jawiki"],
                    out_dir=os.path.join(tmp, "bad_jp"),
                    mozc_id_def_path=id_def_path,
                )
            with self.assertRaises(cal.LicenseIsolationError):
                exp.export_channel(
                    channel="jawiki",
                    dicts=["sudachidict"],
                    out_dir=os.path.join(tmp, "bad_wiki"),
                    mozc_id_def_path=id_def_path,
                )
            with self.assertRaises(cal.LicenseIsolationError):
                exp.export_channel(
                    channel="jawiki",
                    out_dir=os.path.join(tmp, "bad_cal_from"),
                    calibration_from="lexicon-jawiki-2026.12",
                    mozc_id_def_path=id_def_path,
                )

            # Valid isolated jawiki export
            out_wiki = os.path.join(tmp, "out_jawiki")
            exp.export_channel(
                channel="jawiki",
                out_dir=out_wiki,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
            )
            self.assertFalse(os.path.exists(os.path.join(out_wiki, "calibration_model.json")))
            with open(os.path.join(out_wiki, "LICENSE_jawiki.txt"), "r", encoding="utf-8") as fl:
                lic_text = fl.read()
            self.assertIn("CC BY-SA", lic_text)
            self.assertIn("Wikipedia", lic_text)
            self.assertIn("Mozc 5-column TSV", lic_text)
            self.assertTrue(exp.validate_export_dir(out_wiki, id_def_path=id_def_path, upstream_dir=upstream_dir)["valid"])

            # Leak calibration_model.json into jawiki dir -> validate must raise LicenseIsolationError
            _write_calibrator_json(calibrator, os.path.join(out_wiki, "calibration_model.json"))
            with self.assertRaises(cal.LicenseIsolationError):
                exp.validate_export_dir(out_wiki)

    def test_t8_mergeut_surface_normalization_golden_cases(self):
        self.assertEqual(UPSTREAM_MERGEUT_COMMIT, "8c1cc74a9879c5bc63a3022c0a67f3b201a46c02")
        self.assertIsNone(remove_short_or_long_hyouki("あ"))
        self.assertIsNone(remove_short_or_long_hyouki("㈱"))  # len 1 dropped BEFORE NFKC
        self.assertEqual(normalize_mergeut_surface("㈱"), "")
        self.assertEqual(normalize_mergeut_surface("日本"), "日本")
        self.assertEqual(normalize_mergeut_surface("あ" * 25), "あ" * 25)
        self.assertEqual(normalize_mergeut_surface("あ" * 26), "")
        self.assertEqual(normalize_entry("ＡＢＣ１２３"), "ABC123")
        self.assertEqual(normalize_mergeut_surface("ｶﾀｶﾅ"), "カタカナ")
        self.assertEqual(normalize_mergeut_surface("A~B"), "A〜B")
        self.assertEqual(normalize_mergeut_surface("A～B"), "A〜B")

    def test_t9_v7_deterministic_output_sha256(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            pers_dir = os.path.join(upstream_dir, "personal_names")
            os.makedirs(pers_dir, exist_ok=True)
            with bz2.open(
                os.path.join(pers_dir, "mozcdic-ut-personal-names.txt.bz2"),
                "wt",
                encoding="utf-8",
                newline="\n",
            ) as f:
                f.write("さとうたろう\t0000\t0000\t8000\t佐藤太郎\n")
                f.write("たなかはなこ\t0000\t0000\t8200\t田中花子\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            # Supply plain .tsv so deterministic gzip compression is also exercised
            _write_score_cache(
                os.path.join(scores_dir, "scores_personal_names.tsv"),
                {"佐藤太郎": (15.1, 2), "田中花子": (16.4, 2)},
            )

            out_a = os.path.join(tmp, "out_a")
            out_b = os.path.join(tmp, "out_b")
            for out_dir in (out_a, out_b):
                exp.export_channel(
                    channel="jp",
                    dicts=["personal_names"],
                    out_dir=out_dir,
                    scores_dir=scores_dir,
                    calibration_model_path=cal_path,
                    upstream_dir=upstream_dir,
                    offline=True,
                    mozc_id_def_path=id_def_path,
                    mozc_commit="2b9916deb8204f121a91e6ddad7bf88f0567d706",
                )

            files_a = sorted(os.listdir(out_a))
            files_b = sorted(os.listdir(out_b))
            self.assertEqual(files_a, files_b)
            for fn in files_a:
                self.assertEqual(
                    _sha256(os.path.join(out_a, fn)),
                    _sha256(os.path.join(out_b, fn)),
                    f"Determinism failure on {fn}",
                )

    def test_t10_apply_overlay_preserves_rows_and_reports_coverage(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            suda_dir = os.path.join(upstream_dir, "sudachidict")
            os.makedirs(suda_dir, exist_ok=True)
            with bz2.open(
                os.path.join(suda_dir, "mozcdic-ut-sudachidict.txt.bz2"),
                "wt",
                encoding="utf-8",
                newline="\n",
            ) as f:
                f.write("えーびーしー\t0000\t0000\t8000\tＡＢＣ\n")
                f.write("から\t0000\t0000\t8000\tA~B\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            _write_score_cache(
                os.path.join(scores_dir, "scores_sudachidict.tsv.gz"),
                {"ＡＢＣ": (14.0, 2), "A~B": (19.0, 3)},
            )

            out_dir = os.path.join(tmp, "out")
            exp.export_channel(
                channel="jp",
                dicts=["sudachidict"],
                out_dir=out_dir,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
            )
            ov_path = os.path.join(out_dir, "mozc-llmcost-overlay-sudachidict.tsv.gz")

            mu_in = os.path.join(tmp, "mozcdic-ut.txt")
            with open(mu_in, "w", encoding="utf-8", newline="\n") as f:
                # NFKC / tilde normalized forms emitted by merge-ut
                f.write("えーびーしー\t1851\t1851\t8100\tABC\n")
                f.write("から\t1851\t1851\t8200\tA〜B\n")
                f.write("みちご\t1851\t1851\t9111\t未知語\n")

            mu_out = os.path.join(tmp, "mozcdic-ut.llmcost.txt")
            rep_path = os.path.join(tmp, "coverage.json")
            report = exp.apply_overlay(
                mergeut_file=mu_in,
                overlay_paths=[ov_path],
                out_path=mu_out,
                key_column="surface_mergeut",
                on_miss="keep",
                report_path=rep_path,
            )
            self.assertEqual(report["totalRows"], 3)
            self.assertEqual(report["matchedRows"], 2)
            self.assertEqual(report["missedRows"], 1)
            self.assertAlmostEqual(report["coverageRatio"], 2 / 3, places=5)
            self.assertTrue(os.path.isfile(rep_path))

            with open(mu_out, "r", encoding="utf-8") as fo:
                out_rows = [l.rstrip("\n").split("\t") for l in fo]
            self.assertEqual(len(out_rows), 3)
            self.assertEqual(out_rows[0][4], "ABC")
            self.assertNotEqual(out_rows[0][3], "8100")
            self.assertEqual(out_rows[1][4], "A〜B")
            self.assertNotEqual(out_rows[1][3], "8200")
            self.assertEqual(out_rows[2], ["みちご", "1851", "1851", "9111", "未知語"])

            # Exceeding --max-miss-ratio or using --on-miss fail raises ValueError
            with self.assertRaises(ValueError):
                exp.apply_overlay(
                    mergeut_file=mu_in,
                    overlay_paths=[ov_path],
                    out_path=os.path.join(tmp, "fail1.txt"),
                    key_column="surface_mergeut",
                    on_miss="keep",
                    max_miss_ratio=0.1,
                )
            with self.assertRaises(ValueError):
                exp.apply_overlay(
                    mergeut_file=mu_in,
                    overlay_paths=[ov_path],
                    out_path=os.path.join(tmp, "fail2.txt"),
                    key_column="surface_mergeut",
                    on_miss="fail",
                )

    def test_release_hydration_isolation_and_manifest_lookup(self):
        # Verify --release-tag rejects cross-channel tags before network calls
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            with self.assertRaises(cal.LicenseIsolationError):
                exp.export_channel(
                    channel="jp",
                    out_dir=os.path.join(tmp, "x"),
                    release_tag="lexicon-jawiki-2026.12",
                    mozc_id_def_path=id_def_path,
                )
            with self.assertRaises(cal.LicenseIsolationError):
                exp._fetch_release_tag_metadata(
                    "jp",
                    "lexicon-jp-2026.12",
                    "kenichikurihara/jotinput",
                    downloader=lambda _u: json.dumps({"assets": {"jawiki": {}}}).encode("utf-8"),
                )

    def test_t11_cost_offset_monotonic_shift_and_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            id_def_path = os.path.join(tmp, "id.def")
            _write_synthetic_id_def(id_def_path)
            calibrator = _fit_synthetic_calibrator()
            cal_path = os.path.join(tmp, "calibration_model.json")
            _write_calibrator_json(calibrator, cal_path)

            upstream_dir = os.path.join(tmp, "upstream")
            suda_dir = os.path.join(upstream_dir, "sudachidict")
            os.makedirs(suda_dir, exist_ok=True)
            with bz2.open(
                os.path.join(suda_dir, "mozcdic-ut-sudachidict.txt.bz2"),
                "wt",
                encoding="utf-8",
                newline="\n",
            ) as f:
                f.write("たんごぜろ\t0000\t0000\t8000\t単語零\n")
                f.write("たんごいち\t0000\t0000\t8200\t単語壱\n")
                f.write("たんごに\t0000\t0000\t8500\t単語弐\n")

            scores_dir = os.path.join(tmp, "scores")
            os.makedirs(scores_dir, exist_ok=True)
            _write_score_cache(
                os.path.join(scores_dir, "scores_sudachidict.tsv"),
                {"単語零": (12.5, 2), "単語壱": (20.0, 2), "単語弐": (30.0, 3)},
            )

            out_base = os.path.join(tmp, "out_base")
            out_shift = os.path.join(tmp, "out_shift")
            m_base = exp.export_channel(
                channel="jp",
                dicts=["sudachidict"],
                out_dir=out_base,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
            )
            m_shift = exp.export_channel(
                channel="jp",
                dicts=["sudachidict"],
                out_dir=out_shift,
                scores_dir=scores_dir,
                calibration_model_path=cal_path,
                upstream_dir=upstream_dir,
                offline=True,
                mozc_id_def_path=id_def_path,
                cost_floor=7700,
                cost_offset=1200,
            )

            self.assertEqual(m_base["costOffset"], 0)
            self.assertFalse(m_base["costBoundsOverridden"])
            self.assertEqual(m_shift["costOffset"], 1200)
            self.assertEqual(m_shift["costFloor"], 7700)
            self.assertTrue(m_shift["costBoundsOverridden"])

            with open(
                os.path.join(out_shift, "mozcdic-llmcost-sudachidict.meta.json"),
                "r",
                encoding="utf-8",
            ) as fm:
                meta = json.load(fm)
            self.assertEqual(meta["costOffset"], 1200)
            self.assertEqual(meta["costFloor"], 7700)

            def _read_f2(path):
                rows = {}
                with exp._open_dict_text_reader(path) as f:
                    f.readline()  # header
                    for line in f:
                        parts = line.rstrip("\n").split("\t")
                        rows[(parts[0], parts[1])] = (int(parts[3]), float(parts[4]))
                return rows

            base_f2 = _read_f2(os.path.join(out_base, "mozc-llmcost-overlay-sudachidict.tsv.gz"))
            shift_f2 = _read_f2(os.path.join(out_shift, "mozc-llmcost-overlay-sudachidict.tsv.gz"))
            self.assertEqual(set(base_f2.keys()), set(shift_f2.keys()))
            for k in base_f2:
                _, raw_b = base_f2[k]
                cost_s, raw_s = shift_f2[k]
                self.assertAlmostEqual(raw_b, raw_s, places=2)
                self.assertGreaterEqual(cost_s, 7700)
                exp_cost = int(round(max(7700.0, min(14000.0, raw_s + 1200.0))))
                self.assertAlmostEqual(cost_s, exp_cost, delta=1)

            # validate must succeed cleanly even when costBoundsOverridden=True and --check-release is used
            fake_meta = {"assets": {"sudachidict": {"downloadUrl": "https://example.com/dummy.gz", "sha256": "0" * 64}}}
            val_res = exp.validate_export_dir(
                out_shift,
                id_def_path=id_def_path,
                upstream_dir=upstream_dir,
                check_release_tag="lexicon-jp-2026.12",
                metadata_downloader=lambda _u: json.dumps(fake_meta).encode("utf-8"),
            )
            self.assertTrue(val_res["valid"])
            self.assertFalse(val_res["perDict"]["sudachidict"]["v5BinaryParityChecked"])


if __name__ == "__main__":
    unittest.main()
