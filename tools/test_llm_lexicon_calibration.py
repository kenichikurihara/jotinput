#!/usr/bin/env python3
"""
Unit tests for tools/calibrate_mozc_dict_with_llm.py and tools/package_jp_lexicon_release.py,
verifying reading normalization, parser support (weighted & unweighted TSVs),
Mozc-anchored monotone calibration, MYASRDIC v1 binary verification, and strict
Wikipedia (jawiki / CC BY-SA) license isolation.
"""

import bz2
import contextlib
import gzip
import hashlib
import io
import json
import os
import random
import sys
import tempfile
import unittest
from unittest import mock
from unittest.mock import patch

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

    def test_surface_diff_tsv_gz_roundtrip_pruning_and_compatibility_guard(self):
        with tempfile.TemporaryDirectory() as tmp:
            cache_gz = os.path.join(tmp, "scores_sudachidict.tsv.gz")
            initial = {
                "東京": (2.1, 1),
                "古い語": (8.5, 2),
                "新語": (4.2, 2),
            }
            meta = {
                "score_cache_version": "1",
                "model_id": cal.DEFAULT_BIGRAM_MODEL_ID,
                "scoring_method": "bigram_factorized",
                "context_prefix": cal.DEFAULT_CONTEXT_PREFIX,
            }
            wstats = cal.write_score_cache(
                cache_gz,
                initial,
                meta=meta,
                active_surfaces=["新語", "東京"],
            )
            self.assertEqual(wstats["written"], 2)
            self.assertEqual(wstats["pruned"], 1)
            self.assertEqual(cal.resolve_score_cache_path(tmp, "sudachidict"), cache_gz)

            loaded, loaded_meta = cal.load_score_cache_with_meta(cache_gz)
            self.assertEqual(set(loaded.keys()), {"東京", "新語"})
            self.assertAlmostEqual(loaded["東京"][0], 2.1, places=5)
            self.assertEqual(loaded_meta["scoring_method"], "bigram_factorized")
            self.assertEqual(loaded_meta["model_id"], cal.DEFAULT_BIGRAM_MODEL_ID)

            diff = cal.compute_surface_diff(["東京", "新語", "差分の単語"], loaded)
            self.assertEqual(diff["totalUniqueSurfaces"], 3)
            self.assertEqual(diff["cachedHits"], 2)
            self.assertEqual(diff["addedCount"], 1)
            self.assertEqual(diff["removedCount"], 0)
            self.assertEqual(diff["addedSurfaces"], ["差分の単語"])
            self.assertTrue(diff["needsScoring"])

            # Mixing exact_autoregressive into bigram_factorized cache must fail closed
            cal.assert_score_cache_compatible(loaded_meta, "llama_bigram", cal.DEFAULT_CONTEXT_PREFIX)
            with self.assertRaises(ValueError):
                cal.assert_score_cache_compatible(loaded_meta, "hf", cal.DEFAULT_CONTEXT_PREFIX)
            with self.assertRaises(ValueError):
                cal.assert_score_cache_compatible(loaded_meta, "llama_bigram", "別コンテキスト")
            cal.assert_score_cache_compatible(
                loaded_meta, "hf", cal.DEFAULT_CONTEXT_PREFIX, allow_mixed=True
            )

    def test_differential_scoring_invokes_backend_only_for_missing_surfaces(self):
        with tempfile.TemporaryDirectory() as tmp:
            cache_tsv = os.path.join(tmp, "scores_sudachidict.tsv")
            cal.write_score_cache(
                cache_tsv,
                {"既存A": (1.5, 1), "既存B": (2.5, 1), "既存C": (3.5, 2)},
                meta={
                    "score_cache_version": "1",
                    "model_id": cal.DEFAULT_BIGRAM_MODEL_ID,
                    "scoring_method": "bigram_factorized",
                    "context_prefix": cal.DEFAULT_CONTEXT_PREFIX,
                },
            )
            recorded_calls = []

            def fake_bigram(surfaces, **kwargs):
                recorded_calls.append(list(surfaces))
                for s in surfaces:
                    yield (s, 7.25, 2)

            with patch.object(cal, "_score_with_llama_bigram", side_effect=fake_bigram):
                # 1. All cached -> zero backend calls
                res1 = cal.score_surfaces(
                    ["既存A", "既存B"],
                    cache_path=cache_tsv,
                    backend="llama_bigram",
                    source_id="sudachidict",
                )
                self.assertEqual(recorded_calls, [])
                self.assertEqual(len(res1), 3)

                # 2. Mix of cached + 2 new surfaces -> backend sees ONLY the 2 new surfaces
                res2 = cal.score_surfaces(
                    ["既存A", "新規D", "既存B", "新規E"],
                    cache_path=cache_tsv,
                    backend="llama_bigram",
                    source_id="sudachidict",
                )
                self.assertEqual(recorded_calls, [["新規D", "新規E"]])
                self.assertAlmostEqual(res2["既存A"][0], 1.5, places=5)
                self.assertAlmostEqual(res2["新規D"][0], 7.25, places=5)
                self.assertAlmostEqual(res2["新規E"][0], 7.25, places=5)

    def test_hydrate_score_caches_verifies_sha256_merges_and_enforces_cc_by_sa_isolation(self):
        rng = random.Random(99)
        with tempfile.TemporaryDirectory() as tmp:
            # Fit a real Mozc-anchored calibration model JSON
            anchors = []
            anchor_scores = {}
            for i in range(60):
                nll = 2.0 + (i / 59.0) * 10.0
                cost = int(3500 + 420 * nll + rng.uniform(-30, 30))
                surf = f"アンカー{i}"
                anchors.append(cal.TokenRecord(f"あんかー{i}", surf, cost, 1851, 1851, "mozc_general", cost))
                anchor_scores[surf] = (nll, 1)
            calibrator = cal.MozcCostCalibrator.fit_from_anchors(
                anchors,
                anchor_scores,
                model_id=cal.DEFAULT_BIGRAM_MODEL_ID,
                min_bucket_samples=15,
            )
            cal_bytes = json.dumps(calibrator.to_dict()).encode("utf-8")

            suda_gz = os.path.join(tmp, "remote_suda.tsv.gz")
            wiki_gz = os.path.join(tmp, "remote_wiki.tsv.gz")
            meta_hdr = {
                "model_id": cal.DEFAULT_BIGRAM_MODEL_ID,
                "scoring_method": "bigram_factorized",
                "context_prefix": cal.DEFAULT_CONTEXT_PREFIX,
            }
            cal.write_score_cache(suda_gz, {"遠隔語": (4.0, 2), "共通語": (3.0, 1)}, meta=meta_hdr)
            cal.write_score_cache(wiki_gz, {"百科語": (5.0, 2)}, meta=meta_hdr)
            with open(suda_gz, "rb") as f:
                suda_bytes = f.read()
            with open(wiki_gz, "rb") as f:
                wiki_bytes = f.read()

            url_bytes = {
                "https://example.test/jp/scores_sudachidict.tsv.gz": suda_bytes,
                "https://example.test/jp/calibration_model.json": cal_bytes,
                "https://example.test/jawiki/scores_jawiki.tsv.gz": wiki_bytes,
            }
            jp_meta_ok = {
                "scoreCaches": {
                    "sudachidict": {
                        "downloadUrl": "https://example.test/jp/scores_sudachidict.tsv.gz",
                        "sha256": hashlib.sha256(suda_bytes).hexdigest(),
                        "scoringMethod": "bigram_factorized",
                        "modelId": cal.DEFAULT_BIGRAM_MODEL_ID,
                    }
                },
                "calibrationModelAsset": {
                    "downloadUrl": "https://example.test/jp/calibration_model.json",
                    "sha256": hashlib.sha256(cal_bytes).hexdigest(),
                    "modelId": cal.DEFAULT_BIGRAM_MODEL_ID,
                    "anchorSourceId": "mozc_general",
                },
            }
            wiki_meta_ok = {
                "scoreCaches": {
                    "jawiki": {
                        "downloadUrl": "https://example.test/jawiki/scores_jawiki.tsv.gz",
                        "sha256": hashlib.sha256(wiki_bytes).hexdigest(),
                        "scoringMethod": "bigram_factorized",
                        "modelId": cal.DEFAULT_BIGRAM_MODEL_ID,
                    }
                }
            }

            scores_dir = os.path.join(tmp, "hydrated_scores")
            os.makedirs(scores_dir)
            # Pre-seed local cache to verify local-precedence merge
            cal.write_score_cache(
                os.path.join(scores_dir, "scores_sudachidict.tsv"),
                {"共通語": (1.1, 1), "ローカル専用": (6.6, 2)},
                meta=meta_hdr,
            )
            cal_out = os.path.join(scores_dir, "calibration_model.json")

            res = cal.hydrate_score_caches(
                dicts=["sudachidict", "jawiki"],
                scores_dir=scores_dir,
                calibration_model_out=cal_out,
                metadata_fetcher=lambda ch: jp_meta_ok if ch == "jp" else wiki_meta_ok,
                downloader=lambda url: url_bytes[url],
            )
            self.assertTrue(res["calibrationModelHydrated"])
            merged_suda = cal.load_score_cache(os.path.join(scores_dir, "scores_sudachidict.tsv"))
            self.assertAlmostEqual(merged_suda["共通語"][0], 1.1, places=5)  # local preserved
            self.assertAlmostEqual(merged_suda["遠隔語"][0], 4.0, places=5)  # remote merged
            self.assertAlmostEqual(merged_suda["ローカル専用"][0], 6.6, places=5)
            self.assertIn("百科語", cal.load_score_cache(os.path.join(scores_dir, "scores_jawiki.tsv")))
            self.assertTrue(os.path.isfile(cal_out))

            # SHA-256 tamper detection must fail
            jp_bad_sha = json.loads(json.dumps(jp_meta_ok))
            jp_bad_sha["scoreCaches"]["sudachidict"]["sha256"] = "0" * 64
            with self.assertRaises(ValueError):
                cal.hydrate_score_caches(
                    dicts=["sudachidict"],
                    scores_dir=os.path.join(tmp, "bad_sha"),
                    metadata_fetcher=lambda ch: jp_bad_sha,
                    downloader=lambda url: url_bytes[url],
                )

            # Isolation violation: jawiki cache inside jp metadata OR calibrationModelAsset inside jawiki metadata
            jp_polluted = json.loads(json.dumps(jp_meta_ok))
            jp_polluted["scoreCaches"]["jawiki"] = wiki_meta_ok["scoreCaches"]["jawiki"]
            with self.assertRaises(cal.LicenseIsolationError):
                cal.hydrate_score_caches(
                    dicts=["sudachidict"],
                    scores_dir=os.path.join(tmp, "polluted_jp"),
                    metadata_fetcher=lambda ch: jp_polluted,
                    downloader=lambda url: url_bytes[url],
                )

            wiki_polluted = json.loads(json.dumps(wiki_meta_ok))
            wiki_polluted["calibrationModelAsset"] = jp_meta_ok["calibrationModelAsset"]
            with self.assertRaises(cal.LicenseIsolationError):
                cal.hydrate_score_caches(
                    dicts=["jawiki"],
                    scores_dir=os.path.join(tmp, "polluted_wiki"),
                    metadata_fetcher=lambda ch: wiki_polluted,
                    downloader=lambda url: url_bytes[url],
                )

    def test_pipeline_calibrator_reuse_fail_on_missing_and_packaged_score_caches(self):
        rng = random.Random(123)
        with tempfile.TemporaryDirectory() as tmp:
            input_dir = os.path.join(tmp, "inputs")
            scores_dir = os.path.join(tmp, "scores")
            build_dir = os.path.join(tmp, "build")
            os.makedirs(input_dir)
            os.makedirs(scores_dir)

            anchors = []
            anchor_scores = {}
            for i in range(60):
                nll = 2.0 + (i / 59.0) * 10.0
                cost = int(3400 + 430 * nll + rng.uniform(-40, 40))
                surf = f"基本語{i}"
                anchors.append(cal.TokenRecord(f"きほん{i}", surf, cost, 1851, 1851, "mozc_general", cost))
                anchor_scores[surf] = (nll, 1)
            calibrator = cal.MozcCostCalibrator.fit_from_anchors(
                anchors,
                anchor_scores,
                model_id=cal.DEFAULT_BIGRAM_MODEL_ID,
                min_bucket_samples=15,
            )
            cal_file = os.path.join(scores_dir, "calibration_model.json")
            with open(cal_file, "w", encoding="utf-8") as f:
                json.dump(calibrator.to_dict(), f)

            suda_tsv = os.path.join(input_dir, "sudachi.tsv")
            wiki_tsv = os.path.join(input_dir, "jawiki.tsv")
            with open(suda_tsv, "w", encoding="utf-8") as f:
                f.write("すだち\t1851\t1851\t8800\t巣立ち\n")
                f.write("しんちしき\t新知識\n")
            with open(wiki_tsv, "w", encoding="utf-8") as f:
                f.write("うぃき\t1917\t1917\t8900\tウィキ\n")
                f.write("しんうぃき\t新ウィキ項目\n")

            hdr = {
                "model_id": cal.DEFAULT_BIGRAM_MODEL_ID,
                "scoring_method": "bigram_factorized",
                "context_prefix": cal.DEFAULT_CONTEXT_PREFIX,
            }
            cal.write_score_cache(os.path.join(scores_dir, "scores_sudachidict.tsv"), {"巣立ち": (2.1, 1), "削除語": (9.0, 2)}, meta=hdr)
            cal.write_score_cache(os.path.join(scores_dir, "scores_jawiki.tsv"), {"ウィキ": (2.8, 1)}, meta=hdr)

            # 1. Fail closed when missing diff scores are unhandled under backend='cached'
            with self.assertRaises(RuntimeError):
                cal.run_pipeline(
                    dicts=["sudachidict", "jawiki"],
                    input_dir=input_dir,
                    scores_dir=scores_dir,
                    out_dir=os.path.join(tmp, "fail_build"),
                    backend="cached",
                    offline=True,
                    explicit_inputs={"sudachidict": [suda_tsv], "jawiki": [wiki_tsv]},
                    calibration_model_path=cal_file,
                    fail_on_missing_scores=True,
                )

            # 2. Differential run scores ONLY missing diff words and reuses calibration_model.json
            backend_seen = []

            def fake_diff_scorer(surfaces, **kwargs):
                backend_seen.append(list(surfaces))
                for s in surfaces:
                    yield (s, 5.5, 2)

            with patch.object(cal, "_score_with_llama_bigram", side_effect=fake_diff_scorer):
                summary = cal.run_pipeline(
                    dicts=["sudachidict", "jawiki"],
                    input_dir=input_dir,
                    scores_dir=scores_dir,
                    out_dir=build_dir,
                    backend="llama_bigram",
                    offline=True,
                    explicit_inputs={"sudachidict": [suda_tsv], "jawiki": [wiki_tsv]},
                    calibration_model_path=cal_file,
                    fail_on_missing_scores=True,
                )

            self.assertTrue(summary["calibratorReused"])
            self.assertEqual(backend_seen, [["新知識"], ["新ウィキ項目"]])
            self.assertEqual(summary["jp"]["sudachidict"]["diffStats"]["cachedHits"], 1)
            self.assertEqual(summary["jp"]["sudachidict"]["diffStats"]["newlyScored"], 1)
            self.assertEqual(summary["jp"]["sudachidict"]["diffStats"]["prunedCount"], 1)
            self.assertEqual(summary["jawiki"]["jawiki"]["diffStats"]["cachedHits"], 1)
            self.assertEqual(summary["jawiki"]["jawiki"]["diffStats"]["newlyScored"], 1)

            # 3. Package both channels cleanly and verify scoreCaches + calibrationModelAsset isolation
            jp_rel = os.path.join(tmp, "rel_jp")
            wiki_rel = os.path.join(tmp, "rel_jawiki")
            jp_meta = pkg.package_jp_release(
                channel="jp",
                tag="lexicon-jp-latest",
                snapshot_tag="lexicon-jp-2026.12",
                input_dir=os.path.join(build_dir, "jp"),
                out_dir=jp_rel,
                dicts=["sudachidict"],
                git_sha="deadbeef",
                published_at_ms=1796912004848,
            )
            wiki_meta = pkg.package_jp_release(
                channel="jawiki",
                tag="lexicon-jawiki-latest",
                snapshot_tag="lexicon-jawiki-2026.12",
                input_dir=os.path.join(build_dir, "jawiki"),
                out_dir=wiki_rel,
                dicts=["jawiki"],
                git_sha="deadbeef",
                published_at_ms=1796912007538,
            )

            self.assertIn("sudachidict", jp_meta["scoreCaches"])
            self.assertEqual(jp_meta["scoreCaches"]["sudachidict"]["surfaceCount"], 2)
            self.assertEqual(jp_meta["scoreCaches"]["sudachidict"]["scoringMethod"], "bigram_factorized")
            self.assertIn("calibrationModelAsset", jp_meta)
            self.assertIn("jawiki", wiki_meta["scoreCaches"])
            self.assertEqual(wiki_meta["scoreCaches"]["jawiki"]["surfaceCount"], 2)
            self.assertNotIn("calibrationModelAsset", wiki_meta)

            # Cross-channel score / calibration asset leaks must fail
            shutil_src = os.path.join(build_dir, "jp", "calibration_model.json")
            leaked_cal = os.path.join(build_dir, "jawiki", "calibration_model.json")
            with open(shutil_src, "rb") as f_in, open(leaked_cal, "wb") as f_out:
                f_out.write(f_in.read())
            with self.assertRaises(cal.LicenseIsolationError):
                pkg.package_jp_release(
                    channel="jawiki",
                    tag="lexicon-jawiki-latest",
                    snapshot_tag="lexicon-jawiki-2026.12",
                    input_dir=os.path.join(build_dir, "jawiki"),
                    out_dir=os.path.join(tmp, "rel_leak_cal"),
                    dicts=["jawiki"],
                )
            os.remove(leaked_cal)

            leaked_wiki_scores = os.path.join(build_dir, "jp", "scores_jawiki.tsv.gz")
            with open(os.path.join(build_dir, "jawiki", "scores_jawiki.tsv.gz"), "rb") as f_in, open(leaked_wiki_scores, "wb") as f_out:
                f_out.write(f_in.read())
            with self.assertRaises(cal.LicenseIsolationError):
                pkg.package_jp_release(
                    channel="jp",
                    tag="lexicon-jp-latest",
                    snapshot_tag="lexicon-jp-2026.12",
                    input_dir=os.path.join(build_dir, "jp"),
                    out_dir=os.path.join(tmp, "rel_leak_wiki"),
                    dicts=["sudachidict"],
                )

    def test_diff_ensures_emoji_symbols_batch_jp_isolation_and_jawiki_model_id(self):
        with tempfile.TemporaryDirectory() as tmp:
            input_dir = os.path.join(tmp, "inputs")
            scores_dir = os.path.join(tmp, "scores")
            out_dir = os.path.join(tmp, "build")
            pair_dir = os.path.join(tmp, "pair_caches")
            os.makedirs(scores_dir, exist_ok=True)

            # Seed realistic Mozc anchor corpus (30 tokens across distinct costs)
            mozc_lines = [
                f"あんか{i:02d}\t1\t1\t{3500 + i * 180}\t錨語{i:02d}\n"
                for i in range(30)
            ]
            suda_lines = [
                "すだちいち\t0\t0\t8500\t酢橘新語一\n",
                "すだちにつ\t0\t0\t8500\t酢橘新語二\n",
            ]
            wiki_lines = [
                "うぃきいち\t0\t0\t8500\t百科事典項目一\n",
                "うぃきに\t0\t0\t8500\t百科事典項目二\n",
            ]
            emoji_lines = [
                "U+1F600\t😀\tえがお わらい\n",
            ]

            for sid in ("mozc_general", "sudachidict", "emoji_symbols", "jawiki"):
                os.makedirs(os.path.join(input_dir, sid), exist_ok=True)
            with open(os.path.join(input_dir, "mozc_general", "dictionary00.txt"), "w", encoding="utf-8") as f:
                f.writelines(mozc_lines)
            with bz2.open(os.path.join(input_dir, "sudachidict", "mozcdic-ut-sudachidict.txt.bz2"), "wt", encoding="utf-8") as f:
                f.writelines(suda_lines)
            with bz2.open(os.path.join(input_dir, "jawiki", "mozcdic-ut-jawiki.txt.bz2"), "wt", encoding="utf-8") as f:
                f.writelines(wiki_lines)

            # Fake downloaded emoji_data.tsv written by mocked ensure_upstream_inputs
            emoji_target = os.path.join(input_dir, "emoji_symbols", "emoji_data.tsv")
            ensure_calls = []

            def fake_ensure(source_id, inp_dir, offline=False, refresh=False):
                ensure_calls.append((source_id, offline, refresh))
                if source_id == "mozc_general":
                    return [(os.path.join(inp_dir, "mozc_general", "dictionary00.txt"), "https://example.test/dictionary00.txt")]
                if source_id == "sudachidict":
                    return [(os.path.join(inp_dir, "sudachidict", "mozcdic-ut-sudachidict.txt.bz2"), "https://example.test/mozcdic-ut-sudachidict.txt.bz2")]
                if source_id == "jawiki":
                    return [(os.path.join(inp_dir, "jawiki", "mozcdic-ut-jawiki.txt.bz2"), "https://example.test/mozcdic-ut-jawiki.txt.bz2")]
                if source_id == "emoji_symbols":
                    if not os.path.isfile(emoji_target):
                        with open(emoji_target, "w", encoding="utf-8") as f_em:
                            f_em.writelines(emoji_lines)
                    return [(emoji_target, "https://example.test/emoji_data.tsv")]
                raise AssertionError(f"Unexpected source_id {source_id}")

            with patch.object(cal, "ensure_upstream_inputs", side_effect=fake_ensure):
                diff_rep = cal.compute_corpus_diff(
                    dicts=["mozc_general", "sudachidict", "emoji_symbols", "jawiki"],
                    input_dir=input_dir,
                    scores_dir=scores_dir,
                    refresh_inputs=True,
                    offline=False,
                )

            # emoji_symbols must be ensured during diff so offline pipeline finds emoji_data.tsv
            self.assertIn(("emoji_symbols", False, True), ensure_calls)
            self.assertTrue(os.path.isfile(emoji_target))
            self.assertTrue(diff_rep["needsScoring"])
            self.assertEqual(diff_rep["dictionaries"]["mozc_general"]["addedCount"], 30)
            self.assertEqual(diff_rep["dictionaries"]["sudachidict"]["addedCount"], 2)
            self.assertEqual(diff_rep["dictionaries"]["jawiki"]["addedCount"], 2)
            self.assertEqual(diff_rep["dictionaries"]["emoji_symbols"]["calibrateByDefault"], False)

            # Mock qwen_bigram_scorer binary logging invocations & args
            fake_gguf = os.path.join(tmp, "Qwen3.5-2B-Q4_K_M.gguf")
            with open(fake_gguf, "wb") as f_gguf:
                f_gguf.write(b"GGUF_FAKE")
            invocations_log = os.path.join(tmp, "scorer_invocations.jsonl")
            mock_bin = os.path.join(tmp, "mock_qwen_bigram_scorer.py")
            with open(mock_bin, "w", encoding="utf-8") as f_bin:
                f_bin.write(
                    f"""#!/usr/bin/env python3
import json, sys

args = sys.argv[1:]
label = ""
ckpt = ""
dicts = []
i = 0
while i < len(args):
    if args[i] == "--label":
        label = args[i + 1]
        i += 2
    elif args[i] == "--checkpoint":
        ckpt = args[i + 1]
        i += 2
    elif args[i] == "--dict":
        dicts.append(args[i + 1])
        i += 2
    else:
        i += 2

with open({invocations_log!r}, "a", encoding="utf-8") as f_log:
    f_log.write(json.dumps({{"label": label, "checkpoint": ckpt, "dicts": [d.split(":")[0] for d in dicts]}}) + "\\n")

for spec in dicts:
    sid, in_path, out_path = spec.split(":", 2)
    with open(in_path, "r", encoding="utf-8") as f_in, open(out_path, "w", encoding="utf-8") as f_out:
        for idx, line in enumerate(f_in):
            surf = line.strip()
            if surf:
                f_out.write(f"{{surf}}\\t{{5.0 + idx * 0.25:.6f}}\\t2\\n")
"""
                )
            os.chmod(mock_bin, 0o755)

            # Now run pipeline strictly offline (just like CI after diff step)
            with patch.object(cal, "ensure_upstream_inputs", side_effect=fake_ensure):
                summary = cal.run_pipeline(
                    dicts=["mozc_general", "sudachidict", "emoji_symbols", "jawiki"],
                    input_dir=input_dir,
                    scores_dir=scores_dir,
                    out_dir=out_dir,
                    pair_cache_dir=pair_dir,
                    backend="llama_bigram",
                    gguf_path=fake_gguf,
                    scorer_bin=mock_bin,
                    min_bucket_samples=2,
                    offline=True,
                    fail_on_missing_scores=True,
                )

            with open(invocations_log, "r", encoding="utf-8") as f_inv:
                invocations = [json.loads(line) for line in f_inv if line.strip()]

            # Expect 2 invocations total: 1 batched JP call + 1 isolated JAWIKI call
            self.assertEqual(len(invocations), 2, invocations)
            self.assertEqual(invocations[0]["label"], "JP")
            self.assertEqual(sorted(invocations[0]["dicts"]), ["mozc_general", "sudachidict"])
            self.assertTrue(invocations[0]["checkpoint"].endswith("jp_pair_lp.bin"))
            self.assertEqual(invocations[1]["label"], "JAWIKI")
            self.assertEqual(invocations[1]["dicts"], ["JAWIKI"])
            self.assertTrue(invocations[1]["checkpoint"].endswith("jawiki_pair_lp.bin"))

            self.assertIn("emoji_symbols", summary["jp"])
            self.assertEqual(summary["jp"]["mozc_general"]["diffStats"]["newlyScored"], 30)
            self.assertEqual(summary["jp"]["sudachidict"]["diffStats"]["newlyScored"], 2)
            self.assertEqual(summary["jawiki"]["jawiki"]["diffStats"]["newlyScored"], 2)

            # Verify jawiki packaging automatically propagates scoreCaches.jawiki.modelId into top-level calibrationModel
            wiki_rel = os.path.join(tmp, "rel_jawiki")
            wiki_meta = pkg.package_jp_release(
                channel="jawiki",
                tag="lexicon-jawiki-latest",
                snapshot_tag="lexicon-jawiki-2026.12",
                input_dir=os.path.join(out_dir, "jawiki"),
                out_dir=wiki_rel,
                dicts=["jawiki"],
                git_sha="deadbeef",
            )
            self.assertEqual(wiki_meta["calibrationModel"], cal.DEFAULT_BIGRAM_MODEL_ID)
            self.assertNotIn("calibrationModelAsset", wiki_meta)

            # Also verify batch helper itself enforces strict jawiki LicenseIsolationError guard
            with self.assertRaises(cal.LicenseIsolationError):
                cal._score_channel_batch_with_llama_bigram(
                    {"mozc_general": ["テスト"], "jawiki": ["漏洩"]},
                    gguf_path=fake_gguf,
                    scorer_bin=mock_bin,
                )

    def test_score_cache_preserves_hash_prefixed_surfaces_and_headers(self):
        with tempfile.TemporaryDirectory() as tmp:
            raw_lines = [
                "# score_cache_version=1\n",
                f"# model_id={cal.DEFAULT_BIGRAM_MODEL_ID}\n",
                "# scoring_method=bigram_factorized\n",
                "# context_prefix=これは\n",
                "# comment without tabs\n",
                "# surface\tnll\tn_tokens\n",
                "#\t10.500000\t1\n",
                "#SleepMeister\t35.716318\t4\n",
                "#foo=bar\t12.345000\t2\n",
                "#Twitterトレンド大賞\t40.312198\t5\n",
                "通常語\t8.125000\t2\n",
            ]
            parsed, meta = cal.parse_score_cache_lines(raw_lines)
            self.assertEqual(meta["score_cache_version"], "1")
            self.assertEqual(meta["model_id"], cal.DEFAULT_BIGRAM_MODEL_ID)
            self.assertEqual(meta["scoring_method"], "bigram_factorized")
            self.assertEqual(meta["context_prefix"], "これは")
            self.assertNotIn("foo", meta)
            self.assertEqual(set(parsed.keys()), {"#", "#SleepMeister", "#foo=bar", "#Twitterトレンド大賞", "通常語"})
            self.assertAlmostEqual(parsed["#SleepMeister"][0], 35.716318, places=6)
            self.assertEqual(parsed["#SleepMeister"][1], 4)

            # Roundtrip .tsv + append_score_cache + .tsv.gz pruning/loading
            tsv_path = os.path.join(tmp, "scores_sudachidict.tsv")
            gz_path = os.path.join(tmp, "scores_sudachidict.tsv.gz")
            cal.write_score_cache(tsv_path, {"#SleepMeister": (35.716318, 4), "通常語": (8.125, 2)}, meta=meta)
            cal.append_score_cache(tsv_path, [("#", 10.5, 1), ("#foo=bar", 12.345, 2), ("#Twitterトレンド大賞", 40.312198, 5)], meta=meta)
            loaded_tsv, tsv_meta = cal.load_score_cache_with_meta(tsv_path)
            self.assertEqual(set(loaded_tsv.keys()), {"#", "#SleepMeister", "#foo=bar", "#Twitterトレンド大賞", "通常語"})
            self.assertEqual(tsv_meta["scoring_method"], "bigram_factorized")

            cal.write_score_cache(gz_path, loaded_tsv, meta=meta)
            cal.append_score_cache(gz_path, [("#vs WORLD", 36.054007, 3)], meta=meta)
            loaded_gz, gz_meta = cal.load_score_cache_with_meta(gz_path)
            self.assertEqual(set(loaded_gz.keys()), {"#", "#SleepMeister", "#foo=bar", "#Twitterトレンド大賞", "#vs WORLD", "通常語"})
            self.assertEqual(gz_meta["model_id"], cal.DEFAULT_BIGRAM_MODEL_ID)

            # Verify compute_corpus_diff & run_pipeline(fail_on_missing_scores=True) see 0 missing
            inp_dir = os.path.join(tmp, "inputs")
            suda_dir = os.path.join(inp_dir, "sudachidict")
            scores_dir = os.path.join(tmp, "scores")
            out_dir = os.path.join(tmp, "out")
            os.makedirs(suda_dir, exist_ok=True)
            os.makedirs(scores_dir, exist_ok=True)

            suda_bz2 = os.path.join(suda_dir, "mozcdic-ut-sudachidict.txt.bz2")
            with bz2.open(suda_bz2, "wt", encoding="utf-8") as f_bz:
                for idx, surf in enumerate(["#", "#SleepMeister", "#foo=bar", "#vs WORLD", "通常語"]):
                    f_bz.write(f"よみ{idx}\t0\t0\t8500\t{surf}\n")

            # Seed only .tsv.gz cache + valid Mozc anchor & calibration model
            suda_gz = os.path.join(scores_dir, "scores_sudachidict.tsv.gz")
            cal.write_score_cache(suda_gz, loaded_gz, meta=meta)

            diff_rep = cal.compute_corpus_diff(
                dicts=["sudachidict"],
                input_dir=inp_dir,
                scores_dir=scores_dir,
                offline=True,
                explicit_inputs={"sudachidict": [suda_bz2]},
            )
            self.assertEqual(diff_rep["totalMissing"], 0)
            self.assertFalse(diff_rep["needsScoring"])

            # Create calibrator & run fail-closed offline cached pipeline
            anchor_recs = [
                cal.TokenRecord(f"あ{i}", f"語{i}", 3600 + i * 200, 1851, 1851, "mozc_general", 3600 + i * 200)
                for i in range(25)
            ]
            anchor_scores = {f"語{i}": (4.0 + i * 0.3, 1) for i in range(25)}
            calibrator = cal.MozcCostCalibrator.fit_from_anchors(anchor_recs, anchor_scores, model_id=cal.DEFAULT_BIGRAM_MODEL_ID, min_bucket_samples=2)
            cal_path = os.path.join(tmp, "calibration_model.json")
            with open(cal_path, "w", encoding="utf-8") as f_cal:
                json.dump(calibrator.to_dict(), f_cal)

            summary = cal.run_pipeline(
                dicts=["sudachidict"],
                input_dir=inp_dir,
                scores_dir=scores_dir,
                out_dir=out_dir,
                backend="cached",
                calibration_model_path=cal_path,
                offline=True,
                fail_on_missing_scores=True,
                explicit_inputs={"sudachidict": [suda_bz2]},
            )
            self.assertEqual(summary["jp"]["sudachidict"]["diffStats"]["missingAfterScoring"], 0)
            self.assertEqual(summary["jp"]["sudachidict"]["diffStats"]["cachedHits"], 5)
            exported_scores, _ = cal.load_score_cache_with_meta(os.path.join(out_dir, "jp", "scores_sudachidict.tsv.gz"))
            self.assertEqual(set(exported_scores.keys()), {"#", "#SleepMeister", "#foo=bar", "#vs WORLD", "通常語"})

    def test_compare_jp_channel_release_content_and_cli_mode(self):
        base_jp = {
            "channel": "jp",
            "tag": "lexicon-jp-latest",
            "snapshotTag": "lexicon-jp-2026.12",
            "version": "2026.12",
            "gitSha": "1111111",
            "runId": 100,
            "publishedAtMs": 1000,
            "assets": {
                "mozc_general": {
                    "sha256": "aaaa",
                    "uncompressedSha256": "bbbb",
                    "licenseSha256": "cccc",
                },
            },
            "scoreCaches": {
                "mozc_general": {
                    "sha256": "dddd",
                    "surfaceCount": 123,
                },
            },
            "calibrationModelAsset": {
                "sha256": "eeee",
            },
        }

        # 1. Unpublished -> changed=True
        unpub = chk.compare_jp_channel_release_content("jp", base_jp, None)
        self.assertTrue(unpub["changed"])
        self.assertEqual(unpub["reason"], "not_yet_published")
        self.assertEqual(unpub["changedItems"], ["mozc_general"])

        # 2. Only volatile metadata differs -> changed=False
        newer_volatile = json.loads(json.dumps(base_jp))
        newer_volatile["snapshotTag"] = "lexicon-jp-2027.01"
        newer_volatile["version"] = "2027.01"
        newer_volatile["gitSha"] = "2222222"
        newer_volatile["runId"] = 200
        newer_volatile["publishedAtMs"] = 9999
        same_res = chk.compare_jp_channel_release_content("jp", newer_volatile, base_jp)
        self.assertFalse(same_res["changed"])
        self.assertEqual(same_res["reason"], "up_to_date")
        self.assertEqual(same_res["changedItems"], [])
        self.assertEqual(same_res["publishedTag"], "lexicon-jp-2026.12")

        # 3. Changed uncompressedSha256 -> changed=True
        diff_bin = json.loads(json.dumps(base_jp))
        diff_bin["assets"]["mozc_general"]["uncompressedSha256"] = "ffff"
        bin_res = chk.compare_jp_channel_release_content("jp", diff_bin, base_jp)
        self.assertTrue(bin_res["changed"])
        self.assertEqual(bin_res["changedItems"], ["asset:mozc_general"])

        # 4. Changed scoreCaches -> changed=True
        diff_cache = json.loads(json.dumps(base_jp))
        diff_cache["scoreCaches"]["mozc_general"]["surfaceCount"] = 124
        cache_res = chk.compare_jp_channel_release_content("jp", diff_cache, base_jp)
        self.assertTrue(cache_res["changed"])
        self.assertEqual(cache_res["changedItems"], ["scoreCache:mozc_general"])

        # 5. Changed calibrationModelAsset -> changed=True
        diff_cal = json.loads(json.dumps(base_jp))
        diff_cal["calibrationModelAsset"]["sha256"] = "9999"
        cal_res = chk.compare_jp_channel_release_content("jp", diff_cal, base_jp)
        self.assertTrue(cal_res["changed"])
        self.assertEqual(cal_res["changedItems"], ["calibrationModelAsset"])

        # 6. Mismatched channel raises ValueError
        with self.assertRaises(ValueError):
            chk.compare_jp_channel_release_content("jawiki", base_jp, None)

        # 7. CLI --compare-metadata (up-to-date, changed w/ exit 10, error w/ --fail-on-error)
        with tempfile.TemporaryDirectory() as tmp:
            meta_path = os.path.join(tmp, "jp-lexicon-metadata.json")
            with open(meta_path, "w", encoding="utf-8") as f:
                json.dump(newer_volatile, f)

            buf = io.StringIO()
            with (
                mock.patch.object(chk, "fetch_published_channel_metadata", return_value=(base_jp, None)),
                mock.patch.object(sys, "argv", [
                    "check_jp_dict_upstream_changes.py",
                    "--compare-metadata", meta_path,
                    "--channel", "jp",
                    "--json",
                    "--exit-code-on-change",
                ]),
                contextlib.redirect_stdout(buf),
            ):
                chk.main()
            parsed = json.loads(buf.getvalue())
            self.assertFalse(parsed["changed"])
            self.assertEqual(parsed["reason"], "up_to_date")

            with open(meta_path, "w", encoding="utf-8") as f:
                json.dump(diff_bin, f)
            buf_chg = io.StringIO()
            with (
                mock.patch.object(chk, "fetch_published_channel_metadata", return_value=(base_jp, None)),
                mock.patch.object(sys, "argv", [
                    "check_jp_dict_upstream_changes.py",
                    "--compare-metadata", meta_path,
                    "--channel", "jp",
                    "--json",
                    "--exit-code-on-change",
                ]),
                contextlib.redirect_stdout(buf_chg),
            ):
                with self.assertRaises(SystemExit) as ctx_chg:
                    chk.main()
            self.assertEqual(ctx_chg.exception.code, 10)
            self.assertTrue(json.loads(buf_chg.getvalue())["changed"])

            buf_err = io.StringIO()
            with (
                mock.patch.object(chk, "fetch_published_channel_metadata", return_value=(None, "HTTP 500")),
                mock.patch.object(sys, "argv", [
                    "check_jp_dict_upstream_changes.py",
                    "--compare-metadata", meta_path,
                    "--channel", "jp",
                    "--json",
                    "--fail-on-error",
                ]),
                contextlib.redirect_stdout(buf_err),
            ):
                with self.assertRaises(SystemExit) as ctx_err:
                    chk.main()
            self.assertEqual(ctx_err.exception.code, 1)
            self.assertEqual(json.loads(buf_err.getvalue())["reason"], "metadata_fetch_error")


if __name__ == "__main__":
    unittest.main()
