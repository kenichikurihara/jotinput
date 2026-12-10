#!/usr/bin/env python3
"""
Unit tests for tools/calibrate_mozc_dict_with_llm.py and tools/package_jp_lexicon_release.py,
verifying reading normalization, parser support (weighted & unweighted TSVs),
Mozc-anchored monotone calibration, MYASRDIC v1 binary verification, and strict
Wikipedia (jawiki / CC BY-SA) license isolation.
"""

import bz2
import gzip
import hashlib
import json
import os
import random
import sys
import tempfile
import unittest

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

import calibrate_mozc_dict_with_llm as cal  # noqa: E402
import check_jp_dict_upstream_changes as chk  # noqa: E402
import package_jp_lexicon_release as pkg  # noqa: E402


class TestLlmLexiconCalibration(unittest.TestCase):
    def test_normalize_reading_parity(self):
        self.assertEqual(cal.normalize_reading("  カタカナ  "), "かたかな")
        self.assertEqual(cal.normalize_reading("トウキョウ・ト"), "とうきょう・と")
        self.assertEqual(cal.normalize_reading("さくらー"), "さくらー")
        self.assertEqual(cal.normalize_reading("ヴ"), "ゔ")

    def test_parse_weighted_unweighted_bz2_and_emoji_dictionaries(self):
        with tempfile.TemporaryDirectory() as tmp:
            # 1. Weighted 5-col + unweighted 2-col TSV
            tsv_path = os.path.join(tmp, "mixed.tsv")
            with open(tsv_path, "w", encoding="utf-8") as f:
                f.write("# comment\n")
                f.write("トウキョウ\t1917\t1917\t4200\t東京\n")
                f.write("しんご\t新語\n")
                f.write("あいまい\t曖昧\t6100\n")

            records = cal.parse_dictionary_file(tsv_path, source_id="sudachidict")
            self.assertEqual(len(records), 3)
            self.assertEqual(records[0].reading, "とうきょう")
            self.assertEqual(records[0].lid, 1917)
            self.assertEqual(records[0].orig_cost, 4200)
            self.assertEqual(records[1].reading, "しんご")
            self.assertEqual(records[1].surface, "新語")
            self.assertIsNone(records[1].orig_cost)
            self.assertEqual(records[1].lid, cal.POS_NOUN_GENERAL)
            self.assertEqual(records[2].orig_cost, 6100)

            # 2. Compressed bz2 parsing
            bz2_path = os.path.join(tmp, "jawiki.txt.bz2")
            with bz2.open(bz2_path, "wt", encoding="utf-8") as f:
                f.write("ウィキペディア\t1917\t1917\t8500\tウィキペディア\n")
            wiki_records = cal.parse_dictionary_file(bz2_path, source_id="jawiki")
            self.assertEqual(len(wiki_records), 1)
            self.assertEqual(wiki_records[0].reading, "うぃきぺでぃあ")
            self.assertEqual(wiki_records[0].source_id, "jawiki")

            # 3. Special emoji/symbol parsing
            emoji_path = os.path.join(tmp, "emoji_data.tsv")
            with open(emoji_path, "w", encoding="utf-8") as f:
                f.write("U+1F600\t😀\tえがお わらい\n")
            emoji_records = cal.parse_dictionary_file(emoji_path, source_id="emoji_symbols")
            self.assertEqual(len(emoji_records), 2)
            self.assertTrue(all(r.lid == cal.POS_SYMBOL and r.cost == 5500 for r in emoji_records))

            single_kanji_path = os.path.join(tmp, "single_kanji.tsv")
            with open(single_kanji_path, "w", encoding="utf-8") as f:
                f.write("かん\t漢感\n")
            kanji_records = cal.parse_dictionary_file(single_kanji_path, source_id="emoji_symbols")
            self.assertEqual([r.surface for r in kanji_records], ["漢", "感"])
            self.assertEqual([r.cost for r in kanji_records], [7500, 7620])

    def test_wikipedia_cc_by_sa_isolation_guards(self):
        # 1. jawiki or any non-mozc_general or share_alike=True anchor is forbidden
        with self.assertRaises(cal.LicenseIsolationError):
            cal.assert_calibration_anchor_safe("jawiki")
        with self.assertRaises(cal.LicenseIsolationError):
            cal.assert_calibration_anchor_safe("sudachidict")
        with self.assertRaises(cal.LicenseIsolationError):
            cal.assert_calibration_anchor_safe("mozc_general", share_alike=True)
        cal.assert_calibration_anchor_safe("mozc_general", share_alike=False)

        # 2. Mixing sources in one MYASRDIC binary is forbidden
        with self.assertRaises(cal.LicenseIsolationError):
            cal.assert_single_dictionary_binary_isolation(["sudachidict", "jawiki"])
        with self.assertRaises(cal.LicenseIsolationError):
            cal.assert_single_dictionary_binary_isolation(["mozc_general", "place_names"])
        self.assertEqual(
            cal.assert_single_dictionary_binary_isolation(["jawiki", "jawiki"]), "jawiki"
        )

        # 3. Score cache for jawiki cannot share anchor score cache path
        with tempfile.TemporaryDirectory() as tmp:
            anchor_cache = os.path.join(tmp, "scores_mozc_general.tsv")
            wiki_cache = os.path.join(tmp, "scores_jawiki.tsv")
            with self.assertRaises(cal.LicenseIsolationError):
                cal.assert_score_cache_isolated(anchor_cache, anchor_cache, "jawiki")
            cal.assert_score_cache_isolated(anchor_cache, wiki_cache, "jawiki")

            # 4. Packager channel isolation & tag validation
            jp_dir = os.path.join(tmp, "jp")
            jawiki_dir = os.path.join(tmp, "jawiki")
            os.makedirs(jp_dir)
            os.makedirs(jawiki_dir)

            # Build valid minimal binary for sudachidict and jawiki
            suda_recs = [cal.TokenRecord("てすと", "テスト", 4500, 1851, 1851, "sudachidict", 4500)]
            cal.compile_myasrdic_v1(
                suda_recs,
                "sudachidict",
                os.path.join(jp_dir, "dict_sudachidict.bin"),
                os.path.join(jp_dir, "dict_sudachidict.bin.gz"),
            )
            with open(os.path.join(jp_dir, "LICENSE_dict_sudachidict.txt"), "w", encoding="utf-8") as f:
                f.write(cal.build_dictionary_license_text("sudachidict", calibrated=True))

            wiki_recs = [cal.TokenRecord("うぃき", "ウィキ", 5000, 1917, 1917, "jawiki", 5000)]
            cal.compile_myasrdic_v1(
                wiki_recs,
                "jawiki",
                os.path.join(jawiki_dir, "dict_jawiki.bin"),
                os.path.join(jawiki_dir, "dict_jawiki.bin.gz"),
            )
            with open(os.path.join(jawiki_dir, "LICENSE_dict_jawiki.txt"), "w", encoding="utf-8") as f:
                f.write("Missing attribution\n")

            # Missing CC BY-SA & Wikipedia text in LICENSE_dict_jawiki.txt must fail
            with self.assertRaises(cal.LicenseIsolationError):
                pkg.package_jp_release(
                    channel="jawiki",
                    tag="lexicon-jawiki-latest",
                    snapshot_tag="lexicon-jawiki-2026.12",
                    input_dir=jawiki_dir,
                    out_dir=os.path.join(tmp, "out_bad_lic"),
                    dicts=["jawiki"],
                )

            # Fix license file, then test cross-channel rejections
            with open(os.path.join(jawiki_dir, "LICENSE_dict_jawiki.txt"), "w", encoding="utf-8") as f:
                f.write(cal.build_dictionary_license_text("jawiki", calibrated=True))

            with self.assertRaises(cal.LicenseIsolationError):
                pkg.package_jp_release(
                    channel="jp",
                    tag="lexicon-jp-latest",
                    snapshot_tag="lexicon-jp-2026.12",
                    input_dir=jp_dir,
                    out_dir=os.path.join(tmp, "out_cross1"),
                    dicts=["sudachidict", "jawiki"],
                )
            with self.assertRaises(cal.LicenseIsolationError):
                pkg.package_jp_release(
                    channel="jawiki",
                    tag="lexicon-jawiki-latest",
                    snapshot_tag="lexicon-jawiki-2026.12",
                    input_dir=jawiki_dir,
                    out_dir=os.path.join(tmp, "out_cross2"),
                    dicts=["sudachidict"],
                )

            # Rogue jawiki file placed inside jp input_dir must be blocked
            with open(os.path.join(jp_dir, "dict_jawiki.bin.gz"), "wb") as f:
                f.write(b"rogue")
            with self.assertRaises(cal.LicenseIsolationError):
                pkg.package_jp_release(
                    channel="jp",
                    tag="lexicon-jp-latest",
                    snapshot_tag="lexicon-jp-2026.12",
                    input_dir=jp_dir,
                    out_dir=os.path.join(tmp, "out_rogue"),
                    dicts=["sudachidict"],
                )

        # Tag validation guards
        self.assertEqual(pkg.validate_channel_release_tag("jp", "lexicon-jp-latest"), "lexicon-jp-latest")
        self.assertEqual(pkg.validate_channel_release_tag("jawiki", "lexicon-jawiki-latest"), "lexicon-jawiki-latest")
        for bad_tag in ("v1.0.1", "main-head", "lexicon-latest", "lexicon-jawiki-latest", "../bad"):
            with self.assertRaises(ValueError):
                pkg.validate_channel_release_tag("jp", bad_tag)
        for bad_wiki_tag in ("v1.0.1", "main-head", "lexicon-latest", "lexicon-jp-latest", "lexicon-jawiki-2026"):
            with self.assertRaises(ValueError):
                pkg.validate_channel_release_tag("jawiki", bad_wiki_tag)

    def test_calibrator_monotone_accuracy_roundtrip_and_unweighted_support(self):
        rng = random.Random(42)
        anchors = []
        scores = {}
        for i in range(300):
            nll = 1.0 + (i / 299.0) * 14.0
            is_proper = (i % 3 == 0)
            lid = 1917 if is_proper else 1851
            reading = f"たんご{i}"
            surface = f"単語{i}"
            base = 3400.0 + (480.0 if is_proper else 420.0) * nll + rng.uniform(-120.0, 120.0)
            cost = int(max(3000, min(13500, round(base))))
            anchors.append(cal.TokenRecord(reading, surface, cost, lid, lid, "mozc_general", cost))
            scores[surface] = (nll, 1)

        calibrator = cal.MozcCostCalibrator.fit_from_anchors(
            anchor_records=anchors,
            scores=scores,
            anchor_source_id="mozc_general",
            min_cost_floor=3000,
            max_cost_ceiling=14000,
            min_bucket_samples=40,
        )
        self.assertGreater(calibrator.metrics["pearson_r"], 0.90)
        self.assertGreater(calibrator.metrics["spearman_rho"], 0.90)
        self.assertIn("noun_general", calibrator.buckets)
        self.assertIn("proper_noun", calibrator.buckets)

        # Monotonicity check: lower NLL (more common) <= higher NLL (rarer)
        common_cost = calibrator.predict_cost("きょう", "今日", 1851, nll=2.0, orig_cost=None)
        rare_cost = calibrator.predict_cost("きょう", "今日", 1851, nll=12.0, orig_cost=None)
        self.assertLessEqual(common_cost, rare_cost)
        self.assertGreaterEqual(common_cost, calibrator.cost_floor)
        self.assertLessEqual(rare_cost, 14000)

        # JSON serialization round-trip preserves exact predictions
        restored = cal.MozcCostCalibrator.from_dict(json.loads(json.dumps(calibrator.to_dict())))
        self.assertEqual(
            restored.predict_cost("しんご", "新語", 1851, nll=5.5, orig_cost=None),
            calibrator.predict_cost("しんご", "新語", 1851, nll=5.5, orig_cost=None),
        )

    def test_end_to_end_pipeline_and_channel_isolated_packaging(self):
        rng = random.Random(7)
        with tempfile.TemporaryDirectory() as tmp:
            input_dir = os.path.join(tmp, "inputs")
            scores_dir = os.path.join(tmp, "scores")
            build_dir = os.path.join(tmp, "build")
            os.makedirs(input_dir)
            os.makedirs(scores_dir)

            mozc_tsv = os.path.join(input_dir, "mozc.tsv")
            suda_tsv = os.path.join(input_dir, "sudachi.tsv")
            unweighted_place_tsv = os.path.join(input_dir, "place_unweighted.tsv")
            jawiki_bz2 = os.path.join(input_dir, "jawiki.txt.bz2")

            anchor_score_rows = []
            with open(mozc_tsv, "w", encoding="utf-8") as f:
                for i in range(120):
                    nll = 1.5 + (i / 119.0) * 12.0
                    cost = int(3200 + 450 * nll + rng.uniform(-60, 60))
                    surf = f"基本語{i}"
                    f.write(f"きほん{i}\t1851\t1851\t{cost}\t{surf}\n")
                    anchor_score_rows.append((surf, nll, 1))
            cal.append_score_cache(os.path.join(scores_dir, "scores_mozc_general.tsv"), anchor_score_rows)

            with open(suda_tsv, "w", encoding="utf-8") as f:
                f.write("すだち\t1851\t1851\t8800\t巣立ち\n")
                f.write("ぎじゅつ\t1851\t1851\t9200\t技術用語\n")
            cal.append_score_cache(
                os.path.join(scores_dir, "scores_sudachidict.tsv"),
                [("巣立ち", 2.0, 1), ("技術用語", 11.5, 2)],
            )

            # Unweighted 2-column dictionary
            with open(unweighted_place_tsv, "w", encoding="utf-8") as f:
                f.write("とうきょうえき\t東京駅\n")
                f.write("ちんちくりんえき\t珍竹林駅\n")
            cal.append_score_cache(
                os.path.join(scores_dir, "scores_place_names.tsv"),
                [("東京駅", 2.2, 2), ("珍竹林駅", 13.0, 3)],
            )

            with bz2.open(jawiki_bz2, "wt", encoding="utf-8") as f:
                f.write("うぃきぺでぃあ\t1917\t1917\t8900\tウィキペディア\n")
                f.write("みちのたいとる\t1917\t1917\t8900\t未知のタイトル\n")
            cal.append_score_cache(
                os.path.join(scores_dir, "scores_jawiki.tsv"),
                [("ウィキペディア", 2.5, 2), ("未知のタイトル", 12.5, 3)],
            )

            summary = cal.run_pipeline(
                dicts=["mozc_general", "sudachidict", "place_names", "jawiki"],
                input_dir=input_dir,
                scores_dir=scores_dir,
                out_dir=build_dir,
                backend="cached",
                min_bucket_samples=20,
                offline=True,
                explicit_inputs={
                    "mozc_general": [mozc_tsv],
                    "sudachidict": [suda_tsv],
                    "place_names": [unweighted_place_tsv],
                    "jawiki": [jawiki_bz2],
                },
            )

            self.assertIn("mozc_general", summary["jp"])
            self.assertIn("sudachidict", summary["jp"])
            self.assertIn("place_names", summary["jp"])
            self.assertNotIn("jawiki", summary["jp"])
            self.assertIn("jawiki", summary["jawiki"])

            jp_out = os.path.join(tmp, "release_jp")
            wiki_out = os.path.join(tmp, "release_jawiki")

            jp_meta = pkg.package_jp_release(
                channel="jp",
                tag="lexicon-jp-latest",
                snapshot_tag="lexicon-jp-2026.12",
                input_dir=os.path.join(build_dir, "jp"),
                out_dir=jp_out,
                dicts=["mozc_general", "sudachidict", "place_names"],
                git_sha="deadbeef",
                run_id=101,
                published_at_ms=1765315200000,
            )
            wiki_meta = pkg.package_jp_release(
                channel="jawiki",
                tag="lexicon-jawiki-latest",
                snapshot_tag="lexicon-jawiki-2026.12",
                input_dir=os.path.join(build_dir, "jawiki"),
                out_dir=wiki_out,
                dicts=["jawiki"],
                git_sha="deadbeef",
                run_id=101,
                published_at_ms=1765315200000,
            )

            self.assertFalse(jp_meta["shareAlike"])
            self.assertTrue(wiki_meta["shareAlike"])
            self.assertNotIn("jawiki", jp_meta["assets"])
            self.assertEqual(list(wiki_meta["assets"].keys()), ["jawiki"])

            # Verify SHA256SUMS.txt and gzip payloads for both isolated channels
            for rel_dir in (jp_out, wiki_out):
                with open(os.path.join(rel_dir, "SHA256SUMS.txt"), "r", encoding="utf-8") as f_sums:
                    for line in f_sums:
                        digest, fname = line.strip().split("  ", 1)
                        with open(os.path.join(rel_dir, fname), "rb") as f_bin:
                            self.assertEqual(hashlib.sha256(f_bin.read()).hexdigest(), digest)

    def test_upstream_change_detector_atom_parsing_and_channel_isolation(self):
        sample_atom = """<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <updated>2026-12-01T00:00:00Z</updated>
          <entry>
            <id>tag:github.com,2008:Grit::Commit/abc12345</id>
            <updated>2026-12-05T12:34:56Z</updated>
            <title>Monthly SudachiDict update</title>
          </entry>
        </feed>
        """
        parsed = chk.parse_atom_latest_entry(sample_atom)
        expected_ms = chk.parse_iso8601_to_ms("2026-12-05T12:34:56Z")
        self.assertEqual(parsed["updatedAtMs"], expected_ms)
        self.assertEqual(parsed["commitId"], "abc12345")
        self.assertEqual(parsed["title"], "Monthly SudachiDict update")

        all_dicts = [
            "mozc_general",
            "sudachidict",
            "place_names",
            "personal_names",
            "emoji_symbols",
            "jawiki",
        ]
        t_old = chk.parse_iso8601_to_ms("2026-12-01T00:00:00Z")
        t_pub = chk.parse_iso8601_to_ms("2026-12-03T00:00:00Z")
        t_new = chk.parse_iso8601_to_ms("2026-12-05T00:00:00Z")

        upstream_all_old = {d: {"updatedAtMs": t_old, "updatedAtIso": "2026-12-01T00:00:00Z"} for d in all_dicts}
        jp_meta_complete = {
            "publishedAtMs": t_pub,
            "assets": {d: {} for d in all_dicts if d != "jawiki"},
        }
        jawiki_meta_complete = {
            "publishedAtMs": t_pub,
            "assets": {"jawiki": {}},
        }

        # 1. Unpublished releases -> mark all requested dicts as not_yet_published, isolated channels
        unpub = chk.evaluate_upstream_changes(
            all_dicts, upstream_all_old, jp_metadata=None, jawiki_metadata=None
        )
        self.assertTrue(unpub["hasChanges"])
        self.assertTrue(unpub["jpNeedsRelease"])
        self.assertTrue(unpub["jawikiNeedsRelease"])
        self.assertNotIn("jawiki", unpub["jpBuildDicts"])
        self.assertEqual(unpub["jawikiBuildDicts"], ["jawiki"])
        self.assertEqual(unpub["dictionaries"]["sudachidict"]["reason"], "not_yet_published")

        # 2. Up-to-date releases -> zero changes, zero rebuilds
        uptodate = chk.evaluate_upstream_changes(
            all_dicts, upstream_all_old, jp_metadata=jp_meta_complete, jawiki_metadata=jawiki_meta_complete
        )
        self.assertFalse(uptodate["hasChanges"])
        self.assertFalse(uptodate["jpNeedsRelease"])
        self.assertFalse(uptodate["jawikiNeedsRelease"])
        self.assertEqual(uptodate["jpBuildDicts"], [])
        self.assertEqual(uptodate["jawikiBuildDicts"], [])

        # 3. Permissive update (sudachidict newer) -> JP rebuilds all JP dicts, jawiki stays untouched
        upstream_suda = dict(upstream_all_old)
        upstream_suda["sudachidict"] = {"updatedAtMs": t_new, "updatedAtIso": "2026-12-05T00:00:00Z"}
        suda_rep = chk.evaluate_upstream_changes(
            all_dicts, upstream_suda, jp_metadata=jp_meta_complete, jawiki_metadata=jawiki_meta_complete
        )
        self.assertTrue(suda_rep["hasChanges"])
        self.assertTrue(suda_rep["jpNeedsRelease"])
        self.assertFalse(suda_rep["jawikiNeedsRelease"])
        self.assertEqual(suda_rep["jpChangedDicts"], ["sudachidict"])
        self.assertNotIn("jawiki", suda_rep["jpBuildDicts"])
        self.assertEqual(set(suda_rep["jpBuildDicts"]), {d for d in all_dicts if d != "jawiki"})
        self.assertEqual(suda_rep["jawikiBuildDicts"], [])

        # 4. Isolated jawiki update -> only jawiki rebuilds
        upstream_wiki = dict(upstream_all_old)
        upstream_wiki["jawiki"] = {"updatedAtMs": t_new, "updatedAtIso": "2026-12-05T00:00:00Z"}
        wiki_rep = chk.evaluate_upstream_changes(
            all_dicts, upstream_wiki, jp_metadata=jp_meta_complete, jawiki_metadata=jawiki_meta_complete
        )
        self.assertTrue(wiki_rep["hasChanges"])
        self.assertFalse(wiki_rep["jpNeedsRelease"])
        self.assertTrue(wiki_rep["jawikiNeedsRelease"])
        self.assertEqual(wiki_rep["jpBuildDicts"], [])
        self.assertEqual(wiki_rep["jawikiBuildDicts"], ["jawiki"])

        # 5. Anchor update (mozc_general newer, cascade_anchor=True) -> both channels recalibrate in strict isolation
        upstream_anchor = dict(upstream_all_old)
        upstream_anchor["mozc_general"] = {"updatedAtMs": t_new, "updatedAtIso": "2026-12-05T00:00:00Z"}
        anchor_rep = chk.evaluate_upstream_changes(
            all_dicts, upstream_anchor, jp_metadata=jp_meta_complete, jawiki_metadata=jawiki_meta_complete
        )
        self.assertTrue(anchor_rep["hasChanges"])
        self.assertTrue(anchor_rep["anchorUpdated"])
        self.assertTrue(anchor_rep["jpNeedsRelease"])
        self.assertTrue(anchor_rep["jawikiNeedsRelease"])
        self.assertNotIn("jawiki", anchor_rep["jpBuildDicts"])
        self.assertEqual(anchor_rep["jawikiBuildDicts"], ["jawiki"])
        self.assertEqual(anchor_rep["dictionaries"]["jawiki"]["reason"], "anchor_mozc_general_updated")
        self.assertEqual(anchor_rep["dictionaries"]["emoji_symbols"]["reason"], "up_to_date")


if __name__ == "__main__":
    unittest.main()
