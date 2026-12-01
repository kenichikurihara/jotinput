#!/usr/bin/env python3
"""Offline unit tests for the periodic English lexicon pipeline."""

import contextlib
import io
import os
import struct
import sys
import tempfile
import unittest
from unittest import mock

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

import audit_english_lexicon_diff as auditor  # noqa: E402
import build_english_case_model as builder  # noqa: E402
import fetch_english_upstream_corpora as fetcher  # noqa: E402


def _pack_gguf_str(text: str) -> bytes:
    raw = text.encode("utf-8")
    return struct.pack("<Q", len(raw)) + raw


def _write_synthetic_gguf(path: str, tokens) -> None:
    payload = bytearray()
    payload.extend(b"GGUF")
    # version=3, n_tensors=0, n_kv=2
    payload.extend(struct.pack("<IQQ", 3, 0, 2))
    # First KV: general.architecture = "llama" (type 8 = string)
    payload.extend(_pack_gguf_str("general.architecture"))
    payload.extend(struct.pack("<I", 8))
    payload.extend(_pack_gguf_str("llama"))
    # Second KV: tokenizer.ggml.tokens = string[] (type 9 = array, etype 8 = string)
    payload.extend(_pack_gguf_str("tokenizer.ggml.tokens"))
    payload.extend(struct.pack("<IIQ", 9, 8, len(tokens)))
    for tok in tokens:
        payload.extend(_pack_gguf_str(tok))
    with open(path, "wb") as f:
        f.write(payload)


def _baseline_stats():
    return {
        "used_live_nltk": False,
        "nltk_lex_seed": 1000,
        "nltk_lower_seed": 2000,
        "futo_words": 30000,
        "aspell_words": 50000,
        "debian_source": "fetched_xz",
        "debian_files": 1,
        "homebrew_formulas": 7000,
        "homebrew_casks": 7000,
        "mozc_oss_files": 10,
        "mozc_oss_source": "fetched",
        "mozc_ut_files": 2,
        "gguf_files": 19,
        "gguf_source": "fetched",
        "docs_files": 10,
    }


