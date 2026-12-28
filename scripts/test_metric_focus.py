"""Unit tests for scripts/metric_focus.py and docs/metrics_hierarchy.json."""
from __future__ import annotations

import copy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import metric_focus  # noqa: E402


class MetricFocusTests(unittest.TestCase):
    def setUp(self) -> None:
        self.data = metric_focus.load_hierarchy()

    def test_hierarchy_validates_cleanly(self) -> None:
        errors = metric_focus.validate_hierarchy(self.data)
        self.assertEqual(errors, [], f"Unexpected validation errors: {errors}")

    def test_weight_sum_violation_is_detected(self) -> None:
        bad = copy.deepcopy(self.data)
        bad["l1_cujs"]["CUJ-1"]["weight"] = 0.50
        errors = metric_focus.validate_hierarchy(bad)
        self.assertTrue(any("sum to 1.0" in e for e in errors), errors)

    def test_orphan_l2_metric_is_detected(self) -> None:
        bad = copy.deepcopy(self.data)
        bad["l2_metrics"]["orphan_metric"] = {
            "name": "Orphan",
            "parent_l1": ["CUJ-1"],
            "time_term": "T_correct",
            "metrics": ["X"],
            "eis_status": "standalone",
            "wired_into_eis": False,
        }
        errors = metric_focus.validate_hierarchy(bad)
        self.assertTrue(any("orphan_metric" in e for e in errors), errors)

    def test_match_files_to_features(self) -> None:
        matched = metric_focus.match_files_to_features(
            self.data,
            [
                "app/src/main/java/com/example/myasr/context/speech/JapanesePunctuationEngine.kt",
                "app/src/main/cpp/llm_reranker.cc",
                "tools/mozc_eval/evaluate_mozc.py",
            ],
        )
        self.assertEqual(matched, ["kanakanji", "reranking", "speech"])

    def test_resolve_focus_orders_primary_cuj_by_weight(self) -> None:
        res = metric_focus.resolve_focus(self.data, ["english", "speech"])
        ids = [c["id"] for c in res["primary_cujs"]]
        self.assertEqual(ids, ["CUJ-1", "CUJ-4"])
        self.assertIn("G2", [g["id"] for g in res["mandatory_guardrails"]])
        self.assertIn("jp_voice_punctuation", [m["id"] for m in res["focus_l2"]])

    def test_klm_version_mismatch_is_detected(self) -> None:
        bad = copy.deepcopy(self.data)
        bad["eis_version"] = "EIS-v999"
        errors = metric_focus.validate_hierarchy(bad)
        self.assertTrue(any("eval/eis/klm.py" in e and "eis_version" in e for e in errors), errors)

    def test_klm_weight_mismatch_even_when_sum_is_one(self) -> None:
        bad = copy.deepcopy(self.data)
        bad["l1_cujs"]["CUJ-1"]["weight"] = 0.45
        bad["l1_cujs"]["CUJ-2"]["weight"] = 0.30
        errors = metric_focus.validate_hierarchy(bad)
        self.assertTrue(any("eval/eis/klm.py" in e and "weight mismatch" in e for e in errors), errors)

    def test_exact_file_matching_rejects_prefix_collision(self) -> None:
        self.assertEqual(
            metric_focus.match_files_to_features(
                self.data, ["app/src/main/java/com/example/myasr/MainActivity.kt.bak"]
            ),
            [],
        )
        self.assertEqual(
            metric_focus.match_files_to_features(
                self.data, ["app/src/main/java/com/example/myasr/DictionaryActivity.kt"]
            ),
            ["vocabulary"],
        )
        self.assertEqual(
            metric_focus.match_files_to_features(
                self.data, ["app/src/main/java/com/example/myasr/OnboardingActivity.kt"]
            ),
            ["ime"],
        )
        self.assertEqual(
            metric_focus.match_files_to_features(self.data, ["eval/english_voice/dataset.json"]),
            ["english", "speech"],
        )

    def test_directory_path_without_trailing_slash_is_detected(self) -> None:
        bad = copy.deepcopy(self.data)
        bad["features"]["kanakanji"]["paths"][0] = bad["features"]["kanakanji"]["paths"][0].rstrip("/")
        errors = metric_focus.validate_hierarchy(bad)
        self.assertTrue(any("must end with '/'" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