class TestPeriodicEnglishLexiconPipeline(unittest.TestCase):
    def test_fetcher_sources_include_all_upstream_corpora_and_mozc_oss_shards(self):
        names = {src["name"]: src for src in fetcher.SOURCES}
        for required in (
            "debian_translation_en",
            "homebrew_formula",
            "homebrew_cask",
            "mozcdic_ut_jawiki",
            "mozcdic_ut_sudachidict",
        ):
            self.assertIn(required, names)

        for i in range(10):
            shard_name = f"mozc_oss_dictionary{i:02d}"
            self.assertIn(shard_name, names)
            shard = names[shard_name]
            self.assertEqual(shard["filename"], f"mozc_oss/dictionary{i:02d}.txt")
            self.assertTrue(
                any(f"/dictionary{i:02d}.txt" in u for u in shard["urls"]),
                f"Expected dictionary{i:02d}.txt URL in {shard['urls']}",
            )

    def test_fetch_gguf_vocabs_reuses_local_llama_cpp_without_git(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo_root = os.path.join(tmp, "repo")
            out_dir = os.path.join(repo_root, "tools", "data_sources", "english_corpora")
            local_models = os.path.join(repo_root, "tools", "llama_cpp_src", "models")
            os.makedirs(local_models, exist_ok=True)
            os.makedirs(out_dir, exist_ok=True)
            for idx in range(3):
                _write_synthetic_gguf(os.path.join(local_models, f"ggml-vocab-m{idx}.gguf"), ["\u2581Hello"])

            with mock.patch.object(fetcher.subprocess, "run") as mock_run:
                meta = fetcher.fetch_gguf_vocabs(out_dir, repo_root, force=False, max_age_hours=24.0)

            mock_run.assert_not_called()
            self.assertEqual(meta["status"], "reused_local_llama_cpp")
            self.assertEqual(meta["files"], 3)
            self.assertGreater(meta["bytes"], 0)
            self.assertEqual(meta["dir"], "tools/llama_cpp_src/models")

    def test_validate_strict_sources_catches_missing_gguf_mozc_oss_and_apt_fallback(self):
        self.assertEqual(builder.validate_strict_sources(_baseline_stats()), [])

        no_gguf = _baseline_stats()
        no_gguf["gguf_files"] = 2
        gguf_failures = builder.validate_strict_sources(no_gguf)
        self.assertTrue(any("Tier 4 GGUF" in msg for msg in gguf_failures), gguf_failures)

        no_mozc = _baseline_stats()
        no_mozc["mozc_oss_files"] = 9
        mozc_failures = builder.validate_strict_sources(no_mozc)
        self.assertTrue(any("Tier 3A Mozc OSS" in msg for msg in mozc_failures), mozc_failures)

        apt_fallback = _baseline_stats()
        apt_fallback["debian_source"] = "apt_lists"
        apt_failures = builder.validate_strict_sources(apt_fallback)
        self.assertTrue(any("Tier 2A Debian" in msg for msg in apt_failures), apt_failures)

    def test_resolve_fetched_sources_and_read_synthetic_gguf_tokens(self):
        with tempfile.TemporaryDirectory() as tmp:
            up_dir = os.path.join(tmp, "upstream")
            mozc_dir = os.path.join(up_dir, "mozc_oss")
            gguf_dir = os.path.join(up_dir, "gguf_vocabs")
            os.makedirs(mozc_dir, exist_ok=True)
            os.makedirs(gguf_dir, exist_ok=True)

            for i in range(10):
                p = os.path.join(mozc_dir, f"dictionary{i:02d}.txt")
                with open(p, "w", encoding="utf-8") as f:
                    f.write("テスト\t0\t0\t1000\tTestWord\n")

            expected_tokens = ["<s>", "\u2581Kubernetes", "\u0120FastAPI"]
            for i in range(3):
                _write_synthetic_gguf(os.path.join(gguf_dir, f"ggml-vocab-t{i}.gguf"), expected_tokens)

            mozc_files, mozc_kind = builder.resolve_mozc_oss_files(
                upstream_dir=up_dir,
                legacy_dir=os.path.join(tmp, "nonexistent_mozc"),
            )
            self.assertEqual(mozc_kind, "fetched")
            self.assertEqual(len(mozc_files), 10)

            gguf_files, gguf_kind = builder.resolve_gguf_files(
                upstream_dir=up_dir,
                legacy_glob=os.path.join(tmp, "nonexistent_gguf", "*.gguf"),
            )
            self.assertEqual(gguf_kind, "fetched")
            self.assertEqual(len(gguf_files), 3)
            self.assertEqual(builder.read_gguf_tokens(gguf_files[0]), expected_tokens)

    def test_audit_prints_stdout_with_output_and_fails_on_excess_removal(self):
        head_case = [f"{key}\t5.000\t{surf}:1.0000" for key, surf in auditor.CANARY_LEXICON_SURFACES]
        # Add 200 extra words to HEAD so removing 20 exceeds 0.50%
        for i in range(200):
            head_case.append(f"extraword{i}\t4.000\tExtraWord{i}:1.0000")
        head_lower = [f"{w}\t8.000" for w in auditor.CANARY_LOWER_WORDS]
        head_spell = ["the", "Tailscale"]

        work_case_pass = list(head_case)
        work_case_fail = head_case[:-20]  # > 9% removal

        def fake_git_show(rel):
            if rel == auditor.CASE_REL:
                return head_case
            if rel == auditor.LOWER_REL:
                return head_lower
            return head_spell

        with tempfile.TemporaryDirectory() as tmp:
            out_md = os.path.join(tmp, "audit.md")

            def run_audit(work_case_lines):
                def fake_read_work(rel):
                    if rel == auditor.CASE_REL:
                        lines = work_case_lines
                    elif rel == auditor.LOWER_REL:
                        lines = head_lower
                    else:
                        lines = head_spell
                    nbytes = sum(len(line.encode("utf-8")) + 1 for line in lines)
                    return lines, nbytes

                stdout_buf = io.StringIO()
                stderr_buf = io.StringIO()
                with (
                    mock.patch.object(auditor, "git_show_lines", side_effect=fake_git_show),
                    mock.patch.object(auditor, "read_work_lines", side_effect=fake_read_work),
                    mock.patch.object(sys, "argv", [
                        "audit_english_lexicon_diff.py",
                        "--max-removal-pct", "0.5",
                        "--output", out_md,
                    ]),
                    contextlib.redirect_stdout(stdout_buf),
                    contextlib.redirect_stderr(stderr_buf),
                ):
                    auditor.main()
                return stdout_buf.getvalue(), stderr_buf.getvalue()

            # Pass case: stdout still receives full Markdown report even with --output
            stdout_ok, stderr_ok = run_audit(work_case_pass)
            self.assertIn("## Periodic English Lexicon Diff & Safety Audit", stdout_ok)
            self.assertIn("Canary Non-Regression", stdout_ok)
            self.assertEqual(stderr_ok, "")
            with open(out_md, "r", encoding="utf-8") as f:
                self.assertEqual(stdout_ok.rstrip("\n"), f.read().rstrip("\n"))

            # Fail case: exits non-zero AND still prints report to stdout
            stdout_fail_buf = io.StringIO()
            stderr_fail_buf = io.StringIO()
            with (
                mock.patch.object(auditor, "git_show_lines", side_effect=fake_git_show),
                mock.patch.object(
                    auditor,
                    "read_work_lines",
                    side_effect=lambda rel: (
                        (work_case_fail if rel == auditor.CASE_REL else (head_lower if rel == auditor.LOWER_REL else head_spell)),
                        1024,
                    ),
                ),
                mock.patch.object(sys, "argv", [
                    "audit_english_lexicon_diff.py",
                    "--max-removal-pct", "0.5",
                    "--output", out_md,
                ]),
                contextlib.redirect_stdout(stdout_fail_buf),
                contextlib.redirect_stderr(stderr_fail_buf),
            ):
                with self.assertRaises(SystemExit) as ctx:
                    auditor.main()
            self.assertEqual(ctx.exception.code, 1)
            self.assertIn("## Periodic English Lexicon Diff & Safety Audit", stdout_fail_buf.getvalue())
            self.assertIn("Removal pct exceeded threshold", stderr_fail_buf.getvalue())


if __name__ == "__main__":
    unittest.main()
